"""Parsing of the CSV stream forwarded by the phone app.

The phone sends (see android NetworkForwarder.kt):
  - first chunk: comment header lines starting with '#'
  - every frame chunk: one or more CSV rows:
      device_time_ms,seq,x_g,y_g,z_g,|a|_g,lin_x,lin_y,lin_z,steps,activity
Chunks may be split or merged differently over TCP, so a byte buffer is used.
"""
from __future__ import annotations

import time
from dataclasses import dataclass, field
from typing import List, Optional


@dataclass
class Sample:
    device_time_ms: int
    seq: int
    x: float
    y: float
    z: float
    host_time_ms: int

    @property
    def magnitude(self) -> float:
        return (self.x * self.x + self.y * self.y + self.z * self.z) ** 0.5


@dataclass
class StreamStats:
    bytes_received: int = 0
    lines: int = 0
    samples: int = 0
    invalid: int = 0
    seq_gaps: int = 0
    lost_frames: int = 0
    last_seq: Optional[int] = None

    def reset(self) -> None:
        self.bytes_received = 0
        self.lines = 0
        self.samples = 0
        self.invalid = 0
        self.seq_gaps = 0
        self.lost_frames = 0
        self.last_seq = None


def _to_int(text: str) -> int:
    try:
        return int(text)
    except ValueError:
        return int(float(text))


def parse_row(line: str) -> Optional[Sample]:
    """Parse one CSV row. Extra columns (magnitude, steps, activity...) are ignored."""
    parts = [p.strip() for p in line.split(",")]
    if len(parts) < 5:
        return None
    try:
        t = _to_int(parts[0])
        seq = _to_int(parts[1])
        x = float(parts[2])
        y = float(parts[3])
        z = float(parts[4])
    except (ValueError, TypeError):
        return None
    return Sample(
        device_time_ms=t,
        seq=seq,
        x=x,
        y=y,
        z=z,
        host_time_ms=int(time.time() * 1000),
    )


class StreamParser:
    """Incremental byte-stream parser with loss statistics."""

    def __init__(self) -> None:
        self._buf = bytearray()
        self.stats = StreamStats()

    def reset(self) -> None:
        self._buf.clear()
        self.stats.reset()

    def feed(self, data: bytes) -> List[Sample]:
        if not data:
            return []
        self.stats.bytes_received += len(data)
        self._buf.extend(data)
        samples: List[Sample] = []
        while True:
            idx = self._buf.find(b"\n")
            if idx < 0:
                break
            raw = bytes(self._buf[:idx])
            del self._buf[: idx + 1]
            line = raw.decode("utf-8", errors="replace").strip()
            if not line or line.startswith("#"):
                continue
            self.stats.lines += 1
            sample = parse_row(line)
            if sample is None:
                self.stats.invalid += 1
                continue
            last = self.stats.last_seq
            if last is not None and sample.seq > last + 1:
                self.stats.seq_gaps += 1
                self.stats.lost_frames += sample.seq - last - 1
            if last is None or sample.seq >= last:
                self.stats.last_seq = sample.seq
            self.stats.samples += 1
            samples.append(sample)
        return samples
