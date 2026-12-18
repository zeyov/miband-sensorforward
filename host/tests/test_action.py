"""Tests for the host action-recognition runtime (streaming encoder + model)."""
from __future__ import annotations

import sys
import tempfile
import time
import unittest
from pathlib import Path

import numpy as np

HERE = Path(__file__).resolve().parent
HOST_ROOT = HERE.parent
REPO_ROOT = HOST_ROOT.parent
for p in (str(HOST_ROOT), str(REPO_ROOT)):
    if p not in sys.path:
        sys.path.insert(0, p)

from sensor_host.action import (  # noqa: E402
    ActionModel, ActionWorker, StreamingWindowEncoder, assign_class_colors,
    contrast_ratio, load_action_model, normalized_percentages, readable_text_color,
)
from sensor_host.config import ACTION_MODEL_DIR  # noqa: E402
from sensor_host.protocol import Sample  # noqa: E402
from ml.data import DT_S, WINDOW_FRAMES, resample_signal  # noqa: E402


def _synthetic_series(duration_s: float = 5.2):
    """Irregularly spaced samples with a ~380 ms gap inside the last window."""
    rng = np.random.default_rng(7)
    times = [0]
    t = 0.0
    while True:
        step = float(rng.choice([0.012, 0.016, 0.022, 0.026, 0.034, 0.058]))
        t += step
        if 4.42 <= t < 4.80:
            t = 4.80
        if t > duration_s:
            break
        times.append(int(round(t * 1000)))
    # Make sure the last timestamp is not an exact grid multiple.
    if abs((times[-1] / 1000.0) % DT_S) < 1e-6:
        times[-1] += 3
    t_arr = np.asarray(times, dtype=np.int64)
    ts = t_arr / 1000.0
    x = 0.6 * np.sin(2 * np.pi * 0.8 * ts) + 0.05
    y = -3.5 + 0.4 * np.cos(2 * np.pi * 0.7 * ts)
    z = 8.8 + 0.5 * np.sin(2 * np.pi * 1.1 * ts)
    xyz = np.stack([x, y, z], axis=0)
    labels = np.zeros(t_arr.size, dtype=np.int64)
    labels[40:80] = 2
    return t_arr, xyz, labels


class StreamingEncoderTests(unittest.TestCase):
    def test_matches_offline_resample(self) -> None:
        t_ms, xyz, labels = _synthetic_series()
        _, offline_feat, _ = resample_signal(t_ms, xyz, labels)
        enc = StreamingWindowEncoder(25.0, WINDOW_FRAMES, 0.15)
        for i in range(t_ms.size):
            enc.push_sample(int(t_ms[i]), float(xyz[0, i]), float(xyz[1, i]), float(xyz[2, i]))
        self.assertTrue(enc.ready)
        emitted = enc.frame_count
        self.assertEqual(emitted, offline_feat.shape[1])
        win = enc.window
        self.assertEqual(win.shape, (5, WINDOW_FRAMES))
        expected = offline_feat[:, emitted - WINDOW_FRAMES : emitted]
        np.testing.assert_allclose(win, expected, atol=1e-5)
        # Gap flag should capture the synthetic 380 ms hole.
        self.assertGreater(float(win[4].max()), 0.5)

    def test_not_ready_until_window_full_and_bad_timestamps(self) -> None:
        enc = StreamingWindowEncoder(25.0, WINDOW_FRAMES, 0.15)
        t = 1700000000000
        # First sample alone produces nothing.
        self.assertEqual(enc.push_sample(t, 0.0, 0.0, 9.8), 0)
        self.assertIsNone(enc.window)
        # 0.5 s of samples is not enough for a 20-frame window.
        for i in range(1, 20):
            enc.push_sample(t + i * 20, 0.1 * i, 0.0, 9.8)
        self.assertIsNone(enc.window)
        # Finish the window, then check duplicate/out-of-order samples are ignored.
        for i in range(20, 60):
            enc.push_sample(t + i * 20, 0.1 * i, 0.0, 9.8)
        self.assertTrue(enc.ready)
        before = enc.frame_count
        self.assertEqual(enc.push_sample(t + 59 * 20, 9.9, 9.9, 9.9), 0)
        self.assertEqual(enc.push_sample(t + 10 * 20, 9.9, 9.9, 9.9), 0)
        self.assertEqual(enc.frame_count, before)
        self.assertEqual(enc.window.shape, (5, WINDOW_FRAMES))

    def test_reset(self) -> None:
        enc = StreamingWindowEncoder(25.0, WINDOW_FRAMES, 0.15)
        for i in range(80):
            enc.push_sample(1000 + i * 20, 0.0, 0.0, 9.8)
        self.assertTrue(enc.ready)
        enc.reset()
        self.assertFalse(enc.ready)
        self.assertIsNone(enc.window)
        self.assertEqual(enc.frame_count, 0)


