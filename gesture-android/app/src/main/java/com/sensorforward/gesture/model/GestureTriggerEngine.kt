package com.sensorforward.gesture.model

/**
 * Turns per-frame probabilities into one-shot phone operations:
 *  - require top-1 confidence >= threshold for non-default classes,
 *  - require the same class to reach `stableFrames` qualifying frames inside
 *    `stableWindowMs` (tolerates a single low-confidence frame in between),
 *  - fire once per activation (re-armed when the default/静止 class is top-1 for
 *    `stableFrames` consecutive frames),
 *  - per-gesture cooldown.
 *
 * Input should be the raw (un-smoothed) frame probabilities: EMA smoothing used for
 * the on-screen visualization halves single-frame peaks and made short gestures
 * (e.g. 响指) or medium-confidence gestures never reach the trigger threshold.
 *
 * [stableWindowMs] is deliberately wider than 3 frames at 25 Hz (120 ms): inference is
 * fed in batches by the watch link (packets arrive every ~160-200 ms), so three
 * qualifying predictions can be up to ~400 ms apart when a packet is split across
 * executor scheduling. A single-frame spike still never reaches [stableFrames].
 */
class GestureTriggerEngine(
    private val stableFrames: Int = 3,
    private val cooldownMs: Long = 900L,
    private val stableWindowMs: Long = 420L,
) {
    data class Decision(
        val firedClass: String?,
        val topClass: String,
        val confidence: Float,
        val stableClass: String?,
    )

    private val hits = ArrayDeque<Pair<Long, String>>()
    private var defaultStreak = 0
    private var activeGesture: String? = null
    private val lastFired = HashMap<String, Long>()

    fun reset() {
        hits.clear()
        defaultStreak = 0
        activeGesture = null
        lastFired.clear()
    }

    fun onPrediction(
        probs: FloatArray,
        classes: List<String>,
        nowMs: Long,
        defaultClass: String,
        threshold: Float,
        cooldownMs: Long = this.cooldownMs,
    ): Decision {
        if (probs.isEmpty() || classes.isEmpty()) {
            return Decision(null, "", 0f, null)
        }
        var best = 0
        for (i in 1 until minOf(probs.size, classes.size)) {
            if (probs[i] > probs[best]) best = i
        }
        val topClass = classes[best]
        val confidence = probs[best]

        while (hits.isNotEmpty() && nowMs - hits.first().first > stableWindowMs) {
            hits.removeFirst()
        }

        if (topClass == defaultClass) {
            // Returning to the resting class re-arms the next gesture. Low-confidence
            // resting frames are fine; the point is that the gesture is over.
            hits.clear()
            defaultStreak++
            val stableDefault = if (defaultStreak >= stableFrames) {
                activeGesture = null
                defaultClass
            } else null
            return Decision(null, topClass, confidence, stableDefault)
        }
        defaultStreak = 0

        // Non-default class without enough confidence never counts as a trigger frame.
        if (confidence < threshold) {
            return Decision(null, topClass, confidence, null)
        }

        hits.addLast(nowMs to topClass)
        var hitCount = 0
        for (h in hits) if (h.second == topClass) hitCount++
        if (hitCount < stableFrames) {
            return Decision(null, topClass, confidence, null)
        }

        if (activeGesture == topClass) {
            return Decision(null, topClass, confidence, topClass)
        }
        val last = lastFired[topClass]
        if (last != null && nowMs - last < cooldownMs) {
            return Decision(null, topClass, confidence, topClass)
        }
        activeGesture = topClass
        lastFired[topClass] = nowMs
        hits.clear()
        return Decision(topClass, topClass, confidence, topClass)
    }
}
