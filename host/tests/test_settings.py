"""Tests for user-bindable event hotkeys and settings persistence."""
from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path

HOST_ROOT = Path(__file__).resolve().parent.parent
if str(HOST_ROOT) not in sys.path:
    sys.path.insert(0, str(HOST_ROOT))

from sensor_host.settings import AppSettings, format_hotkey  # noqa: E402


class HotkeyFormatTests(unittest.TestCase):
    def test_single_keys(self):
        self.assertEqual(format_hotkey("e", 0, "win32"), "E")
        self.assertEqual(format_hotkey("E", 0, "win32"), "E")
        self.assertEqual(format_hotkey("F2", 0, "win32"), "F2")
        self.assertEqual(format_hotkey("space", 0, "win32"), "Space")
        self.assertEqual(format_hotkey("Return", 0, "win32"), "Enter")
        self.assertEqual(format_hotkey("BackSpace", 0, "win32"), "Backspace")
        self.assertEqual(format_hotkey("1", 0, "win32"), "1")

    def test_modifier_combinations(self):
        self.assertEqual(format_hotkey("e", 0x4, "win32"), "Ctrl+E")
        self.assertEqual(format_hotkey("E", 0x1, "win32"), "Shift+E")
        self.assertEqual(format_hotkey("E", 0x5, "win32"), "Ctrl+Shift+E")
        self.assertEqual(format_hotkey("e", 0x20000, "win32"), "Alt+E")
        self.assertEqual(format_hotkey("e", 0x20004, "win32"), "Ctrl+Alt+E")
        self.assertEqual(format_hotkey("F2", 0x4 | 0x1 | 0x20000, "win32"), "Ctrl+Shift+Alt+F2")
        self.assertEqual(format_hotkey("e", 0x8, "linux"), "Alt+E")

    def test_modifier_only_keys_are_ignored(self):
        for keysym in ("Control_L", "Control_R", "Shift_L", "Shift_R", "Alt_L", "Alt_R", "Caps_Lock"):
            self.assertIsNone(format_hotkey(keysym, 0x4, "win32"))
        self.assertIsNone(format_hotkey("", 0, "win32"))


class SettingsStoreTests(unittest.TestCase):
    def test_default_and_persistence(self):
        with tempfile.TemporaryDirectory() as td:
            path = Path(td) / "settings.json"
            s = AppSettings(path)
            self.assertEqual(s.event_hotkey, "E")
            self.assertEqual(s.set_event_hotkey("Ctrl+Shift+E"), "Ctrl+Shift+E")
            self.assertTrue(path.exists())
            s2 = AppSettings(path)
            self.assertEqual(s2.event_hotkey, "Ctrl+Shift+E")
            # invalid empty falls back to default
            self.assertEqual(s2.set_event_hotkey("  "), "E")
            self.assertEqual(AppSettings(path).event_hotkey, "E")

    def test_corrupted_file_uses_default(self):
        with tempfile.TemporaryDirectory() as td:
            path = Path(td) / "settings.json"
            path.write_text("{not json", encoding="utf-8")
            self.assertEqual(AppSettings(path).event_hotkey, "E")


if __name__ == "__main__":
    unittest.main()
