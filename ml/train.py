"""Train a dynamic-class action classifier and export one best TorchScript model.

Workflow:
1. Discover classes from session annotations (optionally ordered by labels.json).
2. Build a session-level validation split (explicit or automatic) covering all
   classes, and train each preset candidate on the remaining sessions.
3. Pick the candidate with the best validation macro-F1 (accuracy tie-break).
4. Retrain the selected preset on all sessions and export a single ``model.pt``
   plus runtime-only ``config.json``. Evaluation reports go to a separate
   (git-ignored) report directory.

Usage (from repository root, inside ml/.venv-xpu):
    python -m ml.train
    python -m ml.train --presets inv_ce,sqrt_ce
    python -m ml.train --val-sessions session_A session_B
"""
from __future__ import annotations

import argparse
import copy
import json
import platform
import random
import time
from collections import OrderedDict
from datetime import datetime
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

import numpy as np
import torch
import torch.nn as nn
from sklearn.metrics import confusion_matrix, precision_recall_fscore_support

from .data import (
    DT_S,
    FEATURE_CHANNELS,
    GAP_THRESHOLD_S,
    LABEL_OVERLAP_THRESHOLD,
    SAMPLE_RATE_HZ,
    STRIDE_FRAMES,
    WINDOW_FRAMES,
    WINDOW_OVERLAP,
    ResampledSession,
    WindowSet,
    colors_for_classes,
    compute_norm_stats,
    discover_classes,
    discover_sessions,
    encode_labels,
    load_session,
    normalize_features,
    read_labels_config,
    slice_windows,
    window_class_counts,
)
from .model import ActionTCN, RawInputClassifier, count_parameters

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_DATA_DIR = REPO_ROOT / "host" / "data" / "sessions"
DEFAULT_OUT_DIR = REPO_ROOT / "host" / "data" / "models" / "action"
DEFAULT_REPORT_DIR = REPO_ROOT / "host" / "data" / "reports" / "action"
FORMAT_VERSION = "sensor-forward-action-v2"

# Candidate presets evaluated on the session-level validation split.
CANDIDATE_PRESETS: "OrderedDict[str, Dict[str, object]]" = OrderedDict([
    ("inv_ce", {
        "class_weight": "inverse", "label_window": 20, "train_stride": 5, "epochs": 160,
        "batch_size": 64, "lr": 1e-3, "weight_decay": 1e-3, "dropout": 0.2,
        "label_smoothing": 0.05, "seed": 42,
    }),
    ("sqrt_ce_s2", {
        "class_weight": "sqrt", "label_window": 20, "train_stride": 2, "epochs": 140,
        "batch_size": 128, "lr": 1.5e-3, "weight_decay": 2e-3, "dropout": 0.25,
        "label_smoothing": 0.05, "seed": 45,
    }),
    ("sqrt_ce_l10", {
        "class_weight": "sqrt", "label_window": 10, "train_stride": 2, "epochs": 140,
        "batch_size": 128, "lr": 1.5e-3, "weight_decay": 2e-3, "dropout": 0.25,
        "label_smoothing": 0.05, "seed": 46,
    }),
    ("sqrt_ce_l12", {
        "class_weight": "sqrt", "label_window": 12, "train_stride": 2, "epochs": 140,
        "batch_size": 128, "lr": 1.5e-3, "weight_decay": 2e-3, "dropout": 0.25,
        "label_smoothing": 0.05, "seed": 47,
    }),
])


# ---------------------------------------------------------------------------
# Device and seeds
# ---------------------------------------------------------------------------

def resolve_device(requested: str) -> Tuple[torch.device, Dict[str, object]]:
    """Resolve auto/xpu/cpu, running a tiny XPU smoke test before trusting it."""
    info: Dict[str, object] = {"requested": requested, "used": "cpu"}
    if requested == "cpu":
        return torch.device("cpu"), info
    has_xpu = hasattr(torch, "xpu") and bool(torch.xpu.is_available())
    info["xpu_available"] = has_xpu
    if has_xpu:
        try:
            name = str(torch.xpu.get_device_name(0))
            info["xpu_name"] = name
            a = (
                torch.arange(4096, dtype=torch.float32, device="xpu").reshape(64, 64)
                / 4096.0
            )
            b = float((a @ a).sum().item())
            torch.xpu.synchronize()
            a_cpu = a.cpu()
            ref = float((a_cpu @ a_cpu).sum().item())
            if abs(b - ref) > 1e-2 * max(1.0, abs(ref)):
                raise RuntimeError(f"XPU 冒烟测试结果异常: {b} vs {ref}")
            info["used"] = "xpu"
            info["xpu_smoke"] = "ok"
            return torch.device("xpu"), info
        except Exception as exc:  # noqa: BLE001 - fallback to CPU on any XPU issue
            info["xpu_smoke_error"] = f"{type(exc).__name__}: {exc}"
    if requested == "xpu":
        print(f"[device] XPU 不可用，回退 CPU（{info.get('xpu_smoke_error', '未检测到 XPU')}）")
    return torch.device("cpu"), info


