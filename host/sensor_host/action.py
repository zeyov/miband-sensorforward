"""Real-time action recognition runtime for the PC host (display only).

The exported ml model artifacts (``config.json`` + ``fold_*.pt``) expect raw
25 Hz causal windows ``[x, y, z, |a|, gap]`` of 20 frames.  This module:

- loads the TorchScript fold ensemble from ``host/data/models/action/`` (CPU);
- resamples irregular incoming samples onto the same 25 Hz grid as training
  (linear interpolation + |a| + gap flag) in a causal, online way;
- runs inference in a lightweight background thread and keeps the latest
  smoothed class probabilities for the GUI.

Nothing is written to disk here.
"""
from __future__ import annotations

import bisect
import json
import math
import queue
import threading
from collections import deque
from dataclasses import dataclass
from pathlib import Path
from typing import Deque, Dict, List, Optional, Sequence, Tuple

import numpy as np
import torch

DEFAULT_ACTION_CLASSES: Tuple[str, ...] = ("静止", "其他", "顺时针", "逆时针")
DEFAULT_ACTION_COLORS: Dict[str, str] = {
    "静止": "#F472B6",
    "其他": "#FBBF24",
    "顺时针": "#34D399",
    "逆时针": "#A78BFA",
}
MODEL_FORMAT_PREFIX = "sensor-forward-action"


def normalized_percentages(probs: Sequence[float]) -> List[int]:
    """Normalize probabilities and round to integer percentages summing to 100."""
    n = len(probs)
    if n == 0:
        return []
    values = [max(0.0, float(p)) for p in probs]
    total = sum(values)
    if total <= 0:
        return [0] * n
    raw = [v / total * 100.0 for v in values]
    floors = [int(math.floor(x)) for x in raw]
    remainder = 100 - sum(floors)
    order = sorted(range(n), key=lambda i: raw[i] - floors[i], reverse=True)
    for i in order[:max(0, remainder)]:
        floors[i] += 1
    return floors


class ActionModel:
    """TorchScript fold ensemble + model/preprocessing metadata."""

    def __init__(self, model_dir: Path) -> None:
        self.model_dir = Path(model_dir)
        config_path = self.model_dir / "config.json"
        if not config_path.exists():
            raise FileNotFoundError(f"未找到模型配置: {config_path}")
        config = json.loads(config_path.read_text(encoding="utf-8"))
        if not str(config.get("format", "")).startswith(MODEL_FORMAT_PREFIX):
            raise ValueError(f"不支持的模型格式: {config.get('format')}")
        folds = list(config.get("folds", []))
        if not folds:
            raise ValueError("模型配置中没有折模型")
        self.config = config
        self.classes: Tuple[str, ...] = tuple(config["classes"])
        colors = dict(DEFAULT_ACTION_COLORS)
        colors.update(dict(config.get("colors", {})))
        self.colors: Dict[str, str] = {name: colors.get(name, "#64748B") for name in self.classes}
        self.sample_rate_hz = float(config["sample_rate_hz"])
        self.dt_s = float(config["dt_s"])
        self.window_frames = int(config["window_frames"])
        self.gap_threshold_s = float(config["gap_threshold_s"])
        self.label_overlap_threshold = float(config["label_overlap_threshold"])
        self.fold_indices: List[int] = []
        self.models: List[torch.jit.ScriptModule] = []
        # Tiny per-frame inference is much faster without intra-op threads.
        try:
            torch.set_num_threads(1)
        except Exception:
            pass
        for fold in folds:
            file_name = str(fold["file"])
            path = self.model_dir / file_name
            if not path.exists():
                raise FileNotFoundError(f"未找到折模型: {path}")
            model = torch.jit.load(str(path), map_location="cpu")
            model.eval()
            self.models.append(model)
            self.fold_indices.append(int(fold.get("index", len(self.fold_indices))))

    @torch.inference_mode()
    def predict_proba(self, raw_windows: np.ndarray, batch_size: int = 512) -> np.ndarray:
        """Average softmax probabilities over all fold models for raw windows."""
        data = np.asarray(raw_windows, dtype=np.float32)
        if data.ndim == 2:
            data = data[None, :, :]
        if data.ndim != 3 or data.shape[1] != 5 or data.shape[2] != self.window_frames:
            raise ValueError(
                f"模型窗口形状应为 [M, 5, {self.window_frames}]，实际 {data.shape}"
            )
        m = int(data.shape[0])
        if m == 0:
            return np.zeros((0, len(self.classes)), dtype=np.float32)
        total: Optional[np.ndarray] = None
        for model in self.models:
            parts: List[np.ndarray] = []
            for start in range(0, m, batch_size):
                batch = torch.from_numpy(
                    np.ascontiguousarray(data[start : start + batch_size], dtype=np.float32)
                )
                logits = model(batch)
                parts.append(torch.softmax(logits, dim=1).numpy().astype(np.float32))
            probs = np.concatenate(parts, axis=0)
            total = probs if total is None else total + probs
        assert total is not None
        return (total / float(len(self.models))).astype(np.float32)


