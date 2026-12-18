package com.sensorforward.gesture

import android.content.Context
import com.sensorforward.gesture.model.GestureModelConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

data class GestureUiState(
    val serviceRunning: Boolean = false,
    val bandStatus: String = "未连接",
    val bandReady: Boolean = false,
    val deviceName: String = "",
    val wearAppInstalled: Boolean? = null,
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

    fun update(transform: (GestureUiState) -> GestureUiState) {
        _state.update(transform)
    }

    fun bootstrap(context: Context) {
        try {
            val cfg = GestureModelConfig.loadBundled(context.applicationContext)
            update { it.copy(config = it.config ?: cfg) }
        } catch (_: Exception) {
        }
    }
}
