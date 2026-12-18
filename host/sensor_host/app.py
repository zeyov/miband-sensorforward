"""CustomTkinter GUI for the Sensor Forward PC host application (light theme).

Threading model:
  - NetworkReceiver runs UDP/TCP sockets in daemon threads and only pushes raw
    byte chunks into a queue.
  - Firewall checks/elevation run in a daemon thread and report via a queue.
  - All Tk / matplotlib work happens on the main thread via after() timers.

Annotation interaction (direct manipulation):
  - drag on waveform           -> draw a new time selection
  - drag selection edges       -> resize the selection
  - drag inside selection      -> move the selection
  - click an annotation        -> select it for editing (label / note / bounds)
  - label chips or keys 1..9   -> set label (and relabel the selected annotation)
  - Enter / 添加标注按钮        -> add a new annotation or update the selected one
  - Delete / BackSpace         -> delete selected annotation (undoable)
  - Ctrl+Z                     -> undo
  - mouse wheel / right drag   -> zoom / pan time axis
  - double-click table row     -> zoom to that annotation
"""
from __future__ import annotations

import queue
import shutil
import threading
import time
import tkinter as tk
from collections import deque
from pathlib import Path
from tkinter import filedialog, messagebox, ttk
from typing import List, Optional, Sequence, Tuple

import customtkinter as ctk
import matplotlib

matplotlib.use("TkAgg")
import numpy as np  # noqa: E402
from matplotlib.backends._backend_tk import FigureCanvasTk as _MplFigureCanvasTk  # noqa: E402
from matplotlib.backends.backend_tkagg import FigureCanvasTkAgg  # noqa: E402
from matplotlib.figure import Figure  # noqa: E402

from .config import (  # noqa: E402
    ACTION_MODEL_DIR, APP_NAME, COLORS, DEFAULT_HOST, DEFAULT_LABELS, DEFAULT_MODE,
    DEFAULT_OTHER_LABEL, DEFAULT_PORT, LABELS_FILE, LIVE_MAX_POINTS, LIVE_WINDOW_S,
    SESSIONS_DIR, SETTINGS_FILE, VERSION,
)
from . import firewall  # noqa: E402
from .action import (  # noqa: E402
    DEFAULT_ACTION_CLASSES, DEFAULT_ACTION_COLORS, ActionModel, ActionPrediction,
    ActionWorker, load_action_model, normalized_percentages, readable_text_color,
)
from .labels import LabelStore  # noqa: E402
from .network_info import format_lan_hint  # noqa: E402
from .protocol import Sample, StreamParser  # noqa: E402
from .receiver import NetworkReceiver  # noqa: E402
from .settings import AppSettings, format_hotkey  # noqa: E402
from .session import (  # noqa: E402
    Annotation, SessionData, SessionRecorder, compute_default_gaps,
    full_annotation_rows, list_sessions, load_session_csv, save_annotations_csv,
    write_annotation_rows_csv, write_annotation_rows_json,
)

matplotlib.rcParams["font.sans-serif"] = ["Microsoft YaHei", "SimHei", "DejaVu Sans"]
matplotlib.rcParams["axes.unicode_minus"] = False
matplotlib.rcParams["text.color"] = COLORS["text"]
matplotlib.rcParams["axes.labelcolor"] = COLORS["muted"]
matplotlib.rcParams["xtick.color"] = COLORS["muted"]
matplotlib.rcParams["ytick.color"] = COLORS["muted"]


def _force_dpr_one(self, event=None) -> None:
    """Keep Matplotlib at DPR 1: CustomTkinter changes Tk scaling for HiDPI, which
    otherwise makes the TkAgg figure bitmap larger than its canvas widget and clips
    the bottom subplot. Figure DPI is compensated explicitly instead."""
    try:
        self._set_device_pixel_ratio(1.0)
    except Exception:
        pass


_MplFigureCanvasTk._update_device_pixel_ratio = _force_dpr_one

FONT_UI = "Microsoft YaHei UI"
C = COLORS

C_BG = C["bg"]
C_PANEL = C["panel"]
C_PANEL_ALT = C["panel_alt"]
C_BORDER = C["border"]
C_TEXT = C["text"]
C_MUTED = C["muted"]
C_FAINT = C["faint"]
C_CYAN = C["cyan"]
C_GREEN = C["green"]
C_VIOLET = C["violet"]
C_RED = C["red"]
C_AMBER = C["amber"]
C_BLUE = C["blue"]
C_BLUE_HOVER = C["blue_hover"]
C_PILL = C["pill_bg"]
C_INPUT = C["input_bg"]
C_INPUT_BORDER = C["input_border"]
C_SECONDARY = C["secondary"]
C_SECONDARY_HOVER = C["secondary_hover"]
C_SECONDARY_TEXT = C["secondary_text"]
C_PLOT_BG = C["plot_bg"]
C_PLOT_GRID = C["plot_grid"]
C_PLOT_SPINE = C["plot_spine"]

MAX_VISIBLE_POINTS = 1800
DARK_TEXT = "#14213A"
# 1 ms guard band so selections never share a boundary sample with an annotation.
SEL_GAP_S = 0.001


def _relative_luminance(hex_color: str) -> float:
    h = hex_color.lstrip("#")
    if len(h) != 6:
        return 0.0
    r, g, b = (int(h[i:i + 2], 16) / 255.0 for i in (0, 2, 4))

    def lin(c: float) -> float:
        return c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4

    return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)


def _readable_text(bg_hex: str) -> str:
    """Return white or dark text, whichever has more contrast on bg_hex."""
    lum = _relative_luminance(bg_hex)
    white = 1.0
    dark = _relative_luminance(DARK_TEXT)
    contrast_white = (white + 0.05) / (lum + 0.05)
    contrast_dark = (max(lum, dark) + 0.05) / (min(lum, dark) + 0.05)
    return "#FFFFFF" if contrast_white >= contrast_dark else DARK_TEXT


def auto_range(values: np.ndarray) -> float:
    """Symmetric auto y-range (matches the phone chart: peak*1.15, floor 0.25g, 0.05 steps)."""
    if values.size == 0:
        return 0.25
    peak = float(np.max(np.abs(values)))
    target = max(peak * 1.15, 0.25)
    return float(np.ceil(target * 20.0) / 20.0)


class DonutGauge(tk.Canvas):
    """Single multi-segment probability ring with a centered current label."""

    def __init__(self, master, size: int, ring_width: int, bg: str, track: str,
                 name_font, conf_font, segments: int = 4) -> None:
        super().__init__(master, width=size, height=size, bg=bg, highlightthickness=0, bd=0)
        self._size = size
        margin = ring_width / 2.0 + 1.0
        self._bbox = (margin, margin, size - margin, size - margin)
        self.create_arc(
            *self._bbox, start=90, extent=359.9, style="arc", outline=track, width=ring_width,
        )
        self._segments = [
            self.create_arc(
                *self._bbox, start=90, extent=0.0, style="arc", outline=track,
                width=ring_width, state="hidden",
            )
            for _ in range(max(1, int(segments)))
        ]
        self._name = self.create_text(
            size / 2.0, size * 0.40, text="—", font=name_font, fill=C_FAINT,
        )
        self._conf = self.create_text(
            size / 2.0, size * 0.62, text="", font=conf_font, fill=C_MUTED,
        )

    def set_state(self, probs: Sequence[float], colors: Sequence[str], name: str,
                  name_color: str, conf: str, active: bool) -> None:
        values = [max(0.0, float(p)) for p in probs] if active else []
        total = sum(values)
        angle = 90.0
        for i, item in enumerate(self._segments):
            share = (values[i] / total) if (i < len(values) and total > 0) else 0.0
            if share > 0.002:
                extent = -(359.9 if share >= 0.9995 else 360.0 * share)
                color = colors[i] if i < len(colors) else C_MUTED
                self.itemconfigure(
                    item, state="normal", start=angle, extent=extent, outline=color,
                )
                angle += extent
            else:
                self.itemconfigure(item, state="hidden")
        self.itemconfigure(self._name, text=name, fill=name_color)
        self.itemconfigure(self._conf, text=conf, fill=name_color)

    def center_text(self) -> Tuple[str, str]:
        return self.itemcget(self._name, "text"), self.itemcget(self._conf, "text")


