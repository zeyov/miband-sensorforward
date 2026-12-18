"""Data loading, resampling, and causal window slicing for action recognition.

Classes are discovered from the annotations at data-loading time (or supplied
by the caller), so adding new action labels requires no code changes here.

Annotation semantics for model training / recognition:
- Unannotated samples and the legacy background label ``其他`` are both mapped
  to the default state ``静止``. Raw annotation files are never modified.
- No ``其他`` class is produced; only real action labels plus ``静止``.

Pipeline:

1. Read raw host/phone CSV rows: device_time_ms, seq, x_g, y_g, z_g, ...
2. Build a per-raw-sample label-name array from annotations.csv; gaps and
   ``其他`` become ``静止``.
3. Resample the three axes to a uniform 25 Hz grid (40 ms), add |a| and a
   missing/gap flag, and align label names by nearest raw sample.
4. Encode label names into indices for the discovered class order and slice
   causal windows: window ends at frame ``e`` and covers
   ``frames[e - W + 1 : e + 1]`` only (no future samples).
   The window target is the dominant class over the trailing
   ``label_window_frames`` (<= input window) if its share is >= 60%, else
   ambiguous (-1). Separating input context from label horizon lets short
   actions (e.g. snap) be learned while long context still helps distinguish
   periodic actions.
"""
from __future__ import annotations

import csv
import json
from dataclasses import dataclass
from pathlib import Path
from typing import Dict, Iterable, List, Optional, Sequence, Tuple

import numpy as np

OTHER_LABEL = "其他"      # legacy/background annotation label (mapped to DEFAULT_LABEL)
DEFAULT_LABEL = "静止"    # default state for unannotated samples and 其他
# Default order used only when no labels.json/config order is supplied.
DEFAULT_PREFERRED_ORDER: Tuple[str, ...] = (DEFAULT_LABEL,)
# Light dopamine palette assigned to classes by their index in the class list.
CLASS_COLOR_PALETTE: Tuple[str, ...] = (
    "#F472B6", "#FBBF24", "#34D399", "#A78BFA", "#60A5FA", "#FB923C",
    "#2DD4BF", "#F87171", "#818CF8", "#FACC15", "#4ADE80", "#C084FC",
)

SAMPLE_RATE_HZ = 25.0
DT_S = 1.0 / SAMPLE_RATE_HZ
WINDOW_FRAMES = 20           # 0.8 s at 25 Hz
STRIDE_FRAMES = 5            # 0.2 s -> 75% overlap between training windows
WINDOW_OVERLAP = 1.0 - STRIDE_FRAMES / WINDOW_FRAMES
LABEL_OVERLAP_THRESHOLD = 0.60
GAP_THRESHOLD_S = 0.15
FEATURE_CHANNELS: Tuple[str, ...] = ("x", "y", "z", "mag", "gap")


@dataclass
class ResampledSession:
    """A recording resampled onto the uniform 25 Hz grid."""

    name: str
    source: str
    raw_time_ms: np.ndarray          # original device timestamps
    raw_sample_count: int
    grid_t: np.ndarray               # relative seconds, 0, 0.04, 0.08, ...
    raw_features: np.ndarray         # float32 [5, T]: x, y, z, |a|, gap
    frame_label_names: np.ndarray    # object/str [T], label name per frame


@dataclass
class WindowSet:
    """Causal windows sliced from a session."""

    windows: np.ndarray              # float32 [M, 5, W]
    targets: np.ndarray              # int64 [M], -1 = ambiguous (share < threshold)
    ends: np.ndarray                 # int64 [M], end frame index in the session
    purities: np.ndarray             # float32 [M], top-class share in [0, 1]

    def __len__(self) -> int:
        return int(self.targets.size)


# ---------------------------------------------------------------------------
# Raw CSV and annotations
# ---------------------------------------------------------------------------

def _to_int(text: str) -> int:
    try:
        return int(text)
    except ValueError:
        return int(float(text))


def read_raw_csv(path: Path) -> Tuple[np.ndarray, np.ndarray]:
    """Read device_time_ms and x/y/z from a host raw.csv or phone CSV.

    Returns (time_ms int64 [N], xyz float64 [3, N]) sorted by time with
    duplicate timestamps collapsed (keeping the last row).
    """
    path = Path(path)
    times: List[int] = []
    xs: List[float] = []
    ys: List[float] = []
    zs: List[float] = []
    with open(path, "r", encoding="utf-8-sig", errors="replace") as fh:
        for line in fh:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            parts = [p.strip() for p in line.split(",")]
            if len(parts) < 5:
                continue
            try:
                t = _to_int(parts[0])
                x = float(parts[2])
                y = float(parts[3])
                z = float(parts[4])
            except (TypeError, ValueError):
                continue
            times.append(t)
            xs.append(x)
            ys.append(y)
            zs.append(z)
    if not times:
        raise ValueError(f"没有有效样本行: {path}")
    t_arr = np.asarray(times, dtype=np.int64)
    xyz = np.asarray([xs, ys, zs], dtype=np.float64)

    # Sort by timestamp and keep the last row for duplicate timestamps so
    # interpolation has strictly increasing coordinates.
    order = np.argsort(t_arr, kind="stable")
    t_arr = t_arr[order]
    xyz = xyz[:, order]
    keep = np.r_[t_arr[1:] != t_arr[:-1], True]
    t_arr = t_arr[keep]
    xyz = xyz[:, keep]
    return t_arr, xyz


