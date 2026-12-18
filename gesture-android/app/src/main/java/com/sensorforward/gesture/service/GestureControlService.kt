package com.sensorforward.gesture.service

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.sensorforward.gesture.AppPrefs
import com.sensorforward.gesture.AppSigning
import com.sensorforward.gesture.GestureRepository
import com.sensorforward.gesture.GestureUiState
import com.sensorforward.gesture.actions.GestureAccessibilityService
import com.sensorforward.gesture.actions.PhoneAction
import com.sensorforward.gesture.actions.PhoneActions
import com.sensorforward.gesture.band.WearableBandController
import com.sensorforward.gesture.model.GestureEngine
import com.sensorforward.gesture.model.GestureModelConfig
import com.sensorforward.gesture.model.GestureTriggerEngine
import com.sensorforward.gesture.model.StreamingWindowEncoder
import com.sensorforward.gesture.model.TriggerMode
import com.sensorforward.gesture.notification.HyperOsIsland
import com.sensorforward.gesture.notification.NotificationHelper
import com.sensorforward.gesture.sensor.CsvRecorder
import com.sensorforward.gesture.sensor.NetworkForwarder
import com.sensorforward.gesture.sensor.Protocol
import com.sensorforward.gesture.sensor.SignalProcessor
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Single foreground service for the merged app:
 *  - keeps the Xiaomi watch link alive (existing RPK protocol, unchanged),
 *  - decodes sensor frames for live waveform / metrics, CSV recording and TCP/UDP forwarding,
 *  - optionally arms on-device gesture recognition and executes mapped phone actions.
 *
 * Opening the app starts the service in "connected" mode (watch link + relay); arming
 * gesture control requests a 20 ms stream from the RPK just like before.
 */
