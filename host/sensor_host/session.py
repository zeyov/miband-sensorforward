"""Session recording, loading and annotation persistence."""
from __future__ import annotations

import csv
import json
import time
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from typing import Iterable, List, Optional, Tuple

import numpy as np

from .config import DEFAULT_OTHER_LABEL, VERSION
from .protocol import Sample, parse_row

RAW_HEADER = (
    "# sensor-forward host session v1\n"
    "# device_time_ms,seq,x_g,y_g,z_g,host_time_ms\n"
)

ANNOTATION_COLUMNS = [
    "start_ms", "end_ms", "start_index", "length", "label", "note",
]


@dataclass
class Annotation:
    start_ms: int
    end_ms: int
    label: str
    note: str = ""

    def start_s(self, t0_ms: int) -> float:
        return (self.start_ms - t0_ms) / 1000.0

    def end_s(self, t0_ms: int) -> float:
        return (self.end_ms - t0_ms) / 1000.0

    def duration_s(self) -> float:
        return (self.end_ms - self.start_ms) / 1000.0


EVENTS_COLUMNS = ["index", "time_ms", "label"]
EVENTS_HEADER = "# sensor-forward recording events v1\nindex,time_ms,label\n"


@dataclass
class EventMarker:
    """Auxiliary timestamp marker recorded by hotkey during recording.

    Events only assist manual annotation; they are never written into
    annotations.csv or the annotation export.
    """
    index: int
    time_ms: int
    label: str = "事件"

    def time_s(self, t0_ms: int) -> float:
        return (self.time_ms - t0_ms) / 1000.0


def load_events_csv(path: Path) -> List[EventMarker]:
    path = Path(path)
    if not path.exists():
        return []
    events: List[EventMarker] = []
    try:
        with open(path, "r", encoding="utf-8-sig", newline="") as fh:
            reader = csv.DictReader(line for line in fh if not line.lstrip().startswith("#"))
            for row in reader:
                if not row:
                    continue
                try:
                    t = int(float(row.get("time_ms") or row.get("event_time_ms") or 0))
                    idx = int(float(row.get("index") or 0))
                except (TypeError, ValueError):
                    continue
                label = (row.get("label") or "事件").strip() or "事件"
                if t > 0:
                    events.append(EventMarker(idx, t, label))
    except OSError:
        return []
    events.sort(key=lambda e: e.time_ms)
    return events


def sample_index_range(raw_time_ms: np.ndarray, start_ms: int, end_ms: int) -> Tuple[int, int]:
    """0-based half-open sample index range [lo, hi) whose timestamps are in [start_ms, end_ms]."""
    raw = np.asarray(raw_time_ms, dtype=np.int64)
    n = int(raw.size)
    if n == 0:
        return 0, 0
    lo = int(np.searchsorted(raw, start_ms, side="left"))
    hi = int(np.searchsorted(raw, end_ms, side="right"))
    lo = max(0, min(n, lo))
    hi = max(lo, min(n, hi))
    return lo, hi


def annotation_rows_from_manual(raw_time_ms: np.ndarray, annotations: Iterable[Annotation]) -> List[dict]:
    """Convert manual annotations to export rows with start sample index and point count.

    start_index is 0-based inclusive; length is the number of samples in the annotation,
    so the slice is raw[start_index : start_index + length].
    """
    raw = np.asarray(raw_time_ms, dtype=np.int64)
    rows: List[dict] = []
    for ann in sorted(annotations, key=lambda a: (a.start_ms, a.end_ms)):
        lo, hi = sample_index_range(raw, ann.start_ms, ann.end_ms)
        rows.append({
            "start_ms": int(ann.start_ms),
            "end_ms": int(ann.end_ms),
            "start_index": lo,
            "length": hi - lo,
            "label": ann.label,
            "note": ann.note,
        })
    return rows