def read_raw_label_names(raw_time_ms: np.ndarray, annotations_path: Optional[Path]) -> np.ndarray:
    """Build a per-raw-sample label-name array; unannotated samples are 其他."""
    raw = np.asarray(raw_time_ms, dtype=np.int64)
    labels = np.full(raw.size, DEFAULT_LABEL, dtype=object)
    if annotations_path is None:
        return labels
    path = Path(annotations_path)
    if not path.exists():
        return labels
    with open(path, "r", encoding="utf-8-sig", newline="") as fh:
        reader = csv.DictReader(fh)
        for row in reader:
            if not row:
                continue
            label = (row.get("label") or "").strip()
            if not label:
                continue
            if label == OTHER_LABEL:
                label = DEFAULT_LABEL
            lo: Optional[int] = None
            length: Optional[int] = None
            try:
                lo = int(float(row.get("start_index") or ""))
                length = int(float(row.get("length") or ""))
            except (TypeError, ValueError):
                pass
            if lo is None or length is None or length <= 0:
                # Fallback for annotation files without index columns.
                try:
                    start_ms = int(float(row.get("start_ms") or ""))
                    end_ms = int(float(row.get("end_ms") or ""))
                except (TypeError, ValueError):
                    continue
                a = int(np.searchsorted(raw, start_ms, side="left"))
                b = int(np.searchsorted(raw, end_ms, side="right"))
                lo, length = a, b - a
            lo = max(0, min(raw.size, lo))
            hi = max(lo, min(raw.size, lo + length))
            if hi > lo:
                labels[lo:hi] = label
    return labels


def read_labels_config(path: Optional[Path]) -> List[str]:
    """Read label order from a host-style labels.json; returns [] on failure."""
    if path is None:
        return []
    path = Path(path)
    if not path.exists():
        return []
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return []
    raw = data.get("labels") if isinstance(data, dict) else data
    names: List[str] = []
    if isinstance(raw, list):
        for item in raw:
            if isinstance(item, dict):
                name = str(item.get("name") or "").strip()
            else:
                name = str(item or "").strip()
            if name and name not in names:
                names.append(name)
    return names


# ---------------------------------------------------------------------------
# Resampling
# ---------------------------------------------------------------------------

def resample_signal(
    raw_time_ms: np.ndarray,
    xyz: np.ndarray,
    raw_labels,
    sample_rate_hz: float = SAMPLE_RATE_HZ,
    gap_threshold_s: float = GAP_THRESHOLD_S,
) -> Tuple[np.ndarray, np.ndarray, np.ndarray]:
    """Resample axes to a uniform grid and align labels.

    ``raw_labels`` may be label-name strings (for training) or integer class
    indices; the original dtype/values are preserved in ``frame_labels``.
    Returns (grid_t seconds, features [5, T] float32, frame_labels [T]).
    Feature channels: x, y, z, |a|, gap flag.
    """
    t_ms = np.asarray(raw_time_ms, dtype=np.int64)
    xyz = np.asarray(xyz, dtype=np.float64)
    label_arr = np.asarray(raw_labels)
    if t_ms.ndim != 1 or t_ms.size < 2 or xyz.shape != (3, t_ms.size):
        raise ValueError("原始样本不足或数组形状不匹配")
    if label_arr.shape != (t_ms.size,):
        raise ValueError("标签数组长度与原始样本数不一致")

    dt = 1.0 / float(sample_rate_hz)
    t_s = (t_ms.astype(np.float64) - float(t_ms[0])) / 1000.0
    duration = float(t_s[-1])
    n_grid = int(np.floor(duration / dt + 1e-9)) + 1
    grid_t = np.arange(n_grid, dtype=np.float64) * dt

    x = np.interp(grid_t, t_s, xyz[0])
    y = np.interp(grid_t, t_s, xyz[1])
    z = np.interp(grid_t, t_s, xyz[2])
    mag = np.sqrt(x * x + y * y + z * z)

    # Local raw sampling interval around each grid time -> gap flag.
    raw_dt = np.diff(t_s)
    hi = np.searchsorted(t_s, grid_t, side="right")
    hi = np.clip(hi, 1, t_s.size - 1)
    local_dt = raw_dt[hi - 1]
    gap = (local_dt > gap_threshold_s).astype(np.float32)

    # Align labels by nearest raw sample (index-space annotations avoid the
    # 1 ms manual-annotation guard band leaking tiny 其他 gaps into labels).
    pos = np.searchsorted(t_s, grid_t)
    right = np.clip(pos, 0, t_s.size - 1)
    left = np.clip(pos - 1, 0, t_s.size - 1)
    use_left = np.abs(grid_t - t_s[left]) <= np.abs(grid_t - t_s[right])
    nearest = np.where(use_left, left, right)
    frame_labels = label_arr[nearest]

    features = np.stack([x, y, z, mag, gap], axis=0).astype(np.float32)
    return grid_t, features, frame_labels


