package com.sensorforward.gesture.band

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.nio.charset.StandardCharsets

data class AccelSample(val timeMs: Long, val x: Float, val y: Float, val z: Float)

data class DeviceInfo(
    val brand: String = "", val model: String = "", val osVersion: String = "",
    val platformVersion: String = "", val deviceType: String = "",
) {
    fun summary(): String = listOf(brand, model).filter { it.isNotBlank() }.joinToString(" ")
        .ifBlank { listOf(osVersion, platformVersion, deviceType).filter { it.isNotBlank() }.joinToString(" / ").ifBlank { "未知设备" } }
}

sealed class BandMessage {
    data class Hello(val intervalMs: Int, val device: DeviceInfo) : BandMessage()
    data class Accel(val seq: Long, val samples: List<AccelSample>) : BandMessage()
    data class Event(val event: String, val intervalMs: Int) : BandMessage()
    data class Pong(val intervalMs: Int, val samples: Long, val sent: Long, val failed: Long) : BandMessage()
    data class Debug(val text: String) : BandMessage()
}

/** Wire protocol v1 shared with the existing watch RPK (no RPK changes needed). */
object BandProtocol {
    fun text(bytes: ByteArray?): String? {
        if (bytes == null || bytes.isEmpty()) return null
        return try {
            var s = String(bytes, StandardCharsets.UTF_8).trim()
            if (s.isEmpty()) return null
            if (s.length >= 2 && s.first() == '"' && s.endsWith('"')) {
                try { s = JSONTokener(s).nextValue().toString().trim() } catch (_: Exception) {}
            }
            if (s.isEmpty() || s.first() == '{') s else {
                val open = s.indexOf('{'); val close = s.lastIndexOf('}')
                if (open < 0 || close <= open) s else s.substring(open, close + 1)
            }
        } catch (_: Exception) { null }
    }

    private fun unwrap(raw: String): JSONObject? {
        return try {
            val obj = JSONObject(raw)
            val data = obj.opt("data")
            if (!obj.has("t")) {
                if (data is JSONObject && data.has("t")) return data
                if (data is String) {
                    val trimmed = data.trim()
                    if (trimmed.startsWith("{")) {
                        try {
                            val inner = JSONObject(trimmed)
                            if (inner.has("t")) return inner
                        } catch (_: Exception) {}
                    }
                }
            }
            obj
        } catch (_: Exception) { null }
    }

    fun parse(bytes: ByteArray?): BandMessage? {
        val obj = unwrap(text(bytes) ?: return null) ?: return null
        return try {
            when (obj.optString("t", "")) {
                "a" -> {
                    val arr = obj.optJSONArray("d") ?: return null
                    val scale = obj.optInt("u", 1).let { if (it > 0) it.toDouble() else 1.0 }
                    val ts = obj.optLong("ts", 0L)
                    val dt = obj.optInt("dt", 0)
                    val tt = obj.optJSONArray("tt")
                    val samples = ArrayList<AccelSample>(arr.length())
                    for (i in 0 until arr.length()) {
                        val row = arr.optJSONArray(i) ?: continue
                        if (row.length() < 3) continue
                        val offset = when {
                            tt != null && i < tt.length() -> tt.optLong(i, 0L)
                            else -> (i * dt).toLong()
                        }
                        samples.add(
                            AccelSample(
                                timeMs = ts + offset,
                                x = (row.optDouble(0, 0.0) / scale).toFloat(),
                                y = (row.optDouble(1, 0.0) / scale).toFloat(),
                                z = (row.optDouble(2, 0.0) / scale).toFloat(),
                            )
                        )
                    }
                    BandMessage.Accel(obj.optLong("s", 0L), samples)
                }
                "hello" -> {
                    val dev = obj.optJSONObject("dev")
                    BandMessage.Hello(
                        intervalMs = obj.optInt("interval", 0),
                        device = DeviceInfo(
                            brand = dev?.optString("brand", "") ?: "",
                            model = dev?.optString("model", "") ?: "",
                            osVersion = dev?.optString("osVersion", "") ?: "",
                            platformVersion = dev?.optString("platformVersion", "") ?: "",
                            deviceType = dev?.optString("deviceType", "") ?: "",
                        ),
                    )
                }
                "evt" -> BandMessage.Event(obj.optString("e", ""), obj.optInt("interval", 0))
                "pong" -> BandMessage.Pong(obj.optInt("interval", 0), obj.optLong("samples", 0L), obj.optLong("sent", 0L), obj.optLong("failed", 0L))
                "dbg" -> BandMessage.Debug(obj.toString())
                else -> null
            }
        } catch (_: Exception) { null }
    }

    fun command(c: String, r: Int = 0): ByteArray {
        val obj = JSONObject()
        try {
            obj.put("t", "cmd"); obj.put("c", c)
            if (r > 0) obj.put("r", r)
        } catch (_: Exception) {}
        return obj.toString().toByteArray(StandardCharsets.UTF_8)
    }
}
