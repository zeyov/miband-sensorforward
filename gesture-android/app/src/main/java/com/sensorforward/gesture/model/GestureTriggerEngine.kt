package com.sensorforward.gesture.model

/**
 * Turns per-frame probabilities into one-shot phone operations:
 *  - require top-1 confidence >= threshold,
 *  - require the same top-1 class for `stableFrames` consecutive frames,
 *  - fire once per activation (re-armed when the default/静止 class is stable),
 *  - per-gesture cooldown.
 */
class GestureTriggerEngine(
    private val stableFrames: Int = 3,
    private val cooldownMs: Long = 900L,
) {
    data class Decision(
        val firedClass: String?,
        val topClass: String,
        val confidence: Float,
        val stableClass: String?,
    )

    private var candidate: String? = null
    private var candidateCount = 0
    private var activeGesture: String? = null
    private val lastFired = HashMap<String, Long>()

    fun reset() {
        candidate = null
        candidateCount = 0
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

        // Low confidence on a non-default class is treated as unstable noise.
        if (confidence < threshold && topClass != defaultClass) {
            candidate = null
            candidateCount = 0
            return Decision(null, topClass, confidence, null)
        }

        if (candidate == topClass) candidateCount++ else {
            candidate = topClass
            candidateCount = 1
        }
        if (candidateCount < stableFrames) {
            return Decision(null, topClass, confidence, null)
        }

        if (topClass == defaultClass) {
            activeGesture = null
            return Decision(null, topClass, confidence, topClass)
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
        return Decision(topClass, topClass, confidence, topClass)
    }
}