def load_session(path: Path, sample_rate_hz: float = SAMPLE_RATE_HZ) -> ResampledSession:
    """Load a host session directory (raw.csv) or CSV file into 25 Hz form."""
    path = Path(path)
    if path.is_dir():
        csv_path = path / "raw.csv"
        ann_path = path / "annotations.csv"
        name = path.name
    else:
        csv_path = path
        ann_path = path.with_name(path.stem + "_annotations.csv")
        name = path.stem
    raw_time_ms, xyz = read_raw_csv(csv_path)
    raw_labels = read_raw_label_names(raw_time_ms, ann_path)
    grid_t, features, frame_labels = resample_signal(
        raw_time_ms, xyz, raw_labels, sample_rate_hz=sample_rate_hz
    )
    return ResampledSession(
        name=name,
        source=str(csv_path),
        raw_time_ms=raw_time_ms,
        raw_sample_count=int(raw_time_ms.size),
        grid_t=grid_t,
        raw_features=features,
        frame_label_names=np.asarray(frame_labels, dtype=object),
    )


def discover_sessions(data_dir: Path) -> List[Path]:
    """Return session directories containing raw.csv, sorted by folder name."""
    data_dir = Path(data_dir)
    if not data_dir.is_dir():
        return []
    return sorted(p for p in data_dir.iterdir() if p.is_dir() and (p / "raw.csv").exists())


# ---------------------------------------------------------------------------
# Classes, colors and label encoding
# ---------------------------------------------------------------------------

def discover_classes(
    sessions: Iterable[ResampledSession],
    preferred_order: Optional[Sequence[str]] = None,
) -> Tuple[str, ...]:
    """Collect label names from sessions; keep preferred order first.

    The default state 静止 is always included. The legacy background label 其他
    is never emitted as a class. Any label seen in the data but absent from
    preferred_order is appended in sorted order.
    """
    present = {DEFAULT_LABEL}
    for session in sessions:
        for name in np.unique(session.frame_label_names):
            text = str(name).strip()
            if not text or text == OTHER_LABEL:
                continue
            present.add(text)
    ordered: List[str] = []
    for name in preferred_order or ():
        text = str(name).strip()
        if text in present and text not in ordered:
            ordered.append(text)
    for name in sorted(present - set(ordered)):
        ordered.append(name)
    return tuple(ordered)


def colors_for_classes(classes: Sequence[str]) -> Dict[str, str]:
    """Assign distinct light dopamine colors by class index."""
    return {
        str(name): CLASS_COLOR_PALETTE[i % len(CLASS_COLOR_PALETTE)]
        for i, name in enumerate(classes)
    }


def encode_labels(frame_label_names, classes: Sequence[str]) -> np.ndarray:
    """Convert label names into class indices."""
    index = {str(name): i for i, name in enumerate(classes)}
    arr = np.asarray(frame_label_names)
    out = np.empty(arr.shape, dtype=np.int64)
    flat_in = arr.reshape(-1)
    flat_out = out.reshape(-1)
    for i, name in enumerate(flat_in):
        key = str(name).strip()
        if key not in index:
            raise ValueError(f"标签 `{key}` 不在类别列表 {list(classes)} 中")
        flat_out[i] = index[key]
    return out


# ---------------------------------------------------------------------------
# Normalization and slicing
# ---------------------------------------------------------------------------

def compute_norm_stats(sessions: Iterable[ResampledSession]) -> Tuple[np.ndarray, np.ndarray]:
    """Per-channel mean/std for the first 4 channels over resampled frames."""
    chunks = []
    for session in sessions:
        chunks.append(session.raw_features[:4].astype(np.float64))
    if not chunks:
        raise ValueError("没有训练会话，无法计算归一化统计量")
    data = np.concatenate(chunks, axis=1)
    mean = data.mean(axis=1)
    std = data.std(axis=1)
    std = np.maximum(std, 1e-6)
    return mean.astype(np.float32), std.astype(np.float32)


