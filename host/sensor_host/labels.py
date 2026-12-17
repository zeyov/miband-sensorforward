"""Persistent annotation label definitions (name -> color)."""
from __future__ import annotations

import json
from pathlib import Path
from typing import Dict, List

from .config import DEFAULT_LABELS, LABEL_PALETTE, LABELS_FILE, LEGACY_DEFAULT_LABELS


class LabelStore:
    def __init__(self, path: Path = LABELS_FILE) -> None:
        self.path = Path(path)
        self._order: List[str] = []
        self._colors: Dict[str, str] = {}
        self._load()

    def _load(self) -> None:
        data = None
        had_file = self.path.exists()
        try:
            if had_file:
                data = json.loads(self.path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            data = None
        file_items: list = []
        had_legacy = False
        if isinstance(data, dict) and isinstance(data.get("labels"), list):
            for item in data["labels"]:
                if isinstance(item, dict) and item.get("name"):
                    name = str(item["name"]).strip()
                    if not name:
                        continue
                    if name in LEGACY_DEFAULT_LABELS:
                        # Old automatic defaults are dropped; user-added labels are kept.
                        had_legacy = True
                        continue
                    if name not in [n for n, _ in file_items]:
                        file_items.append((name, str(item.get("color") or self._auto_color(name))))
        # Default labels always come first, then user-added labels in file order.
        ordered = list(DEFAULT_LABELS)
        for name, _color in file_items:
            if name not in ordered:
                ordered.append(name)
        colors = {name: color for name, color in file_items}
        for name in ordered:
            if name not in colors:
                colors[name] = self._auto_color(name)
        changed = (
            not had_file
            or had_legacy
            or ordered != [n for n, _ in file_items]
            or any(not isinstance(item, dict) or item.get("color") != colors.get(item.get("name"))
                   for item in (data.get("labels", []) if isinstance(data, dict) else []))
        )
        self._order = ordered
        self._colors = colors
        if changed:
            self.save()

    def _auto_color(self, name: str) -> str:
        idx = sum(ord(c) for c in name) % len(LABEL_PALETTE)
        return LABEL_PALETTE[idx]

    @property
    def labels(self) -> List[str]:
        return list(self._order)

    def color(self, name: str) -> str:
        if name not in self._colors:
            self._colors[name] = self._auto_color(name)
        return self._colors[name]

    def add(self, name: str) -> bool:
        name = name.strip()
        if not name or name in self._order:
            return False
        self._order.append(name)
        self._colors[name] = self._auto_color(name)
        self.save()
        return True

    def save(self) -> None:
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            payload = {
                "labels": [{"name": n, "color": self._colors.get(n, self._auto_color(n))} for n in self._order]
            }
            self.path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
        except OSError:
            pass
