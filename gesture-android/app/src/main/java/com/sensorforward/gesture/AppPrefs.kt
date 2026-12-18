package com.sensorforward.gesture

import android.content.Context
import java.io.File

object AppPrefs {
    private const val NAME = "gesture_control_prefs"
    const val THEME_SYSTEM = 0
    const val THEME_LIGHT = 1
    const val THEME_DARK = 2
    const val SOURCE_BUNDLED = "bundled"
    const val SOURCE_CUSTOM = "custom"

    private fun prefs(context: Context) = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /** Defaults keyed by gesture label; custom classes without an entry default to NONE. */
    fun defaultMappings(): Map<String, String> = linkedMapOf(
        "静止" to "NONE",
        "顺时针" to "MEDIA_NEXT",
        "逆时针" to "MEDIA_PREV",
        "响指" to "MEDIA_PLAY_PAUSE",
        "上下晃动" to "BACK",
        "左转手腕" to "VOLUME_DOWN",
        "右转手腕" to "VOLUME_UP",
    )

    fun getMappings(context: Context, classes: List<String>): Map<String, String> {
        val p = prefs(context)
        val defaults = defaultMappings()
        val out = LinkedHashMap<String, String>()
        for (name in classes) {
            val key = "map_$name"
            out[name] = p.getString(key, defaults[name] ?: "NONE") ?: "NONE"
        }
        return out
    }

    fun setMapping(context: Context, gesture: String, actionId: String) {
        prefs(context).edit().putString("map_$gesture", actionId).apply()
    }

    fun resetMappings(context: Context, classes: List<String>) {
        val e = prefs(context).edit()
        for (name in classes) e.remove("map_$name")
        e.apply()
    }

    fun getThemeMode(context: Context): Int = prefs(context).getInt("theme_mode", THEME_SYSTEM)
    fun setThemeMode(context: Context, mode: Int) { prefs(context).edit().putInt("theme_mode", mode.coerceIn(0, 2)).apply() }

    fun getTriggerThreshold(context: Context): Float = prefs(context).getFloat("trigger_threshold", DEFAULT_THRESHOLD).coerceIn(0.3f, 0.9f)
    fun setTriggerThreshold(context: Context, value: Float) { prefs(context).edit().putFloat("trigger_threshold", value.coerceIn(0.3f, 0.9f)).apply() }

    const val DEFAULT_THRESHOLD = 0.55f

    // Trigger mode: EDGE = fire only when the stable label changes into a gesture;
    // STATE = keep firing the gesture's action at a fixed interval while the label persists.
    const val TRIGGER_EDGE = "edge"
    const val TRIGGER_STATE = "state"
    const val DEFAULT_TRIGGER_MODE = TRIGGER_EDGE
    const val MIN_TRIGGER_INTERVAL_MS = 200
    const val MAX_TRIGGER_INTERVAL_MS = 5000
    const val DEFAULT_TRIGGER_INTERVAL_MS = 1000

    fun getTriggerMode(context: Context): String {
        val raw = prefs(context).getString("trigger_mode", DEFAULT_TRIGGER_MODE) ?: DEFAULT_TRIGGER_MODE
        return if (raw == TRIGGER_STATE) TRIGGER_STATE else TRIGGER_EDGE
    }

    fun setTriggerMode(context: Context, mode: String) {
        val v = if (mode == TRIGGER_STATE) TRIGGER_STATE else TRIGGER_EDGE
        prefs(context).edit().putString("trigger_mode", v).apply()
    }

    fun getTriggerIntervalMs(context: Context): Int =
        prefs(context).getInt("trigger_interval_ms", DEFAULT_TRIGGER_INTERVAL_MS)
            .coerceIn(MIN_TRIGGER_INTERVAL_MS, MAX_TRIGGER_INTERVAL_MS)

    fun setTriggerIntervalMs(context: Context, valueMs: Int) {
        prefs(context).edit().putInt(
            "trigger_interval_ms",
            valueMs.coerceIn(MIN_TRIGGER_INTERVAL_MS, MAX_TRIGGER_INTERVAL_MS),
        ).apply()
    }

    fun getModelSource(context: Context): String = prefs(context).getString("model_source", SOURCE_BUNDLED) ?: SOURCE_BUNDLED
    fun setModelSource(context: Context, source: String) { prefs(context).edit().putString("model_source", source).apply() }

    fun isServiceEnabled(context: Context): Boolean = prefs(context).getBoolean("service_enabled", false)
    fun setServiceEnabled(context: Context, enabled: Boolean) { prefs(context).edit().putBoolean("service_enabled", enabled).apply() }

    fun customModelFile(context: Context): File = File(File(context.filesDir, "models").apply { mkdirs() }, "custom_model.tflite")

    // ---- Legacy Sensor Forward prefs (same file/keys as v1.1.0 so settings survive upgrade) ----
    private const val SENSOR_PREFS = "sensor_forward_prefs"
    private const val KEY_HOST = "forward_host"
    private const val KEY_PORT = "forward_port"
    private const val KEY_TRANSPORT = "forward_transport"

    private fun sensorPrefs(context: Context) = context.getSharedPreferences(SENSOR_PREFS, Context.MODE_PRIVATE)

    fun getForwardHost(context: Context): String = sensorPrefs(context).getString(KEY_HOST, "192.168.1.100") ?: "192.168.1.100"
    fun setForwardHost(context: Context, value: String) { sensorPrefs(context).edit().putString(KEY_HOST, value).apply() }

    fun getForwardPort(context: Context): String = sensorPrefs(context).getString(KEY_PORT, "9000") ?: "9000"
    fun setForwardPort(context: Context, value: String) {
        val digits = value.filter { it.isDigit() }.take(5)
        sensorPrefs(context).edit().putString(KEY_PORT, digits).apply()
    }

    fun getForwardTransport(context: Context): String {
        val raw = sensorPrefs(context).getString(KEY_TRANSPORT, "UDP") ?: "UDP"
        return if (raw == "TCP") "TCP" else "UDP"
    }
    fun setForwardTransport(context: Context, value: String) {
        val t = if (value == "TCP") "TCP" else "UDP"
        sensorPrefs(context).edit().putString(KEY_TRANSPORT, t).apply()
    }
}