def normalize_features(
    features: np.ndarray, mean: np.ndarray, std: np.ndarray
) -> np.ndarray:
    """Normalize first 4 channels; keep gap flag (channel 4) unchanged."""
    f = np.asarray(features, dtype=np.float32)
    out = f.copy()
    out[:4] = (out[:4] - np.asarray(mean, dtype=np.float32).reshape(4, 1)) / np.asarray(
        std, dtype=np.float32
    ).reshape(4, 1)
    return out


def slice_windows(
    features: np.ndarray,
    labels: np.ndarray,
    window_frames: int = WINDOW_FRAMES,
    stride_frames: int = STRIDE_FRAMES,
    overlap_threshold: float = LABEL_OVERLAP_THRESHOLD,
    num_classes: Optional[int] = None,
    label_window_frames: Optional[int] = None,
) -> WindowSet:
    """Slice causal windows ending at each sampled frame.

    A window ending at frame e is ``features[:, e-W+1 : e+1]``.  Its target is
    the majority class over the trailing ``label_window_frames`` (defaults to
    the full input window) if that class covers at least ``overlap_threshold``
    of the label horizon, otherwise -1 (ambiguous).
    """
    feats = np.asarray(features, dtype=np.float32)
    labs = np.asarray(labels, dtype=np.int64)
    if feats.ndim != 2 or labs.ndim != 1 or feats.shape[1] != labs.size:
        raise ValueError("features 需为 [C, T]，labels 需为 [T]")
    if window_frames < 1 or stride_frames < 1:
        raise ValueError("window_frames 和 stride_frames 必须为正")
    if label_window_frames is None:
        label_window_frames = window_frames
    if label_window_frames < 1 or label_window_frames > window_frames:
        raise ValueError("label_window_frames 必须满足 1 <= label_window_frames <= window_frames")
    if num_classes is None:
        num_classes = int(labs.max()) + 1 if labs.size else 1
    num_classes = max(1, int(num_classes))
    n_frames = int(labs.size)
    c = int(feats.shape[0])
    if n_frames < window_frames:
        return WindowSet(
            windows=np.zeros((0, c, window_frames), dtype=np.float32),
            targets=np.zeros(0, dtype=np.int64),
            ends=np.zeros(0, dtype=np.int64),
            purities=np.zeros(0, dtype=np.float32),
        )
    ends = np.arange(window_frames - 1, n_frames, stride_frames, dtype=np.int64)
    count = int(ends.size)
    windows = np.empty((count, c, window_frames), dtype=np.float32)
    targets = np.full(count, -1, dtype=np.int64)
    purities = np.zeros(count, dtype=np.float32)
    for j, e in enumerate(ends):
        start = int(e) - window_frames + 1
        stop = int(e) + 1
        windows[j] = feats[:, start:stop]
        lab_start = int(e) - label_window_frames + 1
        counts = np.bincount(labs[lab_start:stop], minlength=num_classes)
        top = int(np.argmax(counts))
        share = float(counts[top]) / float(label_window_frames)
        purities[j] = share
        if share >= float(overlap_threshold) - 1e-9:
            targets[j] = top
    return WindowSet(windows=windows, targets=targets, ends=ends, purities=purities)


def window_class_counts(targets: np.ndarray, num_classes: Optional[int] = None) -> np.ndarray:
    """Counts of non-ambiguous window labels per class."""
    t = np.asarray(targets, dtype=np.int64)
    valid = t[t >= 0]
    n = int(num_classes) if num_classes is not None else (int(valid.max()) + 1 if valid.size else 1)
    return np.bincount(valid, minlength=n).astype(np.int64)


__all__ = [
    "OTHER_LABEL",
    "DEFAULT_LABEL",
    "DEFAULT_PREFERRED_ORDER",
    "CLASS_COLOR_PALETTE",
    "SAMPLE_RATE_HZ",
    "DT_S",
    "WINDOW_FRAMES",
    "STRIDE_FRAMES",
    "WINDOW_OVERLAP",
    "LABEL_OVERLAP_THRESHOLD",
    "GAP_THRESHOLD_S",
    "FEATURE_CHANNELS",
    "ResampledSession",
    "WindowSet",
    "read_raw_csv",
    "read_raw_label_names",
    "read_labels_config",
    "resample_signal",
    "load_session",
    "discover_sessions",
    "discover_classes",
    "colors_for_classes",
    "encode_labels",
    "compute_norm_stats",
    "normalize_features",
    "slice_windows",
    "window_class_counts",
]