def set_seed(seed: int) -> None:
    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)
    if hasattr(torch, "xpu") and torch.xpu.is_available():
        torch.xpu.manual_seed_all(seed)


# ---------------------------------------------------------------------------
# Metrics
# ---------------------------------------------------------------------------

def compute_metrics(
    y_true: Sequence[int], y_pred: Sequence[int], class_names: Sequence[str]
) -> Dict[str, object]:
    """Accuracy, present-class macro-F1, per-class P/R/F1 and confusion matrix."""
    t = np.asarray(y_true, dtype=np.int64)
    p = np.asarray(y_pred, dtype=np.int64)
    n_classes = len(class_names)
    if t.size == 0:
        return {
            "samples": 0, "accuracy": 0.0, "macro_f1": 0.0, "weighted_f1": 0.0,
            "per_class": {},
            "confusion_matrix": [[0] * n_classes for _ in range(n_classes)],
        }
    labels = list(range(n_classes))
    precision, recall, f1, support = precision_recall_fscore_support(
        t, p, labels=labels, average=None, zero_division=0
    )
    present = [i for i in labels if int(support[i]) > 0]
    macro_f1 = float(np.mean(f1[present])) if present else 0.0
    weighted_f1 = (
        float(np.average(f1[present], weights=support[present])) if present else 0.0
    )
    cm = confusion_matrix(t, p, labels=labels)
    per_class = {}
    for i, name in enumerate(class_names):
        per_class[str(name)] = {
            "precision": float(precision[i]),
            "recall": float(recall[i]),
            "f1": float(f1[i]),
            "support": int(support[i]),
        }
    return {
        "samples": int(t.size),
        "accuracy": float(np.mean(t == p)),
        "macro_f1": macro_f1,
        "weighted_f1": weighted_f1,
        "per_class": per_class,
        "confusion_matrix": [[int(v) for v in row] for row in cm],
    }


# ---------------------------------------------------------------------------
# Window normalization / augmentation / prediction
# ---------------------------------------------------------------------------

def normalize_windows(raw_windows: np.ndarray, mean: np.ndarray, std: np.ndarray) -> np.ndarray:
    """Normalize raw [M, 5, W] windows using first-4-channel stats."""
    out = np.array(raw_windows, dtype=np.float32, copy=True)
    if out.size:
        m = np.asarray(mean, dtype=np.float32).reshape(1, 4, 1)
        s = np.asarray(std, dtype=np.float32).reshape(1, 4, 1)
        out[:, :4, :] = (out[:, :4, :] - m) / s
    return out


def augment_batch(x: torch.Tensor, noise_std: float = 0.04) -> torch.Tensor:
    """Small amplitude gain + Gaussian jitter on normalized channels."""
    xb = x.clone()
    b = xb.size(0)
    gain = torch.empty((b, 4, 1), dtype=xb.dtype, device=xb.device).uniform_(0.92, 1.08)
    jitter = torch.randn_like(xb[:, :4, :]) * noise_std
    xb[:, :4, :] = xb[:, :4, :] * gain + jitter
    return xb


@torch.inference_mode()
def predict_probs_tensor(model: nn.Module, x: torch.Tensor, batch_size: int = 1024) -> np.ndarray:
    model.eval()
    outs: List[torch.Tensor] = []
    for start in range(0, int(x.size(0)), batch_size):
        logits = model(x[start : start + batch_size])
        outs.append(torch.softmax(logits, dim=1))
    if not outs:
        return np.zeros((0, 0), dtype=np.float32)
    return torch.cat(outs, dim=0).detach().cpu().numpy().astype(np.float32)


@torch.inference_mode()
def predict_probs_scripted(
    scripted: torch.jit.ScriptModule, raw_windows: np.ndarray, batch_size: int = 1024
) -> np.ndarray:
    scripted.eval()
    outs: List[torch.Tensor] = []
    for start in range(0, int(raw_windows.shape[0]), batch_size):
        batch = torch.from_numpy(
            np.ascontiguousarray(raw_windows[start : start + batch_size], dtype=np.float32)
        )
        logits = scripted(batch)
        outs.append(torch.softmax(logits, dim=1))
    if not outs:
        return np.zeros((0, 0), dtype=np.float32)
    return torch.cat(outs, dim=0).numpy().astype(np.float32)


