package com.sensorforward.gesture.model

import android.content.Context
import android.graphics.Color
import org.json.JSONObject
import java.io.File

/**
 * Runtime model metadata shared between the bundled LiteRT model and any
 * user-imported model. Classes/colors are data-driven so a retrained model
 * with a different class list can be dropped in without editing UI code.
 */
data class GestureModelConfig(
    val classes: List<String>,
    val colors: Map<String, String>,
    val sampleRateHz: Double,
    val dtS: Double,
    val windowFrames: Int,
    val labelWindowFrames: Int,
    val gapThresholdS: Double,
    val labelOverlapThreshold: Double,
    val modelFile: String,
    val isCustom: Boolean = false,
) {
    val windowSeconds: Double get() = windowFrames * dtS
    val labelWindowSeconds: Double get() = labelWindowFrames * dtS
    val defaultClass: String get() = if ("静止" in classes) "静止" else classes.firstOrNull().orEmpty()

    fun colorFor(name: String): Int {
        val raw = colors[name] ?: FALLBACK_COLORS[classes.indexOf(name).coerceAtLeast(0) % FALLBACK_COLORS.size]
        return parseColor(raw)
    }

    private fun parseColor(hex: String): Int {
        return try {
            Color.parseColor(hex)
        } catch (_: Exception) {
            Color.parseColor("#9CA3AF")
        }
    }

    companion object {
        const val ASSET_CONFIG = "model/gesture_model_config.json"
        const val ASSET_MODEL = "model/gesture_model.tflite"
        val FALLBACK_COLORS = listOf(
            "#F472B6", "#FBBF24", "#34D399", "#A78BFA", "#60A5FA", "#FB923C", "#2DD4BF", "#F87171"
        )

        fun fromJson(text: String, isCustom: Boolean = false): GestureModelConfig {
            val obj = JSONObject(text)
            val classesArr = obj.getJSONArray("classes")
            val classes = ArrayList<String>()
            for (i in 0 until classesArr.length()) classes.add(classesArr.getString(i))
            val colors = LinkedHashMap<String, String>()
            val colorsObj = obj.optJSONObject("colors")
            if (colorsObj != null) {
                for (name in classes) {
                    if (colorsObj.has(name)) colors[name] = colorsObj.getString(name)
                }
            }
            val dt = obj.optDouble("dt_s", 0.04)
            val window = obj.optInt("window_frames", 20)
            return GestureModelConfig(
                classes = classes,
                colors = colors,
                sampleRateHz = obj.optDouble("sample_rate_hz", 25.0),
                dtS = dt,
                windowFrames = window,
                labelWindowFrames = obj.optInt("label_window_frames", window),
                gapThresholdS = obj.optDouble("gap_threshold_s", 0.15),
                labelOverlapThreshold = obj.optDouble("label_overlap_threshold", 0.6),
                modelFile = obj.optString("model_file", "gesture_model.tflite"),
                isCustom = isCustom,
            )
        }

        fun loadBundled(context: Context): GestureModelConfig {
            val text = context.assets.open(ASSET_CONFIG).bufferedReader().use { it.readText() }
            return fromJson(text, isCustom = false)
        }

        fun loadFile(file: File): GestureModelConfig {
            return fromJson(file.readText(), isCustom = true)
        }
    }
}
