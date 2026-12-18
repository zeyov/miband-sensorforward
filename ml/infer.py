"""Load an exported action model and replay a session for verification.

Runtime dependencies: torch (CPU is enough), numpy. No scikit-learn needed.
Supports both the single-model v2 config (``model_file``) and legacy
multi-fold configs (``folds``), with arbitrary class lists from config.json.

CLI (from repo root, inside ml/.venv-xpu):
    python -m ml.infer --session host/data/sessions/session_YYYYMMDD-HHMMSS
    python -m ml.infer --session host/data/sessions/session_YYYYMMDD-HHMMSS --json
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

import numpy as np
import torch

from .data import ResampledSession, encode_labels, load_session, slice_windows

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_MODEL_DIR = REPO_ROOT / "host" / "data" / "models" / "action"


def load_config(model_dir: Path) -> Dict[str, object]:
    model_dir = Path(model_dir)
    path = model_dir / "config.json"
    if not path.exists():
        raise FileNotFoundError(f"未找到模型配置: {path}")
    config = json.loads(path.read_text(encoding="utf-8"))
    if not str(config.get("format", "")).startswith("sensor-forward-action"):
        raise ValueError(f"不支持的模型配置格式: {config.get('format')}")
    if not config.get("classes"):
        raise ValueError("模型配置中没有类别列表")
    return config


def _load_scripted(path: Path) -> torch.jit.ScriptModule:
    model = torch.jit.load(str(path), map_location="cpu")
    model.eval()
    return model


def _softmax(logits: torch.Tensor) -> torch.Tensor:
    return torch.softmax(logits, dim=1)


@torch.inference_mode()
def predict_with_models(
    models: Sequence[torch.jit.ScriptModule],
    raw_windows: np.ndarray,
    batch_size: int = 2048,
) -> np.ndarray:
    """Average softmax probabilities over models for raw [M, 5, W] windows."""
    data = np.asarray(raw_windows, dtype=np.float32)
    if data.ndim != 3:
        raise ValueError("raw_windows 需为 [M, C, W]")
    m = int(data.shape[0])
    if not models:
        raise ValueError("没有可用的模型")
    if m == 0:
        return np.zeros((0, 0), dtype=np.float32)
    total: Optional[np.ndarray] = None
    for model in models:
        outs: List[np.ndarray] = []
        for start in range(0, m, batch_size):
            batch = torch.from_numpy(
                np.ascontiguousarray(data[start : start + batch_size], dtype=np.float32)
            )
            probs = _softmax(model(batch)).numpy().astype(np.float32)
            outs.append(probs)
        probs_all = np.concatenate(outs, axis=0)
        total = probs_all if total is None else total + probs_all
    assert total is not None
    return (total / float(len(models))).astype(np.float32)


class ActionEnsemble:
    """Loaded model file(s) + preprocessing metadata from config.json."""

    def __init__(self, model_dir: Path, fold_index: Optional[int] = None) -> None:
        self.model_dir = Path(model_dir)
        self.config = load_config(self.model_dir)
        self.classes: Tuple[str, ...] = tuple(str(c) for c in self.config["classes"])
        self.colors: Dict[str, str] = dict(self.config.get("colors", {}))
        self.window_frames = int(self.config["window_frames"])
        self.label_window_frames = int(
            self.config.get("label_window_frames", self.window_frames)
        )
        self.dt_s = float(self.config["dt_s"])
        self.sample_rate_hz = float(self.config["sample_rate_hz"])
        self.gap_threshold_s = float(self.config["gap_threshold_s"])
        self.label_overlap_threshold = float(self.config["label_overlap_threshold"])

        self.model_files: List[str] = []
        self.folds: List[Dict[str, object]] = []
        if self.config.get("model_file"):
            if fold_index is not None:
                raise ValueError("当前模型为单模型配置，不支持 --fold-index")
            self.model_files = [str(self.config["model_file"])]
        else:
            folds = list(self.config.get("folds", []))
            if not folds:
                raise ValueError("模型配置中没有任何模型文件")
            if fold_index is not None:
                folds = [f for f in folds if int(f.get("index", -1)) == int(fold_index)]
                if not folds:
                    raise ValueError(f"模型配置中未找到折 {fold_index}")
            self.folds = folds
            self.model_files = [str(f["file"]) for f in folds]

        self.models: List[torch.jit.ScriptModule] = []
        for file_name in self.model_files:
            path = self.model_dir / file_name
            if not path.exists():
                raise FileNotFoundError(f"未找到模型文件: {path}")
            self.models.append(_load_scripted(path))

    @property
    def fold_indices(self) -> List[int]:
        if self.folds:
            return [int(f.get("index", -1)) for f in self.folds]
        return list(range(len(self.model_files)))

    def predict_proba(self, raw_windows: np.ndarray) -> np.ndarray:
        if raw_windows.ndim == 2:
            raw_windows = raw_windows[None, :, :]
        if raw_windows.ndim != 3 or int(raw_windows.shape[1]) != 5:
            raise ValueError("raw_windows 形状应为 [M, 5, W]")
        if int(raw_windows.shape[2]) != self.window_frames:
            raise ValueError(
                f"窗口长度应为 {self.window_frames} 帧，实际 {raw_windows.shape[2]}"
            )
        if int(raw_windows.shape[0]) == 0:
            return np.zeros((0, len(self.classes)), dtype=np.float32)
        return predict_with_models(self.models, raw_windows)

    def predict_window(self, raw_window: np.ndarray) -> Tuple[str, float, np.ndarray]:
        """Classify one [5, W] raw window -> (label, confidence, probabilities)."""
        probs = self.predict_proba(np.asarray(raw_window, dtype=np.float32))[0]
        idx = int(np.argmax(probs))
        return self.classes[idx], float(probs[idx]), probs


# ---------------------------------------------------------------------------
# Lightweight replay metrics (no sklearn dependency)
# ---------------------------------------------------------------------------

def compute_replay_metrics(
    y_true: Sequence[int], y_pred: Sequence[int], class_names: Sequence[str]
) -> Dict[str, object]:
    t = np.asarray(y_true, dtype=np.int64)
    p = np.asarray(y_pred, dtype=np.int64)
    n_classes = len(class_names)
    if t.size == 0:
        return {
            "samples": 0, "accuracy": 0.0, "macro_f1": 0.0,
            "per_class": {},
            "confusion_matrix": [[0] * n_classes for _ in range(n_classes)],
        }
    cm = np.zeros((n_classes, n_classes), dtype=np.int64)
    for a, b in zip(t, p):
        if 0 <= a < n_classes and 0 <= b < n_classes:
            cm[int(a), int(b)] += 1
    per_class: Dict[str, Dict[str, float]] = {}
    f1s: List[float] = []
    for i, name in enumerate(class_names):
        tp = int(cm[i, i])
        fp = int(cm[:, i].sum()) - tp
        fn = int(cm[i, :].sum()) - tp
        support = int(cm[i, :].sum())
        precision = tp / (tp + fp) if (tp + fp) > 0 else 0.0
        recall = tp / (tp + fn) if (tp + fn) > 0 else 0.0
        f1 = 2 * precision * recall / (precision + recall) if (precision + recall) > 0 else 0.0
        per_class[str(name)] = {
            "precision": float(precision), "recall": float(recall),
            "f1": float(f1), "support": support,
        }
        if support > 0:
            f1s.append(float(f1))
    return {
        "samples": int(t.size),
        "accuracy": float(np.mean(t == p)),
        "macro_f1": float(np.mean(f1s)) if f1s else 0.0,
        "per_class": per_class,
        "confusion_matrix": [[int(v) for v in row] for row in cm],
    }


def replay_session(session_path: Path, ensemble: ActionEnsemble) -> Dict[str, object]:
    """Causal per-frame replay (every 40 ms) of one session through the model."""
    session = load_session(session_path)
    labels = encode_labels(session.frame_label_names, ensemble.classes)
    ws = slice_windows(
        session.raw_features, labels,
        window_frames=ensemble.window_frames, stride_frames=1,
        overlap_threshold=ensemble.label_overlap_threshold,
        num_classes=len(ensemble.classes),
        label_window_frames=ensemble.label_window_frames,
    )
    if len(ws) == 0:
        raise ValueError("会话太短，无法切出完整窗口")
    probs = ensemble.predict_proba(ws.windows)
    pred = np.argmax(probs, axis=1).astype(np.int64)
    frame_true = labels[ws.ends]
    eligible = ws.targets >= 0
    return {
        "session": session.name,
        "frames": int(len(ws)),
        "duration_s": float(session.grid_t[-1]),
        "models": ensemble.model_files,
        "classes": list(ensemble.classes),
        "metrics": {
            "frame_at_window_end": compute_replay_metrics(
                frame_true, pred, ensemble.classes
            ),
            "frame_window_majority": compute_replay_metrics(
                ws.targets[eligible], pred[eligible], ensemble.classes
            ),
        },
        "frame_ends": ws.ends,
        "frame_times_s": session.grid_t[ws.ends],
        "predictions": pred,
        "probabilities": probs,
    }


def _print_summary(result: Dict[str, object]) -> None:
    print(f"session: {result['session']}  frames={result['frames']}  "
          f"duration={result['duration_s']:.2f}s  models={result['models']}")
    for key, label in (
        ("frame_at_window_end", "per-frame vs frame-at-window-end truth"),
        ("frame_window_majority", "per-frame vs trailing-window majority (purity>=60%)"),
    ):
        m = result["metrics"][key]
        print(f"{label}: n={m['samples']} acc={m['accuracy']:.3f} macroF1={m['macro_f1']:.3f}")
        for name, d in m["per_class"].items():
            if d["support"] > 0:
                print(f"    {name}: P={d['precision']:.3f} R={d['recall']:.3f} "
                      f"F1={d['f1']:.3f} support={d['support']}")


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Replay one session through an exported action model")
    parser.add_argument("--session", type=Path, required=True,
                        help="会话目录（含 raw.csv/annotations.csv）或 CSV 文件")
    parser.add_argument("--model-dir", type=Path, default=DEFAULT_MODEL_DIR)
    parser.add_argument("--fold-index", type=int, default=None,
                        help="仅旧版多折配置可用：只用指定折模型")
    parser.add_argument("--json", action="store_true", help="以 JSON 输出指标（不含逐帧数组）")
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    ensemble = ActionEnsemble(args.model_dir, fold_index=args.fold_index)
    result = replay_session(args.session, ensemble)
    if args.json:
        payload = {k: v for k, v in result.items()
                   if k not in ("frame_ends", "frame_times_s", "predictions", "probabilities")}
        print(json.dumps(payload, ensure_ascii=False, indent=2))
    else:
        _print_summary(result)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