class NormalizationTests(unittest.TestCase):
    def test_integer_percentages_sum_to_100(self) -> None:
        self.assertEqual(normalized_percentages([1, 1, 1, 1]), [25, 25, 25, 25])
        self.assertEqual(normalized_percentages([3, 1, 6]), [30, 10, 60])
        # Unnormalized inputs are normalized first.
        self.assertEqual(normalized_percentages([0.3, 0.1, 0.6]), [30, 10, 60])
        # Largest-remainder rounding still sums to 100.
        p = normalized_percentages([0.335, 0.335, 0.33])
        self.assertEqual(sum(p), 100)
        self.assertEqual(p[0] + p[1] - p[2], 34)  # two 33.5s round up, 33 stays
        self.assertEqual(normalized_percentages([0.001, 0.999]), [0, 100])
        self.assertEqual(normalized_percentages([0.0, 0.0, 0.0, 0.0]), [0, 0, 0, 0])
        self.assertEqual(normalized_percentages([]), [])


class ModelRuntimeTests(unittest.TestCase):
    def test_missing_model_dir_fails_cleanly(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            with self.assertRaises(FileNotFoundError):
                load_action_model(Path(td) / "nope")

    @unittest.skipUnless((ACTION_MODEL_DIR / "config.json").exists(), "model artifacts not present")
    def test_model_load_and_predict_proba(self) -> None:
        model = ActionModel(ACTION_MODEL_DIR)
        self.assertGreaterEqual(len(model.classes), 2)
        self.assertGreaterEqual(len(model.models), 1)
        self.assertEqual(len(model.colors), len(model.classes))
        self.assertEqual(model.window_frames, WINDOW_FRAMES)
        self.assertTrue(model.model_files)
        rng = np.random.default_rng(0)
        windows = rng.normal(size=(3, 5, model.window_frames)).astype(np.float32)
        probs = model.predict_proba(windows)
        self.assertEqual(probs.shape, (3, len(model.classes)))
        self.assertTrue(np.all(probs >= 0.0))
        np.testing.assert_allclose(probs.sum(axis=1), 1.0, atol=1e-5)
        # Empty input keeps a valid [0, C] shape.
        self.assertEqual(model.predict_proba(np.zeros((0, 5, model.window_frames), dtype=np.float32)).shape,
                         (0, len(model.classes)))
        with self.assertRaises(ValueError):
            model.predict_proba(np.zeros((1, 5, model.window_frames - 1), dtype=np.float32))

    def test_dynamic_color_helpers(self) -> None:
        colors = assign_class_colors(["甲", "乙", "丙"], {"甲": "#123456"})
        self.assertEqual(colors["甲"], "#123456")
        self.assertEqual(len(set(colors.values())), 3)
        # Text color is darkened just enough for readability on the light panel.
        for color in ("#F472B6", "#FBBF24", "#34D399", "#A78BFA", "#60A5FA"):
            text = readable_text_color(color)
            self.assertGreaterEqual(contrast_ratio(text, "#F5F9FE"), 3.49)
            self.assertLessEqual(contrast_ratio(text, "#F5F9FE"), 3.8)

    @unittest.skipUnless((ACTION_MODEL_DIR / "config.json").exists(), "model artifacts not present")
    def test_worker_runs_and_stops(self) -> None:
        model = ActionModel(ACTION_MODEL_DIR)
        worker = ActionWorker(model)
        worker.start()
        try:
            self.assertTrue(worker.running)
            t0 = 1750000000000
            samples = []
            for i in range(110):
                ts = i * 0.02
                x = 0.7 * np.sin(2 * np.pi * 0.8 * ts)
                y = -3.5 + 0.4 * np.cos(2 * np.pi * 0.8 * ts)
                z = 8.8 + 0.5 * np.sin(2 * np.pi * 1.6 * ts)
                samples.append(Sample(t0 + i * 20, i + 1, float(x), float(y), float(z), t0 + i * 20 + 5))
            worker.feed(samples)
            deadline = time.time() + 3.0
            seq, pred = 0, None
            while time.time() < deadline:
                seq, pred = worker.snapshot()
                if pred is not None:
                    break
                time.sleep(0.02)
            self.assertIsNotNone(pred)
            self.assertIn(pred.label, model.classes)
            self.assertEqual(pred.probabilities.shape, (len(model.classes),))
            self.assertGreaterEqual(pred.confidence, 0.0)
            self.assertLessEqual(pred.confidence, 1.0)
            self.assertAlmostEqual(float(pred.probabilities.sum()), 1.0, places=5)
            self.assertAlmostEqual(pred.confidence, float(pred.probabilities.max()), places=5)
            self.assertIsNone(worker.error)
        finally:
            worker.stop()
        self.assertFalse(worker.running)
        self.assertIsNone(worker.snapshot()[1])
        # Feeding after stop is a no-op.
        worker.feed(samples[:5])


if __name__ == "__main__":
    unittest.main()
