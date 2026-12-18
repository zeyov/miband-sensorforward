package com.sensorforward.gesture.sensor

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.nio.charset.StandardCharsets

/**
 * Wire protocol v1 (backward compatible with v1.0.x, extended in v1.1.0).
 *
 * Watch -> phone:
 *   {t:"hello", v:1, ts, interval, dev:{brand,model,osVersion,platformVersion,deviceType}}
 *   {t:"a", s:seq, ts:firstSampleEpochMs, dt:nominalIntervalMs, u:1000,
 *          d:[[x,y,z]*milli-g...], tt:[offsetMsFromTs...]}
 *   {t:"evt", v:1, ts, e:"ready|start|stop|rate|error", interval?, ...}
 *   {t:"pong", v:1, ts, interval, samples, sent, failed}
 *   {t:"dbg", ...} (ignored by phone)
 *
 * Phone -> watch:
 *   {t:"cmd", c:"start|stop|ping|rate", r?:intervalMs}
 */
object Protocol {
    const val VERSION = 1
    const val TYPE_ACCEL = "a"
    const val TYPE_HELLO = "hello"
    const val TYPE_EVENT = "evt"
    const val TYPE_PONG = "pong"
    const val TYPE_DBG = "dbg"

    data class DeviceInfo(
        val brand: String = "",
        val model: String = "",
        val osVersion: String = "",
        val platformVersion: String = "",
        val deviceType: String = ""
    ) {
        fun summary(): String {
            val name = listOf(brand, model).filter { it.isNotBlank() }.joinToString(" ")
            val extra = listOf(osVersion, platformVersion, deviceType).filter { it.isNotBlank() }.joinToString(" / ")
            return when {
                name.isBlank() -> extra.ifBlank { "未知设备" }
                extra.isBlank() -> name
                else -> "$name ($extra)"
            }
        }
    }

    class Message {
        var type: String = ""
        var version: Int = 0
        var ts: Long = 0
        var seq: Long = 0
        var samplePeriodMs: Int = 0
        var samples: List<DoubleArray> = emptyList()
        var sampleOffsets: LongArray? = null
        var intervalMs: Int = 0
        var event: String = ""
        var sent: Long = 0
        var failed: Long = 0
        var device: DeviceInfo = DeviceInfo()
    }

    fun parse(bytes: ByteArray?): Message? {
        val raw = text(bytes) ?: return null
        val obj = unwrap(raw) ?: return null
        try {
            val msg = Message()
            msg.type = obj.optString("t", "")
            msg.version = obj.optInt("v", 0)
            msg.ts = obj.optLong("ts", 0L)
            when (msg.type) {
                TYPE_ACCEL -> {
                    msg.seq = obj.optLong("s", 0L)
                    msg.samplePeriodMs = obj.optInt("dt", 0)
                    val arr = obj.optJSONArray("d") ?: return null
                    val scale = obj.optInt("u", 1).let { if (it > 0) it.toDouble() else 1.0 }
                    val list = ArrayList<DoubleArray>(arr.length())
                    for (i in 0 until arr.length()) {
                        val row = arr.optJSONArray(i)
                        if (row != null && row.length() >= 3) {
                            list.add(
                                doubleArrayOf(
                                    row.optDouble(0, 0.0) / scale,
                                    row.optDouble(1, 0.0) / scale,
                                    row.optDouble(2, 0.0) / scale
                                )
                            )
                        }
                    }
                    msg.samples = list
                    val tt = obj.optJSONArray("tt")
                    if (tt != null && tt.length() == list.size) {
                        val offsets = LongArray(tt.length())
                        for (i in 0 until tt.length()) offsets[i] = tt.optLong(i, 0L)
                        msg.sampleOffsets = offsets
                    }
                }
                TYPE_HELLO -> {
                    msg.intervalMs = obj.optInt("interval", 0)
                    val dev = obj.optJSONObject("dev")
                    if (dev != null) {
                        msg.device = DeviceInfo(
                            brand = dev.optString("brand", ""),
                            model = dev.optString("model", ""),
                            osVersion = dev.optString("osVersion", ""),
                            platformVersion = dev.optString("platformVersion", ""),
                            deviceType = dev.optString("deviceType", "")
                        )
                    }
                }
                TYPE_EVENT -> {
                    msg.event = obj.optString("e", "")
                    msg.intervalMs = obj.optInt("interval", 0)
                }
                TYPE_PONG -> {
                    msg.sent = obj.optLong("sent", 0L)
                    msg.failed = obj.optLong("failed", 0L)
                    msg.intervalMs = obj.optInt("interval", 0)
                }
                else -> Unit
            }
            return msg
        } catch (_: Exception) {
            return null
        }
    }

    fun text(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        try {
            var s = String(bytes, StandardCharsets.UTF_8).trim()
            if (s.isEmpty()) return null
            if (s.length >= 2 && s.first() == '"' && s.endsWith("\"")) {
                try {
                    s = JSONTokener(s).nextValue().toString().trim()
                } catch (_: Exception) {
                }
            }
            if (s.isEmpty() || s.first() == '{') return s
            val open = s.indexOf('{')
            val close = s.lastIndexOf('}')
            return if (open < 0 || close <= open) s else s.substring(open, close + 1)
        } catch (_: Exception) {
            return null
        }
    }

    private fun unwrap(str: String): JSONObject? {
        return try {
            val obj = JSONObject(str)
            val data = obj.opt("data")
            if (!obj.has("t")) {
                if (data is JSONObject && data.has("t")) return data
                if (data is String) {
                    val trimmed = data.trim()
                    if (trimmed.startsWith("{")) {
                        try {
                            val inner = JSONObject(trimmed)
                            if (inner.has("t")) return inner
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            obj
        } catch (_: Exception) {
            null
        }
    }

    fun preview(bytes: ByteArray?, limit: Int): String {
        if (bytes == null) return ""
        val n = minOf(bytes.size, limit)
        val sb = StringBuilder(n)
        for (i in 0 until n) {
            val v = bytes[i].toInt() and 0xFF
            sb.append(if (v < 32 || v >= 127) '.' else v.toChar())
        }
        return sb.toString()
    }

    fun command(c: String, r: Int = 0): ByteArray {
        val obj = JSONObject()
        try {
            obj.put("t", "cmd")
            obj.put("c", c)
            if (r > 0) obj.put("r", r)
        } catch (_: Exception) {
        }
        return obj.toString().toByteArray(StandardCharsets.UTF_8)
    }
}
