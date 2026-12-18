"""Unit tests for dynamic-class data pipeline, slicing, model and export."""
from __future__ import annotations

import tempfile
import unittest
from pathlib import Path

import numpy as np
import torch

from ml.data import (
    DT_S,
    GAP_THRESHOLD_S,
    DEFAULT_LABEL,
    LABEL_OVERLAP_THRESHOLD,
    OTHER_LABEL,
    STRIDE_FRAMES,
    WINDOW_FRAMES,
    ResampledSession,
    colors_for_classes,
    compute_norm_stats,
    discover_classes,
    encode_labels,
    normalize_features,
    read_raw_csv,
    read_raw_label_names,
    resample_signal,
    slice_windows,
)
from ml.infer import compute_replay_metrics
from ml.model import ActionTCN, CausalConv1d, RawInputClassifier, count_parameters, export_torchscript


def _session(name: str, labels) -> ResampledSession:
    arr = np.asarray(labels, dtype=object)
    n = int(arr.size)
    return ResampledSession(
        name=name, source="", raw_time_ms=np.arange(n, dtype=np.int64),
        raw_sample_count=n, grid_t=np.arange(n, dtype=np.float64) * DT_S,
        raw_features=np.zeros((5, n), dtype=np.float32), frame_label_names=arr,
    )