def full_annotation_rows(
    raw_time_ms: np.ndarray,
    annotations: Iterable[Annotation],
    default_label: str = DEFAULT_OTHER_LABEL,
) -> List[dict]:
    """Manual rows plus automatic default_label rows covering every remaining sample.

    Gaps are computed in sample-index space so the exported index ranges partition
    the raw data exactly once (apart from overlapping manual annotations).
    """
    raw = np.asarray(raw_time_ms, dtype=np.int64)
    n = int(raw.size)
    rows = annotation_rows_from_manual(raw, annotations)
    covered = []
    for row in rows:
        lo = int(row["start_index"])
        hi = lo + int(row["length"])
        if hi > lo:
            covered.append((lo, hi))
    covered.sort()
    merged: List[Tuple[int, int]] = []
    for lo, hi in covered:
        if merged and lo <= merged[-1][1]:
            merged[-1] = (merged[-1][0], max(merged[-1][1], hi))
        else:
            merged.append((lo, hi))
    cursor = 0
    gaps: List[Tuple[int, int]] = []
    for lo, hi in merged:
        if lo > cursor:
            gaps.append((cursor, lo))
        if hi > cursor:
            cursor = hi
    if cursor < n:
        gaps.append((cursor, n))
    for gs, ge in gaps:
        rows.append({
            "start_ms": int(raw[gs]),
            "end_ms": int(raw[ge - 1]),
            "start_index": gs,
            "length": ge - gs,
            "label": default_label,
            "note": "",
        })
    rows.sort(key=lambda r: (r["start_index"], r["length"], r["label"]))
    return rows


def load_annotations_csv(path: Path) -> List[Annotation]:
    path = Path(path)
    if not path.exists():
        return []
    result: List[Annotation] = []
    try:
        with open(path, "r", encoding="utf-8-sig", newline="") as fh:
            reader = csv.DictReader(fh)
            for row in reader:
                if not row:
                    continue
                try:
                    start_ms = int(float(row.get("start_ms", "") or 0))
                    end_ms = int(float(row.get("end_ms", "") or 0))
                except (TypeError, ValueError):
                    continue
                label = (row.get("label") or "").strip()
                if not label or end_ms <= start_ms:
                    continue
                result.append(Annotation(start_ms, end_ms, label, (row.get("note") or "").strip()))
    except OSError:
        return []
    result.sort(key=lambda a: a.start_ms)
    return result


def compute_default_gaps(
    annotations: Iterable[Annotation],
    t0_ms: int,
    duration_s: float,
    default_label: str = DEFAULT_OTHER_LABEL,
) -> List[Annotation]:
    """Time ranges not covered by any manual annotation (implicitly default_label)."""
    end_ms = t0_ms + int(round(max(0.0, float(duration_s)) * 1000.0))
    clamped = []
    for ann in annotations:
        s = max(t0_ms, ann.start_ms)
        e = min(end_ms, ann.end_ms)
        if e > s:
            clamped.append((s, e))
    clamped.sort()
    gaps: List[Annotation] = []
    cursor = t0_ms
    for s, e in clamped:
        if s > cursor:
            gaps.append(Annotation(cursor, s, default_label, ""))
        if e > cursor:
            cursor = e
    if cursor < end_ms:
        gaps.append(Annotation(cursor, end_ms, default_label, ""))
    return gaps


def build_full_annotations(
    annotations: Iterable[Annotation],
    t0_ms: int,
    duration_s: float,
    default_label: str = DEFAULT_OTHER_LABEL,
) -> List[Annotation]:
    """Time-domain variant used for tests/visual checks: manual annotations + default gaps."""
    end_ms = t0_ms + int(round(max(0.0, float(duration_s)) * 1000.0))
    manuals: List[Annotation] = []
    for ann in annotations:
        s = max(t0_ms, ann.start_ms)
        e = min(end_ms, ann.end_ms)
        if e > s:
            manuals.append(Annotation(s, e, ann.label, ann.note))
    gaps = compute_default_gaps(manuals, t0_ms, duration_s, default_label)
    result = manuals + gaps
    result.sort(key=lambda a: (a.start_ms, a.end_ms))
    return result


