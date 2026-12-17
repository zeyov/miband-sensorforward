"""Persistent application settings and hotkey formatting helpers."""
from __future__ import annotations

import json
import sys
from pathlib import Path
from typing import Optional

from .config import SETTINGS_FILE

DEFAULT_EVENT_HOTKEY = "E"

# Modifier-only keysyms are ignored while capturing a shortcut.
MODIFIER_KEYSYMS = {
    "Control_L", "Control_R", "Shift_L", "Shift_R", "Alt_L", "Alt_R",
    "Meta_L", "Meta_R", "Super_L", "Super_R", "Caps_Lock", "Num_Lock",
    "ISO_Level3_Shift", "Mode_switch", "Hyper_L", "Hyper_R",
}

# Readable names for common keysyms.
KEY_ALIASES = {
    "space": "Space",
    "Return": "Enter",
    "KP_Enter": "Enter",
    "Escape": "Esc",
    "BackSpace": "Backspace",
    "Prior": "PageUp",
    "Next": "PageDown",
    "minus": "-",
    "equal": "=",
    "comma": ",",
    "period": ".",
    "slash": "/",
    "semicolon": ";",
    "apostrophe": "'",
    "bracketleft": "[",
    "bracketright": "]",
    "backslash": "\\",
    "grave": "`",
    "exclam": "!",
    "at": "@",
    "numbersign": "#",
    "dollar": "$",
    "percent": "%",
    "asciicircum": "^",
    "ampersand": "&",
    "asterisk": "*",
    "parenleft": "(",
    "parenright": ")",
    "underscore": "_",
    "plus": "+",
    "braceleft": "{",
    "braceright": "}",
    "bar": "|",
    "colon": ":",
    "quotedbl": '"',
    "less": "<",
    "greater": ">",
    "question": "?",
}


def _modifier_flags(state: int, platform: str = sys.platform) -> tuple:
    ctrl = bool(state & 0x4)
    shift = bool(state & 0x1)
    if platform == "win32":
        alt = bool(state & 0x20000)
    else:
        alt = bool(state & 0x8) or bool(state & 0x20000)
    return ctrl, shift, alt


def normalize_key_token(keysym: str) -> str:
    if len(keysym) == 1:
        return keysym.upper() if keysym.isalpha() else keysym
    if keysym in KEY_ALIASES:
        return KEY_ALIASES[keysym]
    return keysym


def format_hotkey(keysym: Optional[str], state: int, platform: str = sys.platform) -> Optional[str]:
    """Turn a Tk key event (keysym + state) into a canonical hotkey string.

    Examples: "E", "F2", "Ctrl+E", "Ctrl+Shift+E", "Alt+1", "Space".
    Returns None for pure modifier keys (still waiting for the real key).
    """
    if not keysym or keysym in MODIFIER_KEYSYMS:
        return None
    ctrl, shift, alt = _modifier_flags(int(state or 0), platform)
    mods = []
    if ctrl:
        mods.append("Ctrl")
    if shift:
        mods.append("Shift")
    if alt:
        mods.append("Alt")
    token = normalize_key_token(keysym)
    return "+".join(mods + [token])


class AppSettings:
    """Tiny JSON-backed settings store (currently the event hotkey)."""

    def __init__(self, path: Path = SETTINGS_FILE) -> None:
        self.path = Path(path)
        self.event_hotkey: str = DEFAULT_EVENT_HOTKEY
        self._load()

    def _load(self) -> None:
        try:
            if self.path.exists():
                data = json.loads(self.path.read_text(encoding="utf-8"))
                hk = data.get("event_hotkey") if isinstance(data, dict) else None
                if isinstance(hk, str) and hk.strip():
                    self.event_hotkey = hk.strip()
        except (OSError, ValueError):
            pass

    def set_event_hotkey(self, combo: str) -> str:
        combo = (combo or "").strip() or DEFAULT_EVENT_HOTKEY
        self.event_hotkey = combo
        self.save()
        return combo

    def save(self) -> None:
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True)
            self.path.write_text(
                json.dumps({"event_hotkey": self.event_hotkey}, ensure_ascii=False, indent=2),
                encoding="utf-8",
            )
        except OSError:
            pass
