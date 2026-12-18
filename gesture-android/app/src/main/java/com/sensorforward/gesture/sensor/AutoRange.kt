package com.sensorforward.gesture.sensor

import kotlin.math.abs
import kotlin.math.ceil

/**
 * Dynamic y-axis range for the waveform lanes.
 * The range is symmetric around 0, fits the window peak with 15% headroom,
 * never goes below 0.25 g and is rounded up to 0.05 g steps.
 */
object AutoRange {
    const val MIN_RANGE_G = 0.25f
    const val HEADROOM = 1.15f

    fun forValues(values: FloatArray): Float {
        if (values.isEmpty()) return MIN_RANGE_G
        return forValues(values, 0, values.size)
    }

    fun forValues(values: FloatArray, from: Int, count: Int): Float {
        val start = from.coerceAtLeast(0)
        val end = (start + count).coerceAtMost(values.size)
        var peak = 0f
        for (i in start until end) {
            val a = abs(values[i])
            if (a > peak) peak = a
        }
        val target = maxOf(peak * HEADROOM, MIN_RANGE_G)
        return ceil(target * 20f) / 20f
    }
}