def write_annotation_rows_csv(path: Path, rows: Iterable[dict]) -> None:
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with open(path, "w", encoding="utf-8-sig", newline="") as fh:
        writer = csv.writer(fh)
        writer.writerow(ANNOTATION_COLUMNS)
        for row in rows:
            writer.writerow([row.get(col, "") for col in ANNOTATION_COLUMNS])


def write_annotation_rows_json(
    path: Path,
    rows: Iterable[dict],
    session_name: str,
    t0_ms: int,
    duration_s: float,
    sample_count: int,
) -> None:
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    items = [{col: row.get(col, "") for col in ANNOTATION_COLUMNS} for row in rows]
    payload = {
        "session": session_name,
        "t0_device_time_ms": t0_ms,
        "sample_count": int(sample_count),
        "duration_s": round(duration_s, 3),
        "exported_at": datetime.now().isoformat(timespec="seconds"),
        "columns": ANNOTATION_COLUMNS,
        "index_convention": "start_index is 0-based inclusive; length is sample count; slice = data[start_index:start_index+length]",
        "annotations": items,
    }
    path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")


def save_annotations_csv(
    path: Path, annotations: Iterable[Annotation], t0_ms: int, raw_time_ms: np.ndarray
) -> None:
    write_annotation_rows_csv(path, annotation_rows_from_manual(raw_time_ms, annotations))


def save_annotations_json(
    path: Path,
    annotations: Iterable[Annotation],
    session_name: str,
    t0_ms: int,
    duration_s: float,
    raw_time_ms: Optional[np.ndarray] = None,
) -> None:
    if raw_time_ms is None:
        raw = np.asarray([t0_ms], dtype=np.int64)
    else:
        raw = np.asarray(raw_time_ms, dtype=np.int64)
    write_annotation_rows_json(
        path, annotation_rows_from_manual(raw, annotations), session_name,
        t0_ms, duration_s, int(raw.size),
    )


@dataclass
class SessionData:
    csv_path: Path
    dir: Optional[Path]
    name: str
    t0_ms: int
    t: np.ndarray                 # relative seconds, float64
    raw_time_ms: np.ndarray       # device timestamps (int64)
    seq: np.ndarray               # sequence numbers (int64)
    x: np.ndarray
    y: np.ndarray
    z: np.ndarray
    sample_rate_hz: float
    lost_frames: int
    seq_gaps: int
    annotations: List[Annotation] = field(default_factory=list)
    events: List[EventMarker] = field(default_factory=list)

    @property
    def sample_count(self) -> int:
        return int(self.t.size)

    @property
    def duration_s(self) -> float:
        return float(self.t[-1]) if self.t.size else 0.0

    def count_points(self, start_s: float, end_s: float) -> int:
        """Number of samples whose timestamp falls in [start_s, end_s] (seconds)."""
        if self.t.size == 0:
            return 0
        if start_s > end_s:
            start_s, end_s = end_s, start_s
        return int(np.count_nonzero((self.t >= start_s) & (self.t <= end_s)))

    def annotations_path(self) -> Path:
        if self.dir is not None:
            return self.dir / "annotations.csv"
        return self.csv_path.with_name(self.csv_path.stem + "_annotations.csv")

    def events_path(self) -> Path:
        if self.dir is not None:
            return self.dir / "events.csv"
        return self.csv_path.with_name(self.csv_path.stem + "_events.csv")