class StreamingWindowEncoder:
    """Online equivalent of the training-time 25 Hz resampling + window slicing.

    Raw samples are converted to a uniform grid (``k * dt`` relative to the
    first sample of a recognition session).  A grid frame is emitted once a
    later raw sample brackets it, so interpolation only uses received data.
    The resulting 20-frame window matches ``ml/data.py``'s offline pipeline
    for all emitted frames.
    """

    def __init__(
        self,
        sample_rate_hz: float = 25.0,
        window_frames: int = 20,
        gap_threshold_s: float = 0.15,
    ) -> None:
        self.dt_s = 1.0 / float(sample_rate_hz)
        self.window_frames = int(window_frames)
        self.gap_threshold_s = float(gap_threshold_s)
        self._frames: Deque[np.ndarray] = deque(maxlen=self.window_frames)
        self._t0_ms: Optional[int] = None
        self._raw_t: List[float] = []
        self._raw_xyz: List[Tuple[float, float, float]] = []
        self._next_idx = 0

    def reset(self) -> None:
        self._frames.clear()
        self._t0_ms = None
        self._raw_t = []
        self._raw_xyz = []
        self._next_idx = 0

    @property
    def frame_count(self) -> int:
        """Total grid frames emitted in this recognition session."""
        return self._next_idx

    @property
    def ready(self) -> bool:
        return len(self._frames) >= self.window_frames

    @property
    def window(self) -> Optional[np.ndarray]:
        """Latest causal window [5, W] float32, or None before it is filled."""
        if len(self._frames) < self.window_frames:
            return None
        return np.stack(list(self._frames), axis=1).astype(np.float32)

    def push_sample(self, device_time_ms: int, x: float, y: float, z: float) -> int:
        """Add one raw sample; return the number of new 25 Hz grid frames emitted."""
        t_ms = int(device_time_ms)
        if self._t0_ms is None:
            self._t0_ms = t_ms
        t_rel = (t_ms - self._t0_ms) / 1000.0
        if self._raw_t:
            last = self._raw_t[-1]
            if t_rel < last - 1e-9:
                return 0
            if abs(t_rel - last) <= 1e-9:
                # Duplicate timestamp: offline loading keeps the last row.
                self._raw_xyz[-1] = (float(x), float(y), float(z))
                return 0
        self._raw_t.append(t_rel)
        self._raw_xyz.append((float(x), float(y), float(z)))
        emitted = 0
        if len(self._raw_t) < 2:
            return 0
        t_last = self._raw_t[-1]
        n_raw = len(self._raw_t)
        while True:
            g = self._next_idx * self.dt_s
            # Wait until a later sample strictly brackets g (one-sample lookahead),
            # matching offline interpolation semantics; gaps are emitted as a burst.
            if g >= t_last - 1e-9:
                break
            hi = bisect.bisect_right(self._raw_t, g)
            if hi >= n_raw:
                break
            if hi <= 0:
                # Only possible for negative grid times; keep the first sample.
                xg, yg, zg = self._raw_xyz[0]
                local_dt = self._raw_t[1] - self._raw_t[0]
            else:
                lo = hi - 1
                t_lo = self._raw_t[lo]
                t_hi = self._raw_t[hi]
                span = t_hi - t_lo
                w = (g - t_lo) / span if span > 1e-12 else 0.0
                x0, y0, z0 = self._raw_xyz[lo]
                x1, y1, z1 = self._raw_xyz[hi]
                xg = x0 + (x1 - x0) * w
                yg = y0 + (y1 - y0) * w
                zg = z0 + (z1 - z0) * w
                local_dt = span
            mag = math.sqrt(xg * xg + yg * yg + zg * zg)
            gap = 1.0 if local_dt > self.gap_threshold_s else 0.0
            self._frames.append(np.array([xg, yg, zg, mag, gap], dtype=np.float32))
            self._next_idx += 1
            emitted += 1
        if len(self._raw_t) > 400:
            cutoff = t_last - 4.0
            drop = 0
            while drop < len(self._raw_t) - 2 and self._raw_t[drop + 1] < cutoff:
                drop += 1
            if drop > 0:
                del self._raw_t[:drop]
                del self._raw_xyz[:drop]
        return emitted