class DataPipelineTests(unittest.TestCase):
    def test_raw_csv_and_labels_other_gap(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            raw_lines = ["# header", "# t,seq,x,y,z,host"]
            for i in range(30):
                raw_lines.append(f"{1000 + i * 20},{i},1.0,2.0,3.0,{2000 + i}")
            (root / "raw.csv").write_text("\n".join(raw_lines) + "\n", encoding="utf-8")
            ann = (
                "start_ms,end_ms,start_index,length,label,note\n"
                "1400,1800,20,10,顺时针,ok\n"
            )
            (root / "annotations.csv").write_text(ann, encoding="utf-8-sig")
            t, xyz = read_raw_csv(root / "raw.csv")
            self.assertEqual(t.size, 30)
            self.assertEqual(xyz.shape, (3, 30))
            labels = read_raw_label_names(t, root / "annotations.csv")
            self.assertEqual(labels.size, 30)
            self.assertEqual(str(labels[19]), DEFAULT_LABEL)
            self.assertTrue(np.all(labels[20:30] == "顺时针"))
            self.assertTrue(np.all(labels[:20] == DEFAULT_LABEL))

    def test_explicit_other_label_maps_to_default_static(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            rows = [f"{1000 + i * 20},{i},0,0,9.8,{2000 + i}" for i in range(20)]
            (root / "raw.csv").write_text("\n".join(rows) + "\n", encoding="utf-8")
            ann = (
                "start_ms,end_ms,start_index,length,label,note\n"
                "1000,1200,0,5,其他,\n"
                "1200,1400,5,5,顺时针,\n"
            )
            (root / "annotations.csv").write_text(ann, encoding="utf-8-sig")
            t, _ = read_raw_csv(root / "raw.csv")
            labels = read_raw_label_names(t, root / "annotations.csv")
            self.assertTrue(np.all(labels[:5] == DEFAULT_LABEL))
            self.assertTrue(np.all(labels[5:10] == "顺时针"))
            self.assertTrue(np.all(labels[10:] == DEFAULT_LABEL))
            self.assertNotIn(OTHER_LABEL, set(str(x) for x in labels))

    def test_resample_grid_gap_flag_and_magnitude(self) -> None:
        # Samples every 20 ms, with a 300 ms hole around 0.5-0.8 s.
        t_ms = [0]
        for k in range(1, 51):
            if 500 <= k * 20 < 800:
                continue
            t_ms.append(k * 20)
        t_arr = np.asarray(t_ms, dtype=np.int64)
        n = t_arr.size
        xyz = np.stack([t_arr / 1000.0, np.zeros(n), np.full(n, 9.8)], axis=0)
        labels = np.full(n, DEFAULT_LABEL, dtype=object)
        labels[12:18] = "顺时针"
        grid_t, features, frame_labels = resample_signal(t_arr, xyz, labels)
        self.assertAlmostEqual(float(grid_t[1] - grid_t[0]), DT_S, places=9)
        self.assertEqual(features.shape, (5, grid_t.size))
        self.assertEqual(frame_labels.shape, (grid_t.size,))
        np.testing.assert_allclose(
            features[3], np.sqrt(features[0] ** 2 + 9.8 ** 2), atol=1e-4
        )
        np.testing.assert_allclose(features[1], 0.0, atol=1e-6)
        np.testing.assert_allclose(features[0], grid_t, atol=1e-5)
        gap_times = grid_t[features[4] > 0.5]
        self.assertTrue(gap_times.size > 0)
        self.assertTrue(np.any((gap_times > 0.55) & (gap_times < 0.75)))
        self.assertTrue(np.all(features[4][(grid_t < 0.4) | (grid_t > 0.9)] < 0.5))
        self.assertTrue(set(np.unique(frame_labels)).issubset({DEFAULT_LABEL, "顺时针"}))

    def test_slice_windows_causal_overlap_threshold(self) -> None:
        t = 30
        features = np.zeros((5, t), dtype=np.float32)
        for i in range(t):
            features[:, i] = i
        labels = np.zeros(t, dtype=np.int64)
        labels[10:20] = 2
        labels[20:] = 2
        ws = slice_windows(features, labels, window_frames=20, stride_frames=5, num_classes=3)
        self.assertEqual(ws.ends.tolist(), [19, 24, 29])
        self.assertEqual(len(ws), 3)
        self.assertEqual(int(ws.targets[0]), -1)       # 50% < 60%
        self.assertAlmostEqual(float(ws.purities[0]), 0.5)
        self.assertEqual(int(ws.targets[1]), 2)        # 15/20 = 75%
        self.assertAlmostEqual(float(ws.purities[1]), 0.75)
        self.assertEqual(int(ws.targets[2]), 2)        # 20/20 = 100%
        self.assertAlmostEqual(float(ws.purities[2]), 1.0)
        for j, end in enumerate(ws.ends):
            np.testing.assert_array_equal(ws.windows[j, 0], np.arange(end - 19, end + 1))
            self.assertEqual(int(ws.windows[j, 0, -1]), int(end))
        self.assertEqual(WINDOW_FRAMES, 20)
        self.assertEqual(STRIDE_FRAMES, 5)
        self.assertAlmostEqual(LABEL_OVERLAP_THRESHOLD, 0.60)
        self.assertAlmostEqual(GAP_THRESHOLD_S, 0.15)

    def test_label_share_exactly_60_percent_is_accepted(self) -> None:
        features = np.zeros((5, 20), dtype=np.float32)
        labels = np.zeros(20, dtype=np.int64)
        labels[:12] = 1
        ws = slice_windows(features, labels, window_frames=20, stride_frames=1, num_classes=2)
        self.assertEqual(len(ws), 1)
        self.assertAlmostEqual(float(ws.purities[0]), 0.6)
        self.assertEqual(int(ws.targets[0]), 1)

    def test_label_window_can_be_shorter_than_input_window(self) -> None:
        features = np.zeros((5, 30), dtype=np.float32)
        labels = np.zeros(30, dtype=np.int64)
        labels[15:25] = 2
        ws = slice_windows(
            features, labels, window_frames=20, stride_frames=5, num_classes=3,
            label_window_frames=10,
        )
        # end=19: label horizon 10..19 has 5/10 = 50% -> ambiguous
        # end=24: label horizon 15..24 has 10/10 = 100% -> class 2
        # end=29: label horizon 20..29 has 5/10 = 50% -> ambiguous
        self.assertEqual(ws.targets.tolist(), [-1, 2, -1])
        self.assertAlmostEqual(float(ws.purities[0]), 0.5)
        self.assertAlmostEqual(float(ws.purities[1]), 1.0)
        self.assertEqual(tuple(ws.windows[1].shape), (5, 20))
        with self.assertRaises(ValueError):
            slice_windows(features, labels, window_frames=20, label_window_frames=21)

    def test_normalization_stats_and_gap_channel_untouched(self) -> None:
        a = np.ones((5, 10), dtype=np.float32)
        a[0] = np.arange(10, dtype=np.float32)
        a[4] = np.array([0, 1] * 5, dtype=np.float32)
        b = np.full((5, 10), 2.0, dtype=np.float32)
        mean, std = compute_norm_stats([_session("a", [DEFAULT_LABEL] * 10), _session("b", [DEFAULT_LABEL] * 10)])
        self.assertEqual(mean.shape, (4,))
        self.assertEqual(std.shape, (4,))
        self.assertTrue(np.all(std > 0))
        norm = normalize_features(a, mean, std)
        self.assertTrue(np.allclose(norm[4], a[4]))
        out = normalize_features(a, np.zeros(4), np.ones(4))
        np.testing.assert_allclose(out[:4], a[:4])
        self.assertTrue(np.allclose(out[4], a[4]))

    def test_dynamic_classes_discovery_and_encoding(self) -> None:
        sessions = [
            _session("one", ["静止", "顺时针", "静止", "响指", "响指"]),
            _session("two", ["上下晃动", "静止", "顺时针", "静止"]),
        ]
        # Preferred order is filtered to present labels; new labels seen in
        # data but absent from the preferred list are appended sorted. 其他 is
        # never emitted as a class.
        classes = discover_classes(sessions, preferred_order=["静止", "其他", "顺时针"])
        self.assertEqual(classes, ("静止", "顺时针", "上下晃动", "响指"))
        self.assertNotIn(OTHER_LABEL, classes)
        encoded = encode_labels(sessions[0].frame_label_names, classes)
        self.assertEqual(encoded.tolist(), [0, 1, 0, 3, 3])
        colors = colors_for_classes(classes)
        self.assertEqual(set(colors), set(classes))
        self.assertEqual(len(set(colors.values())), len(classes))
        with self.assertRaises(ValueError):
            encode_labels(["未知动作"], classes)


class ModelTests(unittest.TestCase):
    def test_causal_conv_ignores_future_frames(self) -> None:
        torch.manual_seed(0)
        conv = CausalConv1d(3, 4, kernel_size=5, dilation=2)
        conv.eval()
        x = torch.randn(2, 3, 20)
        y = conv(x)
        self.assertEqual(tuple(y.shape), (2, 4, 20))
        x2 = x.clone()
        x2[:, :, 10:] += 100.0
        y2 = conv(x2)
        self.assertTrue(torch.allclose(y[:, :, :10], y2[:, :, :10], atol=1e-5))

    def test_model_forward_export_parity_variable_classes(self) -> None:
        torch.manual_seed(0)
        num_classes = 6
        model = ActionTCN(in_channels=5, num_classes=num_classes, dropout=0.2)
        n_params = count_parameters(model)
        self.assertGreater(n_params, 5000)
        self.assertLess(n_params, 100000)
        model.eval()
        raw = torch.randn(3, 5, WINDOW_FRAMES)
        mean = np.array([1.0, 2.0, 3.0, 4.0], dtype=np.float32)
        std = np.array([0.5, 0.6, 0.7, 0.8], dtype=np.float32)
        expected_norm = raw.clone()
        expected_norm[:, :4, :] = (
            (raw[:, :4, :] - torch.tensor(mean).view(1, 4, 1))
            / torch.tensor(std).view(1, 4, 1)
        )
        with torch.no_grad():
            expected = model(expected_norm)
            wrapper_logits = RawInputClassifier(model, mean, std)(raw)
        self.assertEqual(tuple(expected.shape), (3, num_classes))
        self.assertTrue(torch.allclose(expected, wrapper_logits, atol=1e-6))

        with tempfile.TemporaryDirectory() as td:
            path = Path(td) / "model.pt"
            export_torchscript(model, mean, std, path)
            loaded = torch.jit.load(str(path), map_location="cpu")
            loaded.eval()
            with torch.inference_mode():
                got = loaded(raw)
                single = loaded(raw[:1])
            self.assertEqual(tuple(got.shape), (3, num_classes))
            self.assertEqual(tuple(single.shape), (1, num_classes))
            self.assertTrue(torch.allclose(got, expected, atol=1e-5))

    def test_replay_metrics_dynamic_classes(self) -> None:
        classes = ["静止", "顺时针", "响指"]
        # 静止, 静止, 顺时针, 顺时针, 响指
        y_true = [0, 0, 1, 1, 2]
        y_pred = [0, 1, 1, 1, 2]
        m = compute_replay_metrics(y_true, y_pred, classes)
        self.assertEqual(m["samples"], 5)
        self.assertAlmostEqual(m["accuracy"], 0.8)
        self.assertEqual(m["per_class"]["响指"]["support"], 1)
        self.assertAlmostEqual(m["per_class"]["响指"]["f1"], 1.0)
        self.assertEqual(m["confusion_matrix"][0][1], 1)
        self.assertEqual(len(m["confusion_matrix"]), 3)
        empty = compute_replay_metrics([], [], classes)
        self.assertEqual(empty["samples"], 0)


if __name__ == "__main__":
    unittest.main()