def load_session_csv(path: Path) -> SessionData:
    """Load a host session raw.csv or a phone CSV (extra columns are ignored)."""
    path = Path(path)
    if not path.exists():
        raise FileNotFoundError(str(path))
    raw_t: List[int] = []
    seqs: List[int] = []
    xs: List[float] = []
    ys: List[float] = []
    zs: List[float] = []
    with open(path, "r", encoding="utf-8-sig", errors="replace") as fh:
        for line in fh:
            line = line.strip()
            if not line or line.startswith("#"):
                continue
            sample = parse_row(line)
            if sample is None:
                continue
            raw_t.append(sample.device_time_ms)
            seqs.append(sample.seq)
            xs.append(sample.x)
            ys.append(sample.y)
            zs.append(sample.z)
    if not raw_t:
        raise ValueError("文件中没有有效样本行")

    raw_arr = np.asarray(raw_t, dtype=np.int64)
    seq_arr = np.asarray(seqs, dtype=np.int64)
    t0 = int(raw_arr[0])
    t_rel = (raw_arr - t0).astype(np.float64) / 1000.0
    duration = float(t_rel[-1]) if t_rel.size else 0.0
    rate = (float(len(t_rel) - 1) / duration) if (len(t_rel) > 1 and duration > 0) else 0.0

    diffs = np.diff(seq_arr)
    gaps_mask = diffs > 1
    seq_gaps = int(gaps_mask.sum())
    lost_frames = int((diffs[gaps_mask] - 1).sum()) if seq_gaps else 0

    is_host_raw = path.name == "raw.csv"
    session_dir = path.parent if is_host_raw else None
    ann_path = (path.parent / "annotations.csv") if is_host_raw else path.with_name(path.stem + "_annotations.csv")
    annotations = load_annotations_csv(ann_path)
    ev_path = (path.parent / "events.csv") if is_host_raw else path.with_name(path.stem + "_events.csv")
    events = load_events_csv(ev_path)

    return SessionData(
        csv_path=path,
        dir=session_dir,
        name=path.parent.name if is_host_raw else path.stem,
        t0_ms=t0,
        t=t_rel,
        raw_time_ms=raw_arr,
        seq=seq_arr,
        x=np.asarray(xs, dtype=np.float64),
        y=np.asarray(ys, dtype=np.float64),
        z=np.asarray(zs, dtype=np.float64),
        sample_rate_hz=rate,
        lost_frames=lost_frames,
        seq_gaps=seq_gaps,
        annotations=annotations,
        events=events,
    )


def list_sessions(sessions_dir: Path) -> List[Path]:
    sessions_dir = Path(sessions_dir)
    if not sessions_dir.exists():
        return []
    dirs = [p for p in sessions_dir.iterdir() if p.is_dir() and (p / "raw.csv").exists()]
    dirs.sort(key=lambda p: p.stat().st_mtime, reverse=True)
    return dirs


