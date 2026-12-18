package com.sensorforward.gesture.sensor

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue

/** Rolling 3-axis sample buffer for the live waveform (capacity 480 samples). */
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
