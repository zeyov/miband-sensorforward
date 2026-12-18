package com.sensorforward.gesture.model

/** How mapped actions are triggered from the debounced recognized gesture state. */
enum class TriggerMode {
    /** Fire once at the moment the recognized label changes to a gesture. */
    EDGE,
    /** While the gesture state is held, fire repeatedly every repeat interval. */
    STATE,
}

/**
 * Turns per-frame probabilities into action triggers based on label changes.
 *
 * A debounced "stable" recognized state is maintained from raw per-frame probabilities:
 *  - non-default class: `stableFrames` qualifying frames (confidence >= threshold) of the
 *    same class inside `stableWindowMs` (tolerates low-confidence dips and coarse ~6Hz
 *    watch-packet cadence),
 *  - default class (静止): `stableFrames` consecutive frames with default as top-1.
 *
 * Trigger modes:
 *  - [TriggerMode.EDGE]: fire only on the transition into a new non-default stable state
 *    (e.g. 静止 → 响指, or 顺时针 → 逆时针). Holding the same state does nothing.
 *  - [TriggerMode.STATE]: fire on entering the state, then keep firing every
 *    `repeatIntervalMs` while the state persists; switching directly to another gesture
 *    fires that gesture immediately. Leaving to the default state stops the repetition.
 */
class GestureTriggerEngine(
    private val stableFrames: Int = 3,
    private val stableWindowMs: Long = 420L,
) {
    data class Decision(
        /** Gesture class whose mapped action should be executed on this frame, if any. */
        val firedClass: String?,
        /** Current frame's top-1 class (for display). */
        val topClass: String,
        val confidence: Float,
        /** Current debounced recognized state (null before the first state is established). */
        val stableClass: String?,
        /** True on the frame where the debounced state changed. */
        val stateChanged: Boolean = false,
    )

    private val hits = ArrayDeque<Pair<Long, String>>()
    private var defaultStreak = 0
    private var stableClass: String? = null
    private var lastFiredClass: String? = null
    private var lastFiredAt = 0L

    fun reset() {
        hits.clear()
        defaultStreak = 0
        stableClass = null
        lastFiredClass = null
        lastFiredAt = 0L
    }

    fun onPrediction(
        probs: FloatArray,
        classes: List<String>,
        nowMs: Long,
        defaultClass: String,
        threshold: Float,
        mode: TriggerMode = TriggerMode.EDGE,
        repeatIntervalMs: Long = 1000L,
    ): Decision {
        if (probs.isEmpty() || classes.isEmpty()) {
            return Decision(null, "", 0f, stableClass, false)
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

        var observed: String? = null
        if (topClass == defaultClass) {
            hits.clear()
            defaultStreak++
            if (defaultStreak >= stableFrames) observed = defaultClass
        } else {
            defaultStreak = 0
            if (confidence >= threshold) {
                hits.addLast(nowMs to topClass)
                var count = 0
                for (h in hits) if (h.second == topClass) count++
                if (count >= stableFrames) observed = topClass
            }
        }

        var changed = false
        if (observed != null && observed != stableClass) {
            stableClass = observed
            changed = true
        }

        val current = stableClass
        var fired: String? = null
        if (current == null || current == defaultClass) {
            // Resting / unknown state never fires; the next gesture will fire on entry.
            lastFiredClass = null
        } else {
            when (mode) {
                TriggerMode.EDGE -> if (changed) fired = current
                TriggerMode.STATE -> {
                    if (changed || lastFiredClass != current) {
                        fired = current
                    } else if (nowMs - lastFiredAt >= repeatIntervalMs.coerceAtLeast(0L)) {
                        fired = current
                    }
                }
            }
            if (fired != null) {
                lastFiredClass = current
                lastFiredAt = nowMs
            }
        }
        return Decision(fired, topClass, confidence, current, changed)
    }
}