def class_weights_for(counts: Sequence[int], mode: str) -> np.ndarray:
    """Per-class CrossEntropy weights normalized to mean 1 over present classes."""
    c = np.asarray(counts, dtype=np.float64)
    present = c > 0
    weights = np.zeros(c.size, dtype=np.float64)
    if mode == "none":
        weights[present] = 1.0
    elif mode == "sqrt":
        raw = np.sqrt(c[present].sum() / (present.sum() * c[present]))
        weights[present] = raw
    else:  # "inverse"
        weights[present] = c[present].sum() / (present.sum() * c[present])
    # Normalize the average weight over present classes to 1.
    if present.any():
        weights[present] = weights[present] / weights[present].mean()
    return weights.astype(np.float32)


# ---------------------------------------------------------------------------
# Data preparation
# ---------------------------------------------------------------------------

def prepare_encoded_sessions(
    sessions: Sequence[ResampledSession], classes: Sequence[str]
) -> Dict[str, np.ndarray]:
    """Encode frame label names into class indices."""
    class_list = list(classes)
    return {
        session.name: encode_labels(session.frame_label_names, class_list)
        for session in sessions
    }


def slice_raw_windows(
    names: Sequence[str],
    sessions_by_name: Dict[str, ResampledSession],
    encoded: Dict[str, np.ndarray],
    num_classes: int,
    window_frames: int = WINDOW_FRAMES,
    label_window_frames: int = WINDOW_FRAMES,
    stride_frames: int = STRIDE_FRAMES,
) -> Dict[str, WindowSet]:
    """Slice raw input windows with the given label horizon and stride."""
    return {
        name: slice_windows(
            sessions_by_name[name].raw_features, encoded[name],
            window_frames=window_frames, stride_frames=stride_frames,
            overlap_threshold=LABEL_OVERLAP_THRESHOLD, num_classes=num_classes,
            label_window_frames=label_window_frames,
        )
        for name in names
    }


def session_class_window_counts(
    raw_windows: Dict[str, WindowSet], names: Sequence[str], num_classes: int
) -> Dict[str, np.ndarray]:
    counts: Dict[str, np.ndarray] = {}
    for name in names:
        ws = raw_windows[name]
        valid = ws.targets[ws.targets >= 0]
        counts[name] = np.bincount(valid, minlength=num_classes).astype(np.int64)
    return counts


def pick_validation_sessions(
    names: Sequence[str],
    class_names: Sequence[str],
    raw_windows: Dict[str, WindowSet],
) -> List[str]:
    """Automatic fallback: greedily choose sessions so every class has validation data."""
    n_classes = len(class_names)
    counts = session_class_window_counts(raw_windows, names, n_classes)
    totals = sum((counts[n] for n in names), np.zeros(n_classes, dtype=np.int64))
    targets = np.array([
        min(30, max(1, int(round(float(totals[c]) * 0.25)))) if totals[c] > 0 else 0
        for c in range(n_classes)
    ], dtype=np.int64)
    val: List[str] = []
    val_counts = np.zeros(n_classes, dtype=np.int64)
    remaining = set(names)
    while True:
        deficits = np.maximum(0, targets - val_counts)
        if not bool(np.any(deficits > 0)):
            break
        best_name = None
        best_score: Optional[Tuple[int, int, str]] = None
        for name in sorted(remaining):
            sc = counts[name]
            # Leave enough windows for training in every class.
            feasible = True
            for c in range(n_classes):
                if totals[c] <= 0:
                    continue
                left = totals[c] - val_counts[c] - sc[c]
                need_left = max(1, int(totals[c] * 0.25))
                if sc[c] > 0 and left < need_left:
                    feasible = False
                    break
            if not feasible:
                continue
            gain = int(np.sum(np.minimum(sc, deficits)))
            if gain <= 0:
                continue
            score = (gain, -int(sc.sum()), name)
            if best_score is None or score[:2] > best_score[:2] or (
                score[:2] == best_score[:2] and name < str(best_score[2])
            ):
                best_score = score
                best_name = name
        if best_name is None:
            break
        val.append(best_name)
        val_counts += counts[best_name]
        remaining.remove(best_name)
    if not val and len(names) > 1:
        # Fallback for tiny datasets: hold out the last session.
        val = [names[-1]]
    return val


def gather_windows(
    names: Sequence[str],
    raw_windows: Dict[str, WindowSet],
    mean: np.ndarray,
    std: np.ndarray,
) -> Tuple[np.ndarray, np.ndarray]:
    xs: List[np.ndarray] = []
    ys: List[np.ndarray] = []
    for name in names:
        ws = raw_windows[name]
        keep = ws.targets >= 0
        if not bool(keep.any()):
            continue
        xs.append(normalize_windows(ws.windows[keep], mean, std))
        ys.append(ws.targets[keep].astype(np.int64))
    if not xs:
        raise ValueError("所选会话没有可用训练窗口")
    return np.concatenate(xs, axis=0), np.concatenate(ys, axis=0)


# ---------------------------------------------------------------------------
# Model training
# ---------------------------------------------------------------------------

