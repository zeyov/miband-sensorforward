"""Application-wide configuration and paths."""
import os
from pathlib import Path

APP_NAME = "Sensor Forward"
VERSION = "1.0.0"

BASE_DIR = Path(__file__).resolve().parent.parent
DATA_DIR = Path(os.environ.get("SENSOR_HOST_DATA", str(BASE_DIR / "data")))
SESSIONS_DIR = DATA_DIR / "sessions"
LABELS_FILE = DATA_DIR / "labels.json"
SETTINGS_FILE = DATA_DIR / "settings.json"
# Trained action-recognition artifacts belong to the host project itself and
# stay available even when --data-dir overrides the runtime recording folder.
ACTION_MODEL_DIR = BASE_DIR / "data" / "models" / "action"

DEFAULT_HOST = "0.0.0.0"
DEFAULT_PORT = 9000
DEFAULT_MODE = "UDP"

DEFAULT_LABELS = ["静止", "其他"]
DEFAULT_OTHER_LABEL = "其他"
# Labels created by older builds as defaults; removed automatically on load.
LEGACY_DEFAULT_LABELS = ["步行", "跑步", "上下楼"]
LABEL_PALETTE = [
    "#059669", "#0284C7", "#DC2626", "#D97706", "#7C3AED",
    "#DB2777", "#0EA5E9", "#CA8A04", "#10B981", "#EA580C",
]

# Live view: visible time window and maximum number of points kept per channel.
LIVE_WINDOW_S = 12.0
LIVE_MAX_POINTS = 4000

# Stream columns (as sent by the phone NetworkForwarder):
# device_time_ms,seq,x_g,y_g,z_g,|a|_g,lin_x,lin_y,lin_z,steps,activity
STREAM_FIELDS = [
    "device_time_ms", "seq", "x_g", "y_g", "z_g",
    "|a|_g", "lin_x", "lin_y", "lin_z", "steps", "activity",
]

# Light theme palette.
COLORS = {
    "bg": "#EEF3FA",
    "panel": "#FFFFFF",
    "panel_alt": "#F5F9FE",
    "panel_hi": "#EAF2FC",
    "border": "#D6E1F0",
    "text": "#14213A",
    "muted": "#5B6E8C",
    "faint": "#6B7C96",
    "cyan": "#0369A1",
    "green": "#047857",
    "violet": "#6D28D9",
    "red": "#DC2626",
    "amber": "#B45309",
    "blue": "#2563EB",
    "blue_hover": "#1D4ED8",
    "pill_bg": "#E8F0FB",
    "input_bg": "#FFFFFF",
    "input_border": "#C9D7EA",
    "secondary": "#E8F0FB",
    "secondary_hover": "#D9E6F7",
    "secondary_text": "#334155",
    "plot_bg": "#FFFFFF",
    "plot_grid": "#E4ECF6",
    "plot_spine": "#D6E1F0",
    "track": "#E4ECF6",
    "selected_bg": "#DBEAFE",
    "selected_fg": "#1D4ED8",
}
