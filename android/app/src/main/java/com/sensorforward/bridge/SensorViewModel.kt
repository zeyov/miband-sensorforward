package com.sensorforward.bridge

import android.app.Application
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sensorforward.bridge.data.CsvRecorder
import com.sensorforward.bridge.model.Protocol
import com.sensorforward.bridge.model.SignalProcessor
import com.sensorforward.bridge.net.NetworkForwarder
import com.sensorforward.bridge.net.NetworkForwarder.Transport
import com.sensorforward.bridge.sensor.WearableController
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

class WaveBuffer(val capacity: Int = 480) {
    private val cx = FloatArray(capacity)
    private val cy = FloatArray(capacity)
    private val cz = FloatArray(capacity)
    private var head = 0
    private var count = 0
    var revision by mutableIntStateOf(0)
        private set

    fun push(x: Float, y: Float, z: Float) {
        cx[head] = x
        cy[head] = y
        cz[head] = z
        head = (head + 1) % capacity
        if (count < capacity) count++
        revision++
    }

    fun clear() {
        head = 0
        count = 0
        revision++
    }

    fun snapshot(): Array<FloatArray> {
        val n = count
        val out = arrayOf(FloatArray(n), FloatArray(n), FloatArray(n))
        val start = if (n == capacity) head else 0
        for (i in 0 until n) {
            val idx = (start + i) % capacity
            out[0][i] = cx[idx]
            out[1][i] = cy[idx]
            out[2][i] = cz[idx]
        }
        return out
    }
}

data class UiState(
    val statusText: String = "未连接",
    val statusReady: Boolean = false,
    val nodeName: String = "",
    val nodeId: String = "",
    val wearAppInstalled: Boolean? = null,
    val listening: Boolean = false,
    val deviceBrand: String = "",
    val deviceModel: String = "",
    val deviceOs: String = "",
    val devicePlatform: String = "",
    val deviceType: String = "",
    val watchIntervalMs: Int = 60,
    val watchRunning: Boolean = false,
    val lastSampleX: Double = 0.0,
    val lastSampleY: Double = 0.0,
    val lastSampleZ: Double = 0.0,
    val magnitude: Double = 0.0,
    val hz: Double = 0.0,
    val sampleCount: Long = 0,
    val payloadCount: Int = 0,
    val lastPayloadSize: Int = 0,
    val frames: Long = 0,
    val lastSeq: Long = -1,
    val lostFrames: Long = 0,
    val gaps: Long = 0,
    val activity: String = "静止",
    val steps: Int = 0,
    val cadence: Double = 0.0,
    val rms: Double = 0.0,
    val peak: Double = 0.0,
    val pitch: Double = 0.0,
    val roll: Double = 0.0,
    val recording: Boolean = false,
    val recordFile: String = "",
    val recordRows: Long = 0,
    val recordDurationMs: Long = 0,
    val forwardEnabled: Boolean = false,
    val forwardTransport: Transport = Transport.UDP,
    val forwardHost: String = "192.168.1.100",
    val forwardPort: String = "9000",
    val forwardState: String = "OFF",
    val forwardChunks: Long = 0,
    val forwardBytes: Long = 0,
    val forwardErrors: Long = 0,
    val forwardDropped: Long = 0,
    val forwardLastError: String = "",
    val lastFrameAt: Long = 0,
    val linkStale: Boolean = false,
    val apkCertShort: String = ""
)

class SensorViewModel(app: Application) : AndroidViewModel(app), WearableController.Callback {

    companion object {
        val RATE_OPTIONS = listOf(20, 60, 200)
        private const val PREFS = "sensor_forward_prefs"
        private const val KEY_HOST = "forward_host"
        private const val KEY_PORT = "forward_port"
        private const val KEY_TRANSPORT = "forward_transport"
    }

    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val processor = SignalProcessor()
    private val recorder = CsvRecorder()
    private val forwarder = NetworkForwarder()
    private val wearable = WearableController(app, this)
    private val sampleTimes = ArrayDeque<Long>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    val wave = WaveBuffer()
    val logs = mutableStateListOf<String>()

    var state by mutableStateOf(UiState())
        private set

    private var lastSeq = -1L
    private var lostFrames = 0L
    private var lastIntervalMs = 60
    private var ignoredPayloads = 0
    private var lastFrameAt = 0L
    private var lastPingAt = 0L
    private var lastPongLogAt = 0L
    private var lastCsvFile: File? = null