class HostApp(ctk.CTk):
    def __init__(self, auto_firewall: bool = True, action_model_dir: Optional[Path] = None) -> None:
        super().__init__()
        ctk.set_appearance_mode("light")
        ctk.set_default_color_theme("blue")

        self.title(f"{APP_NAME} v{VERSION}")
        self.configure(fg_color=C_BG)
        self.protocol("WM_DELETE_WINDOW", self._on_close)

        # ---- firewall auto-configuration state ----
        self.auto_firewall = bool(auto_firewall) and firewall.is_windows()
        self._fw_events: "queue.Queue[tuple]" = queue.Queue()
        self._fw_busy_port: Optional[int] = None
        self._fw_checked_ports = set()
        self._icon_cache: dict = {}

        # ---- action recognition model (optional downstream of listening) ----
        self.action_model_dir = (
            Path(action_model_dir) if action_model_dir is not None else ACTION_MODEL_DIR
        )
        self.action_model: Optional[ActionModel] = None
        self.action_model_error: Optional[str] = None
        try:
            self.action_model = load_action_model(self.action_model_dir)
        except Exception as exc:  # noqa: BLE001 - recognition button stays disabled
            self.action_model_error = f"{type(exc).__name__}: {exc}"
        self.action_worker: Optional[ActionWorker] = None
        self._action_display_seq = -1
        if self.action_model is not None:
            self.action_classes = list(self.action_model.classes)
            self.action_colors = dict(self.action_model.colors)
        else:
            self.action_classes = list(DEFAULT_ACTION_CLASSES)
            self.action_colors = dict(DEFAULT_ACTION_COLORS)
        # Darker same-hue text colors derived from the configured ring colors,
        # so any future classes automatically stay readable.
        self.action_text_colors = {
            name: readable_text_color(self.action_colors.get(name, "#64748B"))
            for name in self.action_classes
        }

        ui_scale = self._get_ui_scale()
        self.ui_scale = ui_scale
        self.fig_dpi = max(100, int(round(100 * ui_scale)))
        self._apply_adaptive_geometry(ui_scale)

        # ---- fonts ----
        self.f_title = ctk.CTkFont(family=FONT_UI, size=21, weight="bold")
        self.f_sub = ctk.CTkFont(family=FONT_UI, size=11)
        self.f_h2 = ctk.CTkFont(family=FONT_UI, size=13, weight="bold")
        self.f_body = ctk.CTkFont(family=FONT_UI, size=12)
        self.f_small = ctk.CTkFont(family=FONT_UI, size=11)
        self.f_tiny = ctk.CTkFont(family=FONT_UI, size=10)
        self.f_mono = ctk.CTkFont(family="Consolas", size=11)
        self.f_mono_big = ctk.CTkFont(family="Consolas", size=19, weight="bold")
        self.f_mono_mid = ctk.CTkFont(family="Consolas", size=14, weight="bold")
        self.f_donut_name = ctk.CTkFont(family=FONT_UI, size=18, weight="bold")
        self.f_donut_conf = ctk.CTkFont(family="Consolas", size=14, weight="bold")
        self.f_ring = ctk.CTkFont(family="Consolas", size=10, weight="bold")

        # ---- core state ----
        SESSIONS_DIR.mkdir(parents=True, exist_ok=True)
        self.receiver = NetworkReceiver()
        self.parser = StreamParser()
        self.recorder: Optional[SessionRecorder] = None
        self.label_store = LabelStore(LABELS_FILE)
        self.settings = AppSettings(SETTINGS_FILE)
        self._capturing_hotkey = False
        self._capture_token = 0
        self.last_saved_dir: Optional[Path] = None

        # live buffers
        self.live_t = deque(maxlen=LIVE_MAX_POINTS)
        self.live_x = deque(maxlen=LIVE_MAX_POINTS)
        self.live_y = deque(maxlen=LIVE_MAX_POINTS)
        self.live_z = deque(maxlen=LIVE_MAX_POINTS)
        self.live_origin_ms: Optional[int] = None
        self.last_sample: Optional[Sample] = None
        self.hz_times = deque()
        self.last_chunk_wall = 0.0
        self.live_dirty = False

        # annotation state
        self.session: Optional[SessionData] = None
        self.annotations: List[Annotation] = []
        self.selected_ann_index: Optional[int] = None
        self.sel_range: Optional[Tuple[float, float]] = None
        self.view_xlim: Optional[Tuple[float, float]] = None
        self.cursor_s: Optional[float] = None
        selectable0 = [n for n in self.label_store.labels if n != DEFAULT_OTHER_LABEL]
        self.current_label: str = (selectable0[0] if selectable0 else "")
        self._edit_label: Optional[str] = None
        self._label_chips: dict = {}
        self._undo_stack: List[tuple] = []
        self._drag: Optional[dict] = None
        self._last_ann_render = 0.0
        self.ann_axes = []
        self.session_paths: List[Path] = []
        self._last_ui_update = 0.0

        self._build_ui()
        self._sync_mode_controls()
        self._refresh_sessions()
        self._render_annotation_plot()
        self._update_periodic_ui(force=True)

        self.after(60, self._poll)
        self.after(120, self._live_tick)
        if self.auto_firewall:
            # Give the window time to appear before a possible UAC prompt shows up.
            self.after(350, self._auto_firewall_startup)
        else:
            self._update_fw_label("off" if firewall.is_windows() else "na", DEFAULT_PORT)

    # ================= geometry / scaling helpers =================

    def _get_ui_scale(self) -> float:
        try:
            from customtkinter.windows.widgets.scaling.scaling_tracker import ScalingTracker
            return float(ScalingTracker.get_window_scaling(self)) or 1.0
        except Exception:
            return 1.0

    def _apply_adaptive_geometry(self, scale: float = 1.0) -> None:
        """Pick a window size that fits the current screen (accounting for DPI scaling)."""
        self.update_idletasks()
        logical_w = int(self.winfo_screenwidth() / scale)
        logical_h = int(self.winfo_screenheight() / scale)
        width = min(1400, max(1120, int(logical_w * 0.94)))
        height = min(900, max(700, int(logical_h * 0.92)))
        x = max(0, (logical_w - width) // 2)
        y = max(0, (logical_h - height) // 2)
        self.geometry(f"{width}x{height}+{x}+{y}")
        self.minsize(min(1180, logical_w), min(720, logical_h))

    # ================= UI construction =================

    def _icon(self, name: str, color: str = DARK_TEXT, size: int = 18) -> ctk.CTkImage:
        from .icons import make_icon
        key = (name, color, size)
        img = self._icon_cache.get(key)
        if img is None:
            pil = make_icon(name, color, 64)
            img = ctk.CTkImage(light_image=pil, dark_image=pil, size=(size, size))
            self._icon_cache[key] = img
        return img

    def _attach_tooltip(self, widget, text: str) -> None:
        if not text:
            return
        state = {"win": None}

        def hide(_e=None):
            win = state.get("win")
            if win is not None:
                try:
                    win.destroy()
                except Exception:
                    pass
                state["win"] = None

        def show(_e=None):
            if state["win"] is not None:
                return
            tip = getattr(widget, "_tooltip_text", text) or text
            try:
                x = widget.winfo_rootx() + widget.winfo_width() // 2
                y = widget.winfo_rooty() + widget.winfo_height() + 6
            except Exception:
                return
            try:
                tw = tk.Toplevel(self)
                tw.wm_overrideredirect(True)
                tw.configure(bg="#14213A")
                tk.Label(tw, text=tip, bg="#14213A", fg="#FFFFFF", font=(FONT_UI, 9),
                         padx=7, pady=3, bd=0).pack()
                tw.update_idletasks()
                x = max(4, x - tw.winfo_reqwidth() // 2)
                tw.wm_geometry(f"+{int(x)}+{int(y)}")
                state["win"] = tw
            except Exception:
                hide()

        widget.bind("<Enter>", show, add="+")
        widget.bind("<Leave>", hide, add="+")
        widget.bind("<ButtonPress>", hide, add="+")
        widget.bind("<Destroy>", hide, add="+")

    def _set_tooltip(self, widget, text: str) -> None:
        widget._tooltip_text = text

    def _icon_button(self, parent, icon_name: str, command, tooltip: str = "",
                     kind: str = "secondary", width: int = 34, height: int = 30,
                     icon_size: int = 18) -> ctk.CTkButton:
        styles = {
            "secondary": (C_SECONDARY, C_SECONDARY_HOVER, C_SECONDARY_TEXT),
            "primary": ("#047857", "#065F46", "#FFFFFF"),
            "danger": ("#FEE2E2", "#FECACA", "#B91C1C"),
            "violet": ("#6D28D9", "#5B21B6", "#FFFFFF"),
            "blue": (C_BLUE, C_BLUE_HOVER, "#FFFFFF"),
        }
        fg, hover, fg_text = styles.get(kind, styles["secondary"])
        btn = ctk.CTkButton(
            parent, text="", image=self._icon(icon_name, fg_text, icon_size),
            width=width, height=height, corner_radius=10,
            fg_color=fg, hover_color=hover, command=command,
        )
        self._attach_tooltip(btn, tooltip)
        return btn

    def _set_commit_mode(self, mode: str) -> None:
        if mode == "update":
            self.btn_commit.configure(text="更新标注", image=self._icon("check", "#FFFFFF", 16), compound="left")
        else:
            self.btn_commit.configure(text="添加标注", image=self._icon("plus", "#FFFFFF", 16), compound="left")

    def _side_card(self, parent, title: str) -> ctk.CTkFrame:
        card = ctk.CTkFrame(parent, fg_color=C_PANEL_ALT, corner_radius=14, border_width=1, border_color=C_BORDER)
        card.pack(fill="x", padx=10, pady=(10, 0))
        ctk.CTkLabel(card, text=title, font=self.f_h2, text_color=C_TEXT, anchor="w").pack(fill="x", padx=12, pady=(10, 2))
        return card

    def _build_ui(self) -> None:
        self.grid_columnconfigure(0, weight=1)
        self.grid_rowconfigure(1, weight=1)

        # ---------- header: top-right status icons only ----------
        header = ctk.CTkFrame(self, fg_color="transparent")
        header.grid(row=0, column=0, sticky="ew", padx=16, pady=(8, 0))
        header.grid_columnconfigure(0, weight=1)
        chip_kw = dict(text="", corner_radius=14, height=28, width=34, fg_color=C_PILL)
        self.chip_listen = ctk.CTkLabel(
            header, image=self._icon("broadcast", C_FAINT, 16), **chip_kw,
        )
        self.chip_listen.grid(row=0, column=1, sticky="e", padx=(0, 6))
        self._attach_tooltip(self.chip_listen, "监听 · 关闭")
        self.chip_record = ctk.CTkLabel(
            header, image=self._icon("record", C_FAINT, 16), **chip_kw,
        )
        self.chip_record.grid(row=0, column=2, sticky="e", padx=(0, 6))
        self._attach_tooltip(self.chip_record, "录制 · 关闭")
        self.chip_action = ctk.CTkLabel(
            header, image=self._icon("activity", C_FAINT, 16), **chip_kw,
        )
        self.chip_action.grid(row=0, column=3, sticky="e")
        self._attach_tooltip(self.chip_action, "识别 · 关闭")

        # ---------- main area ----------
        main = ctk.CTkFrame(self, fg_color="transparent")
        main.grid(row=1, column=0, sticky="nsew", padx=14, pady=(2, 2))
        main.grid_columnconfigure(1, weight=1)
        main.grid_rowconfigure(0, weight=1)

        side = ctk.CTkScrollableFrame(
            main, width=330, corner_radius=18, fg_color=C_PANEL, border_width=1,
            border_color=C_BORDER, scrollbar_button_color=C["track"],
            scrollbar_button_hover_color="#CBD8E8",
        )
        side.grid(row=0, column=0, sticky="ns", padx=(0, 12))
        self._build_sidebar(side)

        self.tabview = ctk.CTkTabview(
            main, corner_radius=18, fg_color=C_PANEL, border_width=1, border_color=C_BORDER,
            text_color=C_TEXT, segmented_button_fg_color=C_PILL,
            segmented_button_selected_color="#AFCBFF", segmented_button_selected_hover_color="#9CC0FF",
            segmented_button_unselected_color=C_PILL, segmented_button_unselected_hover_color=C_SECONDARY_HOVER,
            command=self._on_tab_changed,
        )
        self.tabview.grid(row=0, column=1, sticky="nsew")
        tab_live = self.tabview.add("实时监控")
        tab_ann = self.tabview.add("数据标注")
        self._build_live_tab(tab_live)
        self._build_annotation_tab(tab_ann)
        self.tabview.set("实时监控")

        # ---------- status bar ----------
        bar = ctk.CTkFrame(self, fg_color="transparent")
        bar.grid(row=2, column=0, sticky="ew", padx=18, pady=(0, 8))
        self.lbl_status = ctk.CTkLabel(bar, text="就绪", font=self.f_tiny, text_color=C_MUTED, anchor="w")
        self.lbl_status.pack(side="left")
        self.lbl_status_right = ctk.CTkLabel(bar, text="", font=self.f_mono, text_color=C_FAINT, anchor="e")
        self.lbl_status_right.pack(side="right")

    def _build_sidebar(self, side) -> None:
        # --- 接收 ---
        card = self._side_card(side, "接收")
        self.var_mode = tk.StringVar(value=DEFAULT_MODE)
        self.seg_mode = ctk.CTkSegmentedButton(
            card, values=["UDP", "TCP"], variable=self.var_mode, height=30, font=self.f_small,
            selected_color="#AFCBFF", selected_hover_color="#9CC0FF",
            unselected_color=C_PILL, unselected_hover_color=C_SECONDARY_HOVER,
            text_color=C_TEXT, text_color_disabled=C_TEXT, fg_color=C_PILL,
        )
        self.seg_mode.pack(fill="x", padx=12, pady=(4, 8))
        self.seg_mode.set(DEFAULT_MODE)

        row = ctk.CTkFrame(card, fg_color="transparent")
        row.pack(fill="x", padx=12)
        col_host = ctk.CTkFrame(row, fg_color="transparent")
        col_host.pack(side="left", fill="x", expand=True)
        ctk.CTkLabel(col_host, text="监听地址", font=self.f_tiny, text_color=C_MUTED).pack(anchor="w")
        self.ent_host = ctk.CTkEntry(
            col_host, height=32, font=self.f_mono, fg_color=C_INPUT, border_color=C_INPUT_BORDER, text_color=C_TEXT,
        )
        self.ent_host.insert(0, DEFAULT_HOST)
        self.ent_host.pack(fill="x", pady=(2, 0))
        col_port = ctk.CTkFrame(row, fg_color="transparent")
        col_port.pack(side="left", padx=(8, 0))
        ctk.CTkLabel(col_port, text="端口", font=self.f_tiny, text_color=C_MUTED).pack(anchor="w")
        self.ent_port = ctk.CTkEntry(
            col_port, width=78, height=32, font=self.f_mono, fg_color=C_INPUT, border_color=C_INPUT_BORDER, text_color=C_TEXT,
        )
        self.ent_port.insert(0, str(DEFAULT_PORT))
        self.ent_port.pack(pady=(2, 0))

        self.btn_listen = ctk.CTkButton(
            card, text="监听", image=self._icon("broadcast", "#FFFFFF", 18), compound="left",
            height=36, corner_radius=12, font=self.f_h2,
            fg_color=C_BLUE, hover_color=C_BLUE_HOVER, text_color="white", command=self._toggle_listen,
        )
        self.btn_listen.pack(fill="x", padx=12, pady=(10, 6))
        self._attach_tooltip(self.btn_listen, "开始/停止监听")

        try:
            lan_hint = format_lan_hint()
        except Exception:
            lan_hint = "本机 IP：检测失败"
        self.lbl_lan_ip = ctk.CTkLabel(
            card, text=lan_hint, font=self.f_tiny, text_color=C_CYAN, justify="left",
            anchor="w", wraplength=268,
        )
        self.lbl_lan_ip.pack(fill="x", padx=12, pady=(0, 2))
        fw_row = ctk.CTkFrame(card, fg_color="transparent")
        fw_row.pack(fill="x", padx=12, pady=(0, 8))
        self.lbl_fw_status = ctk.CTkLabel(
            fw_row, text="防火墙 检测中…", font=self.f_tiny, text_color=C_FAINT,
            justify="left", anchor="w", wraplength=230,
        )
        self.lbl_fw_status.pack(side="left", fill="x", expand=True)
        self.btn_fw = self._icon_button(
            fw_row, "shield", self._manual_firewall_fix, "放行防火墙端口",
            width=32, height=26, icon_size=15,
        )
        self.btn_fw.pack(side="right")

        # --- 录制 / 识别（监听的两个并列下游，目前互斥）---
        card = self._side_card(side, "录制 / 识别")
        mode_row = ctk.CTkFrame(card, fg_color="transparent")
        mode_row.pack(fill="x", padx=12, pady=(4, 6))
        mode_row.grid_columnconfigure(0, weight=1, uniform="mode")
        mode_row.grid_columnconfigure(1, weight=1, uniform="mode")
        self.btn_record = ctk.CTkButton(
            mode_row, text="录制", image=self._icon("record", "#FFFFFF", 17), compound="left",
            height=34, corner_radius=11, font=self.f_h2, fg_color="#047857",
            hover_color="#065F46", text_color="#FFFFFF", command=self._toggle_record,
        )
        self.btn_record.grid(row=0, column=0, sticky="ew", padx=(0, 4))
        self._attach_tooltip(self.btn_record, "开始录制")
        self.btn_action = ctk.CTkButton(
            mode_row, text="识别", image=self._icon("activity", "#FFFFFF", 17), compound="left",
            height=34, corner_radius=11, font=self.f_h2, fg_color=C_VIOLET,
            hover_color="#5B21B6", text_color="#FFFFFF", command=self._toggle_action_recognition,
        )
        self.btn_action.grid(row=0, column=1, sticky="ew", padx=(4, 0))
        self._attach_tooltip(self.btn_action, "开始动作识别")

        opt_row = ctk.CTkFrame(card, fg_color="transparent")
        opt_row.pack(fill="x", padx=12, pady=(0, 8))
        opt_row.grid_columnconfigure(1, weight=1)
        self.var_autoload = tk.BooleanVar(value=True)
        self.chk_autoload = ctk.CTkCheckBox(
            opt_row, text="自动加载", variable=self.var_autoload,
            font=self.f_tiny, text_color=C_MUTED, checkbox_width=17, checkbox_height=17,
            corner_radius=5, fg_color=C_BLUE, hover_color=C_BLUE_HOVER,
            border_color="#94A3B8", checkmark_color="#FFFFFF",
        )
        self.chk_autoload.grid(row=0, column=0, sticky="w")
        self.btn_event = ctk.CTkButton(
            opt_row, text=self.settings.event_hotkey,
            image=self._icon("flag", C_SECONDARY_TEXT, 14), compound="left",
            height=28, corner_radius=9, font=self.f_tiny, fg_color=C_SECONDARY,
            hover_color=C_SECONDARY_HOVER, text_color=C_SECONDARY_TEXT, command=self._mark_event,
        )
        self.btn_event.grid(row=0, column=1, sticky="ew", padx=(6, 4))
        self._attach_tooltip(self.btn_event, "标记事件（录制时可用）")
        self.btn_hotkey = self._icon_button(
            opt_row, "keyboard", self._toggle_capture_hotkey, "设置事件快捷键",
            width=30, height=28, icon_size=15,
        )
        self.btn_hotkey.grid(row=0, column=2, sticky="e")

        # --- 动作识别（仅识别开启时显示，位于会话上方）---
        self.card_action = self._side_card(side, "动作识别")
        ring_area = ctk.CTkFrame(self.card_action, fg_color="transparent")
        ring_area.pack(fill="x", padx=8, pady=(2, 8))
        ring_area.grid_columnconfigure(0, weight=1)

        # Left: category list (color dot + label + percent)
        list_frame = ctk.CTkFrame(ring_area, fg_color="transparent")
        list_frame.grid(row=0, column=0, sticky="w", padx=(8, 6), pady=10)
        name_width = max(48, min(120, 12 * max((len(str(n)) for n in self.action_classes), default=2)))
        self.action_legend: dict = {}
        for name in self.action_classes:
            color = self.action_colors.get(name, C_MUTED)
            text_color = self.action_text_colors.get(name, C_SECONDARY_TEXT)
            row = ctk.CTkFrame(list_frame, fg_color="transparent")
            row.pack(fill="x", pady=2)
            ctk.CTkLabel(
                row, text="●", font=self.f_tiny, text_color=color, width=12, anchor="w",
            ).pack(side="left")
            ctk.CTkLabel(
                row, text=name, font=self.f_small, text_color=text_color,
                width=name_width, anchor="w",
            ).pack(side="left", padx=(2, 0))
            pct = ctk.CTkLabel(
                row, text="0%", font=self.f_mono, text_color=text_color, width=36, anchor="e",
            )
            pct.pack(side="right")
            self.action_legend[name] = {"pct": pct, "color": color}

        # Right: one multi-segment ring, centered current action + confidence
        ring_px = max(94, int(round(116 * self.ui_scale)))
        ring_w = max(6, int(round(8 * self.ui_scale)))
        self.donut = DonutGauge(
            ring_area, size=ring_px, ring_width=ring_w, bg=C_PANEL_ALT, track=C_PILL,
            name_font=self.f_donut_name, conf_font=self.f_donut_conf,
            segments=len(self.action_classes),
        )
        self.donut.grid(row=0, column=1, sticky="e", padx=(0, 8), pady=2)
        self.card_action.pack_forget()
        self._action_card_visible = False

        # --- 会话 ---
        self.card_sessions = self._side_card(side, "会话")
        card = self.card_sessions
        self.session_list = tk.Listbox(
            card, height=7, bg="#FFFFFF", fg="#1E293B", selectbackground="#DBEAFE",
            selectforeground="#1D4ED8", highlightthickness=1, highlightbackground=C_BORDER,
            highlightcolor=C_BLUE, borderwidth=0, activestyle="none",
            font=(FONT_UI, 10), exportselection=False,
        )
        self.session_list.pack(fill="x", padx=12, pady=(4, 6))
        self.session_list.bind("<Double-Button-1>", lambda _e: self._open_selected_session())
        self.session_list.bind("<Delete>", lambda _e: self._delete_selected_session())
        btn_row = ctk.CTkFrame(card, fg_color="transparent")
        btn_row.pack(fill="x", padx=12)
        self.btn_refresh = self._icon_button(btn_row, "refresh", self._refresh_sessions, "刷新会话列表")
        self.btn_refresh.pack(side="left", fill="x", expand=True)
        self.btn_open_sel = self._icon_button(btn_row, "folder", self._open_selected_session, "加载选中会话")
        self.btn_open_sel.pack(side="left", fill="x", expand=True, padx=(6, 0))
        self.btn_delete_session = self._icon_button(
            btn_row, "trash", self._delete_selected_session, "删除选中会话（Del）", kind="danger",
        )
        self.btn_delete_session.pack(side="left", fill="x", expand=True, padx=(6, 0))
        self.btn_open_csv = ctk.CTkButton(
            card, text="打开 CSV", image=self._icon("file", C_SECONDARY_TEXT, 15), compound="left",
            height=32, corner_radius=10, font=self.f_small,
            fg_color=C_SECONDARY, hover_color=C_SECONDARY_HOVER, text_color=C_SECONDARY_TEXT,
            command=self._open_csv_dialog,
        )
        self.btn_open_csv.pack(fill="x", padx=12, pady=(8, 10))

    # ---------------- live tab ----------------
    def _build_live_tab(self, tab) -> None:
        tab.grid_columnconfigure(0, weight=1)
        tab.grid_rowconfigure(1, weight=1)

        # --- compact live stats strip ---
        stats = ctk.CTkFrame(
            tab, fg_color=C_PANEL_ALT, corner_radius=12, border_width=1, border_color=C_BORDER,
        )
        stats.grid(row=0, column=0, sticky="ew", padx=10, pady=(6, 8))
        specs = [
            ("mag", "|a| (g)", C_CYAN), ("x", "X (g)", C_CYAN), ("y", "Y (g)", C_GREEN),
            ("z", "Z (g)", C_VIOLET), ("hz", "速率", C_AMBER), ("n", "样本", C_MUTED),
        ]
        self.live_stat_values = {}
        for i, (key, title, color) in enumerate(specs):
            stats.grid_columnconfigure(i, weight=1, uniform="stat")
            cell = ctk.CTkFrame(stats, fg_color="transparent")
            cell.grid(row=0, column=i, sticky="ew", padx=(12 if i == 0 else 8, 0), pady=5)
            ctk.CTkLabel(
                cell, text=title, font=self.f_tiny, text_color=color, anchor="w",
            ).pack(fill="x")
            initial = "0.0 Hz" if key == "hz" else ("0" if key == "n" else "0.00")
            val = ctk.CTkLabel(
                cell, text=initial, font=self.f_mono_mid, text_color=C_TEXT, anchor="w",
            )
            val.pack(fill="x")
            self.live_stat_values[key] = val

        # --- waveform plot ---
        plot_card = ctk.CTkFrame(
            tab, fg_color=C_PLOT_BG, corner_radius=14, border_width=1, border_color=C_BORDER,
        )
        plot_card.grid(row=1, column=0, sticky="nsew", padx=10, pady=(0, 10))
        self.live_plot_card = plot_card
        self.live_fig = Figure(figsize=(8, 4.4), dpi=self.fig_dpi, facecolor=C_PLOT_BG)
        self.live_axes = list(self.live_fig.subplots(3, 1, sharex=True))
        self.live_fig.subplots_adjust(left=0.065, right=0.985, top=0.965, bottom=0.11, hspace=0.28)
        self.live_lines = []
        for ax, name, color in zip(self.live_axes, ["X", "Y", "Z"], [C_CYAN, C_GREEN, C_VIOLET]):
            self._style_axis(ax, f"{name} (g)", color)
            (line,) = ax.plot([], [], color=color, linewidth=1.25, antialiased=True)
            self.live_lines.append(line)
            ax.set_ylim(-1.0, 1.0)
            ax.set_yticks([-1.0, 0.0, 1.0])
            ax.set_yticklabels(["-1.00", "0", "1.00"], fontsize=7.5)
        self.live_axes[-1].set_xlabel("时间 (s)", fontsize=8.5, color=C_MUTED, labelpad=2)
        self.live_axes[-1].set_xlim(-LIVE_WINDOW_S, 0.0)
        self.live_canvas = FigureCanvasTkAgg(self.live_fig, master=plot_card)
        self.live_canvas_widget = self.live_canvas.get_tk_widget()
        self.live_canvas_widget.pack(fill="both", expand=True, padx=6, pady=6)
        self.live_canvas.draw_idle()

    # ---------------- annotation tab ----------------
    def _build_annotation_tab(self, tab) -> None:
        tab.grid_columnconfigure(0, weight=1)
        tab.grid_rowconfigure(1, weight=1)

        bar = ctk.CTkFrame(tab, fg_color="transparent")
        bar.grid(row=0, column=0, sticky="ew", padx=10, pady=(4, 4))

        # row 1: session info + note + actions
        row1 = ctk.CTkFrame(bar, fg_color="transparent")
        row1.pack(fill="x")
        self.lbl_session_info = ctk.CTkLabel(
            row1, text="未加载数据", font=self.f_small, text_color=C_MUTED, anchor="w",
        )
        self.lbl_session_info.pack(side="left", fill="x", expand=True)
        self.btn_export = self._icon_button(
            row1, "download", self._export_annotations, "导出标注（自动补全其他）",
            kind="violet", width=34, height=30, icon_size=17,
        )
        self.btn_export.pack(side="right", padx=(6, 0))
        self._icon_button(row1, "clear_all", self._clear_annotations, "清空全部标注").pack(side="right", padx=(6, 0))
        self._icon_button(row1, "trash", self._delete_selected_annotation, "删除选中标注 (Del)", kind="danger").pack(side="right", padx=(6, 0))
        self._icon_button(row1, "undo", self._undo, "撤销 (Ctrl+Z)").pack(side="right", padx=(6, 0))
        self._icon_button(row1, "fit", self._reset_view, "全览 (0)").pack(side="right", padx=(6, 0))
        self.ent_note = ctk.CTkEntry(
            row1, width=148, height=30, font=self.f_small, fg_color=C_INPUT,
            border_color=C_INPUT_BORDER, text_color=C_TEXT, placeholder_text="备注",
            placeholder_text_color=C_FAINT,
        )
        self.ent_note.pack(side="right", padx=(0, 6))
        self.ent_note.bind("<Return>", lambda _e: self._commit_add_or_update())

        # row 2: label chips + selection readout + bounds + primary button
        row2 = ctk.CTkFrame(bar, fg_color="transparent")
        row2.pack(fill="x", pady=(8, 0))
        self.label_bar = ctk.CTkFrame(row2, fg_color="transparent")
        self.label_bar.pack(side="left")
        self.btn_add_label = self._icon_button(
            row2, "plus", self._add_label_dialog, "新增标签", width=32, height=30, icon_size=16,
        )
        self.btn_add_label.pack(side="left", padx=(4, 0))

        right = ctk.CTkFrame(row2, fg_color="transparent")
        right.pack(side="right")
        self.btn_commit = ctk.CTkButton(
            right, text="添加标注", image=self._icon("plus", "#FFFFFF", 16), compound="left",
            width=102, height=30, corner_radius=10, font=self.f_small,
            fg_color="#047857", hover_color="#065F46", text_color="white",
            command=self._commit_add_or_update,
        )
        self.btn_commit.pack(side="right", padx=(8, 0))
        self.ent_end = self._inline_entry(right, 68)
        ctk.CTkLabel(right, text="终", font=self.f_tiny, text_color=C_MUTED).pack(side="right", padx=(6, 2))
        self.ent_start = self._inline_entry(right, 68)
        ctk.CTkLabel(right, text="起", font=self.f_tiny, text_color=C_MUTED).pack(side="right", padx=(8, 2))
        self.lbl_selection = ctk.CTkLabel(right, text="选区 —", font=self.f_tiny, text_color=C_FAINT, anchor="e")
        self.lbl_selection.pack(side="right", padx=(0, 6))
        for ent in (self.ent_start, self.ent_end):
            ent.bind("<Return>", lambda _ev: self._commit_add_or_update())
            ent.bind("<FocusOut>", lambda _ev: self._selection_from_entries())

        self._rebuild_label_chips()

        # plot
        ann_plot = ctk.CTkFrame(tab, fg_color=C_PLOT_BG, corner_radius=14, border_width=1, border_color=C_BORDER)
        ann_plot.grid(row=1, column=0, sticky="nsew", padx=10, pady=(0, 6))
        ann_plot.grid_rowconfigure(0, weight=1)
        ann_plot.grid_columnconfigure(0, weight=1)
        self.ann_fig = Figure(figsize=(8, 4.2), dpi=self.fig_dpi, facecolor=C_PLOT_BG)
        self.ann_canvas = FigureCanvasTkAgg(self.ann_fig, master=ann_plot)
        self.ann_canvas_widget = self.ann_canvas.get_tk_widget()
        self.ann_canvas_widget.grid(row=0, column=0, sticky="nsew", padx=6, pady=6)
        self.ann_canvas.mpl_connect("button_press_event", self._on_ann_press)
        self.ann_canvas.mpl_connect("motion_notify_event", self._on_ann_motion)
        self.ann_canvas.mpl_connect("button_release_event", self._on_ann_release)
        w = self.ann_canvas_widget
        w.bind("<MouseWheel>", self._on_ann_wheel)
        w.bind("<Button-4>", self._on_ann_wheel)
        w.bind("<Button-5>", self._on_ann_wheel)
        w.bind("<Return>", lambda _e: self._commit_add_or_update())
        w.bind("<Delete>", lambda _e: self._delete_selected_annotation())
        w.bind("<BackSpace>", lambda _e: self._delete_selected_annotation())
        w.bind("<Escape>", lambda _e: self._clear_selection())
        w.bind("0", lambda _e: self._reset_view())
        for i in range(1, 10):
            w.bind(str(i), lambda _e, idx=i - 1: self._select_label_by_index(idx))

        # annotation table
        list_card = ctk.CTkFrame(tab, fg_color=C_PLOT_BG, corner_radius=14, border_width=1, border_color=C_BORDER, height=150)
        list_card.grid(row=2, column=0, sticky="ew", padx=10, pady=(0, 4))
        list_card.grid_propagate(False)
        list_card.grid_columnconfigure(0, weight=1)
        list_card.grid_rowconfigure(0, weight=1)
        style = ttk.Style()
        try:
            style.theme_use("clam")
        except tk.TclError:
            pass
        style.configure(
            "Ann.Treeview", background="#FFFFFF", fieldbackground="#FFFFFF", foreground="#1E293B",
            rowheight=24, bordercolor=C_BORDER, font=(FONT_UI, 9), borderwidth=0,
        )
        style.configure(
            "Ann.Treeview.Heading", background="#EEF4FB", foreground="#334155",
            relief="flat", font=(FONT_UI, 9, "bold"), borderwidth=0,
        )
        style.map("Ann.Treeview", background=[("selected", "#DBEAFE")], foreground=[("selected", "#1D4ED8")])
        style.configure(
            "Ann.Vertical.TScrollbar", background="#D6E1F0", troughcolor="#F5F9FE",
            bordercolor="#F5F9FE", arrowcolor="#5B6E8C",
        )
        cols = ("idx", "start", "end", "dur", "label", "note")
        self.ann_tree = ttk.Treeview(list_card, columns=cols, show="headings", style="Ann.Treeview", height=5, selectmode="browse")
        headings = {"idx": ("#", 40), "start": ("开始 (s)", 84), "end": ("结束 (s)", 84), "dur": ("时长 (s)", 78), "label": ("标签", 96), "note": ("备注", 320)}
        for key in cols:
            text, width = headings[key]
            self.ann_tree.heading(key, text=text, anchor="w" if key in ("label", "note") else "center")
            self.ann_tree.column(key, width=width, anchor="w" if key in ("label", "note") else "center", stretch=(key == "note"))
        self.ann_tree.grid(row=0, column=0, sticky="nsew", padx=(10, 0), pady=8)
        ann_scroll = ttk.Scrollbar(list_card, orient="vertical", command=self.ann_tree.yview, style="Ann.Vertical.TScrollbar")
        self.ann_tree.configure(yscrollcommand=ann_scroll.set)
        ann_scroll.grid(row=0, column=1, sticky="ns", padx=(0, 8), pady=8)
        self.ann_tree.bind("<<TreeviewSelect>>", self._on_tree_select)
        self.ann_tree.bind("<Delete>", lambda _e: self._delete_selected_annotation())
        self.ann_tree.bind("<BackSpace>", lambda _e: self._delete_selected_annotation())
        self.ann_tree.bind("<Double-1>", lambda _e: self._zoom_to_selected_annotation())
        self.bind("<Control-z>", lambda _e: self._undo())
        self.bind("<Control-Z>", lambda _e: self._undo())
        # global key handler: user-bindable event hotkey + key capture for rebinding
        self.bind("<KeyPress>", self._on_event_key)

        # footer hint + hover readout
        foot = ctk.CTkFrame(tab, fg_color="transparent")
        foot.grid(row=3, column=0, sticky="ew", padx=14, pady=(0, 6))
        ctk.CTkLabel(
            foot,
            text="拖拽选区 · 拖边缘调整 · 点击标注编辑 · 滚轮缩放 · 右键平移 · Enter 确认 · Del 删除 · Ctrl+Z 撤销",
            font=self.f_tiny, text_color=C_FAINT, anchor="w",
        ).pack(side="left")
        self.lbl_cursor_info = ctk.CTkLabel(foot, text="", font=self.f_tiny, text_color=C_MUTED, anchor="e")
        self.lbl_cursor_info.pack(side="right")

    def _inline_entry(self, parent, width: int) -> ctk.CTkEntry:
        ent = ctk.CTkEntry(parent, width=width, height=30, font=self.f_mono, fg_color=C_INPUT, border_color=C_INPUT_BORDER, text_color=C_TEXT)
        ent.pack(side="right")
        return ent

    def _style_axis(self, ax, ylabel: str, color: str) -> None:
        ax.set_facecolor(C_PLOT_BG)
        ax.grid(True, color=C_PLOT_GRID, linewidth=0.7, alpha=1.0)
        ax.set_axisbelow(True)
        for spine in ax.spines.values():
            spine.set_color(C_PLOT_SPINE)
        ax.tick_params(colors=C_MUTED, labelsize=8, length=3)
        ax.set_ylabel(ylabel, fontsize=8.5, color=color, labelpad=4)

    # ================= firewall helpers =================

    def _port_from_entry(self) -> int:
        try:
            p = int(self.ent_port.get().strip())
        except Exception:
            return DEFAULT_PORT
        return p if 1 <= p <= 65535 else DEFAULT_PORT

    def _auto_firewall_startup(self) -> None:
        self._start_firewall_ensure(self._port_from_entry(), manual=False)

    def _manual_firewall_fix(self) -> None:
        self._start_firewall_ensure(self._port_from_entry(), manual=True)

    def _update_fw_label(self, state: str, port: int) -> None:
        if state == "checking":
            text, color = f"防火墙 检测 {port}…", C_MUTED
        elif state == "prompt":
            text, color = "防火墙 等待授权…", C_AMBER
        elif state == "ok":
            text, color = f"防火墙 已放行 {port}", C_GREEN
        elif state == "na":
            text, color = "防火墙 无需设置", C_MUTED
        elif state == "off":
            text, color = "防火墙 已关闭", C_AMBER
        else:
            text, color = "防火墙 未放行", C_RED
        try:
            self.lbl_fw_status.configure(text=text, text_color=color)
        except Exception:
            pass

    def _set_fw_button_busy(self, busy: bool) -> None:
        try:
            self.btn_fw.configure(state="disabled" if busy else "normal")
        except Exception:
            pass

    def _start_firewall_ensure(self, port: int, manual: bool = False) -> None:
        if not firewall.is_windows():
            self._update_fw_label("na", port)
            return
        if self._fw_busy_port is not None:
            return
        if not manual and port in self._fw_checked_ports:
            return
        self._fw_busy_port = port
        self._set_fw_button_busy(True)
        self._update_fw_label("checking", port)

        def worker() -> None:
            try:
                if firewall.rules_present(port):
                    self._fw_events.put(("done", port, True))
                    return
                self._fw_events.put(("status", port, "prompt"))
                ok = firewall.ensure_rules(port)
                self._fw_events.put(("done", port, bool(ok)))
            except Exception:
                self._fw_events.put(("done", port, False))

        threading.Thread(target=worker, daemon=True, name="firewall-ensure").start()

    def _drain_firewall_events(self) -> None:
        while True:
            try:
                ev = self._fw_events.get_nowait()
            except queue.Empty:
                break
            if ev[0] == "status":
                self._update_fw_label(ev[2], ev[1])
            elif ev[0] == "done":
                _, port, ok = ev
                self._fw_busy_port = None
                self._fw_checked_ports.add(port)
                self._set_fw_button_busy(False)
                self._update_fw_label("ok" if ok else "fail", port)
                if ok:
                    self._set_status(f"防火墙已放行 TCP/UDP {port}")
                else:
                    self._set_status("防火墙未放行：请在 UAC 弹窗点「是」，或点「放行」重试")

    # ================= auxiliary recording events =================

    def _on_event_key(self, event=None):
        if self._capturing_hotkey:
            keysym = getattr(event, "keysym", "")
            if keysym == "Escape":
                self._cancel_capture_hotkey("已取消改键")
                return "break"
            combo = format_hotkey(keysym, getattr(event, "state", 0))
            if combo is None:
                return "break"  # pure modifier key: keep waiting
            self._apply_event_hotkey(combo)
            return "break"
        w = self.focus_get()
        if isinstance(w, (tk.Entry, tk.Text)):
            return None
        combo = format_hotkey(getattr(event, "keysym", None), getattr(event, "state", 0))
        if combo is not None and combo == self.settings.event_hotkey:
            self._mark_event()
            return "break"
        return None

    def _toggle_capture_hotkey(self) -> None:
        if self._capturing_hotkey:
            self._cancel_capture_hotkey("已取消改键")
            return
        self._capturing_hotkey = True
        self._capture_token += 1
        token = self._capture_token
        try:
            self.focus_set()
        except Exception:
            pass
        self._sync_mode_controls()
        self._set_status("按下新的快捷键（可带 Ctrl / Shift / Alt 组合），Esc 取消")

        def timeout() -> None:
            if self._capturing_hotkey and token == self._capture_token:
                self._cancel_capture_hotkey("改键超时，已取消")

        self.after(6000, timeout)

    def _cancel_capture_hotkey(self, status_text: str = "已取消改键") -> None:
        if not self._capturing_hotkey:
            return
        self._capturing_hotkey = False
        self._capture_token += 1
        self._sync_mode_controls()
        self._set_status(status_text)

    def _apply_event_hotkey(self, combo: str) -> None:
        self._capturing_hotkey = False
        self._capture_token += 1
        combo = self.settings.set_event_hotkey(combo)
        self._sync_mode_controls()
        self._set_status(f"事件快捷键已设为 {combo}")

    def _mark_event(self) -> None:
        rec = self.recorder
        if rec is None or not rec.active:
            self._set_status("录制中才能标记事件（按 E）")
            return
        if rec.sample_count <= 0 or self.last_sample is None or rec.first_time_ms is None:
            self._set_status("等待首个数据样本后再标记事件")
            return
        now_ms = int(time.time() * 1000)
        delta = max(0, min(500, now_ms - int(self.last_sample.host_time_ms)))
        event_ms = int(self.last_sample.device_time_ms) + delta
        marker = rec.add_event(event_ms, rec.sample_count - 1, "事件")
        if marker is None:
            return
        rel = (marker.time_ms - rec.first_time_ms) / 1000.0
        self._set_status(f"已标记事件 #{rec.event_count} @ {rel:.2f} s（仅辅助标注，不参与导出）")
        self._update_periodic_ui(force=True)

    # ================= receiver / recording =================

    def _set_status(self, text: str) -> None:
        self.lbl_status.configure(text=text)

    # ================= action recognition (display only) =================

    def _action_running(self) -> bool:
        worker = self.action_worker
        return worker is not None and worker.running

    def _style_chip(self, chip, icon_name: str, active: bool, active_bg: str,
                    active_fg: str, label: str) -> None:
        chip.configure(
            image=self._icon(icon_name, active_fg if active else C_FAINT, 16),
            fg_color=active_bg if active else C_PILL,
        )
        self._set_tooltip(chip, f"{label} · {'开启' if active else '关闭'}")

    def _configure_mode_button(self, btn, text: str, icon_name: str, enabled: bool,
                               kind: str, tooltip: str) -> None:
        styles = {
            "record": ("#047857", "#065F46"),
            "action": (C_VIOLET, "#5B21B6"),
            "stop": ("#DC2626", "#B91C1C"),
            "disabled": (C_SECONDARY, C_SECONDARY),
        }
        fg, hover = styles.get(kind, styles["disabled"])
        btn.configure(
            state="normal" if enabled else "disabled",
            text=text,
            image=self._icon(icon_name, "#FFFFFF" if enabled else C_FAINT, 17),
            compound="left",
            fg_color=fg, hover_color=hover,
            text_color="#FFFFFF", text_color_disabled=C_FAINT,
        )
        self._set_tooltip(btn, tooltip)

    def _sync_mode_controls(self) -> None:
        listening = bool(self.receiver.running)
        recording = self.recorder is not None and self.recorder.active
        recognizing = self._action_running()
        model_ok = self.action_model is not None

        if listening:
            self.btn_listen.configure(
                text="停止", image=self._icon("stop", "#FFFFFF", 18),
                fg_color="#DC2626", hover_color="#B91C1C",
            )
            self._set_tooltip(self.btn_listen, "停止监听（同时停止录制/识别）")
        else:
            self.btn_listen.configure(
                text="监听", image=self._icon("broadcast", "#FFFFFF", 18),
                fg_color=C_BLUE, hover_color=C_BLUE_HOVER,
            )
            self._set_tooltip(self.btn_listen, "开始监听")
        input_state = "disabled" if listening else "normal"
        for widget in (self.seg_mode, self.ent_host, self.ent_port):
            try:
                widget.configure(state=input_state)
            except Exception:
                pass

        if recording:
            self._configure_mode_button(
                self.btn_record, "停止录制", "stop", True, "stop", "停止录制"
            )
        elif not listening:
            self._configure_mode_button(
                self.btn_record, "录制", "record", False, "disabled", "先开始监听"
            )
        elif recognizing:
            self._configure_mode_button(
                self.btn_record, "录制", "record", False, "disabled", "识别中不可用"
            )
        else:
            self._configure_mode_button(
                self.btn_record, "录制", "record", True, "record", "开始录制"
            )

        if recognizing:
            self._configure_mode_button(
                self.btn_action, "停止识别", "stop", True, "stop", "停止动作识别"
            )
        elif not model_ok:
            self._configure_mode_button(
                self.btn_action, "识别", "activity", False, "disabled", "模型未加载"
            )
        elif not listening:
            self._configure_mode_button(
                self.btn_action, "识别", "activity", False, "disabled", "先开始监听"
            )
        elif recording:
            self._configure_mode_button(
                self.btn_action, "识别", "activity", False, "disabled", "录制中不可用"
            )
        else:
            self._configure_mode_button(
                self.btn_action, "识别", "activity", True, "action", "开始动作识别"
            )

        # Recording-only options are disabled while recognizing.
        try:
            self.chk_autoload.configure(state="disabled" if recognizing else "normal")
        except Exception:
            pass
        hotkey_enabled = not recognizing
        self.btn_hotkey.configure(
            state="normal" if hotkey_enabled else "disabled",
            fg_color=C_SECONDARY, hover_color=C_SECONDARY_HOVER,
            image=self._icon("keyboard", C_SECONDARY_TEXT if hotkey_enabled else C_FAINT, 15),
        )
        self._set_tooltip(self.btn_hotkey, "设置事件快捷键" if hotkey_enabled else "识别中不可用")
        event_enabled = recording and not recognizing and not self._capturing_hotkey
        event_text = "按键…" if self._capturing_hotkey else self.settings.event_hotkey
        if event_enabled:
            self.btn_event.configure(
                state="normal", text=event_text,
                image=self._icon("flag", C_SECONDARY_TEXT, 14), compound="left",
                fg_color=C_SECONDARY, hover_color=C_SECONDARY_HOVER,
                text_color=C_SECONDARY_TEXT, text_color_disabled=C_FAINT,
            )
            self._set_tooltip(self.btn_event, "标记事件（当前快捷键）")
        else:
            self.btn_event.configure(
                state="disabled", text=event_text,
                image=self._icon("flag", C_FAINT, 14), compound="left",
                fg_color=C_SECONDARY, hover_color=C_SECONDARY,
                text_color_disabled=C_FAINT,
            )
            self._set_tooltip(self.btn_event, "识别中不可用" if recognizing else "录制中可用")

        if recognizing and not self._action_card_visible:
            self.card_action.pack(fill="x", padx=10, pady=(10, 0), before=self.card_sessions)
            self._action_card_visible = True
        elif not recognizing and self._action_card_visible:
            self.card_action.pack_forget()
            self._action_card_visible = False

        self._style_chip(self.chip_listen, "broadcast", listening, "#DBEAFE", "#1D4ED8", "监听")
        self._style_chip(self.chip_record, "record", recording, "#FEE2E2", "#B91C1C", "录制")
        self._style_chip(self.chip_action, "activity", recognizing, "#EDE9FE", "#6D28D9", "识别")

    def _set_action_display(self, state: str, pred: Optional[ActionPrediction] = None) -> None:
        colors = [self.action_colors.get(n, C_MUTED) for n in self.action_classes]
        if state == "active" and pred is not None:
            n = len(self.action_classes)
            raw = [
                max(0.0, float(pred.probabilities[i])) if i < len(pred.probabilities) else 0.0
                for i in range(n)
            ]
            total = sum(raw)
            probs = [p / total for p in raw] if total > 0 else [0.0] * n
            pct_ints = normalized_percentages(probs)
            label_idx = int(pred.label_index) if 0 <= int(pred.label_index) < n else 0
            if total > 0 and n:
                label_idx = int(max(range(n), key=lambda i: probs[i]))
            text_color = self.action_text_colors.get(pred.label, C_TEXT)
            self.donut.set_state(
                probs, colors, pred.label, text_color, f"{pct_ints[label_idx]}%", True,
            )
            for i, name in enumerate(self.action_classes):
                entry = self.action_legend.get(name)
                if entry is not None:
                    entry["pct"].configure(text=f"{pct_ints[i]}%")
            return
        # inactive / waiting / reset
        self.donut.set_state(
            [], colors, "…" if state == "waiting" else "—",
            C_MUTED if state == "waiting" else C_FAINT, "", False,
        )
        for name in self.action_classes:
            entry = self.action_legend.get(name)
            if entry is not None:
                entry["pct"].configure(text="–" if state == "waiting" else "0%")

    def _update_action_display(self) -> None:
        worker = self.action_worker
        if worker is None:
            return
        seq, pred = worker.snapshot()
        if pred is not None and seq != self._action_display_seq:
            self._action_display_seq = seq
            self._set_action_display("active", pred)

    def _toggle_action_recognition(self) -> None:
        if self._action_running():
            self._stop_action_recognition()
            return
        if not self.receiver.running:
            self._set_status("先开始监听")
            return
        if self.recorder is not None and self.recorder.active:
            self._set_status("录制中不能开启识别")
            return
        if self.action_model is None:
            self._set_status("动作识别模型未加载")
            return
        if self._capturing_hotkey:
            self._cancel_capture_hotkey("已取消改键")
        worker = ActionWorker(self.action_model)
        worker.start()
        self.action_worker = worker
        self._action_display_seq = -1
        self._set_action_display("waiting")
        self._sync_mode_controls()
        self._set_status("动作识别已开启")

    def _stop_action_recognition(self, status_text: Optional[str] = "已停止识别") -> None:
        worker = self.action_worker
        self.action_worker = None
        if worker is not None:
            worker.stop()
        self._action_display_seq = -1
        self._set_action_display("off")
        self._sync_mode_controls()
        if status_text is not None:
            self._set_status(status_text)

    # ================= receiver / recording =================

    def _set_status(self, text: str) -> None:
        self.lbl_status.configure(text=text)

    def _toggle_listen(self) -> None:
        if self.receiver.running:
            if self.recorder is not None and self.recorder.active:
                self._stop_recording(autoload=False)
            if self._action_running():
                self._stop_action_recognition(status_text=None)
            self.receiver.stop()
            self._sync_mode_controls()
            self._set_status("已停止监听")
            self._update_periodic_ui(force=True)
            return
        try:
            port = int(self.ent_port.get().strip())
        except ValueError:
            self._set_status("端口无效：请输入 1–65535")
            return
        if not (1 <= port <= 65535):
            self._set_status("端口无效：请输入 1–65535")
            return
        mode = self.var_mode.get().upper()
        host = self.ent_host.get().strip() or "0.0.0.0"
        self.receiver.configure(mode, host, port)
        if not self.receiver.start():
            messagebox.showerror("监听失败", self.receiver.last_error or "无法绑定监听地址")
            return
        self.parser.reset()
        self._clear_live()
        self._action_display_seq = -1
        self._set_action_display("off")
        self.last_chunk_wall = 0.0
        self._sync_mode_controls()
        bound_host, bound_port = self.receiver.bound_address()
        self._set_status(f"开始监听 {mode} {bound_host}:{bound_port}")
        self._start_firewall_ensure(port, manual=False)
        self._update_periodic_ui(force=True)

    def _clear_live(self) -> None:
        self.live_t.clear()
        self.live_x.clear()
        self.live_y.clear()
        self.live_z.clear()
        self.hz_times.clear()
        self.live_origin_ms = None
        self.last_sample = None
        self.live_dirty = True

    def _toggle_record(self) -> None:
        if self.recorder is not None and self.recorder.active:
            self._stop_recording()
            return
        if not self.receiver.running:
            self._set_status("先开始监听")
            return
        if self._action_running():
            self._set_status("识别中不能开启录制")
            return
        if self._capturing_hotkey:
            self._cancel_capture_hotkey("已取消改键")
        rec = SessionRecorder(SESSIONS_DIR, self.receiver.mode, self.receiver.host, self.receiver.port)
        try:
            folder = rec.start()
        except OSError as exc:
            messagebox.showerror("录制失败", f"无法创建会话文件: {exc}")
            return
        self.recorder = rec
        self._sync_mode_controls()
        self._set_status(f"开始录制 → {folder.name}")
        self._update_periodic_ui(force=True)

    def _stop_recording(self, autoload: Optional[bool] = None) -> None:
        rec = self.recorder
        if rec is None or not rec.active:
            return
        folder = rec.stop()
        self.recorder = None
        self._sync_mode_controls()
        self._refresh_sessions()
        if folder is not None:
            self.last_saved_dir = folder
            meta = folder / "raw.csv"
            self._set_status(f"录制完成 → {folder.name}")
            do_load = self.var_autoload.get() if autoload is None else autoload
            if do_load and meta.exists():
                self._load_session(meta, switch=True)
        self._update_periodic_ui(force=True)

    def _unload_session(self) -> None:
        self.session = None
        self.annotations = []
        self.selected_ann_index = None
        self.sel_range = None
        self.view_xlim = None
        self.cursor_s = None
        self._edit_label = None
        self._undo_stack.clear()
        self._drag = None
        self.ent_note.delete(0, "end")
        self._set_commit_mode("add")
        self._sync_entries_from_selection()
        self._update_selection_label()
        self._apply_chip_styles()
        self.lbl_session_info.configure(text="未加载数据")
        self.lbl_cursor_info.configure(text="")
        self._refresh_annotation_tree()
        self._render_annotation_plot()

    def _delete_selected_session(self) -> None:
        sel = self.session_list.curselection()
        if not sel:
            self._set_status("请先选择要删除的会话")
            return
        idx = int(sel[0])
        if not (0 <= idx < len(self.session_paths)):
            return
        folder = self.session_paths[idx]
        if self.recorder is not None and self.recorder.active and self.recorder.session_dir == folder:
            self._set_status("正在录制的会话不能删除")
            return
        if not messagebox.askyesno(
            "删除会话",
            f"确定删除会话 {folder.name} 吗？\n该目录下的 raw.csv / meta.json / events.csv / annotations.csv 都会被删除，且无法撤销。",
        ):
            return
        if self.session is not None and self.session.csv_path.parent == folder:
            self._unload_session()
        try:
            shutil.rmtree(folder)
        except OSError as exc:
            messagebox.showerror("删除失败", str(exc))
            return
        if self.last_saved_dir == folder:
            self.last_saved_dir = None
        self._refresh_sessions()
        self._set_status(f"已删除会话 {folder.name}")

    def _refresh_sessions(self) -> None:
        self.session_paths = list_sessions(SESSIONS_DIR)
        self.session_list.delete(0, "end")
        for p in self.session_paths:
            self.session_list.insert("end", p.name)

    def _open_selected_session(self) -> None:
        sel = self.session_list.curselection()
        if not sel:
            self._set_status("请先选择一个会话")
            return
        idx = int(sel[0])
        if 0 <= idx < len(self.session_paths):
            raw = self.session_paths[idx] / "raw.csv"
            if raw.exists():
                self._load_session(raw, switch=True)

    def _open_csv_dialog(self) -> None:
        path = filedialog.askopenfilename(
            title="打开 CSV 数据文件",
            filetypes=[("CSV 文件", "*.csv"), ("所有文件", "*.*")],
        )
        if path:
            self._load_session(Path(path), switch=True)

    # ================= polling / live view =================

    def _poll(self) -> None:
        try:
            self._drain_firewall_events()
            chunks = self.receiver.drain(400)
            samples: List[Sample] = []
            for data, _addr in chunks:
                self.last_chunk_wall = time.time()
                samples.extend(self.parser.feed(data))
            if samples:
                now_ms = int(time.time() * 1000)
                if self.live_origin_ms is None:
                    self.live_origin_ms = samples[0].device_time_ms
                for s in samples:
                    t_rel = (s.device_time_ms - self.live_origin_ms) / 1000.0
                    self.live_t.append(t_rel)
                    self.live_x.append(s.x)
                    self.live_y.append(s.y)
                    self.live_z.append(s.z)
                    self.hz_times.append(now_ms)
                self.last_sample = samples[-1]
                if self.recorder is not None and self.recorder.active:
                    self.recorder.write(samples)
                if self._action_running() and self.action_worker is not None:
                    self.action_worker.feed(samples)
                self.live_dirty = True

            # Handle worker failure/exit and pull the latest prediction.
            if self.action_worker is not None and not self._action_running():
                worker = self.action_worker
                err = worker.error
                self.action_worker = None
                try:
                    worker.stop()
                except Exception:
                    pass
                self._action_display_seq = -1
                self._set_action_display("off")
                self._sync_mode_controls()
                self._set_status("动作识别出错" + (f"：{err}" if err else ""))
            elif self._action_running():
                self._update_action_display()

            now_ms = int(time.time() * 1000)
            while self.hz_times and now_ms - self.hz_times[0] > 2000:
                self.hz_times.popleft()
            now = time.time()
            if now - self._last_ui_update >= 0.15:
                self._last_ui_update = now
                self._update_periodic_ui()
        finally:
            self.after(60, self._poll)

    def _update_periodic_ui(self, force: bool = False) -> None:
        rx = self.receiver
        stats = self.parser.stats
        hz = len(self.hz_times) / 2.0

        if rx.running:
            host, port = rx.bound_address()
            self.lbl_status_right.configure(
                text=f"{rx.mode} {host}:{port} · 样本 {stats.samples:,} · {hz:.1f} Hz"
            )
        else:
            self.lbl_status_right.configure(text="")

        s = self.last_sample
        if s is not None:
            vals = {
                "mag": f"{s.magnitude:.2f}", "x": f"{s.x:+.2f}", "y": f"{s.y:+.2f}", "z": f"{s.z:+.2f}",
            }
        else:
            vals = {"mag": "0.00", "x": "0.00", "y": "0.00", "z": "0.00"}
        vals["hz"] = f"{hz:.1f} Hz"
        vals["n"] = f"{stats.samples:,}"
        if force or rx.running or s is not None:
            for k, v in vals.items():
                self.live_stat_values[k].configure(text=v)

    def _live_tick(self) -> None:
        try:
            if self.tabview.get() == "实时监控" and self.live_dirty and len(self.live_t) >= 1:
                self._redraw_live()
                self.live_dirty = False
        finally:
            self.after(120, self._live_tick)

    def _redraw_live(self) -> None:
        t = np.asarray(self.live_t, dtype=np.float64)
        if t.size == 0:
            return
        t_last = float(t[-1])
        xmin = t_last - LIVE_WINDOW_S
        xmax = max(t_last, xmin + 0.5)
        mask = t >= xmin
        chans = [
            (np.asarray(self.live_x, dtype=np.float64), self.live_lines[0], self.live_axes[0]),
            (np.asarray(self.live_y, dtype=np.float64), self.live_lines[1], self.live_axes[1]),
            (np.asarray(self.live_z, dtype=np.float64), self.live_lines[2], self.live_axes[2]),
        ]
        for arr, line, ax in chans:
            line.set_data(t, arr)
            rng = auto_range(arr[mask] if np.any(mask) else arr)
            ax.set_ylim(-rng, rng)
            ax.set_yticks([-rng, 0.0, rng])
            ax.set_yticklabels([f"{-rng:.2f}", "0", f"{rng:.2f}"], fontsize=7.5)
        self.live_axes[-1].set_xlim(xmin, xmax)
        self.live_canvas.draw_idle()

    def _on_tab_changed(self, *_args) -> None:
        if self.tabview.get() == "实时监控":
            self.live_dirty = True

    # ================= annotation: data & undo =================

    def _load_session(self, path: Path, switch: bool = True) -> None:
        try:
            data = load_session_csv(path)
        except Exception as exc:  # noqa: BLE001
            messagebox.showerror("加载失败", f"无法读取数据文件:\n{path}\n\n{exc}")
            return
        self.session = data
        self.annotations = list(data.annotations)
        self.selected_ann_index = None
        self.sel_range = None
        self.cursor_s = None
        self.view_xlim = (0.0, max(data.duration_s, 0.05))
        self._undo_stack.clear()
        self._drag = None
        self._edit_label = None
        self._sync_entries_from_selection()
        self.ent_note.delete(0, "end")
        self._set_commit_mode("add")
        self.lbl_cursor_info.configure(text="")
        self._update_selection_label()
        self._update_session_info_label()
        self._refresh_annotation_tree()
        self._render_annotation_plot()
        if switch:
            self.tabview.set("数据标注")
        self._set_status(f"已加载 {data.name}")

    def _update_session_info_label(self) -> None:
        d = self.session
        if d is None:
            return
        ev_txt = f" · 事件 {len(d.events)} 个" if d.events else ""
        self.lbl_session_info.configure(
            text=f"{d.name} · {d.sample_count:,} 样本 · {d.duration_s:.2f} s · {d.sample_rate_hz:.1f} Hz · 标注 {len(self.annotations)} 条{ev_txt}"
        )

    def _snapshot(self) -> tuple:
        anns = [Annotation(a.start_ms, a.end_ms, a.label, a.note) for a in self.annotations]
        return anns, self.selected_ann_index

    def _push_undo_snapshot(self, snapshot: Optional[tuple] = None) -> None:
        snap = snapshot if snapshot is not None else self._snapshot()
        self._undo_stack.append(snap)
        if len(self._undo_stack) > 80:
            self._undo_stack.pop(0)

    def _push_undo(self) -> None:
        self._push_undo_snapshot()

    def _undo(self) -> None:
        if self.session is None or not self._undo_stack:
            self._set_status("没有可撤销的操作")
            return
        anns, sel = self._undo_stack.pop()
        self.annotations = anns
        self.selected_ann_index = None
        if sel is not None and 0 <= sel < len(self.annotations):
            ann = self.annotations[sel]
            self.selected_ann_index = sel
            self.sel_range = (ann.start_s(self.session.t0_ms), ann.end_s(self.session.t0_ms))
            self.ent_note.delete(0, "end")
            self.ent_note.insert(0, ann.note)
            self._edit_label = ann.label
            if ann.label in self._selectable_labels():
                self.current_label = ann.label
            self._apply_chip_styles()
            self._set_commit_mode("update")
        else:
            self.sel_range = None
            self._edit_label = None
            self.ent_note.delete(0, "end")
            self._set_commit_mode("add")
            self._apply_chip_styles()
        self.cursor_s = None
        self._sync_entries_from_selection()
        self._update_selection_label()
        self._save_annotations_auto()
        self._refresh_annotation_tree()
        self._update_session_info_label()
        self._render_annotation_plot()
        self._set_status("已撤销")

    # ================= annotation: labels =================

    def _selectable_labels(self) -> List[str]:
        return [n for n in self.label_store.labels if n != DEFAULT_OTHER_LABEL]

    def _active_label(self) -> str:
        if self.selected_ann_index is not None and self._edit_label:
            return self._edit_label
        return self.current_label

    def _rebuild_label_chips(self) -> None:
        for child in self.label_bar.winfo_children():
            child.destroy()
        self._label_chips = {}
        selectable = self._selectable_labels()
        if self.current_label not in selectable:
            self.current_label = selectable[0] if selectable else ""
        for i, name in enumerate(selectable):
            text = (f"{i + 1} " if i < 9 else "") + name
            btn = ctk.CTkButton(
                self.label_bar, text=text, width=max(52, 24 + 13 * len(text)), height=30,
                corner_radius=15, font=self.f_small,
                command=lambda n=name: self._on_label_chip(n),
            )
            btn.pack(side="left", padx=(0, 6))
            self._label_chips[name] = btn
        # "其他" is the implicit default label: shown last, not selectable.
        self._other_chip = ctk.CTkButton(
            self.label_bar, text=DEFAULT_OTHER_LABEL, width=52, height=30, corner_radius=15,
            font=self.f_small, fg_color=C_SECONDARY, hover_color=C_SECONDARY,
            text_color=C_FAINT, text_color_disabled=C_FAINT, state="disabled",
        )
        self._other_chip.pack(side="left", padx=(0, 6))
        self._apply_chip_styles()

    def _apply_chip_styles(self) -> None:
        active = self._active_label()
        for name, btn in self._label_chips.items():
            color = self.label_store.color(name)
            selected = name == active
            btn.configure(
                fg_color=color if selected else C_SECONDARY,
                hover_color=color if selected else C_SECONDARY_HOVER,
                text_color=_readable_text(color) if selected else C_SECONDARY_TEXT,
            )

    def _on_label_chip(self, name: str) -> None:
        if name == DEFAULT_OTHER_LABEL or name not in self._selectable_labels():
            return
        self.current_label = name
        if self.session is not None and self.selected_ann_index is not None:
            idx = self.selected_ann_index
            if 0 <= idx < len(self.annotations):
                self._edit_label = name
                if self.annotations[idx].label != name:
                    self._push_undo()
                    self.annotations[idx].label = name
                    self._save_annotations_auto()
                    self._refresh_annotation_tree()
                    self._render_annotation_plot()
                    self._set_status(f"标签已改为 {name}")
        self._apply_chip_styles()

    def _select_label_by_index(self, idx: int) -> None:
        selectable = self._selectable_labels()
        if 0 <= idx < len(selectable):
            self._on_label_chip(selectable[idx])

    def _add_label_dialog(self) -> None:
        dialog = ctk.CTkInputDialog(text="标签名称", title="新增标签")
        name = (dialog.get_input() or "").strip()
        if not name:
            return
        if self.label_store.add(name):
            self.current_label = name
            self._rebuild_label_chips()
            self._on_label_chip(name)
            self._set_status(f"已新增标签：{name}")
        elif name in self.label_store.labels:
            if name == DEFAULT_OTHER_LABEL:
                self._set_status("「其他」为默认标签，不可选")
            else:
                self._on_label_chip(name)

    # ================= annotation: selection & table =================

    def _effective_view(self) -> Tuple[float, float]:
        d = self.session
        if d is None:
            return 0.0, 1.0
        total = max(d.duration_s, 0.05)
        if self.view_xlim is None:
            return 0.0, total
        x0, x1 = self.view_xlim
        x0 = max(0.0, min(total, x0))
        x1 = max(x0 + 0.02, min(total, x1))
        return x0, x1

    def _sync_entries_from_selection(self) -> None:
        for ent, idx in ((self.ent_start, 0), (self.ent_end, 1)):
            ent.delete(0, "end")
            if self.sel_range is not None:
                ent.insert(0, f"{self.sel_range[idx]:.3f}")

    def _update_selection_label(self) -> None:
        if self.sel_range is not None:
            s, e = self.sel_range
            count = self.session.count_points(s, e) if self.session is not None else 0
            self.lbl_selection.configure(
                text=f"选区 {s:.3f}–{e:.3f} s · {e - s:.3f} s · {count:,} 点",
                text_color=C_CYAN,
            )
        else:
            self.lbl_selection.configure(text="选区 —", text_color=C_FAINT)

    def _selection_from_entries(self) -> None:
        if self.session is None:
            return
        try:
            s = float(self.ent_start.get().strip())
            e = float(self.ent_end.get().strip())
        except ValueError:
            return
        dur = max(self.session.duration_s, 0.001)
        s = max(0.0, min(dur, s))
        e = max(0.0, min(dur, e))
        if e < s:
            s, e = e, s
        if e - s <= 0.0:
            return
        if self.sel_range is not None and abs(s - self.sel_range[0]) < 1e-6 and abs(e - self.sel_range[1]) < 1e-6:
            return
        self.sel_range = (s, e)
        self._update_selection_label()
        self._render_annotation_plot()

    def _clear_selection(self) -> None:
        if self.session is None:
            return
        self.selected_ann_index = None
        self.sel_range = None
        self.cursor_s = None
        self._edit_label = None
        self.ent_note.delete(0, "end")
        self._set_commit_mode("add")
        self._apply_chip_styles()
        self._sync_entries_from_selection()
        self._update_selection_label()
        self._refresh_annotation_tree()
        self._render_annotation_plot()

    def _annotation_at(self, t: float) -> Optional[int]:
        d = self.session
        if d is None:
            return None
        best = None
        for i, a in enumerate(self.annotations):
            s = a.start_s(d.t0_ms)
            e = a.end_s(d.t0_ms)
            if s <= t <= e:
                width = e - s
                if best is None or width < best[1]:
                    best = (i, width)
        return best[0] if best else None

    def _select_annotation(self, idx: int) -> None:
        d = self.session
        if d is None or not (0 <= idx < len(self.annotations)):
            return
        self.selected_ann_index = idx
        ann = self.annotations[idx]
        self.sel_range = (ann.start_s(d.t0_ms), ann.end_s(d.t0_ms))
        self.cursor_s = None
        self._sync_entries_from_selection()
        self.ent_note.delete(0, "end")
        self.ent_note.insert(0, ann.note)
        self._edit_label = ann.label
        if ann.label in self._selectable_labels():
            self.current_label = ann.label
        self._apply_chip_styles()
        self._set_commit_mode("update")
        self._update_selection_label()
        self._refresh_annotation_tree()
        self._render_annotation_plot()

    def _refresh_annotation_tree(self) -> None:
        for iid in self.ann_tree.get_children():
            self.ann_tree.delete(iid)
        if self.session is None:
            return
        t0 = self.session.t0_ms
        for idx, ann in enumerate(self.annotations):
            self.ann_tree.insert(
                "", "end", iid=str(idx),
                values=(
                    idx + 1,
                    f"{ann.start_s(t0):.3f}",
                    f"{ann.end_s(t0):.3f}",
                    f"{ann.duration_s():.3f}",
                    ann.label,
                    ann.note,
                ),
            )
        if self.selected_ann_index is not None and 0 <= self.selected_ann_index < len(self.annotations):
            iid = str(self.selected_ann_index)
            self.ann_tree.selection_set(iid)
            self.ann_tree.see(iid)

    def _on_tree_select(self, _event=None) -> None:
        if self.session is None:
            return
        sel = self.ann_tree.selection()
        if not sel:
            return
        try:
            idx = int(sel[0])
        except ValueError:
            return
        if idx != self.selected_ann_index and 0 <= idx < len(self.annotations):
            self._select_annotation(idx)

    def _zoom_to_selected_annotation(self) -> None:
        d = self.session
        if d is None or self.selected_ann_index is None:
            return
        ann = self.annotations[self.selected_ann_index]
        dur = max(d.duration_s, 0.05)
        s = max(0.0, ann.start_s(d.t0_ms))
        e = min(dur, ann.end_s(d.t0_ms))
        pad = max(0.05, (e - s) * 0.25)
        x0 = max(0.0, s - pad)
        x1 = min(dur, e + pad)
        if x1 > x0:
            self.view_xlim = (x0, x1)
            self._render_annotation_plot()

    def _reset_view(self) -> None:
        if self.session is None:
            return
        self.view_xlim = (0.0, max(self.session.duration_s, 0.05))
        self._render_annotation_plot()

    # ================= annotation: commit / delete =================

    def _commit_add_or_update(self) -> None:
        d = self.session
        if d is None:
            self._set_status("请先加载或录制数据")
            return
        try:
            s = float(self.ent_start.get().strip())
            e = float(self.ent_end.get().strip())
        except ValueError:
            self._set_status("请输入有效的起点/终点秒数")
            return
        dur = max(d.duration_s, 0.001)
        s = max(0.0, min(dur, min(s, e)))
        e = max(0.0, min(dur, max(s, e)))
        if e - s < 0.005:
            self._set_status("区间无效：请拖拽或输入有效范围")
            return
        self.sel_range = (s, e)
        self._sync_entries_from_selection()
        self._update_selection_label()
        if self.selected_ann_index is not None and 0 <= self.selected_ann_index < len(self.annotations):
            label = self._edit_label or self.annotations[self.selected_ann_index].label
        else:
            selectable = self._selectable_labels()
            label = self.current_label or (selectable[0] if selectable else DEFAULT_OTHER_LABEL)
        if not label:
            self._set_status("请先选择标签")
            return
        note = self.ent_note.get().strip()
        new_start = d.t0_ms + int(round(s * 1000))
        new_end = d.t0_ms + int(round(e * 1000))

        if self.selected_ann_index is not None and 0 <= self.selected_ann_index < len(self.annotations):
            ann = self.annotations[self.selected_ann_index]
            if ann.start_ms == new_start and ann.end_ms == new_end and ann.note == note and ann.label == label:
                self._set_status("没有变化")
                return
            self._push_undo()
            ann.start_ms = new_start
            ann.end_ms = new_end
            ann.label = label
            ann.note = note
            self.annotations.sort(key=lambda a: a.start_ms)
            self.selected_ann_index = next(i for i, a in enumerate(self.annotations) if a is ann)
            self._save_annotations_auto()
            self._refresh_annotation_tree()
            self._update_session_info_label()
            self._render_annotation_plot()
            self._set_status(f"已更新标注：{label} {s:.2f}–{e:.2f} s")
            return

        self._push_undo()
        ann = Annotation(new_start, new_end, label, note)
        self.annotations.append(ann)
        self.annotations.sort(key=lambda a: a.start_ms)
        self.selected_ann_index = next(i for i, a in enumerate(self.annotations) if a is ann)
        self._edit_label = label
        self.ent_note.delete(0, "end")
        self._set_commit_mode("update")
        self._save_annotations_auto()
        self._refresh_annotation_tree()
        self._update_session_info_label()
        self._render_annotation_plot()
        self._set_status(f"已添加标注：{label} {s:.2f}–{e:.2f} s（Enter 继续编辑，拖拽新建下一条）")

    def _delete_selected_annotation(self) -> None:
        if self.session is None or not self.annotations:
            return
        sel = self.ann_tree.selection()
        idx = int(sel[0]) if sel else self.selected_ann_index
        if idx is None or not (0 <= idx < len(self.annotations)):
            self._set_status("请先选中一条标注")
            return
        removed = self.annotations[idx]
        self._push_undo()
        self.annotations.pop(idx)
        if self.annotations:
            self._select_annotation(min(idx, len(self.annotations) - 1))
        else:
            self.selected_ann_index = None
            self.sel_range = None
            self._edit_label = None
            self.ent_note.delete(0, "end")
            self._set_commit_mode("add")
            self._apply_chip_styles()
            self._sync_entries_from_selection()
            self._update_selection_label()
            self._refresh_annotation_tree()
            self._render_annotation_plot()
        self._save_annotations_auto()
        self._update_session_info_label()
        self._set_status(f"已删除 {removed.label}（Ctrl+Z 撤销）")

    def _clear_annotations(self) -> None:
        if self.session is None or not self.annotations:
            return
        count = len(self.annotations)
        self._push_undo()
        self.annotations.clear()
        self.selected_ann_index = None
        self.sel_range = None
        self._edit_label = None
        self.ent_note.delete(0, "end")
        self._set_commit_mode("add")
        self._apply_chip_styles()
        self._sync_entries_from_selection()
        self._update_selection_label()
        self._save_annotations_auto()
        self._refresh_annotation_tree()
        self._update_session_info_label()
        self._render_annotation_plot()
        self._set_status(f"已清空 {count} 条标注（Ctrl+Z 撤销）")

    def _save_annotations_auto(self) -> None:
        d = self.session
        if d is None:
            return
        try:
            save_annotations_csv(d.annotations_path(), self.annotations, d.t0_ms, d.raw_time_ms)
        except OSError as exc:
            self._set_status(f"保存标注失败: {exc}")

    def _export_annotations(self) -> None:
        d = self.session
        if d is None:
            self._set_status("请先加载或录制数据")
            return
        # Unannotated ranges are automatically filled with the default label "其他".
        # Export columns are sample-index based (start_index/end_index/length), no second columns.
        rows = full_annotation_rows(d.raw_time_ms, self.annotations, DEFAULT_OTHER_LABEL)
        auto_count = max(0, len(rows) - len(self.annotations))
        default_name = (d.dir.name if d.dir else d.name) + "_annotations.csv"
        path = filedialog.asksaveasfilename(
            title="导出标注结果（未标注区间自动记为「其他」）",
            defaultextension=".csv",
            initialfile=default_name,
            filetypes=[("CSV 标注文件", "*.csv"), ("JSON 标注文件", "*.json")],
        )
        if not path:
            return
        target = Path(path)
        try:
            if target.suffix.lower() == ".json":
                write_annotation_rows_json(target, rows, d.name, d.t0_ms, d.duration_s, d.sample_count)
            else:
                write_annotation_rows_csv(target, rows)
        except OSError as exc:
            messagebox.showerror("导出失败", str(exc))
            return
        suffix = f"（含自动「{DEFAULT_OTHER_LABEL}」{auto_count} 段）" if auto_count else ""
        self._set_status(f"已导出 {len(rows)} 条{suffix} → {target.name}")

    # ================= annotation: rendering =================

    def _render_throttled(self) -> None:
        now = time.time()
        if now - self._last_ann_render >= 0.035:
            self._last_ann_render = now
            self._render_annotation_plot()

    def _render_annotation_plot(self) -> None:
        fig = self.ann_fig
        fig.clear()
        if self.session is None:
            ax = fig.add_subplot(111)
            ax.set_facecolor(C_PLOT_BG)
            ax.axis("off")
            ax.text(
                0.5, 0.5, "录制完成后自动加载，或从左侧选择会话 / 打开 CSV",
                transform=ax.transAxes, ha="center", va="center", color=C_MUTED, fontsize=11,
            )
            self.ann_axes = []
            self.ann_canvas.draw_idle()
            return

        d = self.session
        x0, x1 = self._effective_view()
        xmax = max(d.duration_s, 0.05)
        axs = list(fig.subplots(3, 1, sharex=True))
        fig.subplots_adjust(left=0.06, right=0.985, top=0.97, bottom=0.125, hspace=0.16)

        i0 = int(np.searchsorted(d.t, x0, side="left"))
        i1 = int(np.searchsorted(d.t, x1, side="right"))
        i0 = max(0, min(d.sample_count - 1, i0))
        i1 = max(i0 + 1, min(d.sample_count, i1))
        visible_n = i1 - i0
        stride = max(1, visible_n // MAX_VISIBLE_POINTS)
        sl = slice(i0, i1, stride)
        tv = d.t[sl]

        lanes = [
            (d.x, "X (g)", C_CYAN), (d.y, "Y (g)", C_GREEN), (d.z, "Z (g)", C_VIOLET),
        ]
        for ax, (arr_full, name, color) in zip(axs, lanes):
            self._style_axis(ax, name, color)
            arr = arr_full[sl]
            ax.plot(tv, arr, color=color, linewidth=1.0, antialiased=True)
            rng = auto_range(arr_full[i0:i1:max(1, stride)])
            ax.set_ylim(-rng, rng)
            ax.set_yticks([-rng, 0.0, rng])
            ax.set_yticklabels([f"{-rng:.2f}", "0", f"{rng:.2f}"], fontsize=7.5)
            ax.set_xlim(x0, x1)
        axs[-1].set_xlabel("时间 (s)", fontsize=8.5, color=C_MUTED, labelpad=1)

        # implicit default "其他" regions (unannotated time, no manual labeling needed)
        gaps = compute_default_gaps(self.annotations, d.t0_ms, d.duration_s, DEFAULT_OTHER_LABEL)
        gap_rgba = (0.58, 0.64, 0.72)
        for gap in gaps:
            gs = max(x0, gap.start_s(d.t0_ms))
            ge = min(x1, gap.end_s(d.t0_ms))
            if ge <= gs:
                continue
            for ax in axs:
                ax.axvspan(gs, ge, facecolor=gap_rgba, alpha=0.14, linewidth=0, zorder=0)

        # auxiliary recording events: dashed lines + markers (never part of annotations/export)
        event_color = "#C2410C"
        view_span = max(x1 - x0, 1e-6)
        for ei, ev in enumerate(d.events):
            et = ev.time_s(d.t0_ms)
            if et < x0 or et > x1:
                continue
            for ax in axs:
                ax.axvline(et, color=event_color, linewidth=1.0, linestyle=(0, (3, 3)), alpha=0.85, zorder=3)
            axs[0].plot([et], [1.0], marker="v", markersize=6, color=event_color,
                        transform=axs[0].get_xaxis_transform(), clip_on=False, zorder=7)
            axs[0].text(
                et + view_span * 0.004, 0.96, f"E{ei + 1}",
                transform=axs[0].get_xaxis_transform(), ha="left", va="top",
                fontsize=7.5, color=event_color, zorder=7, clip_on=True,
            )

        # annotations
        for idx, ann in enumerate(self.annotations):
            rs = ann.start_s(d.t0_ms)
            re_ = ann.end_s(d.t0_ms)
            if re_ < x0 or rs > x1:
                continue
            rs_c = max(x0, min(x1, rs))
            re_c = max(x0, min(x1, re_))
            if re_c <= rs_c:
                continue
            color = self.label_store.color(ann.label)
            selected = idx == self.selected_ann_index
            alpha = 0.36 if selected else 0.20
            for ax in axs:
                ax.axvspan(rs_c, re_c, color=color, alpha=alpha, linewidth=0, zorder=0)
            if selected:
                for ax in axs:
                    ax.axvline(rs_c, color=color, linewidth=1.2, alpha=0.95, zorder=4)
                    ax.axvline(re_c, color=color, linewidth=1.2, alpha=0.95, zorder=4)
            if re_c - rs_c > (x1 - x0) * 0.06:
                axs[0].text(
                    (rs_c + re_c) / 2.0, 0.95, ann.label, transform=axs[0].get_xaxis_transform(),
                    ha="center", va="top", fontsize=8, color=color, zorder=5,
                )

        # selection / handles
        if self.sel_range is not None:
            s, e = self.sel_range
            s_c = max(x0, s)
            e_c = min(x1, e)
            if e_c > s_c:
                is_existing = self.selected_ann_index is not None and 0 <= self.selected_ann_index < len(self.annotations)
                if is_existing:
                    handle_color = self.label_store.color(self.annotations[self.selected_ann_index].label)
                else:
                    handle_color = C_BLUE
                    for ax in axs:
                        ax.axvspan(s_c, e_c, color=C_BLUE, alpha=0.10, linewidth=0, zorder=1)
                if 0 <= s <= x1 and s >= x0:
                    for ax in axs:
                        ax.axvline(s_c, color=handle_color, linewidth=1.4, alpha=0.95, zorder=5)
                    axs[0].plot([s_c], [1.0], marker="s", markersize=6, color=handle_color,
                                transform=axs[0].get_xaxis_transform(), clip_on=False, zorder=6)
                if 0 <= e <= x1 and e >= x0:
                    for ax in axs:
                        ax.axvline(e_c, color=handle_color, linewidth=1.4, alpha=0.95, zorder=5)
                    axs[0].plot([e_c], [1.0], marker="s", markersize=6, color=handle_color,
                                transform=axs[0].get_xaxis_transform(), clip_on=False, zorder=6)

        # cursor line
        if self.cursor_s is not None and x0 <= self.cursor_s <= x1:
            for ax in axs:
                ax.axvline(self.cursor_s, color="#0F172A", linewidth=0.8, linestyle=":", alpha=0.5, zorder=3)

        self.ann_axes = axs
        self._last_ann_render = time.time()
        self.ann_canvas.draw_idle()

    # ================= annotation: mouse & keyboard interaction =================

    def _handle_epsilon(self, ax, t: float) -> float:
        x0, x1 = self._effective_view()
        width = max(getattr(ax.bbox, "width", 600.0), 50.0)
        return max((x1 - x0) * 6.0 / width, 1e-4)

    def _snap_to_event(self, t: float, ax) -> float:
        if self.session is None or not self.session.events or ax is None:
            return t
        eps = self._handle_epsilon(ax, t) * 0.9
        best = None
        best_d = eps
        for ev in self.session.events:
            et = ev.time_s(self.session.t0_ms)
            dd = abs(et - t)
            if dd < best_d:
                best_d = dd
                best = et
        return best if best is not None else t

    # --- overlap protection: new/edited ranges may not overlap existing annotations ---

    def _annotation_obstacles(self, exclude_idx: Optional[int] = None):
        """Merged occupied intervals (seconds, relative to t0) of existing annotations."""
        d = self.session
        if d is None:
            return []
        dur = max(d.duration_s, 0.001)
        intervals = []
        for i, ann in enumerate(self.annotations):
            if exclude_idx is not None and i == exclude_idx:
                continue
            s = max(0.0, ann.start_s(d.t0_ms))
            e = min(dur, ann.end_s(d.t0_ms))
            if e > s + 1e-9:
                intervals.append((s, e))
        intervals.sort()
        merged = []
        for s, e in intervals:
            if merged and s <= merged[-1][1] + 1e-9:
                merged[-1] = (merged[-1][0], max(merged[-1][1], e))
            else:
                merged.append((s, e))
        return merged

    def _free_components(self, obstacles):
        """Unoccupied time intervals (seconds) between obstacles."""
        if self.session is None:
            return []
        dur = max(self.session.duration_s, 0.001)
        comps = []
        cursor = 0.0
        for s, e in obstacles:
            if s > cursor + 1e-9:
                comps.append((cursor, s))
            if e > cursor:
                cursor = e
        if cursor < dur - 1e-9:
            comps.append((cursor, dur))
        return comps

    def _component_containing(self, t: float, obstacles):
        comps = self._free_components(obstacles)
        for a, b in comps:
            if a - 1e-7 <= t <= b + 1e-7:
                return a, b
        return None

    def _clamp_new_selection(self, anchor: float, t: float, obstacles):
        """Free portion of the drag [anchor, t] that does not overlap any annotation.

        If the drag starts in free space, the selection is restricted to the free
        interval containing the anchor (dragging past an existing annotation stops at
        its border). If the drag starts inside an annotation, the adjacent free
        interval in the drag direction is used.
        """
        comps = self._free_components(obstacles)
        if not comps:
            return None
        dur = max(self.session.duration_s, 0.001)

        def effective(a: float, b: float):
            lo = a + SEL_GAP_S if a > 1e-9 else a
            hi = b - SEL_GAP_S if b < dur - 1e-9 else b
            return lo, hi

        for a, b in comps:
            if a - 1e-7 <= anchor <= b + 1e-7:
                ea, eb = effective(a, b)
                lo = max(ea, min(anchor, t))
                hi = min(eb, max(anchor, t))
                return (lo, hi) if hi > lo + 1e-9 else None
        if t > anchor:
            for a, b in comps:
                if a >= anchor - 1e-7:
                    ea, eb = effective(a, b)
                    lo, hi = ea, min(eb, t)
                    return (lo, hi) if hi > lo + 1e-9 else None
            return None
        if t < anchor:
            for a, b in reversed(comps):
                if b <= anchor + 1e-7:
                    ea, eb = effective(a, b)
                    lo, hi = max(ea, t), eb
                    return (lo, hi) if hi > lo + 1e-9 else None
            return None
        return None

    def _on_ann_press(self, event) -> None:
        if self.session is None or not self.ann_axes:
            return
        w = self.ann_canvas_widget
        try:
            w.focus_set()
        except Exception:
            pass
        if event.button == 3 and event.inaxes is not None:
            x0, x1 = self._effective_view()
            self._drag = {
                "mode": "pan", "x0": x0, "x1": x1,
                "press_px": event.x, "bbox_w": max(event.inaxes.bbox.width, 50.0),
            }
            return
        if event.button != 1 or event.inaxes is None or event.xdata is None:
            return
        t = float(event.xdata)
        dur = max(self.session.duration_s, 0.001)
        eps = self._handle_epsilon(event.inaxes, t)
        drag = {
            "mode": "new", "t0": t, "press_px": event.x, "press_y": event.y,
            "moved": False, "duration": dur, "snapshot": self._snapshot(),
            "created_selection": False,
        }
        if self.sel_range is not None:
            s, e = self.sel_range
            if abs(t - s) <= eps:
                drag.update(mode="resize_start", orig_start=s, orig_end=e)
            elif abs(t - e) <= eps:
                drag.update(mode="resize_end", orig_start=s, orig_end=e)
            elif s < t < e:
                drag.update(mode="move", orig_start=s, orig_end=e)
        if drag["mode"] == "new":
            hit = self._annotation_at(t)
            if hit is not None:
                drag["annotation_hit"] = hit
        self._drag = drag

    def _on_ann_motion(self, event) -> None:
        if self.session is None:
            return
        drag = self._drag
        if drag is None:
            self._update_hover(event)
            return
        if drag["mode"] == "pan":
            if event.x is None:
                return
            span = drag["x1"] - drag["x0"]
            total = max(self.session.duration_s, 0.05)
            dt = -float(event.x - drag["press_px"]) / drag["bbox_w"] * span
            nx0 = max(0.0, min(total - span, drag["x0"] + dt))
            new_view = (nx0, nx0 + span)
            if new_view != self.view_xlim:
                self.view_xlim = new_view
                self._render_throttled()
            return
        if event.xdata is None:
            return
        t = float(event.xdata)
        if not drag.get("moved"):
            if abs(event.x - drag["press_px"]) < 4 and abs((event.y or 0) - (drag.get("press_y") or 0)) < 4:
                return
            drag["moved"] = True
        dur = drag["duration"]
        min_len = min(0.02, max(dur * 0.05, 0.001))
        mode = drag["mode"]
        if mode in ("new", "resize_start", "resize_end"):
            t = self._snap_to_event(t, event.inaxes)
        if mode == "new":
            obstacles = self._annotation_obstacles()
            clamped = self._clamp_new_selection(drag["t0"], t, obstacles)
            if clamped is None:
                return
            s, e = clamped
            if e - s < min_len:
                return
            if self.selected_ann_index is not None:
                self.selected_ann_index = None
                self._edit_label = None
                self._set_commit_mode("add")
                self.ent_note.delete(0, "end")
                self._apply_chip_styles()
            self.sel_range = (s, e)
            drag["created_selection"] = True
        elif mode == "resize_start":
            s, e = drag["orig_start"], drag["orig_end"]
            comp = self._component_containing(e, self._annotation_obstacles(self.selected_ann_index))
            low = 0.0
            if comp is not None:
                low = comp[0] + SEL_GAP_S if comp[0] > 1e-9 else comp[0]
            s = max(low, min(e - min_len, t))
            self.sel_range = (s, e)
        elif mode == "resize_end":
            s, e = drag["orig_start"], drag["orig_end"]
            comp = self._component_containing(s, self._annotation_obstacles(self.selected_ann_index))
            high = dur
            if comp is not None:
                high = comp[1] - SEL_GAP_S if comp[1] < dur - 1e-9 else comp[1]
            e = min(high, max(s + min_len, t))
            self.sel_range = (s, e)
        elif mode == "move":
            s0, e0 = drag["orig_start"], drag["orig_end"]
            width = e0 - s0
            comp = self._component_containing((s0 + e0) / 2.0, self._annotation_obstacles(self.selected_ann_index))
            if comp is not None:
                low = comp[0] + SEL_GAP_S if comp[0] > 1e-9 else comp[0]
                high = comp[1] - SEL_GAP_S if comp[1] < dur - 1e-9 else comp[1]
            else:
                low, high = 0.0, dur
            ns = s0
            if high - width >= low:
                ns = max(low, min(high - width, s0 + (t - drag["t0"])))
            self.sel_range = (ns, ns + width)
        self._sync_entries_from_selection()
        self._update_selection_label()
        self._render_throttled()

    def _on_ann_release(self, event) -> None:
        drag = self._drag
        self._drag = None
        if drag is None or self.session is None:
            return
        mode = drag["mode"]
        if mode == "pan":
            self._render_annotation_plot()
            return
        d = self.session
        t0 = d.t0_ms
        if not drag.get("moved"):
            if mode == "new":
                hit = drag.get("annotation_hit")
                if hit is not None:
                    self._select_annotation(hit)
                    self._set_status(f"已选中标注 #{hit + 1}（拖动边界/内部调整，数字键改标签）")
                    return
                # bare click on empty area: move cursor, clear selection
                t = drag["t0"]
                if event.xdata is not None:
                    t = float(event.xdata)
                self.cursor_s = max(0.0, min(max(d.duration_s, 0.001), t))
                self.selected_ann_index = None
                self.sel_range = None
                self._edit_label = None
                self.ent_note.delete(0, "end")
                self._set_commit_mode("add")
                self._apply_chip_styles()
                self._sync_entries_from_selection()
                self._update_selection_label()
                self._refresh_annotation_tree()
                self._render_annotation_plot()
            return

        # finished a real drag
        if mode == "new" and not drag.get("created_selection"):
            self._render_annotation_plot()
            return
        if self.sel_range is None:
            self._render_annotation_plot()
            return
        s, e = self.sel_range
        if self.selected_ann_index is not None and 0 <= self.selected_ann_index < len(self.annotations):
            idx = self.selected_ann_index
            ann = self.annotations[idx]
            ns = t0 + int(round(s * 1000))
            ne = t0 + int(round(e * 1000))
            if ann.start_ms != ns or ann.end_ms != ne:
                self._push_undo_snapshot(drag["snapshot"])
                ann.start_ms = ns
                ann.end_ms = ne
                self.annotations.sort(key=lambda a: a.start_ms)
                self.selected_ann_index = next(i for i, a in enumerate(self.annotations) if a is ann)
                self._save_annotations_auto()
                self._refresh_annotation_tree()
                self._update_session_info_label()
                self._set_status("已调整标注区间（Ctrl+Z 撤销）")
            self._render_annotation_plot()
            return

        self._set_commit_mode("add")
        self._refresh_annotation_tree()
        self._render_annotation_plot()
        self._set_status(f"已选 {s:.2f}–{e:.2f} s，按 Enter 添加「{self.current_label}」")

    def _on_ann_wheel(self, event) -> None:
        if self.session is None or not self.ann_axes:
            return
        delta = getattr(event, "delta", 0)
        if getattr(event, "num", None) == 4:
            delta = 120
        elif getattr(event, "num", None) == 5:
            delta = -120
        if delta == 0:
            return
        d = self.session
        total = max(d.duration_s, 0.05)
        ax = self.ann_axes[0]
        try:
            t = float(ax.transData.inverted().transform((event.x, ax.bbox.y0))[0])
        except Exception:
            return
        x0, x1 = self._effective_view()
        span = x1 - x0
        factor = 0.8 if delta > 0 else 1.25
        min_span = min(total, max(0.15, 15.0 / max(d.sample_rate_hz, 1.0)))
        new_span = max(min_span, min(total, span * factor))
        if abs(new_span - span) < 1e-9:
            return
        ratio = (t - x0) / span if span > 0 else 0.5
        nx0 = t - ratio * new_span
        nx0 = max(0.0, min(total - new_span, nx0))
        self.view_xlim = (nx0, nx0 + new_span)
        self._render_annotation_plot()

    def _update_hover(self, event) -> None:
        if self.session is None:
            return
        w = self.ann_canvas_widget
        if event.inaxes is None or event.xdata is None:
            try:
                w.configure(cursor="")
            except Exception:
                pass
            self.lbl_cursor_info.configure(text="")
            return
        t = float(event.xdata)
        x0, x1 = self._effective_view()
        eps = self._handle_epsilon(event.inaxes, t)
        cursor = "crosshair"
        info = f"t = {t:.3f} s"
        if self.sel_range is not None:
            s, e = self.sel_range
            if abs(t - s) <= eps or abs(t - e) <= eps:
                cursor = "sb_h_double_arrow"
                info = "拖动边界"
            elif s < t < e:
                cursor = "fleur"
                info = "拖动移动选区"
        if cursor == "crosshair":
            hit = self._annotation_at(t)
            if hit is not None:
                a = self.annotations[hit]
                cursor = "hand2"
                info = f"{a.label}  {a.start_s(self.session.t0_ms):.2f}–{a.end_s(self.session.t0_ms):.2f} s"
            else:
                for ei, ev in enumerate(self.session.events):
                    et = ev.time_s(self.session.t0_ms)
                    if abs(t - et) <= eps:
                        info = f"E{ei + 1} 事件 {et:.3f} s"
                        break
        try:
            w.configure(cursor=cursor)
        except Exception:
            pass
        self.lbl_cursor_info.configure(text=info)

    # ================= shutdown =================

    def _on_close(self) -> None:
        try:
            worker = self.action_worker
            self.action_worker = None
            if worker is not None:
                worker.stop()
        except Exception:
            pass
        try:
            if self.recorder is not None and self.recorder.active:
                self.recorder.stop()
        except Exception:
            pass
        try:
            self.receiver.stop()
        except Exception:
            pass
        self.destroy()