class SessionRecorder:
    """Writes raw.csv (timestamp + 3-axis raw data) and meta.json for one recording."""

    def __init__(
        self,
        sessions_dir: Path,
        mode: str,
        host: str,
        port: int,
        app_version: str = VERSION,
    ) -> None:
        self.sessions_dir = Path(sessions_dir)
        self.mode = mode
        self.host = host
        self.port = port
        self.app_version = app_version
        self._fh = None
        self._pending: List[str] = []
        self.session_dir: Optional[Path] = None
        self.raw_path: Optional[Path] = None
        self.events_path: Optional[Path] = None
        self._events: List[EventMarker] = []
        self.started_at_ms = 0
        self._count = 0
        self._last_seq: Optional[int] = None
        self._gaps = 0
        self._lost = 0
        self._first_t: Optional[int] = None
        self._last_t: Optional[int] = None

    @property
    def active(self) -> bool:
        return self._fh is not None

    @property
    def sample_count(self) -> int:
        return self._count

    @property
    def event_count(self) -> int:
        return len(self._events)

    @property
    def first_time_ms(self) -> Optional[int]:
        return self._first_t

    @property
    def session_name(self) -> str:
        return self.session_dir.name if self.session_dir else ""

    @property
    def duration_ms(self) -> int:
        if self._first_t is None or self._last_t is None:
            return 0
        return max(0, self._last_t - self._first_t)

    def start(self) -> Path:
        self.sessions_dir.mkdir(parents=True, exist_ok=True)
        stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
        base = f"session_{stamp}"
        folder = self.sessions_dir / base
        suffix = 1
        while folder.exists():
            folder = self.sessions_dir / f"{base}_{suffix}"
            suffix += 1
        folder.mkdir(parents=True)
        raw = folder / "raw.csv"
        fh = open(raw, "w", encoding="utf-8", newline="")
        fh.write(RAW_HEADER)
        fh.flush()
        self._fh = fh
        self._pending.clear()
        self.session_dir = folder
        self.raw_path = raw
        self.events_path = folder / "events.csv"
        self._events = []
        try:
            self.events_path.write_text(EVENTS_HEADER, encoding="utf-8")
        except OSError:
            pass
        self.started_at_ms = int(time.time() * 1000)
        self._count = 0
        self._last_seq = None
        self._gaps = 0
        self._lost = 0
        self._first_t = None
        self._last_t = None
        return folder

    def write(self, samples: Iterable[Sample]) -> None:
        if self._fh is None:
            return
        for s in samples:
            self._count += 1
            if self._first_t is None:
                self._first_t = s.device_time_ms
            self._last_t = s.device_time_ms
            last = self._last_seq
            if last is not None and s.seq > last + 1:
                self._gaps += 1
                self._lost += s.seq - last - 1
            if last is None or s.seq >= last:
                self._last_seq = s.seq
            self._pending.append(
                f"{s.device_time_ms},{s.seq},{s.x:.4f},{s.y:.4f},{s.z:.4f},{s.host_time_ms}\n"
            )
        if len(self._pending) >= 200:
            self.flush()

    def add_event(self, time_ms: int, index: int = -1, label: str = "事件") -> Optional[EventMarker]:
        """Append one auxiliary event marker to events.csv (no effect on data/annotations)."""
        if self._fh is None or self.events_path is None:
            return None
        marker = EventMarker(int(index), int(time_ms), (label or "事件").strip() or "事件")
        self._events.append(marker)
        try:
            with open(self.events_path, "a", encoding="utf-8", newline="") as ef:
                writer = csv.writer(ef)
                writer.writerow([marker.index, marker.time_ms, marker.label])
        except OSError:
            pass
        return marker

    def flush(self) -> None:
        if self._fh is not None and self._pending:
            try:
                self._fh.writelines(self._pending)
                self._fh.flush()
            except OSError:
                pass
            self._pending.clear()

    def stop(self) -> Optional[Path]:
        if self._fh is None:
            return self.session_dir
        self.flush()
        try:
            self._fh.close()
        except OSError:
            pass
        self._fh = None
        if self.session_dir is None:
            return None
        ended_at_ms = int(time.time() * 1000)
        duration_ms = self.duration_ms
        rate = (self._count - 1) / (duration_ms / 1000.0) if (self._count > 1 and duration_ms > 0) else 0.0
        meta = {
            "session": self.session_dir.name,
            "app_version": self.app_version,
            "mode": self.mode,
            "host": self.host,
            "port": self.port,
            "started_at": datetime.fromtimestamp(self.started_at_ms / 1000).isoformat(timespec="seconds"),
            "ended_at": datetime.fromtimestamp(ended_at_ms / 1000).isoformat(timespec="seconds"),
            "sample_count": self._count,
            "duration_ms": duration_ms,
            "estimated_hz": round(rate, 3),
            "seq_gaps": self._gaps,
            "lost_frames": self._lost,
            "raw_file": "raw.csv",
            "raw_columns": ["device_time_ms", "seq", "x_g", "y_g", "z_g", "host_time_ms"],
            "event_count": len(self._events),
            "events_file": "events.csv",
        }
        try:
            (self.session_dir / "meta.json").write_text(
                json.dumps(meta, ensure_ascii=False, indent=2), encoding="utf-8"
            )
        except OSError:
            pass
        return self.session_dir