def train_single_model(
    train_x_np: np.ndarray,
    train_y_np: np.ndarray,
    num_classes: int,
    preset: Dict[str, object],
    device: torch.device,
    class_names: Sequence[str],
    log_prefix: str = "",
) -> Tuple[nn.Module, Dict[str, object], float]:
    """Train one ActionTCN; return (model on device, metadata, seconds)."""
    seed = int(preset["seed"])
    set_seed(seed)
    epochs = int(preset["epochs"])
    batch_size = int(preset["batch_size"])
    lr = float(preset["lr"])
    weight_decay = float(preset["weight_decay"])
    dropout = float(preset["dropout"])
    label_smoothing = float(preset["label_smoothing"])
    weight_mode = str(preset["class_weight"])

    counts = np.bincount(train_y_np, minlength=num_classes).astype(np.int64)
    class_weights = class_weights_for(counts, weight_mode)
    x_train = torch.from_numpy(train_x_np).to(device)
    y_train = torch.from_numpy(train_y_np.astype(np.int64)).to(device)
    n_train = int(y_train.numel())

    model = ActionTCN(in_channels=len(FEATURE_CHANNELS), num_classes=num_classes, dropout=dropout).to(device)
    n_params = count_parameters(model)
    criterion = nn.CrossEntropyLoss(
        weight=torch.from_numpy(class_weights).to(device),
        label_smoothing=label_smoothing,
    )
    optimizer = torch.optim.AdamW(model.parameters(), lr=lr, weight_decay=weight_decay)
    scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(
        optimizer, T_max=max(1, epochs), eta_min=lr * 0.02
    )

    print(
        f"{log_prefix} train_windows={n_train} params={n_params} seed={seed} "
        f"weights={np.round(class_weights, 3).tolist()}"
    )
    history: List[float] = []
    t0 = time.perf_counter()
    for epoch in range(epochs):
        model.train()
        perm = torch.randperm(n_train, device=device)
        total_loss = torch.zeros((), dtype=torch.float32, device=device)
        for start in range(0, n_train, batch_size):
            idx = perm[start : start + batch_size]
            xb = augment_batch(x_train[idx])
            yb = y_train[idx]
            optimizer.zero_grad(set_to_none=True)
            logits = model(xb)
            loss = criterion(logits, yb)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            optimizer.step()
            total_loss = total_loss + loss.detach() * int(idx.numel())
        scheduler.step()
        history.append(float(total_loss.item()) / max(1, n_train))
        if (epoch + 1) % 40 == 0 or epoch == 0 or epoch == epochs - 1:
            print(f"{log_prefix}   epoch {epoch + 1:3d}/{epochs} loss={history[-1]:.4f}")
    seconds = time.perf_counter() - t0
    meta: Dict[str, object] = {
        "class_weight": weight_mode,
        "epochs": epochs,
        "batch_size": batch_size,
        "lr": lr,
        "weight_decay": weight_decay,
        "dropout": dropout,
        "label_smoothing": label_smoothing,
        "seed": seed,
        "train_windows": n_train,
        "train_window_counts": {
            str(name): int(counts[i]) for i, name in enumerate(class_names)
        },
        "class_weights": [float(v) for v in class_weights],
        "parameters": n_params,
        "final_train_loss": float(np.mean(history[-5:])) if history else 0.0,
        "train_seconds": float(seconds),
    }
    return model, meta, seconds


# ---------------------------------------------------------------------------
# Report helpers
# ---------------------------------------------------------------------------

def _md_table(headers: Sequence[str], rows: Sequence[Sequence[object]]) -> str:
    lines = ["| " + " | ".join(str(h) for h in headers) + " |",
             "| " + " | ".join("---" for _ in headers) + " |"]
    for row in rows:
        lines.append("| " + " | ".join(str(v) for v in row) + " |")
    return "\n".join(lines)


def _metrics_table(metrics: Dict[str, object], class_names: Sequence[str]) -> str:
    rows = []
    for name in class_names:
        d = metrics["per_class"].get(str(name), {})
        rows.append([
            name, f"{d.get('precision', 0.0):.3f}", f"{d.get('recall', 0.0):.3f}",
            f"{d.get('f1', 0.0):.3f}", int(d.get("support", 0)),
        ])
    return _md_table(["类别", "precision", "recall", "F1", "support"], rows)


def _confusion_table(metrics: Dict[str, object], class_names: Sequence[str]) -> str:
    cm = metrics["confusion_matrix"]
    rows = []
    for i, name in enumerate(class_names):
        rows.append([name] + [int(v) for v in cm[i]])
    return _md_table(["真实\\预测"] + list(class_names), rows)