@dataclass(frozen=True)
class ActionPrediction:
    label: str
    label_index: int
    confidence: float
    probabilities: np.ndarray


class ActionWorker:
    """Background inference thread consuming batches of protocol.Sample objects."""

    def __init__(self, model: ActionModel, ema_alpha: float = 0.5) -> None:
        self.model = model
        self._ema_alpha = float(ema_alpha)
        self._queue: "queue.Queue[Optional[Sequence[object]]]" = queue.Queue()
        self._stop = threading.Event()
        self._thread: Optional[threading.Thread] = None
        self._lock = threading.Lock()
        self._latest: Optional[ActionPrediction] = None
        self._seq = 0
        self._error: Optional[str] = None

    @property
    def running(self) -> bool:
        thread = self._thread
        return thread is not None and thread.is_alive() and not self._stop.is_set()

    @property
    def error(self) -> Optional[str]:
        with self._lock:
            return self._error

    def start(self) -> None:
        if self._thread is not None and self._thread.is_alive():
            return
        self._stop.clear()
        self._queue = queue.Queue()
        with self._lock:
            self._latest = None
            self._error = None
        self._thread = threading.Thread(target=self._run, daemon=True, name="action-recognition")
        self._thread.start()

    def feed(self, samples: Sequence[object]) -> None:
        if not self.running or not samples:
            return
        try:
            self._queue.put_nowait(list(samples))
        except Exception:
            pass

    def stop(self, timeout: float = 2.0) -> None:
        self._stop.set()
        try:
            self._queue.put_nowait(None)
        except Exception:
            pass
        thread = self._thread
        if thread is not None and thread.is_alive() and thread is not threading.current_thread():
            thread.join(timeout=timeout)
        self._thread = None
        with self._lock:
            self._latest = None

    def snapshot(self) -> Tuple[int, Optional[ActionPrediction]]:
        with self._lock:
            return self._seq, self._latest

    def _run(self) -> None:
        encoder = StreamingWindowEncoder(
            sample_rate_hz=self.model.sample_rate_hz,
            window_frames=self.model.window_frames,
            gap_threshold_s=self.model.gap_threshold_s,
        )
        smooth: Optional[np.ndarray] = None
        try:
            while not self._stop.is_set():
                try:
                    batch = self._queue.get(timeout=0.1)
                except queue.Empty:
                    continue
                if batch is None:
                    break
                emitted = 0
                for sample in batch:
                    emitted += encoder.push_sample(
                        getattr(sample, "device_time_ms"),
                        getattr(sample, "x"),
                        getattr(sample, "y"),
                        getattr(sample, "z"),
                    )
                if emitted <= 0:
                    continue
                window = encoder.window
                if window is None:
                    continue
                probs = self.model.predict_proba(window[None, :, :])[0]
                if smooth is None:
                    smooth = probs.astype(np.float64).copy()
                else:
                    smooth = self._ema_alpha * probs + (1.0 - self._ema_alpha) * smooth
                total = float(smooth.sum())
                if total > 0:
                    smooth = smooth / total
                idx = int(np.argmax(smooth))
                pred = ActionPrediction(
                    label=self.model.classes[idx],
                    label_index=idx,
                    confidence=float(smooth[idx]),
                    probabilities=smooth.astype(np.float32).copy(),
                )
                with self._lock:
                    self._latest = pred
                    self._seq += 1
        except Exception as exc:  # noqa: BLE001 - report to GUI instead of crashing thread
            with self._lock:
                self._error = f"{type(exc).__name__}: {exc}"
            self._stop.set()


def load_action_model(model_dir: Path) -> ActionModel:
    """Load the enabled model artifacts; raises with a concise reason on failure."""
    return ActionModel(model_dir)


__all__ = [
    "ActionModel",
    "ActionPrediction",
    "ActionWorker",
    "StreamingWindowEncoder",
    "load_action_model",
    "normalized_percentages",
    "DEFAULT_ACTION_CLASSES",
    "DEFAULT_ACTION_COLORS",
]