    init {
        val savedTransport = runCatching {
            Transport.valueOf(prefs.getString(KEY_TRANSPORT, Transport.UDP.name) ?: Transport.UDP.name)
        }.getOrDefault(Transport.UDP)
        val certShort = AppSigning.shortFingerprint(app)
        val versionName = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName
        }.getOrNull() ?: ""
        state = state.copy(
            forwardHost = prefs.getString(KEY_HOST, state.forwardHost) ?: state.forwardHost,
            forwardPort = prefs.getString(KEY_PORT, state.forwardPort) ?: state.forwardPort,
            forwardTransport = savedTransport,
            apkCertShort = certShort
        )
        log("传感器中继 v$versionName · 本机签名 $certShort…")
        wearable.connect()
        viewModelScope.launch {
            while (isActive) {
                delay(220)
                tick()
            }
        }
    }

    // ---------------- Wearable callbacks ----------------

    override fun onStatus(text: String, ready: Boolean) {
        state = state.copy(
            statusText = text,
            statusReady = ready,
            listening = wearable.isListening()
        )
    }

    override fun onLog(line: String) {
        log(line)
    }

    override fun onNode(id: String, name: String, wearAppInstalled: Boolean) {
        state = state.copy(nodeId = id, nodeName = name, wearAppInstalled = wearAppInstalled)
    }

    override fun onPayload(bytes: ByteArray) {
        val size = bytes.size
        val preview = Protocol.preview(bytes, 56)
        state = state.copy(
            payloadCount = state.payloadCount + 1,
            lastPayloadSize = size,
            listening = wearable.isListening()
        )
        if (state.payloadCount <= 3) log("← 收到 $size B: $preview")
        val msg = Protocol.parse(bytes)
        if (msg == null) {
            ignoredPayloads++
            if (ignoredPayloads <= 3 || ignoredPayloads % 20 == 0) {
                log("无法解析 $size B（原样: $preview）")
            }
            return
        }
        when (msg.type) {
            Protocol.TYPE_ACCEL -> handleFrame(msg)
            Protocol.TYPE_HELLO -> handleHello(msg)
            Protocol.TYPE_EVENT -> handleEvent(msg)
            Protocol.TYPE_PONG -> handlePong(msg)
            Protocol.TYPE_DBG -> Unit // periodic watch diagnostics: intentionally silent
            else -> log("未知类型 ${msg.type}: $preview")
        }
    }

    private fun handleHello(msg: Protocol.Message) {
        val devText = if (msg.device.summary() == "未知设备") "" else "，设备 ${msg.device.summary()}"
        log("手表握手: 协议 v${msg.version}，采样间隔 ${msg.intervalMs}ms$devText")
        if (msg.intervalMs > 0) {
            lastIntervalMs = msg.intervalMs
            processor.setNominalPeriod(msg.intervalMs)
            state = state.copy(watchIntervalMs = msg.intervalMs)
        }
        state = state.copy(
            deviceBrand = msg.device.brand,
            deviceModel = msg.device.model,
            deviceOs = msg.device.osVersion,
            devicePlatform = msg.device.platformVersion,
            deviceType = msg.device.deviceType
        )
    }

    private fun handleEvent(msg: Protocol.Message) {
        val suffix = if (msg.intervalMs > 0) " (${msg.intervalMs}ms)" else ""
        log("手表事件: ${msg.event}$suffix")
        if (msg.intervalMs > 0) {
            lastIntervalMs = msg.intervalMs
            processor.setNominalPeriod(msg.intervalMs)
            state = state.copy(watchIntervalMs = msg.intervalMs)
        }
        when (msg.event) {
            "start" -> state = state.copy(watchRunning = true, linkStale = false)
            "stop" -> state = state.copy(watchRunning = false)
            "error" -> log("手表上报错误事件，请查看手表端提示")
        }
    }

    private fun handlePong(msg: Protocol.Message) {
        val now = System.currentTimeMillis()
        if (msg.intervalMs > 0) {
            lastIntervalMs = msg.intervalMs
            processor.setNominalPeriod(msg.intervalMs)
            state = state.copy(watchIntervalMs = msg.intervalMs)
        }
        if (now - lastPongLogAt > 30000L) {
            lastPongLogAt = now
            log("pong ← 手表在线，已发 ${msg.sent} 帧 / 失败 ${msg.failed}")
        }
    }

    private fun handleFrame(msg: Protocol.Message) {
        val n = msg.samples.size
        if (n == 0) return
        val period = if (msg.samplePeriodMs > 0) msg.samplePeriodMs else lastIntervalMs
        if (msg.samplePeriodMs > 0 && msg.samplePeriodMs != lastIntervalMs) {
            lastIntervalMs = msg.samplePeriodMs
        }
        processor.setNominalPeriod(period)
        processor.onFrame(n)
        val offsets = msg.sampleOffsets
        val times = LongArray(n)
        if (offsets != null && offsets.size >= n) {
            for (i in 0 until n) times[i] = msg.ts + offsets[i]
        } else {
            // Legacy frame without per-sample offsets: ts is the last sample time.
            for (i in 0 until n) times[i] = msg.ts - (n - 1 - i).toLong() * period
        }
        val activity = processor.classify()
        val recording = recorder.isRecording
        val forwarding = state.forwardEnabled
        val chunk = if (forwarding) StringBuilder() else null
        var lx = 0.0
        var ly = 0.0
        var lz = 0.0
        for (i in 0 until n) {
            val x = msg.samples[i][0]
            val y = msg.samples[i][1]
            val z = msg.samples[i][2]
            val t = times[i]
            processor.addSample(x, y, z, t)
            sampleTimes.addLast(t)
            wave.push(x.toFloat(), y.toFloat(), z.toFloat())
            if (recording || forwarding) {
                val mag = sqrt(x * x + y * y + z * z)
                val line = CsvRecorder.formatRow(
                    t, msg.seq, x, y, z, mag,
                    processor.linX(), processor.linY(), processor.linZ(),
                    processor.steps(), activity
                )
                if (recording) recorder.writeLine(line)
                if (chunk != null) chunk.append(line).append('\n')
            }
            lx = x
            ly = y
            lz = z
        }
        if (chunk != null && chunk.isNotEmpty()) forwarder.sendChunk(chunk.toString())
        if (lastSeq >= 0 && msg.seq > lastSeq + 1) {
            val lost = msg.seq - lastSeq - 1
            lostFrames += lost
            log("检测到帧序号缺口: ${lastSeq} → ${msg.seq}（丢 ${lost} 帧）")
        }
        if (msg.seq >= lastSeq) lastSeq = msg.seq
        lastFrameAt = System.currentTimeMillis()
        state = state.copy(
            lastSeq = lastSeq,
            lostFrames = lostFrames,
            lastSampleX = lx,
            lastSampleY = ly,
            lastSampleZ = lz,
            magnitude = sqrt(lx * lx + ly * ly + lz * lz),
            lastFrameAt = System.currentTimeMillis(),
            frames = processor.frames(),
            watchIntervalMs = if (msg.samplePeriodMs > 0) msg.samplePeriodMs else state.watchIntervalMs,
            linkStale = false
        )
    }

    // ---------------- periodic tick ----------------

    private fun tick() {
        val now = System.currentTimeMillis()
        while (sampleTimes.isNotEmpty()) {
            val first = sampleTimes.peekFirst() ?: break
            if (now - first <= 2000L) break
            sampleTimes.pollFirst()
        }
        val hz = sampleTimes.size / 2.0
        if (wearable.isListening() && now - lastPingAt > 5000L) {
            lastPingAt = now
            wearable.sendQuiet(Protocol.command("ping"))
        }
        val fs = forwarder.stats()
        var next = state.copy(
            hz = hz,
            listening = wearable.isListening(),
            sampleCount = processor.samples(),
            gaps = processor.gaps(),
            activity = processor.classify(),
            steps = processor.steps(),
            cadence = processor.cadence(),
            rms = processor.rms(),
            peak = processor.peak(),
            pitch = processor.pitchDeg(),
            roll = processor.rollDeg(),
            recording = recorder.isRecording,
            recordRows = recorder.rows,
            recordDurationMs = recorder.durationMs,
            recordFile = recorder.currentFile()?.absolutePath ?: state.recordFile,
            frames = processor.frames(),
            linkStale = lastFrameAt > 0L && now - lastFrameAt > 3000L && wearable.isReady()
        )
        if (state.forwardEnabled) {
            next = next.copy(
                forwardState = fs.state,
                forwardChunks = fs.chunks,
                forwardBytes = fs.bytes,
                forwardErrors = fs.errors,
                forwardDropped = fs.dropped,
                forwardLastError = fs.lastError
            )
        }
        state = next
    }

    // ---------------- user actions ----------------

    fun reconnect() {
        wearable.disconnect()
        wearable.connect()
        log("重连")
    }

    fun sendStartCommand() {
        wearable.send(Protocol.command("start"))
    }

    fun sendStopCommand() {
        wearable.send(Protocol.command("stop"))
    }

    fun sendPingCommand() {
        wearable.send(Protocol.command("ping"))
    }

    fun sendRate(ms: Int) {
        wearable.send(Protocol.command("rate", ms))
    }

    fun toggleRecording() {
        if (recorder.isRecording) {
            recorder.stop()
            val f = recorder.currentFile()
            lastCsvFile = f
            state = state.copy(recording = false, recordRows = recorder.rows, recordDurationMs = 0)
            log("CSV 已保存: ${f?.absolutePath ?: ""}")
            return
        }
        try {
            val f = recorder.start(File(getApplication<Application>().getExternalFilesDir(null), "sessions"))
            lastCsvFile = f
            state = state.copy(
                recording = true,
                recordFile = f.absolutePath,
                recordRows = 0,
                recordDurationMs = 0
            )
            log("开始记录 → ${f.absolutePath}")
        } catch (e: Exception) {
            log("无法创建 CSV: ${e.message}")
        }
    }

    fun latestCsvFile(): File? {
        lastCsvFile?.let { if (it.exists()) return it }
        val dir = File(getApplication<Application>().getExternalFilesDir(null), "sessions")
        return dir.listFiles { f -> f.isFile && f.name.endsWith(".csv") }?.maxByOrNull { it.lastModified() }
    }

    fun updateForwardHost(v: String) {
        if (state.forwardEnabled) return
        state = state.copy(forwardHost = v)
        prefs.edit().putString(KEY_HOST, v).apply()
    }

    fun updateForwardPort(v: String) {
        if (state.forwardEnabled) return
        val digits = v.filter { it.isDigit() }.take(5)
        state = state.copy(forwardPort = digits)
        prefs.edit().putString(KEY_PORT, digits).apply()
    }

    fun updateForwardTransport(t: Transport) {
        if (state.forwardEnabled || t == Transport.OFF) return
        state = state.copy(forwardTransport = t)
        prefs.edit().putString(KEY_TRANSPORT, t.name).apply()
    }

    fun toggleForwarding() {
        if (state.forwardEnabled) {
            forwarder.stop()
            state = state.copy(forwardEnabled = false, forwardState = "OFF")
            log("网络转发已停止")
            return
        }
        val t = state.forwardTransport
        val host = state.forwardHost.trim()
        val port = state.forwardPort.toIntOrNull() ?: 0
        if (t == Transport.OFF || host.isEmpty() || port !in 1..65535) {
            log("网络转发配置无效：请填写主机和 1-65535 端口")
            return
        }
        val ok = forwarder.start(NetworkForwarder.Config(t, host, port))
        if (ok) {
            state = state.copy(
                forwardEnabled = true,
                forwardHost = host,
                forwardPort = port.toString(),
                forwardState = "CONNECTING",
                forwardChunks = 0,
                forwardBytes = 0,
                forwardErrors = 0,
                forwardDropped = 0,
                forwardLastError = ""
            )
            log("网络转发已启动: ${t.name} $host:$port")
        } else {
            log("网络转发启动失败")
        }
    }

    fun clearLogs() {
        logs.clear()
    }

    fun clearSession() {
        processor.reset()
        sampleTimes.clear()
        wave.clear()
        logs.clear()
        lastSeq = -1L
        lostFrames = 0L
        ignoredPayloads = 0
        lastFrameAt = 0L
        lastIntervalMs = state.watchIntervalMs.takeIf { it > 0 } ?: 60
        processor.setNominalPeriod(lastIntervalMs)
        state = state.copy(
            lastSampleX = 0.0,
            lastSampleY = 0.0,
            lastSampleZ = 0.0,
            magnitude = 0.0,
            hz = 0.0,
            sampleCount = 0,
            payloadCount = 0,
            lastPayloadSize = 0,
            frames = 0,
            lastSeq = -1,
            lostFrames = 0,
            gaps = 0,
            activity = SignalProcessor.ACT_STILL,
            steps = 0,
            cadence = 0.0,
            rms = 0.0,
            peak = 0.0,
            pitch = 0.0,
            roll = 0.0,
            lastFrameAt = 0,
            linkStale = false
        )
        log("已清空统计与会话数据。")
    }

    private fun log(msg: String) {
        logs.add(timeFmt.format(Date()) + "  " + msg)
        while (logs.size > 160) logs.removeAt(0)
    }

    override fun onCleared() {
        wearable.disconnect()
        recorder.stop()
        forwarder.stop()
        super.onCleared()
    }
}