def build_report_md(config: Dict[str, object], metrics: Dict[str, object]) -> str:
    classes = list(config["classes"])
    lines: List[str] = []
    lines.append("# 动作识别模型训练报告")
    lines.append("")
    lines.append(f"- 生成时间：{metrics.get('created_at')}")
    lines.append(f"- 模型产物：`{config.get('out_dir', '')}`")
    device = metrics.get("device", {})
    lines.append(f"- 训练设备：`{device.get('used')}`"
                 + (f"（{device.get('xpu_name')}）" if device.get("xpu_name") else ""))
    lines.append(f"- PyTorch：`{metrics.get('torch_version')}`，Python：`{metrics.get('python_version')}`")
    lines.append(f"- 类别（{len(classes)}）：{' / '.join(classes)}")
    lw = int(config.get("label_window_frames", WINDOW_FRAMES))
    lines.append(f"- 输入：25 Hz，因果上下文窗 {WINDOW_FRAMES} 帧（{WINDOW_FRAMES * DT_S:.2f} s），"
                 f"标签窗 {lw} 帧（{lw * DT_S:.2f} s），纯度阈值 {LABEL_OVERLAP_THRESHOLD:.0%}")
    model_info = config.get("model", {})
    lines.append(f"- 模型：{model_info.get('name', 'ActionTCN')}，参数量 {model_info.get('parameters')}，"
                 f"输出类别数 {len(classes)}")
    training = config.get("training", {})
    lines.append(f"- 最终模型：在全部训练会话上训练，选中候选 `{training.get('selected_preset')}`；"
                 f"导出 `{config.get('model_file')}`")
    lines.append("")
    lines.append("## 候选模型（会话级留出验证）")
    lines.append("")
    val_sessions = metrics.get("validation_sessions", [])
    lines.append(f"验证会话（{len(val_sessions)}）：" + "、".join(f"`{n}`" for n in val_sessions))
    lines.append("")
    cand_rows = []
    for c in metrics.get("candidate_results", []):
        m = c["validation_metrics"]
        cand_rows.append([
            c["preset"], c["meta"].get("class_weight", ""), c["meta"].get("label_window", ""),
            c["meta"].get("train_stride", ""), c["meta"].get("epochs", ""),
            c["meta"].get("batch_size", ""), c["meta"].get("train_windows", ""),
            f"{m['accuracy']:.3f}", f"{m['macro_f1']:.3f}", f"{c['train_seconds']:.1f}s",
            "★" if c["preset"] == metrics.get("best_preset") else "",
        ])
    lines.append(_md_table(
        ["候选", "class_weight", "标签窗", "stride", "epochs", "batch", "训练窗口", "验证准确率",
         "验证 macro-F1", "耗时", "选中"],
        cand_rows,
    ))
    lines.append("")
    lines.append(f"选择标准：验证 macro-F1 最高（准确率作为次序）；最终在全部会话上重新训练选中配置并只导出一个模型文件。")
    lines.append("")
    best = next((c for c in metrics.get("candidate_results", []) if c["preset"] == metrics.get("best_preset")), None)
    if best is not None:
        vm = best["validation_metrics"]
        lines.append("### 选中候选的验证指标（留出会话）")
        lines.append("")
        lines.append(f"样本数：{vm['samples']}，准确率：{vm['accuracy']:.3f}，macro-F1：{vm['macro_f1']:.3f}，"
                     f"weighted-F1：{vm['weighted_f1']:.3f}")
        lines.append("")
        lines.append(_metrics_table(vm, classes))
        lines.append("")
        lines.append(_confusion_table(vm, classes))
        lines.append("")
    final = metrics.get("final", {})
    lines.append("### 最终导出")
    lines.append("")
    lines.append(f"- 训练窗口数：{final.get('train_windows')}；训练耗时：{final.get('train_seconds', 0.0):.1f}s")
    ec = final.get("export_check", {})
    lines.append(f"- TorchScript 导出一致性：最大概率误差 {ec.get('max_abs_prob_diff', 0.0):.2e}，"
                 f"argmax 一致率 {ec.get('argmax_match', 1.0):.4f}")
    if metrics.get("training_sessions"):
        lines.append(f"- 最终训练会话（{len(metrics['training_sessions'])}）："
                     + "、".join(f"`{n}`" for n in metrics["training_sessions"]))
    lines.append("")
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def parse_presets(arg: str) -> List[str]:
    text = str(arg or "all").strip()
    if text.lower() == "all":
        return list(CANDIDATE_PRESETS.keys())
    names = [p.strip() for p in text.split(",") if p.strip()]
    unknown = [n for n in names if n not in CANDIDATE_PRESETS]
    if unknown or not names:
        raise SystemExit(f"未知候选预设: {unknown}；可选: {', '.join(CANDIDATE_PRESETS)} 或 all")
    return names


