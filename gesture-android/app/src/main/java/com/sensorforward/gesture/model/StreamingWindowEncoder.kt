package com.sensorforward.gesture.model

/**
 * Online resampler + causal window builder, a Kotlin port of
 * `host/sensor_host/action.py::StreamingWindowEncoder`.
 *
 * Raw samples arrive at irregular intervals from the watch (50 Hz requested).
 * Grid frames at [sampleRateHz] are emitted once a later raw sample brackets
 * the grid time; the last [windowFrames] frames form a channel-major
 * [5, windowFrames] tensor (x, y, z, |a|, gap) matching the LiteRT model input.
 */
class StreamingWindowEncoder(
    val sampleRateHz: Double = 25.0,
    val windowFrames: Int = 20,
    val gapThresholdS: Double = 0.15,
) {
    private val dt = 1.0 / sampleRateHz
    private val frames = ArrayDeque<FloatArray>()
    private var t0Ms: Long? = null
    private val rawT = ArrayList<Double>()
    private val rawX = ArrayList<Float>()
    private val rawY = ArrayList<Float>()
    private val rawZ = ArrayList<Float>()
    private var nextIdx = 0

    var frameCount: Int = 0
        private set

    val ready: Boolean get() = frames.size >= windowFrames

    fun reset() {
        frames.clear()
        t0Ms = null
        rawT.clear(); rawX.clear(); rawY.clear(); rawZ.clear()
        nextIdx = 0
        frameCount = 0
    }

    /** Latest causal window flattened channel-major: [x0..xW-1, y0.., z0.., |a|0.., gap0..]. */
    fun window(): FloatArray? {
        if (frames.size < windowFrames) return null
        val out = FloatArray(5 * windowFrames)
        for (c in 0 until 5) {
            var i = 0
            for (f in frames) out[c * windowFrames + i++] = f[c]
        }
        return out
    }

    /**
     * Feed one raw sample; returns number of new grid frames emitted.
     * When [windows] is supplied, every newly completed 25Hz causal window is appended
     * to it (one per emitted grid frame once the window is full). Packet batching on the
     * watch delivers several samples at once (~6 Hz), so the caller can still run one
     * inference per 25Hz frame instead of one per packet.
     */
    fun pushSample(
        deviceTimeMs: Long,
        x: Float,
        y: Float,
        z: Float,
        windows: MutableList<FloatArray>? = null,
    ): Int {
        if (t0Ms == null) t0Ms = deviceTimeMs
        val tRel = (deviceTimeMs - t0Ms!!) / 1000.0
        if (rawT.isNotEmpty()) {
            val last = rawT.last()
            if (tRel < last - 1e-9) return 0
            if (kotlin.math.abs(tRel - last) <= 1e-9) {
                rawX[rawX.size - 1] = x
                rawY[rawY.size - 1] = y
                rawZ[rawZ.size - 1] = z
                return 0
            }
        }
        rawT.add(tRel); rawX.add(x); rawY.add(y); rawZ.add(z)
        if (rawT.size < 2) return 0

        var emitted = 0
        while (true) {
            val g = nextIdx * dt
            val tLast = rawT.last()
            if (g >= tLast - 1e-9) break
            val hi = upperBound(rawT, g)
            if (hi >= rawT.size) break
            if (hi <= 0) break
            val lo = hi - 1
            val tLo = rawT[lo]; val tHi = rawT[hi]
            val span = tHi - tLo
            val w = if (span > 1e-12) (g - tLo) / span else 0.0
            val wf = w.toFloat()
            val xg = rawX[lo] + (rawX[hi] - rawX[lo]) * wf
            val yg = rawY[lo] + (rawY[hi] - rawY[lo]) * wf
            val zg = rawZ[lo] + (rawZ[hi] - rawZ[lo]) * wf
            val mag = kotlin.math.sqrt(xg * xg + yg * yg + zg * zg)
            val gap = if (span > gapThresholdS) 1f else 0f
            frames.addLast(floatArrayOf(xg, yg, zg, mag, gap))
            while (frames.size > windowFrames) frames.removeFirst()
            nextIdx++
            frameCount++
            emitted++
            if (windows != null && frames.size == windowFrames) {
                window()?.let { windows.add(it) }
            }
        }

        if (rawT.size > 400) {
            val cutoff = rawT.last() - 4.0
            var drop = 0
            while (drop < rawT.size - 2 && rawT[drop + 1] < cutoff) drop++
            if (drop > 0) {
                repeat(drop) {
                    rawT.removeAt(0); rawX.removeAt(0); rawY.removeAt(0); rawZ.removeAt(0)
                }
            }
        }
        return emitted
    }

    private fun upperBound(arr: List<Double>, value: Double): Int {
        var lo = 0; var hi = arr.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (arr[mid] <= value) lo = mid + 1 else hi = mid
        }
        return lo
    }
}
