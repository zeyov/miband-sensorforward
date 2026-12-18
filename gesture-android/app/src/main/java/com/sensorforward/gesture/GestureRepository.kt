package com.sensorforward.gesture

import android.content.Context
import com.sensorforward.gesture.model.GestureModelConfig
import com.sensorforward.gesture.sensor.WaveBuffer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class GestureUiState(
    // ---- Foreground service / watch link ----
    val serviceRunning: Boolean = false,
    val gestureActive: Boolean = false,
    val bandStatus: String = "未连接",
    val bandReady: Boolean = false,
    val listening: Boolean = false,
    val nodeId: String = "",
    val nodeName: String = "",
    val deviceName: String = "",
    val wearAppInstalled: Boolean? = null,
    val apkCertShort: String = "",
    val statusReady: Boolean = false,
    val deviceBrand: String = "",
    val deviceModel: String = "",
    val deviceOs: String = "",
    val devicePlatform: String = "",
    val deviceType: String = "",
    val watchIntervalMs: Int = 60,
    val watchRunning: Boolean = false,
    // ---- Live sensor values / metrics ----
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
    val lastFrameAt: Long = 0,
    val linkStale: Boolean = false,
    val logs: List<String> = emptyList(),
    // ---- CSV recorder ----
    val recording: Boolean = false,
    val recordFile: String = "",
    val recordRows: Long = 0,
    val recordDurationMs: Long = 0,
    // ---- Network forwarder ----
    val forwardEnabled: Boolean = false,
    val forwardTransport: String = "UDP",
    val forwardHost: String = "192.168.1.100",
    val forwardPort: String = "9000",
    val forwardState: String = "OFF",
    val forwardChunks: Long = 0,
    val forwardBytes: Long = 0,
    val forwardErrors: Long = 0,
    val forwardDropped: Long = 0,
    val forwardLastError: String = "",
    // ---- Gesture model / inference ----
    val modelReady: Boolean = false,
    val backend: String = "—",
    val modelSource: String = AppPrefs.SOURCE_BUNDLED,
    val config: GestureModelConfig? = null,
    val probabilities: List<Float> = emptyList(),
    val topLabel: String = "待机",
    val topConfidence: Float = 0f,
    val inferenceMs: Float = 0f,
    val lastAction: String = "",
    val overlayActive: Boolean = false,
    val message: String = "",
)

object GestureRepository {
    private val _state = MutableStateFlow(GestureUiState())
    val state: StateFlow<GestureUiState> = _state.asStateFlow()

    /** Shared rolling waveform buffer written by the service and read by the waveform canvas. */
    val wave = WaveBuffer()

    fun update(transform: (GestureUiState) -> GestureUiState) {
        _state.update(transform)
    }

    fun bootstrap(context: Context) {
        try {
            val app = context.applicationContext
            val cfg = GestureModelConfig.loadBundled(app)
            update {
                it.copy(
                    config = it.config ?: cfg,
                    forwardHost = AppPrefs.getForwardHost(app),
                    forwardPort = AppPrefs.getForwardPort(app),
                    forwardTransport = AppPrefs.getForwardTransport(app),
                )
            }
        } catch (_: Exception) {
        }
    }
}