def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Train dynamic-class Sensor Forward action TCN")
    parser.add_argument("--data-dir", type=Path, default=DEFAULT_DATA_DIR)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    parser.add_argument("--report-dir", type=Path, default=DEFAULT_REPORT_DIR,
                        help="评估报告输出目录（默认在 git 忽略的 host/data/reports/action）")
    parser.add_argument("--labels-file", type=Path, default=None,
                        help="用于决定类别顺序的 labels.json；默认 data-dir 上一级的 labels.json")
    parser.add_argument("--val-sessions", nargs="*", default=None,
                        help="指定留出验证的会话目录名（不指定时自动选择）")
    parser.add_argument("--presets", default="all",
                        help=f"逗号分隔的候选预设，或 all；可选: {', '.join(CANDIDATE_PRESETS)}")
    parser.add_argument("--device", choices=["auto", "xpu", "cpu"], default="auto")
    parser.add_argument("--results-md", type=Path, default=None,
                        help="可选：额外复制一份 Markdown 报告到指定路径")
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    args.data_dir = Path(args.data_dir).resolve()
    args.out_dir = Path(args.out_dir).resolve()
    args.report_dir = Path(args.report_dir).resolve()
    args.report_dir.mkdir(parents=True, exist_ok=True)
    args.out_dir.mkdir(parents=True, exist_ok=True)

    session_dirs = discover_sessions(args.data_dir)
    if len(session_dirs) < 2:
        raise SystemExit(f"至少需要 2 个会话目录（每个目录含 raw.csv）：{args.data_dir}")
    sessions = [load_session(p) for p in session_dirs]
    sessions_by_name = {s.name: s for s in sessions}
    names = [s.name for s in sessions]

    labels_file = args.labels_file if args.labels_file is not None else (args.data_dir.parent / "labels.json")
    preferred_order = read_labels_config(labels_file)
    classes = discover_classes(sessions, preferred_order=preferred_order)
    class_list = list(classes)
    num_classes = len(class_list)
    colors = colors_for_classes(class_list)

    print(f"[data] {len(sessions)} sessions from {args.data_dir}")
    print(f"[classes] {num_classes}: {' / '.join(class_list)}"
          + (f" (order from {labels_file.name})" if preferred_order else ""))
    for s in sessions:
        cnt = np.bincount(encode_labels(s.frame_label_names, class_list), minlength=num_classes)
        print(f"  - {s.name}: raw={s.raw_sample_count} grid={s.grid_t.size} dur={s.grid_t[-1]:.2f}s "
              + ", ".join(f"{n}:{int(c)}" for n, c in zip(class_list, cnt)))

    encoded = prepare_encoded_sessions(sessions, class_list)
    windows_cache: Dict[Tuple[int, int, int], Dict[str, WindowSet]] = {}
    VAL_STRIDE = 2

    def raw_windows_for(
        label_window: int, stride: int, window_frames: int = WINDOW_FRAMES
    ) -> Dict[str, WindowSet]:
        key = (int(window_frames), int(label_window), int(stride))
        if key not in windows_cache:
            windows_cache[key] = slice_raw_windows(
                names, sessions_by_name, encoded, num_classes,
                window_frames=int(window_frames), label_window_frames=int(label_window),
                stride_frames=int(stride),
            )
        return windows_cache[key]

    raw_windows_default = raw_windows_for(WINDOW_FRAMES, STRIDE_FRAMES)
    raw_windows_eval = raw_windows_for(WINDOW_FRAMES, VAL_STRIDE)

    # Validation split (explicit or automatic).
    if args.val_sessions:
        unknown = [n for n in args.val_sessions if n not in sessions_by_name]
        if unknown:
            raise SystemExit(f"--val-sessions 中包含未知会话: {unknown}")
        val_names = [n for n in names if n in set(args.val_sessions)]
    else:
        val_names = pick_validation_sessions(names, class_list, raw_windows_default)
    if not val_names or len(val_names) >= len(names):
        raise SystemExit("验证会话划分无效：至少保留 1 个训练会话和 1 个验证会话")
    train_names = [n for n in names if n not in set(val_names)]
    print(f"[split] validation ({len(val_names)}): {', '.join(val_names)}")
    print(f"[split] training   ({len(train_names)}): {', '.join(train_names)}")

    train_sessions = [sessions_by_name[n] for n in train_names]
    val_sessions = [sessions_by_name[n] for n in val_names]
    mean_val, std_val = compute_norm_stats(train_sessions)

    device, device_info = resolve_device(args.device)
    print(f"[device] requested={args.device} used={device.type}"
          + (f" ({device_info.get('xpu_name')})" if device_info.get("xpu_name") else ""))

    preset_names = parse_presets(args.presets)
    candidate_results: List[Dict[str, object]] = []
    best_preset_name: Optional[str] = None
    best_key: Optional[Tuple[float, float]] = None

    for preset_name in preset_names:
        preset = dict(CANDIDATE_PRESETS[preset_name])
        label_window = int(preset.get("label_window", WINDOW_FRAMES))
        stride = int(preset.get("train_stride", STRIDE_FRAMES))

        raw_train = raw_windows_for(label_window, stride)
        train_x_np, train_y_np = gather_windows(train_names, raw_train, mean_val, std_val)
        train_counts = np.bincount(train_y_np, minlength=num_classes)

        raw_val = raw_windows_for(label_window, VAL_STRIDE)
        val_x_np, val_y_np = gather_windows(val_names, raw_val, mean_val, std_val)
        val_counts = np.bincount(val_y_np, minlength=num_classes)

        print(f"\n[candidate] {preset_name}: {preset}")
        print(f"[{preset_name}] label_window={label_window} stride={stride}; "
              "train windows: "
              + ", ".join(f"{n}:{int(c)}" for n, c in zip(class_list, train_counts))
              + " | val windows: "
              + ", ".join(f"{n}:{int(c)}" for n, c in zip(class_list, val_counts)))

        set_seed(int(preset["seed"]))
        model, meta, seconds = train_single_model(
            train_x_np, train_y_np, num_classes, preset, device, class_list,
            log_prefix=f"[{preset_name}]",
        )
        meta["label_window"] = label_window
        meta["train_stride"] = stride

        val_x_t = torch.from_numpy(val_x_np).to(device)
        probs = predict_probs_tensor(model, val_x_t)
        val_pred = np.argmax(probs, axis=1).astype(np.int64) if probs.size else np.zeros(0, dtype=np.int64)
        val_metrics = compute_metrics(val_y_np, val_pred, class_list)
        print(
            f"[{preset_name}] val acc={val_metrics['accuracy']:.3f} "
            f"macroF1={val_metrics['macro_f1']:.3f} time={seconds:.1f}s"
        )
        candidate_results.append({
            "preset": preset_name,
            "meta": meta,
            "validation_metrics": val_metrics,
            "train_seconds": float(seconds),
        })
        key = (float(val_metrics["macro_f1"]), float(val_metrics["accuracy"]))
        if best_key is None or key > best_key:
            best_key = key
            best_preset_name = preset_name

    assert best_preset_name is not None
    print(f"\n[select] best preset: {best_preset_name} "
          f"(val macroF1={best_key[0]:.3f}, acc={best_key[1]:.3f})")

    # Retrain the selected preset on ALL sessions.
    best_preset = dict(CANDIDATE_PRESETS[best_preset_name])
    best_stride = int(best_preset.get("train_stride", STRIDE_FRAMES))
    best_label_window = int(best_preset.get("label_window", WINDOW_FRAMES))
    mean_all, std_all = compute_norm_stats(sessions)
    raw_windows_final = raw_windows_for(best_label_window, best_stride)
    all_x_np, all_y_np = gather_windows(names, raw_windows_final, mean_all, std_all)
    print(f"[final] training on all {len(names)} sessions; label_window={best_label_window}; "
          f"stride={best_stride}; windows={len(all_y_np)}")
    final_model, final_meta, final_seconds = train_single_model(
        all_x_np, all_y_np, num_classes, best_preset, device, class_list,
        log_prefix="[final]",
    )
    final_meta["train_stride"] = best_stride
    final_meta["label_window"] = best_label_window

    # Export single raw-input TorchScript model.
    model_path = args.out_dir / "model.pt"
    backbone_cpu = copy.deepcopy(final_model).to("cpu").eval()
    wrapper = RawInputClassifier(backbone_cpu, mean_all, std_all).eval()
    scripted = torch.jit.script(wrapper)
    scripted.save(str(model_path))
    # Remove obsolete fold/checkpoint weight files; keep only the single best model.
    for old in args.out_dir.glob("fold_*.pt"):
        old.unlink()
    if args.report_dir.resolve() != args.out_dir.resolve():
        for stale in ("metrics.json", "metrics.md"):
            p = args.out_dir / stale
            if p.exists():
                p.unlink()
    reloaded = torch.jit.load(str(model_path), map_location="cpu")
    raw_parts: List[np.ndarray] = []
    for n in val_names:
        ws = raw_windows_eval[n]
        keep = ws.targets >= 0
        if bool(keep.any()):
            raw_parts.append(ws.windows[keep])
    raw_check = (
        np.concatenate(raw_parts, axis=0)[:512].astype(np.float32)
        if raw_parts else np.zeros((0, 5, WINDOW_FRAMES), dtype=np.float32)
    )
    # The exported wrapper embeds the final all-session normalization stats,
    # so compare against in-memory probabilities normalized with the same stats.
    norm_check = normalize_windows(raw_check, mean_all, std_all)
    with torch.inference_mode():
        inmem = predict_probs_tensor(
            final_model, torch.from_numpy(np.ascontiguousarray(norm_check)).to(device)
        ) if len(norm_check) else np.zeros((0, 0), dtype=np.float32)
    scripted_probs = predict_probs_scripted(reloaded, raw_check)
    max_diff = float(np.max(np.abs(scripted_probs - inmem))) if inmem.size and scripted_probs.size else 0.0
    match = (
        float(np.mean(np.argmax(scripted_probs, axis=1) == np.argmax(inmem, axis=1)))
        if inmem.size and scripted_probs.size else 1.0
    )
    if max_diff > 2e-3:
        print(f"[warn] final TorchScript parity diff is {max_diff:.4e}")
    print(f"[export] {model_path} max_diff={max_diff:.2e} argmax_match={match:.4f}")

    created_at = datetime.now().astimezone().isoformat(timespec="seconds")
    n_params = count_parameters(final_model)
    config: Dict[str, object] = {
        "format": "sensor-forward-action",
        "version": 2,
        "created_at": created_at,
        "classes": class_list,
        "colors": colors,
        "sample_rate_hz": float(SAMPLE_RATE_HZ),
        "dt_s": float(DT_S),
        "window_frames": int(WINDOW_FRAMES),
        "window_seconds": float(WINDOW_FRAMES * DT_S),
        "label_window_frames": int(best_label_window),
        "label_window_seconds": float(best_label_window * DT_S),
        "stride_frames": int(best_stride),
        "stride_seconds": float(best_stride * DT_S),
        "window_overlap": float(1.0 - best_stride / WINDOW_FRAMES),
        "inference_stride_frames": 1,
        "label_overlap_threshold": float(LABEL_OVERLAP_THRESHOLD),
        "gap_threshold_s": float(GAP_THRESHOLD_S),
        "feature_channels": list(FEATURE_CHANNELS),
        "normalized_channels": 4,
        "model_file": model_path.name,
        "model": {
            "name": "ActionTCN",
            "parameters": n_params,
            "in_channels": len(FEATURE_CHANNELS),
            "num_classes": num_classes,
            "dropout": float(best_preset["dropout"]),
            "dilations": [1, 1, 2, 4],
            "kernel_size": 5,
        },
        "training": {
            "method": "session-holdout-candidate-selection + full-data-final",
            "selected_preset": best_preset_name,
            "train_stride": int(best_stride),
            "label_window": int(best_label_window),
            "epochs": int(best_preset["epochs"]),
            "batch_size": int(best_preset["batch_size"]),
            "lr": float(best_preset["lr"]),
            "weight_decay": float(best_preset["weight_decay"]),
            "dropout": float(best_preset["dropout"]),
            "label_smoothing": float(best_preset["label_smoothing"]),
            "class_weight": str(best_preset["class_weight"]),
            "seed": int(best_preset["seed"]),
            "augment": True,
            "device": device.type,
        },
    }
    metrics: Dict[str, object] = {
        "created_at": created_at,
        "device": device_info,
        "torch_version": torch.__version__,
        "python_version": platform.python_version(),
        "platform": platform.platform(),
        "classes": class_list,
        "colors": colors,
        "validation_sessions": val_names,
        "training_sessions": train_names,
        "final_training_sessions": names,
        "best_preset": best_preset_name,
        "candidate_results": candidate_results,
        "final": {
            **final_meta,
            "train_seconds": float(final_seconds),
            "train_windows": int(len(all_y_np)),
            "train_window_counts": {
                str(name): int(v) for name, v in zip(class_list, np.bincount(all_y_np, minlength=num_classes))
            },
            "export_check": {"max_abs_prob_diff": max_diff, "argmax_match": match},
        },
    }

    (args.out_dir / "config.json").write_text(
        json.dumps(config, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    report_config = dict(config)
    report_config["out_dir"] = str(args.out_dir)
    report = build_report_md(report_config, metrics)
    (args.report_dir / "metrics.json").write_text(
        json.dumps(metrics, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    (args.report_dir / "metrics.md").write_text(report, encoding="utf-8")
    if args.results_md is not None:
        rp = Path(args.results_md)
        rp.parent.mkdir(parents=True, exist_ok=True)
        rp.write_text(report, encoding="utf-8")

    print("\n===== Summary =====")
    print("classes:", " / ".join(class_list))
    print("best preset:", best_preset_name)
    best_result = next(c for c in candidate_results if c["preset"] == best_preset_name)
    bm = best_result["validation_metrics"]
    print(f"validation: acc={bm['accuracy']:.3f} macroF1={bm['macro_f1']:.3f} "
          f"weightedF1={bm['weighted_f1']:.3f} samples={bm['samples']}")
    print(f"model: {model_path}")
    print(f"config: {args.out_dir / 'config.json'}")
    print(f"report: {args.report_dir / 'metrics.json'} / metrics.md")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
