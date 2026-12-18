package com.sensorforward.gesture.sensor

import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Derived metrics from 3-axis accelerometer samples (units: g).
 * Pure accelerometer implementation - no gyroscope required.
 */
class SignalProcessor {
    companion object {
        const val ACT_LIGHT = "轻微活动"
        const val ACT_RUN = "跑步"
        const val ACT_SHAKE = "剧烈晃动"
        const val ACT_STILL = "静止"
        const val ACT_WALK = "步行"

        private const val BASELINE_ALPHA = 0.004
        private const val ENERGY_ALPHA = 0.15
        private const val GRAVITY_ALPHA = 0.05
        private const val STEP_REARM_G = 0.008
        private const val STEP_REFRACTORY_MS = 220L
        private const val STEP_THRESHOLD_G = 0.055
    }

    private var bytes = 0L
    private var cadence = 0.0
    private var energy = 0.0
    private var frames = 0L
    private var gaps = 0L
    private var gravityInit = false
    private var gx = 0.0
    private var gy = 0.0
    private var gz = 0.0
    private var lastLinX = 0.0
    private var lastLinY = 0.0
    private var lastLinZ = 0.0
    private var lastSampleTs = 0L
    private var lastStepTs = 0L
    private var peak = 0.0
    private var samples = 0L
    private var steps = 0
    private var verticalEma = 0.0
    private var wCount = 0
    private var wPos = 0
    private var lastMag = 1.0
    private var baseline = 0.02
    private val wMag = DoubleArray(64)
    private val wLin = DoubleArray(64)
    private var armed = true
    private var nominalDt = 60
    var activity: String = ACT_STILL
        private set

    fun setNominalPeriod(i: Int) {
        if (i > 0) nominalDt = i
    }

    fun onFrame(sampleCount: Int) {
        frames++
        bytes += sampleCount.toLong() * 12L
    }

    fun addSample(x: Double, y: Double, z: Double, ts: Long) {
        samples++
        val prevTs = lastSampleTs
        if (prevTs > 0 && ts - prevTs > maxOf(1500L, nominalDt.toLong() * 8L)) {
            gaps++
        }
        lastSampleTs = ts
        if (!gravityInit) {
            gx = x
            gy = y
            gz = z
            gravityInit = true
        }
        gx += (x - gx) * GRAVITY_ALPHA
        gy += (y - gy) * GRAVITY_ALPHA
        gz += (z - gz) * GRAVITY_ALPHA
        lastLinX = x - gx
        lastLinY = y - gy
        lastLinZ = z - gz
        val mag = sqrt(x * x + y * y + z * z)
        lastMag = mag
        if (mag > peak) peak = mag
        val linMag = sqrt(lastLinX * lastLinX + lastLinY * lastLinY + lastLinZ * lastLinZ)
        energy += (linMag - energy) * ENERGY_ALPHA
        baseline += (linMag - baseline) * BASELINE_ALPHA
        wMag[wPos] = mag
        wLin[wPos] = linMag
        wPos = (wPos + 1) % wMag.size
        if (wCount < wMag.size) wCount++
        detectStep(ts)
    }

    private fun vertical(): Double {
        val norm = sqrt(gx * gx + gy * gy + gz * gz)
        if (norm < 0.2) return 0.0
        return (lastLinX * gx + lastLinY * gy + lastLinZ * gz) / norm
    }

    private fun detectStep(ts: Long) {
        val v = vertical()
        verticalEma += (v - verticalEma) * 0.5
        if (verticalEma < STEP_REARM_G) armed = true
        if (!armed || verticalEma <= STEP_THRESHOLD_G) return
        val prev = lastStepTs
        if (ts - prev > STEP_REFRACTORY_MS) {
            if (prev > 0) {
                var c = 60000.0 / (ts - prev).toDouble()
                if (cadence != 0.0) c = c * 0.3 + cadence * 0.7
                cadence = c
            }
            lastStepTs = ts
            steps++
            armed = false
        }
    }

    fun classify(): String {
        val sd = stdDev(wMag)
        if (mean(wMag) > 1.6 && peak > 2.0) {
            activity = ACT_SHAKE
            return activity
        }
        if (sd < 0.035 && energy < GRAVITY_ALPHA) {
            activity = ACT_STILL
            return activity
        }
        if (cadence >= 150.0 && sd > 0.06) {
            activity = ACT_RUN
            return activity
        }
        if (cadence >= 55.0 && cadence < 150.0 && sd > 0.045) {
            activity = ACT_WALK
            return activity
        }
        activity = ACT_LIGHT
        return activity
    }

    fun rms(): Double {
        val n = minOf(wCount, wMag.size)
        if (n == 0) return 0.0
        var sum = 0.0
        for (i in 0 until n) {
            val v = wLin[i]
            sum += v * v
        }
        return sqrt(sum / n.toDouble())
    }

    fun pitchDeg(): Double = Math.toDegrees(atan2(-gy, sqrt(gx * gx + gz * gz)))

    fun rollDeg(): Double = Math.toDegrees(atan2(gx, gz))

    private fun mean(a: DoubleArray): Double {
        if (wCount == 0) return 0.0
        var sum = 0.0
        for (i in 0 until wCount) sum += a[i]
        return sum / wCount.toDouble()
    }

    private fun stdDev(a: DoubleArray): Double {
        if (wCount < 2) return 0.0
        val m = mean(a)
        var sum = 0.0
        for (i in 0 until wCount) {
            val d = a[i] - m
            sum += d * d
        }
        return sqrt(sum / wCount.toDouble())
    }

    fun samples(): Long = samples
    fun frames(): Long = frames
    fun gaps(): Long = gaps
    fun bytes(): Long = bytes
    fun steps(): Int = steps
    fun cadence(): Double = cadence
    fun peak(): Double = peak
    fun magnitude(): Double = lastMag
    fun linX(): Double = lastLinX
    fun linY(): Double = lastLinY
    fun linZ(): Double = lastLinZ
    fun gravityX(): Double = gx
    fun gravityY(): Double = gy
    fun gravityZ(): Double = gz

    fun reset() {
        gravityInit = false
        gz = 0.0
        gy = 0.0
        gx = 0.0
        lastLinZ = 0.0
        lastLinY = 0.0
        lastLinX = 0.0
        lastMag = 1.0
        energy = 0.0
        baseline = 0.02
        wPos = 0
        wCount = 0
        lastStepTs = 0L
        steps = 0
        cadence = 0.0
        armed = true
        verticalEma = 0.0
        samples = 0L
        frames = 0L
        gaps = 0L
        bytes = 0L
        peak = 0.0
        lastSampleTs = 0L
        activity = ACT_STILL
    }
}
