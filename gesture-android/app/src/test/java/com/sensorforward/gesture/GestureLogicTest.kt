package com.sensorforward.gesture.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GestureLogicTest {
    private val classes = listOf("静止", "顺时针", "逆时针", "响指", "上下晃动", "左转手腕", "右转手腕")

    private fun probs(idx: Int, p: Float = 0.9f) = FloatArray(7) { if (it == idx) p else (1f - p) / 6f }

    @Test
    fun configParsesBundledShape() {
        val json = """
        {
          "classes": ["静止", "顺时针", "逆时针", "响指", "上下晃动", "左转手腕", "右转手腕"],
          "colors": {"静止": "#F472B6", "顺时针": "#FBBF24"},
          "sample_rate_hz": 25.0,
          "dt_s": 0.04,
          "window_frames": 20,
          "label_window_frames": 12,
          "gap_threshold_s": 0.15,
          "model_file": "gesture_model.tflite"
        }
        """.trimIndent()
        val cfg = GestureModelConfig.fromJson(json)
        assertEquals(7, cfg.classes.size)
        assertEquals("静止", cfg.defaultClass)
        assertEquals(20, cfg.windowFrames)
        assertEquals(12, cfg.labelWindowFrames)
        assertEquals(0.8, cfg.windowSeconds, 1e-9)
        assertEquals(0.48, cfg.labelWindowSeconds, 1e-9)
        assertEquals(25.0, cfg.sampleRateHz, 1e-9)
        assertEquals("gesture_model.tflite", cfg.modelFile)
    }

    @Test
    fun encoderEmits25HzFramesAndChannelMajorWindow() {
        val enc = StreamingWindowEncoder(25.0, 20, 0.15)
        // 50 Hz samples: x = t seconds, y = 0, z = 0
        var emitted = 0
        for (i in 0 until 60) {
            val tMs = i * 20L
            emitted += enc.pushSample(tMs, i * 0.02f, 0f, 0f)
        }
        assertEquals(30, emitted) // tLast=1.18s -> grid frames 0, 0.04 ... 1.16
        assertTrue(enc.ready)
        val w = enc.window()
        assertNotNull(w)
        assertEquals(100, w!!.size)
        // Last grid frame index 29 => t = 1.16s; x channel last value ~1.16
        val lastX = w[19]
        assertEquals(1.16f, lastX, 0.011f)
        // mag channel matches x since y=z=0
        assertEquals(lastX, w[3 * 20 + 19], 1e-4f)
        // gap all zero for 20ms spacing
        for (i in 40 until 60) assertEquals(0f, w[i], 0f)
    }

    @Test
    fun encoderFlagsGaps() {
        val enc = StreamingWindowEncoder(25.0, 5, 0.15)
        enc.pushSample(0, 0f, 0f, 0f)
        enc.pushSample(20, 0f, 0f, 0f)
        enc.pushSample(20, 0f, 0f, 0f)
        enc.pushSample(320, 0f, 0f, 0f) // 300ms jump
        val w = enc.window()
        assertNotNull(w)
        val gapOffset = 4 * 5
        assertEquals(1f, w!![gapOffset + 4], 0f)
    }

    @Test
    fun encoderEmitsWindowForEveryFrameOnceFull() {
        val enc = StreamingWindowEncoder(25.0, 5, 0.15)
        val windows = ArrayList<FloatArray>()
        var emitted = 0
        // 80 samples at 50 Hz = 1.58 s -> 40 grid frames at 25 Hz, window of 5 frames.
        for (i in 0 until 80) {
            emitted += enc.pushSample(i * 20L, i * 0.02f, 0f, 0f, windows)
        }
        assertEquals(40, emitted)
        assertEquals(emitted - 4, windows.size)
        assertEquals(5 * 5, windows.last().size)
        // Consecutive windows are shifted by one 25 Hz frame (x channel, frame stride 3).
        assertEquals(windows[0][1], windows[1][0], 1e-5f)
        assertEquals(windows[1][1], windows[2][0], 1e-5f)
    }

    // ---------------- Trigger engine: edge mode (default) ----------------

    @Test
    fun edgeModeFiresOnceOnEnteringGestureAndAgainAfterDefault() {
        val trig = GestureTriggerEngine(stableFrames = 3)
        // 3 qualifying frames -> stable state becomes 顺时针, fires on the entering edge.
        assertNull(trig.onPrediction(probs(1), classes, 0, "静止", 0.55f).firedClass)
        assertNull(trig.onPrediction(probs(1), classes, 40, "静止", 0.55f).firedClass)
        val entered = trig.onPrediction(probs(1), classes, 80, "静止", 0.55f)
        assertEquals("顺时针", entered.firedClass)
        assertTrue(entered.stateChanged)
        // Holding the same state never re-fires in edge mode, no matter how long.
        for (t in listOf(120L, 160L, 200L, 400L, 1000L)) {
            assertNull(trig.onPrediction(probs(1), classes, t, "静止", 0.55f).firedClass)
        }
        // Resting frames (3 consecutive) return the state to default without firing.
        assertNull(trig.onPrediction(probs(0), classes, 1040, "静止", 0.55f).firedClass)
        assertNull(trig.onPrediction(probs(0), classes, 1080, "静止", 0.55f).firedClass)
        val resting = trig.onPrediction(probs(0), classes, 1120, "静止", 0.55f)
        assertNull(resting.firedClass)
        assertEquals("静止", resting.stableClass)
        // Entering 顺时针 again is a new edge -> fires once more.
        assertNull(trig.onPrediction(probs(1), classes, 1160, "静止", 0.55f).firedClass)
        assertNull(trig.onPrediction(probs(1), classes, 1200, "静止", 0.55f).firedClass)
        assertEquals("顺时针", trig.onPrediction(probs(1), classes, 1240, "静止", 0.55f).firedClass)
    }

    @Test
    fun edgeModeFiresNewGestureWithoutReturningToDefault() {
        val trig = GestureTriggerEngine(stableFrames = 3)
        assertNull(trig.onPrediction(probs(1), classes, 0, "静止", 0.55f).firedClass)
        assertNull(trig.onPrediction(probs(1), classes, 40, "静止", 0.55f).firedClass)
        assertEquals("顺时针", trig.onPrediction(probs(1), classes, 80, "静止", 0.55f).firedClass)
        // Direct label change 顺时针 -> 逆时针: fires 逆时针 when it becomes stable.
        assertNull(trig.onPrediction(probs(2), classes, 120, "静止", 0.55f).firedClass)
        assertNull(trig.onPrediction(probs(2), classes, 160, "静止", 0.55f).firedClass)
        val switched = trig.onPrediction(probs(2), classes, 200, "静止", 0.55f)
        assertEquals("逆时针", switched.firedClass)
        assertEquals("逆时针", switched.stableClass)
        // Still holding 逆时针 -> no repeat in edge mode.
        assertNull(trig.onPrediction(probs(2), classes, 240, "静止", 0.55f).firedClass)
    }

    // ---------------- Trigger engine: state mode ----------------

    @Test
    fun stateModeRepeatsAtConfiguredIntervalWhileGesturePersists() {
        val trig = GestureTriggerEngine(stableFrames = 3)
        val firedAt = ArrayList<Long>()
        for (t in 0L..1000L step 40L) {
            val d = trig.onPrediction(probs(3), classes, t, "静止", 0.55f, TriggerMode.STATE, 400L)
            if (d.firedClass != null) {
                assertEquals("响指", d.firedClass)
                firedAt.add(t)
            }
        }
        // Fires on entering (t=80), then every 400 ms while 响指 stays the stable state.
        assertEquals(listOf(80L, 480L, 880L), firedAt)
        // Returning to default stops the repetition.
        for (t in listOf(1040L, 1080L, 1120L)) {
            assertNull(trig.onPrediction(probs(0), classes, t, "静止", 0.55f, TriggerMode.STATE, 400L).firedClass)
        }
        // Re-entering 响指 fires again on entry even though the interval has not elapsed.
        assertNull(trig.onPrediction(probs(3), classes, 1160, "静止", 0.55f, TriggerMode.STATE, 400L).firedClass)
        assertNull(trig.onPrediction(probs(3), classes, 1200, "静止", 0.55f, TriggerMode.STATE, 400L).firedClass)
        assertEquals("响指", trig.onPrediction(probs(3), classes, 1240, "静止", 0.55f, TriggerMode.STATE, 400L).firedClass)
    }

    @Test
    fun stateModeSwitchingGestureFiresNewGestureImmediately() {
        val trig = GestureTriggerEngine(stableFrames = 3)
        assertNull(trig.onPrediction(probs(1), classes, 0, "静止", 0.55f, TriggerMode.STATE, 2000L).firedClass)
        assertNull(trig.onPrediction(probs(1), classes, 40, "静止", 0.55f, TriggerMode.STATE, 2000L).firedClass)
        assertEquals("顺时针", trig.onPrediction(probs(1), classes, 80, "静止", 0.55f, TriggerMode.STATE, 2000L).firedClass)
        // Long interval not elapsed, but the state changed to 逆时针 -> fires immediately.
        assertNull(trig.onPrediction(probs(2), classes, 120, "静止", 0.55f, TriggerMode.STATE, 2000L).firedClass)
        assertNull(trig.onPrediction(probs(2), classes, 160, "静止", 0.55f, TriggerMode.STATE, 2000L).firedClass)
        assertEquals("逆时针", trig.onPrediction(probs(2), classes, 200, "静止", 0.55f, TriggerMode.STATE, 2000L).firedClass)
        // Holding 逆时针 waits for the 2000 ms interval (fired at 200 -> next at 2200).
        assertNull(trig.onPrediction(probs(2), classes, 240, "静止", 0.55f, TriggerMode.STATE, 2000L).firedClass)
        assertNull(trig.onPrediction(probs(2), classes, 2160, "静止", 0.55f, TriggerMode.STATE, 2000L).firedClass)
        assertEquals("逆时针", trig.onPrediction(probs(2), classes, 2200, "静止", 0.55f, TriggerMode.STATE, 2000L).firedClass)
        assertNull(trig.onPrediction(probs(2), classes, 2240, "静止", 0.55f, TriggerMode.STATE, 2000L).firedClass)
    }

    // ---------------- Trigger engine: debouncing / robustness ----------------

    @Test
    fun triggerRespectsThreshold() {
        val trig = GestureTriggerEngine(stableFrames = 2)
        val low = FloatArray(7) { if (it == 3) 0.5f else 1f / 12f }
        repeat(5) {
            val d = trig.onPrediction(low, classes, 100L + it * 50, "静止", 0.8f)
            assertNull(d.firedClass)
        }
        assertNull(GestureTriggerEngine(stableFrames = 2).onPrediction(FloatArray(0), classes, 0, "静止", 0.6f).firedClass)
    }

    @Test
    fun triggerIgnoresSingleFrameSpike() {
        val trig = GestureTriggerEngine(stableFrames = 3)
        // One confident frame followed by resting frames must not fire.
        assertNull(trig.onPrediction(probs(1, 0.95f), classes, 1000, "静止", 0.55f).firedClass)
        for (t in listOf(1040L, 1080L, 1120L, 1160L)) {
            assertNull(trig.onPrediction(probs(0, 0.95f), classes, t, "静止", 0.55f).firedClass)
        }
        // Another isolated spike is still ignored.
        assertNull(trig.onPrediction(probs(1, 0.95f), classes, 1500, "静止", 0.55f).firedClass)
        assertNull(trig.onPrediction(probs(0, 0.95f), classes, 1540, "静止", 0.55f).firedClass)
    }

    @Test
    fun triggerToleratesOneLowConfidenceFrameInsideWindow() {
        val trig = GestureTriggerEngine(stableFrames = 3)
        // 25 Hz frames: qualifying, low-confidence dip (top-1 still the gesture), qualifying, qualifying.
        assertNull(trig.onPrediction(probs(5, 0.8f), classes, 0, "静止", 0.55f).firedClass)
        assertNull(trig.onPrediction(probs(5, 0.4f), classes, 40, "静止", 0.55f).firedClass)
        assertNull(trig.onPrediction(probs(5, 0.7f), classes, 80, "静止", 0.55f).firedClass)
        assertEquals("左转手腕", trig.onPrediction(probs(5, 0.72f), classes, 120, "静止", 0.55f).firedClass)
    }

    @Test
    fun triggerFiresAtCoarseWatchPacketCadence() {
        val trig = GestureTriggerEngine(stableFrames = 3)
        fun p(idx: Int) = FloatArray(7) { if (it == idx) 0.8f else 0.03f }
        // RPK batches samples (FLUSH_AT=8 / FLUSH_MS=200): worst case ~200 ms between
        // predictions if only one inference per packet were run. Three qualifying hits
        // 160 ms apart (320 ms span) must still fire inside the 420 ms tolerance window.
        assertNull(trig.onPrediction(p(4), classes, 0, "静止", 0.55f).firedClass)
        assertNull(trig.onPrediction(p(4), classes, 160, "静止", 0.55f).firedClass)
        assertEquals("上下晃动", trig.onPrediction(p(4), classes, 320, "静止", 0.55f).firedClass)
    }

    @Test
    fun resetClearsStableStateSoNextGestureIsAnEdge() {
        val trig = GestureTriggerEngine(stableFrames = 3)
        assertNull(trig.onPrediction(probs(3), classes, 0, "静止", 0.55f).firedClass)
        assertNull(trig.onPrediction(probs(3), classes, 40, "静止", 0.55f).firedClass)
        assertEquals("响指", trig.onPrediction(probs(3), classes, 80, "静止", 0.55f).firedClass)
        trig.reset()
        assertNull(trig.onPrediction(probs(3), classes, 120, "静止", 0.55f).firedClass)
        assertNull(trig.onPrediction(probs(3), classes, 160, "静止", 0.55f).firedClass)
        assertEquals("响指", trig.onPrediction(probs(3), classes, 200, "静止", 0.55f).firedClass)
    }
}
