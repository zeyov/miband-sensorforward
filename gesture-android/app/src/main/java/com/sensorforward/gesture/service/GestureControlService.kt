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
import com.sensorforward.gesture.GestureRepository
import com.sensorforward.gesture.actions.PhoneAction
import com.sensorforward.gesture.actions.PhoneActions
import com.sensorforward.gesture.band.AccelSample
import com.sensorforward.gesture.band.BandMessage
import com.sensorforward.gesture.band.BandProtocol
import com.sensorforward.gesture.band.WearableBandController
import com.sensorforward.gesture.model.GestureEngine
import com.sensorforward.gesture.model.GestureModelConfig
import com.sensorforward.gesture.model.GestureTriggerEngine
import com.sensorforward.gesture.model.StreamingWindowEncoder
import com.sensorforward.gesture.notification.NotificationHelper
import com.sensorforward.gesture.overlay.OverlayCapsule
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Foreground service that keeps the watch link alive, runs LiteRT inference
 * on the incoming 50 Hz stream, triggers mapped phone actions and drives both
 * the ongoing notification capsule and the optional floating capsule overlay.
 */
class GestureControlService : Service(), WearableBandController.Callback {
    companion object {
        const val ACTION_START = "com.sensorforward.gesture.action.START"
        const val ACTION_STOP = "com.sensorforward.gesture.action.STOP"
        const val ACTION_RELOAD = "com.sensorforward.gesture.action.RELOAD_MODEL"
        private const val WATCH_INTERVAL_MS = 20

        fun start(context: Context) {
            AppPrefs.setServiceEnabled(context, true)
            val intent = Intent(context, GestureControlService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            AppPrefs.setServiceEnabled(context, false)
            context.stopService(Intent(context, GestureControlService::class.java))
        }

        fun reloadModel(context: Context) {
            if (!AppPrefs.isServiceEnabled(context)) return
            val intent = Intent(context, GestureControlService::class.java).setAction(ACTION_RELOAD)
            try { context.startService(intent) } catch (_: Exception) {}
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var band: WearableBandController? = null
    private var engine: GestureEngine? = null
    private var encoder: StreamingWindowEncoder? = null
    private var overlay: OverlayCapsule? = null
    private val trigger = GestureTriggerEngine(stableFrames = 3, cooldownMs = 900L)
    private var ioExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var inferenceExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val inferenceBusy = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null

    @Volatile private var active = false
    @Volatile private var modelReady = false
    @Volatile private var bandReady = false
    @Volatile private var bandStreamingConfigured = false
    private var modelConfig: GestureModelConfig? = null
    private var smoothProbs: FloatArray? = null
    private var lastActionText = ""
    private var actionHoldUntil = 0L
    private var lastOverlayUpdate = 0L
    private var lastNotifUpdate = 0L
    private var lastNotifTitle = ""
    private var lastNotifSubtitle = ""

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
        overlay = OverlayCapsule(applicationContext)
        GestureRepository.update { it.copy(serviceRunning = true) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AppPrefs.setServiceEnabled(this, false)
            stopEverything()
            stopSelf()
            return START_NOT_STICKY
        }
        AppPrefs.setServiceEnabled(this, true)
        active = true
        ensureForeground("正在启动…")
        GestureRepository.update { it.copy(serviceRunning = true) }
        if (!modelReady) {
            startPipeline()
        } else {
            configureBandStreaming()
        }
        if (intent?.action == ACTION_RELOAD) {
            reloadModelAsync()
        }
        return START_STICKY
    }

    private fun ensureForeground(subtitle: String) {
        val notification = NotificationHelper.build(this, "手势控制", subtitle)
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

    private fun startPipeline() {
        if (!active) return
        if (band == null) {
            val controller = WearableBandController(applicationContext, this)
            band = controller
            GestureRepository.update { it.copy(bandStatus = "搜索手环", bandReady = false) }
            try { controller.connect() } catch (t: Throwable) {
                GestureRepository.update { it.copy(bandStatus = "连接失败", message = t.message ?: "无法连接手环") }
            }
        }
        if (engine == null) engine = GestureEngine(applicationContext)
        loadModelAsync(useCustom = AppPrefs.getModelSource(this) == AppPrefs.SOURCE_CUSTOM)
    }

    private fun reloadModelAsync() {
        if (!active) return
        modelReady = false
        bandStreamingConfigured = false
        encoder?.reset()
        trigger.reset()
        smoothProbs = null
        actionHoldUntil = 0
        inferenceBusy.set(false)
        GestureRepository.update { it.copy(modelReady = false, backend = "加载中…", probabilities = emptyList(), topLabel = "待机", topConfidence = 0f) }
        loadModelAsync(useCustom = AppPrefs.getModelSource(this) == AppPrefs.SOURCE_CUSTOM)
    }

    private fun loadModelAsync(useCustom: Boolean) {
        val exec = ioExecutor
        exec.execute {
            val eng = engine ?: return@execute
            var tryCustom = useCustom
            var outcome: GestureEngine.LoadOutcome? = null
            var error: String? = null
            var usedFallbackBundled = false
            try {
                outcome = eng.load(tryCustom)
            } catch (t: Throwable) {
                if (tryCustom) {
                    // Broken custom model: transparently fall back to the bundled model.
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
                    updateNotificationNow("模型加载失败", "请检查模型文件或在「模型」页恢复内置模型")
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
                GestureRepository.update {
                    it.copy(
                        modelReady = true, backend = outcome.backend, modelSource = outcome.source,
                        config = cfg, message = msg, probabilities = emptyList(),
                        topLabel = "待机", topConfidence = 0f, lastAction = "",
                    )
                }
                configureBandStreaming()
                updateVisuals(label = null, confidence = 0f, force = true)
            }
        }
    }

    private fun configureBandStreaming() {
        if (!active || !modelReady || !bandReady || bandStreamingConfigured) return
        val controller = band ?: return
        bandStreamingConfigured = true
        encoder?.reset()
        trigger.reset()
        smoothProbs = null
        // Request 50 Hz from the unmodified RPK (rate 20 ms), then start sampling.
        controller.send(BandProtocol.command("rate", WATCH_INTERVAL_MS))
        mainHandler.postDelayed({
            if (active && bandReady && modelReady && controller.isReady()) {
                controller.send(BandProtocol.command("start"))
                updateNotificationNow("手势待机", "监听中 · 等待手势")
            }
        }, 200L)
    }

    // ---------------- WearableBandController.Callback ----------------

    override fun onStatus(text: String, ready: Boolean) {
        bandReady = ready
        GestureRepository.update { it.copy(bandStatus = text, bandReady = ready) }
        if (ready) {
            configureBandStreaming()
        } else {
            bandStreamingConfigured = false
            encoder?.reset()
            trigger.reset()
            smoothProbs = null
            actionHoldUntil = 0
            inferenceBusy.set(false)
            GestureRepository.update {
                it.copy(probabilities = emptyList(), topLabel = "待机", topConfidence = 0f, lastAction = "")
            }
            updateVisuals(label = null, confidence = 0f, force = true)
        }
    }

    override fun onNode(id: String, name: String, wearAppInstalled: Boolean) {
        GestureRepository.update {
            it.copy(deviceName = name.ifBlank { id }, wearAppInstalled = wearAppInstalled)
        }
    }

    override fun onLog(line: String) = Unit

    override fun onPayload(bytes: ByteArray) {
        when (val msg = BandProtocol.parse(bytes)) {
            is BandMessage.Accel -> handleSamples(msg.samples)
            is BandMessage.Hello -> {
                val summary = msg.device.summary()
                if (summary.isNotBlank() && summary != "未知设备") {
                    GestureRepository.update { it.copy(deviceName = summary) }
                }
            }
            is BandMessage.Event -> {
                if (msg.event == "error") {
                    GestureRepository.update { it.copy(message = "手环采样异常") }
                }
            }
            is BandMessage.Pong -> Unit
            else -> Unit
        }
    }

    private fun handleSamples(samples: List<AccelSample>) {
        if (!active || !modelReady || samples.isEmpty()) return
        val enc = encoder ?: return
        var emitted = 0
        for (s in samples) emitted += enc.pushSample(s.timeMs, s.x, s.y, s.z)
        if (emitted <= 0) return
        val window = enc.window() ?: return
        if (!inferenceBusy.compareAndSet(false, true)) return
        try {
            inferenceExecutor.execute {
                try {
                    val classification = engine?.classify(window)
                    mainHandler.post {
                        inferenceBusy.set(false)
                        if (active && classification != null) onProbabilities(classification)
                    }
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

    private fun onProbabilities(clf: GestureEngine.Classification) {
        if (!active) return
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
        val decision = trigger.onPrediction(
            probs = smooth, classes = cfg.classes, nowMs = now,
            defaultClass = cfg.defaultClass, threshold = AppPrefs.getTriggerThreshold(this),
        )

        var pulse = false
        if (decision.firedClass != null) {
            val gesture = decision.firedClass
            val mappings = AppPrefs.getMappings(this, cfg.classes)
            val action = PhoneAction.fromId(mappings[gesture] ?: PhoneAction.NONE.name)
            if (action != PhoneAction.NONE) {
                val ok = PhoneActions.execute(applicationContext, action)
                lastActionText = "$gesture → ${action.label}"
                actionHoldUntil = now + 1300L
                pulse = true
                GestureRepository.update {
                    it.copy(
                        lastAction = lastActionText,
                        message = when {
                            ok -> ""
                            action.requiresAccessibility -> "需要开启无障碍服务才能执行 ${action.label}"
                            else -> "无法执行：${action.label}"
                        },
                    )
                }
                if (!ok) {
                    val toast = if (action.requiresAccessibility) "请先在首页开启无障碍服务" else "当前设备无法执行：${action.label}"
                    Toast.makeText(applicationContext, toast, Toast.LENGTH_SHORT).show()
                }
                updateNotificationNow("$gesture · ${action.label}", "${(decision.confidence * 100).roundToInt()}% · ${engine?.backend ?: ""}")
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

    private fun updateVisuals(label: String?, confidence: Float, pulse: Boolean = false, force: Boolean = false) {
        if (!active) return
        val cfg = modelConfig
        val now = SystemClock.elapsedRealtime()
        val backend = engine?.backend ?: "—"
        val holdAction = if (now < actionHoldUntil) lastActionText else null
        val isDefault = label == null || label == cfg?.defaultClass
        val overlayLabel = if (isDefault) null else label
        if (AppPrefs.getOverlayEnabled(this)) {
            val ov = overlay
            if (ov != null) {
                if (!ov.isShowing() && ov.canShow()) ov.show()
                if (ov.isShowing() && (force || pulse || now - lastOverlayUpdate >= 90L)) {
                    lastOverlayUpdate = now
                    ov.update(overlayLabel, confidence, holdAction, cfg, backend, pulse)
                }
                GestureRepository.update { if (it.overlayActive != ov.isShowing()) it.copy(overlayActive = ov.isShowing()) else it }
            }
        } else {
            overlay?.hide()
            GestureRepository.update { if (it.overlayActive) it.copy(overlayActive = false) else it }
        }

        val title = if (isDefault) "手势待机" else (label ?: "手势待机")
        val subtitle = when {
            holdAction != null -> holdAction
            !bandReady -> "等待手环连接"
            !modelReady -> "模型加载中"
            isDefault -> "监听中 · $backend"
            else -> "${(confidence * 100).roundToInt()}% · $backend"
        }
        if (force || pulse || now - lastNotifUpdate >= 450L) {
            lastNotifUpdate = now
            updateNotificationNow(title, subtitle)
        }
    }

    private fun updateNotificationNow(title: String, subtitle: String) {
        if (!active) return
        if (title == lastNotifTitle && subtitle == lastNotifSubtitle) return
        lastNotifTitle = title
        lastNotifSubtitle = subtitle
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        try {
            nm.notify(NotificationHelper.NOTIFICATION_ID, NotificationHelper.build(this, title, subtitle))
        } catch (_: Exception) {}
    }

    private fun stopEverything() {
        if (!active) {
            // Still make sure overlay/engine are cleaned up if partially initialized.
        }
        active = false
        mainHandler.removeCallbacksAndMessages(null)
        val controller = band
        band = null
        bandReady = false
        bandStreamingConfigured = false
        modelReady = false
        if (controller != null) {
            runCatching { controller.sendQuiet(BandProtocol.command("stop")) }
            runCatching { controller.disconnect() }
        }
        runCatching { overlay?.hide() }
        overlay = null
        inferenceBusy.set(false)
        encoder?.reset()
        encoder = null
        trigger.reset()
        smoothProbs = null
        modelConfig = null
        inferenceExecutor.shutdownNow()
        ioExecutor.shutdownNow()
        val eng = engine
        engine = null
        runCatching { eng?.close() }
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        }
        wakeLock = null
        lastActionText = ""
        actionHoldUntil = 0
        lastNotifTitle = ""
        lastNotifSubtitle = ""
        GestureRepository.update {
            it.copy(
                serviceRunning = false, bandStatus = "未连接", bandReady = false,
                modelReady = false, backend = "—", probabilities = emptyList(),
                topLabel = "待机", topConfidence = 0f, lastAction = "",
                overlayActive = false, message = "",
            )
        }
    }

    override fun onDestroy() {
        if (active) {
            stopEverything()
        } else {
            runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        }
        super.onDestroy()
    }
}