class GestureControlService : Service(), WearableBandController.Callback {
    companion object {
        const val ACTION_CONNECT = "com.sensorforward.gesture.action.CONNECT"
        const val ACTION_ARM = "com.sensorforward.gesture.action.ARM"
        const val ACTION_DISARM = "com.sensorforward.gesture.action.DISARM"
        const val ACTION_STOP = "com.sensorforward.gesture.action.STOP"
        const val ACTION_RELOAD = "com.sensorforward.gesture.action.RELOAD_MODEL"
        const val ACTION_SEND_START = "com.sensorforward.gesture.action.SEND_START"
        const val ACTION_SEND_STOP = "com.sensorforward.gesture.action.SEND_STOP"
        const val ACTION_SEND_PING = "com.sensorforward.gesture.action.SEND_PING"
        const val ACTION_SEND_RATE = "com.sensorforward.gesture.action.SEND_RATE"
        const val ACTION_TOGGLE_RECORD = "com.sensorforward.gesture.action.TOGGLE_RECORD"
        const val ACTION_TOGGLE_FORWARD = "com.sensorforward.gesture.action.TOGGLE_FORWARD"
        const val ACTION_CLEAR_SESSION = "com.sensorforward.gesture.action.CLEAR_SESSION"
        const val ACTION_RECONNECT = "com.sensorforward.gesture.action.RECONNECT"
        const val EXTRA_RATE = "rate"
        private const val WATCH_INTERVAL_MS = 20
        private const val NOTIF_REFRESH_MS = 45_000L
        val RATE_OPTIONS = listOf(20, 60, 200)

        private fun intent(context: Context, action: String) =
            Intent(context, GestureControlService::class.java).setAction(action)

        fun connect(context: Context) {
            try {
                ContextCompat.startForegroundService(context, intent(context, ACTION_CONNECT))
            } catch (_: Exception) {}
        }

        fun arm(context: Context) {
            AppPrefs.setServiceEnabled(context, true)
            try {
                ContextCompat.startForegroundService(context, intent(context, ACTION_ARM))
            } catch (_: Exception) {}
        }

        fun disarm(context: Context) {
            AppPrefs.setServiceEnabled(context, false)
            try { context.startService(intent(context, ACTION_DISARM)) } catch (_: Exception) {}
        }

        fun reloadModel(context: Context) {
            if (!GestureRepository.state.value.serviceRunning && !AppPrefs.isServiceEnabled(context)) return
            try { context.startService(intent(context, ACTION_RELOAD)) } catch (_: Exception) {}
        }

        fun sendStart(context: Context) { try { context.startService(intent(context, ACTION_SEND_START)) } catch (_: Exception) {} }
        fun sendStop(context: Context) { try { context.startService(intent(context, ACTION_SEND_STOP)) } catch (_: Exception) {} }
        fun sendPing(context: Context) { try { context.startService(intent(context, ACTION_SEND_PING)) } catch (_: Exception) {} }
        fun sendRate(context: Context, ms: Int) {
            try { context.startService(intent(context, ACTION_SEND_RATE).putExtra(EXTRA_RATE, ms)) } catch (_: Exception) {}
        }
        fun toggleRecording(context: Context) { try { context.startService(intent(context, ACTION_TOGGLE_RECORD)) } catch (_: Exception) {} }
        fun toggleForwarding(context: Context) { try { context.startService(intent(context, ACTION_TOGGLE_FORWARD)) } catch (_: Exception) {} }
        fun clearSession(context: Context) { try { context.startService(intent(context, ACTION_CLEAR_SESSION)) } catch (_: Exception) {} }
        fun reconnect(context: Context) { try { context.startService(intent(context, ACTION_RECONNECT)) } catch (_: Exception) {} }

        fun updateForwardHost(context: Context, value: String) {
            if (GestureRepository.state.value.forwardEnabled) return
            AppPrefs.setForwardHost(context, value)
            GestureRepository.update { it.copy(forwardHost = value) }
        }

        fun updateForwardPort(context: Context, value: String) {
            if (GestureRepository.state.value.forwardEnabled) return
            val digits = value.filter { it.isDigit() }.take(5)
            AppPrefs.setForwardPort(context, digits)
            GestureRepository.update { it.copy(forwardPort = digits) }
        }

        fun updateForwardTransport(context: Context, transport: String) {
            if (GestureRepository.state.value.forwardEnabled) return
            val t = if (transport == "TCP") "TCP" else "UDP"
            AppPrefs.setForwardTransport(context, t)
            GestureRepository.update { it.copy(forwardTransport = t) }
        }

        fun latestCsvFile(context: Context): File? {
            val dir = File(context.getExternalFilesDir(null), "sessions")
            return dir.listFiles { f -> f.isFile && f.name.endsWith(".csv") }?.maxByOrNull { it.lastModified() }
        }

        fun clearLogs(context: Context) {
            GestureRepository.update { it.copy(logs = emptyList()) }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var band: WearableBandController? = null
    private var engine: GestureEngine? = null
    private var encoder: StreamingWindowEncoder? = null
    private val trigger = GestureTriggerEngine(stableFrames = 3)
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val inferenceExecutor = Executors.newSingleThreadExecutor()
    private val inferenceBusy = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null

    // Sensor pipeline (ported from Sensor Forward v1.1.0).
    private val processor = SignalProcessor()
    private val recorder = CsvRecorder()
    private val forwarder = NetworkForwarder()
    private val sampleTimes = ArrayDeque<Long>()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var lastSeq = -1L
    private var lostFrames = 0L
    private var lastIntervalMs = 60
    private var ignoredPayloads = 0
    private var lastFrameAt = 0L
    private var lastPingAt = 0L
    private var lastPongLogAt = 0L
    private var lastCsvFile: File? = null
    private var forwardingActive = false

    @Volatile private var active = false
    @Volatile private var modelReady = false
    @Volatile private var bandReady = false
    @Volatile private var bandStreamingConfigured = false
    @Volatile private var gestureActive = false
    @Volatile private var gestureOwnsSampling = false
    private var modelConfig: GestureModelConfig? = null
    private var smoothProbs: FloatArray? = null
    private var lastActionText = ""
    private var lastActionShort = ""
    private var actionHoldUntil = 0L
    private var lastNotifUpdate = 0L
    private var lastContent: HyperOsIsland.Content? = null
    private var lastContentLive = false
    private var lastNotifPostAt = 0L
    private var lastA11yWarnAt = 0L

    private val ticker = object : Runnable {
        override fun run() {
            if (!active) return
            tick()
            mainHandler.postDelayed(this, 200L)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        active = true
        NotificationHelper.ensureChannel(this)
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GestureControl:recognition").apply {
            setReferenceCounted(false)
            acquire()
        }
        val app = applicationContext
        GestureRepository.update {
            it.copy(
                serviceRunning = true,
                forwardHost = AppPrefs.getForwardHost(app),
                forwardPort = AppPrefs.getForwardPort(app),
                forwardTransport = AppPrefs.getForwardTransport(app),
                apkCertShort = AppSigning.shortFingerprint(app),
            )
        }
        val versionName = runCatching {
            app.packageManager.getPackageInfo(app.packageName, 0).versionName
        }.getOrNull() ?: ""
        log("传感器中继 v$versionName · 本机签名 ${AppSigning.shortFingerprint(app)}…")
        mainHandler.postDelayed(ticker, 200L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            AppPrefs.setServiceEnabled(this, false)
            stopEverything()
            stopSelf()
            return START_NOT_STICKY
        }
        ensureForeground(if (GestureRepository.state.value.bandReady) "监听中" else "正在连接…")
        active = true
        GestureRepository.update { it.copy(serviceRunning = true) }
        ensurePipeline()

        when (action) {
            null, ACTION_CONNECT -> {
                val want = AppPrefs.isServiceEnabled(this)
                if (want && !gestureActive) {
                    gestureActive = true
                    resetGestureStreaming()
                    GestureRepository.update { it.copy(gestureActive = true) }
                    if (modelReady && bandReady) {
                        configureBandStreaming()
                        updateVisuals(label = null, confidence = 0f, force = true)
                    }
                } else if (!want && gestureActive) {
                    disarmGesture()
                }
            }
            ACTION_ARM -> {
                AppPrefs.setServiceEnabled(this, true)
                if (!gestureActive) resetGestureStreaming()
                gestureActive = true
                GestureRepository.update { it.copy(gestureActive = true, message = "") }
                if (modelReady && bandReady) {
                    configureBandStreaming()
                    updateVisuals(label = null, confidence = 0f, force = true)
                }
            }
            ACTION_DISARM -> {
                AppPrefs.setServiceEnabled(this, false)
                disarmGesture()
            }
            ACTION_RELOAD -> reloadModelAsync()
            ACTION_SEND_START -> {
                gestureOwnsSampling = false
                band?.send(Protocol.command("start"))
            }
            ACTION_SEND_STOP -> {
                gestureOwnsSampling = false
                band?.send(Protocol.command("stop"))
            }
            ACTION_SEND_PING -> band?.send(Protocol.command("ping"))
            ACTION_SEND_RATE -> {
                val rate = intent.getIntExtra(EXTRA_RATE, 60)
                gestureOwnsSampling = false
                encoder?.reset(); trigger.reset(); smoothProbs = null
                band?.send(Protocol.command("rate", rate))
            }
            ACTION_TOGGLE_RECORD -> toggleRecording()
            ACTION_TOGGLE_FORWARD -> toggleForwarding()
            ACTION_CLEAR_SESSION -> clearSession()
            ACTION_RECONNECT -> reconnect()
        }
        return START_STICKY
    }

    private fun ensureForeground(subtitle: String) {
        val content = lastContent ?: HyperOsIsland.Content(
            title = if (gestureActive) "手势待机" else "手势控制",
            detail = subtitle,
            tail = "",
            colorHex = HyperOsIsland.Content.DEFAULT_COLOR,
        )
        val live = if (lastContent != null) lastContentLive else gestureActive
        val notification = NotificationHelper.build(this, content, live)
        lastContent = content
        lastContentLive = live
        lastNotifPostAt = SystemClock.elapsedRealtime()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NotificationHelper.NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NotificationHelper.NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            try { startForeground(NotificationHelper.NOTIFICATION_ID, notification) } catch (_: Exception) {}
        }
    }

    private fun ensurePipeline() {
        if (!active) return
        if (band == null) {
            val controller = WearableBandController(applicationContext, this)
            band = controller
            GestureRepository.update { it.copy(bandStatus = "搜索手环", bandReady = false) }
            try {
                controller.connect()
            } catch (t: Throwable) {
                GestureRepository.update { it.copy(bandStatus = "连接失败", message = t.message ?: "无法连接手环") }
            }
        }
        if (engine == null) {
            engine = GestureEngine(applicationContext)
            loadModelAsync(useCustom = AppPrefs.getModelSource(this) == AppPrefs.SOURCE_CUSTOM)
        }
    }

    private fun reloadModelAsync() {
        if (!active) return
        modelReady = false
        bandStreamingConfigured = false
        resetGestureStreaming()
        GestureRepository.update {
            it.copy(modelReady = false, backend = "加载中…", probabilities = emptyList(), topLabel = "待机", topConfidence = 0f)
        }
        loadModelAsync(useCustom = AppPrefs.getModelSource(this) == AppPrefs.SOURCE_CUSTOM)
    }

    private fun loadModelAsync(useCustom: Boolean) {
        ioExecutor.execute {
            val eng = engine ?: return@execute
            var tryCustom = useCustom
            var outcome: GestureEngine.LoadOutcome? = null
            var error: String? = null
            var usedFallbackBundled = false
            try {
                outcome = eng.load(tryCustom)
            } catch (t: Throwable) {
                if (tryCustom) {
                    try {
                        outcome = eng.load(false)
                        tryCustom = false
                        usedFallbackBundled = true
                        AppPrefs.setModelSource(applicationContext, AppPrefs.SOURCE_BUNDLED)
                    } catch (t2: Throwable) {
                        error = t2.message ?: t2.javaClass.simpleName
                    }
                } else {
                    error = t.message ?: t.javaClass.simpleName
                }
            }
            mainHandler.post {
                if (!active) return@post
                if (outcome == null) {
                    modelReady = false
                    GestureRepository.update {
                        it.copy(modelReady = false, backend = "不可用", message = "模型加载失败：${error ?: "未知错误"}")
                    }
                    publish(
                        HyperOsIsland.Content(
                            title = "模型加载失败",
                            detail = "请检查模型文件或在模型页恢复内置模型",
                            tail = "模型错误",
                            colorHex = "#EF4444",
                        ),
                        live = gestureActive,
                        force = true,
                    )
                    return@post
                }
                val cfg = eng.config
                if (cfg == null) {
                    modelReady = false
                    return@post
                }
                modelConfig = cfg
                modelReady = true
                encoder = StreamingWindowEncoder(cfg.sampleRateHz, cfg.windowFrames, cfg.gapThresholdS)
                smoothProbs = null
                actionHoldUntil = 0
                trigger.reset()
                bandStreamingConfigured = false
                inferenceBusy.set(false)
                val msg = when {
                    outcome.fallbackReason != null && !usedFallbackBundled -> "NPU 不可用，已回退 CPU"
                    usedFallbackBundled -> "自定义模型无效，已恢复内置模型"
                    else -> ""
                }
                if (outcome.fallbackReason != null && !usedFallbackBundled) {
                    log("NPU 不可用，已回退 CPU：${outcome.fallbackReason}")
                } else if (outcome.backend.contains("NPU")) {
                    log("模型已加载：${outcome.backend} 加速")
                }
                GestureRepository.update {
                    it.copy(
                        modelReady = true, backend = outcome.backend, modelSource = outcome.source,
                        config = cfg, message = msg, probabilities = emptyList(),
                        topLabel = "待机", topConfidence = 0f, lastAction = "",
                    )
                }
                if (gestureActive && bandReady) configureBandStreaming()
                if (gestureActive) updateVisuals(label = null, confidence = 0f, force = true)
            }
        }
    }

    private fun configureBandStreaming() {
        if (!active || !gestureActive || !modelReady || !bandReady || bandStreamingConfigured) return
        val controller = band ?: return
        bandStreamingConfigured = true
        gestureOwnsSampling = true
        encoder?.reset()
        trigger.reset()
        smoothProbs = null
        // Request 50 Hz from the unmodified RPK (rate 20 ms), then start sampling.
        controller.send(Protocol.command("rate", WATCH_INTERVAL_MS))
        mainHandler.postDelayed({
            if (active && gestureActive && bandReady && modelReady && controller.isReady()) {
                controller.send(Protocol.command("start"))
                GestureRepository.update { it.copy(watchRunning = true, watchIntervalMs = WATCH_INTERVAL_MS) }
                updateVisuals(label = null, confidence = 0f, force = true)
            }
        }, 200L)
    }

    private fun resetGestureStreaming() {
        bandStreamingConfigured = false
        encoder?.reset()
        trigger.reset()
        smoothProbs = null
        inferenceBusy.set(false)
        actionHoldUntil = 0
    }

    private fun disarmGesture() {
        val owns = gestureOwnsSampling
        gestureOwnsSampling = false
        gestureActive = false
        if (owns) {
            runCatching { band?.sendQuiet(Protocol.command("stop")) }
        }
        resetGestureStreaming()
        lastActionText = ""
        lastActionShort = ""
        GestureRepository.update {
            it.copy(
                gestureActive = false,
                probabilities = emptyList(), topLabel = "待机", topConfidence = 0f,
                lastAction = "",
            )
        }
        updateIdleNotification(force = true)
    }

    // ---------------- Wearable callbacks ----------------

    override fun onStatus(text: String, ready: Boolean) {
        bandReady = ready
        GestureRepository.update { it.copy(bandStatus = text, bandReady = ready, listening = ready, statusReady = ready) }
        if (ready) {
            if (gestureActive && modelReady) configureBandStreaming()
        } else {
            resetGestureStreaming()
            GestureRepository.update {
                it.copy(probabilities = emptyList(), topLabel = "待机", topConfidence = 0f, lastAction = "", watchRunning = false)
            }
            if (gestureActive) updateVisuals(label = null, confidence = 0f, force = true)
        }
    }

    override fun onNode(id: String, name: String, wearAppInstalled: Boolean) {
        if (!wearAppInstalled) log("手机端未安装/未打开对应应用，包名需一致：$id")
        GestureRepository.update {
            it.copy(
                nodeId = id,
                nodeName = name,
                deviceName = name.ifBlank { id },
                wearAppInstalled = wearAppInstalled,
            )
        }
    }

    override fun onLog(line: String) {
        if (line.isNotBlank()) log(line)
    }

    override fun onPayload(bytes: ByteArray) {
        if (!active) return
        val size = bytes.size
        val preview = Protocol.preview(bytes, 56)
        GestureRepository.update {
            it.copy(payloadCount = it.payloadCount + 1, lastPayloadSize = size, listening = bandReady)
        }
        val payloadCount = GestureRepository.state.value.payloadCount
        if (payloadCount <= 3) log("← 收到 $size B: $preview")
        val msg = Protocol.parse(bytes)
        if (msg == null) {
            ignoredPayloads++
            if (ignoredPayloads <= 3 || ignoredPayloads % 20 == 0) log("无法解析 $size B（原样: $preview）")
            return
        }
        when (msg.type) {
            Protocol.TYPE_ACCEL -> handleFrame(msg)
            Protocol.TYPE_HELLO -> handleHello(msg)
            Protocol.TYPE_EVENT -> handleEvent(msg)
            Protocol.TYPE_PONG -> handlePong(msg)
            Protocol.TYPE_DBG -> Unit
            else -> log("未知类型 ${msg.type}: $preview")
        }
    }

    private fun handleHello(msg: Protocol.Message) {
        val devText = if (msg.device.summary() == "未知设备") "" else "，设备 ${msg.device.summary()}"
        log("手表握手: 协议 v${msg.version}，采样间隔 ${msg.intervalMs}ms$devText")
        if (msg.intervalMs > 0) {
            lastIntervalMs = msg.intervalMs
            processor.setNominalPeriod(msg.intervalMs)
        }
        GestureRepository.update {
            it.copy(
                watchIntervalMs = if (msg.intervalMs > 0) msg.intervalMs else it.watchIntervalMs,
                deviceBrand = msg.device.brand,
                deviceModel = msg.device.model,
                deviceOs = msg.device.osVersion,
                devicePlatform = msg.device.platformVersion,
                deviceType = msg.device.deviceType,
            )
        }
    }

    private fun handleEvent(msg: Protocol.Message) {
        val suffix = if (msg.intervalMs > 0) " (${msg.intervalMs}ms)" else ""
        log("手表事件: ${msg.event}$suffix")
        if (msg.intervalMs > 0) {
            lastIntervalMs = msg.intervalMs
            processor.setNominalPeriod(msg.intervalMs)
        }
        when (msg.event) {
            "start" -> {
                encoder?.reset(); trigger.reset(); smoothProbs = null
                GestureRepository.update {
                    it.copy(
                        watchRunning = true, linkStale = false,
                        watchIntervalMs = if (msg.intervalMs > 0) msg.intervalMs else it.watchIntervalMs,
                    )
                }
            }
            "stop" -> {
                encoder?.reset(); trigger.reset(); smoothProbs = null
                GestureRepository.update {
                    it.copy(
                        watchRunning = false,
                        watchIntervalMs = if (msg.intervalMs > 0) msg.intervalMs else it.watchIntervalMs,
                    )
                }
            }
            "error" -> log("手表上报错误事件，请查看手表端提示")
            else -> if (msg.intervalMs > 0) GestureRepository.update { it.copy(watchIntervalMs = msg.intervalMs) }
        }
    }

    private fun handlePong(msg: Protocol.Message) {
        val now = System.currentTimeMillis()
        if (msg.intervalMs > 0) {
            lastIntervalMs = msg.intervalMs
            processor.setNominalPeriod(msg.intervalMs)
            GestureRepository.update { it.copy(watchIntervalMs = msg.intervalMs) }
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
        val forwarding = forwardingActive
        val chunk = if (forwarding) StringBuilder() else null
        val enc = if (gestureActive && modelReady) encoder else null
        val windows = if (enc != null) ArrayList<FloatArray>(4) else null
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
            GestureRepository.wave.push(x.toFloat(), y.toFloat(), z.toFloat())
            if (enc != null && windows != null) {
                enc.pushSample(t, x.toFloat(), y.toFloat(), z.toFloat(), windows)
            }
            if (recording || forwarding) {
                val mag = sqrt(x * x + y * y + z * z)
                val line = CsvRecorder.formatRow(
                    t, msg.seq, x, y, z, mag,
                    processor.linX(), processor.linY(), processor.linZ(),
                    processor.steps(), activity,
                )
                if (recording) recorder.writeLine(line)
                if (chunk != null) chunk.append(line).append('\n')
            }
            lx = x; ly = y; lz = z
        }
        if (chunk != null && chunk.isNotEmpty()) forwarder.sendChunk(chunk.toString())
        if (lastSeq >= 0 && msg.seq > lastSeq + 1) {
            val lost = msg.seq - lastSeq - 1
            lostFrames += lost
            log("检测到帧序号缺口: $lastSeq → ${msg.seq}（丢 $lost 帧）")
        }
        if (msg.seq >= lastSeq) lastSeq = msg.seq
        lastFrameAt = System.currentTimeMillis()
        val now = lastFrameAt
        val mag = sqrt(lx * lx + ly * ly + lz * lz)
        GestureRepository.update {
            it.copy(
                lastSeq = lastSeq,
                lostFrames = lostFrames,
                lastSampleX = lx, lastSampleY = ly, lastSampleZ = lz,
                magnitude = mag,
                lastFrameAt = now,
                frames = processor.frames(),
                activity = activity,
                steps = processor.steps(),
                sampleCount = processor.samples(),
                gaps = processor.gaps(),
                rms = processor.rms(), peak = processor.peak(),
                pitch = processor.pitchDeg(), roll = processor.rollDeg(),
                watchIntervalMs = if (msg.samplePeriodMs > 0) msg.samplePeriodMs else it.watchIntervalMs,
                linkStale = false,
            )
        }

        // The watch RPK batches samples (flush every 8 samples / 200 ms), so a packet
        // carries ~4 newly emitted 25Hz grid frames. Classify every frame window in the
        // packet (true 25Hz inference) instead of only the last one; classifying once per
        // packet yields ~6 predictions/s and breaks frame-count based triggering.
        if (enc != null && windows != null && windows.isNotEmpty()) {
            if (!inferenceBusy.compareAndSet(false, true)) return
            try {
                inferenceExecutor.execute {
                    try {
                        for (window in windows) {
                            val classification = engine?.classify(window) ?: break
                            mainHandler.post {
                                if (active && gestureActive) onProbabilities(classification)
                            }
                        }
                        mainHandler.post { inferenceBusy.set(false) }
                    } catch (t: Throwable) {
                        inferenceBusy.set(false)
                        mainHandler.post {
                            if (active) GestureRepository.update { it.copy(message = "推理错误：${t.message ?: t.javaClass.simpleName}") }
                        }
                    }
                }
            } catch (_: Exception) {
                inferenceBusy.set(false)
            }
        }
    }

    // ---------------- periodic tick ----------------

    private fun tick() {
        if (!active) return
        val now = System.currentTimeMillis()
        while (sampleTimes.isNotEmpty()) {
            val first = sampleTimes.peekFirst() ?: break
            if (now - first <= 2000L) break
            sampleTimes.pollFirst()
        }
        val hz = sampleTimes.size / 2.0
        val controller = band
        if (bandReady && controller != null && now - lastPingAt > 5000L) {
            lastPingAt = now
            controller.sendQuiet(Protocol.command("ping"))
        }
        val fs = forwarder.stats()
        val st = GestureRepository.state.value
        val stale = lastFrameAt > 0L && now - lastFrameAt > 3000L && bandReady
        var next: GestureUiState = st.copy(
            hz = hz,
            listening = bandReady,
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
            recordFile = recorder.currentFile()?.absolutePath ?: st.recordFile,
            frames = processor.frames(),
            linkStale = stale,
        )
        if (st.forwardEnabled) {
            next = next.copy(
                forwardState = fs.state,
                forwardChunks = fs.chunks,
                forwardBytes = fs.bytes,
                forwardErrors = fs.errors,
                forwardDropped = fs.dropped,
                forwardLastError = fs.lastError,
            )
        }
        GestureRepository.update { next }
        if (!gestureActive) {
            updateIdleNotification(false)
        } else {
            if (now - lastA11yWarnAt > 10_000L && GestureAccessibilityService.isEnabled(this) && !GestureAccessibilityService.isConnected()) {
                lastA11yWarnAt = now
                log("无障碍服务已开启但系统尚未连接：请到系统设置关闭再重新开启无障碍服务")
                GestureRepository.update { it.copy(message = "无障碍服务已开启但未连接，请到系统设置关闭再重新开启") }
            }
            // Refresh the ongoing island notification periodically so it does not time out.
            val content = lastContent
            if (content != null && SystemClock.elapsedRealtime() - lastNotifPostAt >= NOTIF_REFRESH_MS) {
                publish(content, live = true, force = true)
            }
        }
    }

    // ---------------- user actions ----------------

    private fun reconnect() {
        val controller = band
        if (controller != null) {
            runCatching { controller.disconnect() }
            runCatching { controller.connect() }
        }
        bandStreamingConfigured = false
        resetGestureStreaming()
        log("重连")
    }

    private fun toggleRecording() {
        if (recorder.isRecording) {
            recorder.stop()
            val f = recorder.currentFile()
            lastCsvFile = f
            GestureRepository.update { it.copy(recording = false, recordRows = recorder.rows, recordDurationMs = 0) }
            log("CSV 已保存: ${f?.absolutePath ?: ""}")
            return
        }
        try {
            val f = recorder.start(File(applicationContext.getExternalFilesDir(null), "sessions"))
            lastCsvFile = f
            GestureRepository.update {
                it.copy(recording = true, recordFile = f.absolutePath, recordRows = 0, recordDurationMs = 0)
            }
            log("开始记录 → ${f.absolutePath}")
        } catch (e: Exception) {
            log("无法创建 CSV: ${e.message}")
        }
    }

    private fun toggleForwarding() {
        val st = GestureRepository.state.value
        if (st.forwardEnabled) {
            forwarder.stop()
            forwardingActive = false
            GestureRepository.update { it.copy(forwardEnabled = false, forwardState = "OFF") }
            log("网络转发已停止")
            updateIdleNotification(force = true)
            return
        }
        val t = if (st.forwardTransport == "TCP") NetworkForwarder.Transport.TCP else NetworkForwarder.Transport.UDP
        val host = st.forwardHost.trim()
        val port = st.forwardPort.toIntOrNull() ?: 0
        if (host.isEmpty() || port !in 1..65535) {
            log("网络转发配置无效：请填写主机和 1-65535 端口")
            return
        }
        val ok = forwarder.start(NetworkForwarder.Config(t, host, port))
        if (ok) {
            forwardingActive = true
            GestureRepository.update {
                it.copy(
                    forwardEnabled = true,
                    forwardHost = host,
                    forwardPort = port.toString(),
                    forwardState = "CONNECTING",
                    forwardChunks = 0, forwardBytes = 0, forwardErrors = 0, forwardDropped = 0,
                    forwardLastError = "",
                )
            }
            log("网络转发已启动: ${t.name} $host:$port")
            updateIdleNotification(force = true)
        } else {
            log("网络转发启动失败")
        }
    }

    private fun clearSession() {
        processor.reset()
        sampleTimes.clear()
        GestureRepository.wave.clear()
        lastSeq = -1L
        lostFrames = 0L
        ignoredPayloads = 0
        lastFrameAt = 0L
        lastIntervalMs = GestureRepository.state.value.watchIntervalMs.takeIf { it > 0 } ?: 60
        processor.setNominalPeriod(lastIntervalMs)
        encoder?.reset(); trigger.reset(); smoothProbs = null
        GestureRepository.update {
            it.copy(
                lastSampleX = 0.0, lastSampleY = 0.0, lastSampleZ = 0.0,
                magnitude = 0.0, hz = 0.0, sampleCount = 0,
                payloadCount = 0, lastPayloadSize = 0,
                frames = 0, lastSeq = -1, lostFrames = 0, gaps = 0,
                activity = SignalProcessor.ACT_STILL, steps = 0, cadence = 0.0,
                rms = 0.0, peak = 0.0, pitch = 0.0, roll = 0.0,
                lastFrameAt = 0, linkStale = false,
                logs = emptyList(),
            )
        }
        log("已清空统计与会话数据。")
    }

    private fun onProbabilities(clf: GestureEngine.Classification) {
        if (!active || !gestureActive) return
        val cfg = modelConfig ?: return
        val raw = clf.probabilities
        if (raw.size != cfg.classes.size) return
        val prev = smoothProbs
        val smooth = FloatArray(raw.size)
        if (prev != null && prev.size == raw.size) {
            for (i in raw.indices) smooth[i] = 0.5f * raw[i] + 0.5f * prev[i]
        } else {
            raw.copyInto(smooth)
        }
        var sum = 0f
        for (v in smooth) sum += v
        if (sum > 0f) for (i in smooth.indices) smooth[i] = smooth[i] / sum
        smoothProbs = smooth

        val now = SystemClock.elapsedRealtime()
        // Triggering uses the raw frame probabilities: EMA smoothing (kept for the UI
        // display below) delays onset and caps single-frame peaks, which made short
        // gestures never reach the threshold on real devices. The engine debounces the
        // label state and either fires on label changes (EDGE) or repeats while the
        // gesture state persists (STATE, interval from settings).
        val mode = if (AppPrefs.getTriggerMode(this) == AppPrefs.TRIGGER_STATE) TriggerMode.STATE else TriggerMode.EDGE
        val decision = trigger.onPrediction(
            probs = raw, classes = cfg.classes, nowMs = now,
            defaultClass = cfg.defaultClass, threshold = AppPrefs.getTriggerThreshold(this),
            mode = mode,
            repeatIntervalMs = AppPrefs.getTriggerIntervalMs(this).toLong(),
        )

        var pulse = false
        if (decision.firedClass != null) {
            val gesture = decision.firedClass
            val mappings = AppPrefs.getMappings(this, cfg.classes)
            val action = PhoneAction.fromId(mappings[gesture] ?: PhoneAction.NONE.name)
            if (action != PhoneAction.NONE) {
                val ok = PhoneActions.execute(applicationContext, action)
                lastActionText = "$gesture → ${action.label}"
                lastActionShort = action.label
                actionHoldUntil = now + 1300L
                // Auto-expand the native island on the entering edge only; repeated state
                // triggers still execute/show feedback without re-expanding every interval.
                pulse = decision.stateChanged
                val failure = if (ok) "" else actionFailureMessage(action)
                GestureRepository.update {
                    it.copy(lastAction = lastActionText, message = failure)
                }
                log(if (ok) "手势触发 $gesture → ${action.label}" else "手势触发 $gesture → ${action.label} 失败：$failure")
                Toast.makeText(
                    applicationContext,
                    if (ok) "$gesture → ${action.label}" else "$gesture：$failure",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }

        GestureRepository.update {
            it.copy(
                probabilities = smooth.toList(),
                topLabel = decision.topClass,
                topConfidence = decision.confidence,
                inferenceMs = clf.inferenceMs,
            )
        }
        updateVisuals(label = decision.topClass, confidence = decision.confidence, pulse = pulse)
    }

    private fun actionFailureMessage(action: PhoneAction): String = when {
        action.requiresAccessibility && !GestureAccessibilityService.isEnabled(this) ->
            "需要开启无障碍服务才能执行 ${action.label}"
        action.requiresAccessibility && !GestureAccessibilityService.isConnected() ->
            "无障碍服务已开启但未连接，请到系统设置关闭再重新开启"
        action.requiresAccessibility ->
            "系统未执行 ${action.label}，请重试"
        action.requiresApi > 0 && Build.VERSION.SDK_INT < action.requiresApi ->
            "当前系统版本不支持 ${action.label}"
        else -> "当前设备无法执行：${action.label}"
    }

    private fun colorHexOf(color: Int): String = String.format(Locale.US, "#%06X", 0xFFFFFF and color)

    private fun updateVisuals(label: String?, confidence: Float, pulse: Boolean = false, force: Boolean = false) {
        if (!active || !gestureActive) return
        val cfg = modelConfig
        val now = SystemClock.elapsedRealtime()
        val backend = engine?.backend ?: "—"
        val holdAction = now < actionHoldUntil
        val isDefault = label == null || label == cfg?.defaultClass
        val title = if (isDefault) "手势待机" else label
        val pct = "${(confidence * 100).roundToInt()}%"
        val backendShort = when {
            backend.contains("NPU") -> "NPU"
            backend == "CPU" -> "CPU"
            else -> backend
        }
        val detail = when {
            holdAction -> "→ $lastActionShort"
            !bandReady -> "等待手环连接"
            !modelReady -> "模型加载中"
            isDefault -> "监听中 · $backend"
            else -> "$pct · $backend"
        }
        val tail = when {
            holdAction -> "→ $lastActionShort"
            isDefault -> backendShort
            else -> pct
        }
        if (force || pulse || now - lastNotifUpdate >= 450L) {
            lastNotifUpdate = now
            val colorHex = if (!isDefault && cfg != null) {
                colorHexOf(cfg.colorFor(label))
            } else {
                HyperOsIsland.Content.DEFAULT_COLOR
            }
            publish(
                HyperOsIsland.Content(
                    title = title,
                    detail = detail,
                    tail = tail,
                    colorHex = colorHex,
                    expand = pulse,
                ),
                live = true,
                force = force || pulse,
            )
        }
    }

    private fun updateIdleNotification(force: Boolean) {
        if (!active || gestureActive) return
        val st = GestureRepository.state.value
        val title = if (bandReady) "传感器在线" else "等待手环"
        val detail = when {
            !bandReady -> st.bandStatus
            st.forwardEnabled -> "转发中 · ${st.forwardState}"
            st.recording -> "录制中"
            else -> "监听中"
        }
        publish(
            HyperOsIsland.Content(title = title, detail = detail, tail = detail),
            live = false,
            force = force,
        )
    }

    /**
     * Single entry point for the ongoing notification. [live] = true attaches the native
     * HyperOS focus notification / Super Island params (and Android 16+ Live Updates
     * request); the transition live -> plain cancels and re-posts so the island goes away.
     * Repeated identical content is only re-posted every [NOTIF_REFRESH_MS] to keep the
     * native island from timing out while gesture control is armed.
     */
    private fun publish(content: HyperOsIsland.Content, live: Boolean, force: Boolean = false) {
        if (!active) return
        val now = SystemClock.elapsedRealtime()
        val same = content == lastContent && live == lastContentLive
        if (!force && same && now - lastNotifPostAt < NOTIF_REFRESH_MS) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val wasLive = lastContentLive
        lastContent = content
        lastContentLive = live
        lastNotifPostAt = now
        try {
            if (wasLive && !live) nm.cancel(NotificationHelper.NOTIFICATION_ID)
            nm.notify(NotificationHelper.NOTIFICATION_ID, NotificationHelper.build(this, content, live))
        } catch (_: Exception) {
        }
    }

    private fun log(msg: String) {
        val line = timeFmt.format(Date()) + "  " + msg
        GestureRepository.update { it.copy(logs = (it.logs + line).takeLast(160)) }
    }

    private fun stopEverything() {
        active = false
        mainHandler.removeCallbacksAndMessages(null)
        forwardingActive = false
        runCatching { forwarder.stop() }
        runCatching { recorder.stop() }
        val controller = band
        band = null
        bandReady = false
        bandStreamingConfigured = false
        modelReady = false
        gestureActive = false
        gestureOwnsSampling = false
        if (controller != null) {
            runCatching { controller.sendQuiet(Protocol.command("stop")) }
            runCatching { controller.disconnect() }
        }
        inferenceBusy.set(false)
        encoder?.reset()
        encoder = null
        trigger.reset()
        smoothProbs = null
        modelConfig = null
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (lastContentLive) nm?.cancel(NotificationHelper.NOTIFICATION_ID)
        }
        runCatching { inferenceExecutor.shutdownNow() }
        runCatching { ioExecutor.shutdownNow() }
        val eng = engine
        engine = null
        runCatching { eng?.close() }
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        lastActionText = ""
        lastActionShort = ""
        actionHoldUntil = 0
        lastContent = null
        lastContentLive = false
        lastNotifPostAt = 0L
        GestureRepository.update {
            it.copy(
                serviceRunning = false, gestureActive = false,
                bandStatus = "未连接", bandReady = false, listening = false,
                watchRunning = false,
                modelReady = false, backend = "—", probabilities = emptyList(),
                topLabel = "待机", topConfidence = 0f, lastAction = "",
                message = "",
                recording = false, forwardEnabled = false, forwardState = "OFF",
                linkStale = false,
            )
        }
    }

    override fun onDestroy() {
        if (active) stopEverything()
        else runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        super.onDestroy()
    }
}
