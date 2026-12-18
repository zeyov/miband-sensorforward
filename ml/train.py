"""Train 4-fold leave-one-session-out action classifier and export TorchScript.

Usage (from repository root, inside ml/.venv-xpu):
    python -m ml.train
    python -m ml.train --device cpu --epochs 120 --results-md ml/RESULTS.md
"""
from __future__ import annotations

import argparse
import json
import platform
import random
import time
from datetime import datetime
from pathlib import Path
from typing import Dict, List, Optional, Sequence, Tuple

import numpy as np
import torch
import torch.nn as nn
from sklearn.metrics import confusion_matrix, precision_recall_fscore_support

from .data import (
    CLASS_COLORS,
    CLASS_NAMES,
    DT_S,
    FEATURE_CHANNELS,
    GAP_THRESHOLD_S,
    LABEL_OVERLAP_THRESHOLD,
    NUM_CLASSES,
    SAMPLE_RATE_HZ,
    STRIDE_FRAMES,
    WINDOW_FRAMES,
    WINDOW_OVERLAP,
    ResampledSession,
    WindowSet,
    compute_norm_stats,
    discover_sessions,
    load_session,
    normalize_features,
    slice_windows,
)
from .model import ActionTCN, count_parameters, export_torchscript

REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_DATA_DIR = REPO_ROOT / "host" / "data" / "sessions"
DEFAULT_OUT_DIR = REPO_ROOT / "host" / "data" / "models" / "action"
FORMAT_VERSION = "sensor-forward-action-v1"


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
    y_true: Sequence[int], y_pred: Sequence[int], class_names: Sequence[str] = CLASS_NAMES
) -> Dict[str, object]:
    """Accuracy, present-class macro-F1, per-class P/R/F1 and confusion matrix.

    ``macro_f1`` averages only over classes with true support > 0, because a
    held-out session may not contain both rotation directions. The combined
    out-of-fold metrics include all four classes.
    """
    t = np.asarray(y_true, dtype=np.int64)
    p = np.asarray(y_pred, dtype=np.int64)
    n_classes = len(class_names)
    if t.size == 0:
        return {
            "samples": 0,
            "accuracy": 0.0,
            "macro_f1": 0.0,
            "weighted_f1": 0.0,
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
        per_class[name] = {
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

def normalize_windows(
    raw_windows: np.ndarray, mean: np.ndarray, std: np.ndarray
) -> np.ndarray:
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
def predict_probs_tensor(
    model: nn.Module, x: torch.Tensor, batch_size: int = 1024
) -> np.ndarray:
    model.eval()
    outs: List[torch.Tensor] = []
    for start in range(0, int(x.size(0)), batch_size):
        logits = model(x[start : start + batch_size])
        outs.append(torch.softmax(logits, dim=1))
    if not outs:
        return np.zeros((0, NUM_CLASSES), dtype=np.float32)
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
        return np.zeros((0, NUM_CLASSES), dtype=np.float32)
    return torch.cat(outs, dim=0).numpy().astype(np.float32)


# ---------------------------------------------------------------------------
# Training
# ---------------------------------------------------------------------------

def train_fold(
    fold_idx: int,
    held_out: ResampledSession,
    train_sessions: Sequence[ResampledSession],
    args: argparse.Namespace,
    device: torch.device,
    out_dir: Path,
) -> Tuple[Dict[str, object], np.ndarray, np.ndarray, np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
    """Train one fold and return metadata + OOF prediction arrays."""
    seed = int(args.seed) + fold_idx
    set_seed(seed)

    mean, std = compute_norm_stats(train_sessions)

    train_raw_parts: List[np.ndarray] = []
    train_target_parts: List[np.ndarray] = []
    for session in train_sessions:
        ws = slice_windows(
            session.raw_features, session.frame_labels,
            window_frames=WINDOW_FRAMES, stride_frames=STRIDE_FRAMES,
            overlap_threshold=LABEL_OVERLAP_THRESHOLD,
        )
        keep = ws.targets >= 0
        train_raw_parts.append(ws.windows[keep])
        train_target_parts.append(ws.targets[keep])
    train_raw = np.concatenate(train_raw_parts, axis=0)
    train_y_np = np.concatenate(train_target_parts, axis=0)
    train_x_np = normalize_windows(train_raw, mean, std)

    class_counts = np.bincount(train_y_np, minlength=NUM_CLASSES).astype(np.float64)
    present = class_counts > 0
    class_weights = np.zeros(NUM_CLASSES, dtype=np.float32)
    class_weights[present] = (
        class_counts[present].sum() / (present.sum() * class_counts[present])
    ).astype(np.float32)

    x_train = torch.from_numpy(train_x_np).to(device)
    y_train = torch.from_numpy(train_y_np.astype(np.int64)).to(device)
    n_train = int(y_train.numel())

    # Held-out evaluation sets: stride-5 windows and every-frame (stride-1) windows.
    test_ws5 = slice_windows(
        held_out.raw_features, held_out.frame_labels,
        window_frames=WINDOW_FRAMES, stride_frames=STRIDE_FRAMES,
        overlap_threshold=LABEL_OVERLAP_THRESHOLD,
    )
    test5_valid = test_ws5.targets >= 0
    test5_x = torch.from_numpy(normalize_windows(test_ws5.windows, mean, std)).to(device)

    frame_ws = slice_windows(
        held_out.raw_features, held_out.frame_labels,
        window_frames=WINDOW_FRAMES, stride_frames=1,
        overlap_threshold=LABEL_OVERLAP_THRESHOLD,
    )
    frame_x = torch.from_numpy(normalize_windows(frame_ws.windows, mean, std)).to(device)

    model = ActionTCN(
        in_channels=len(FEATURE_CHANNELS), num_classes=NUM_CLASSES, dropout=args.dropout
    ).to(device)
    n_params = count_parameters(model)
    criterion = nn.CrossEntropyLoss(
        weight=torch.from_numpy(class_weights).to(device),
        label_smoothing=args.label_smoothing,
    )
    optimizer = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=args.weight_decay)
    scheduler = torch.optim.lr_scheduler.CosineAnnealingLR(
        optimizer, T_max=args.epochs, eta_min=args.lr * 0.02
    )

    print(
        f"[fold {fold_idx}] held_out={held_out.name} train_windows={n_train} "
        f"weights={np.round(class_weights, 3).tolist()} params={n_params} seed={seed}"
    )
    history: List[float] = []
    t0 = time.perf_counter()
    for epoch in range(args.epochs):
        model.train()
        perm = torch.randperm(n_train, device=device)
        total_loss = torch.zeros((), dtype=torch.float32, device=device)
        for start in range(0, n_train, args.batch_size):
            idx = perm[start : start + args.batch_size]
            xb = x_train[idx]
            yb = y_train[idx]
            if not args.no_augment:
                xb = augment_batch(xb)
            optimizer.zero_grad(set_to_none=True)
            logits = model(xb)
            loss = criterion(logits, yb)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            optimizer.step()
            total_loss = total_loss + loss.detach() * int(idx.numel())
        scheduler.step()
        history.append(float(total_loss.item()) / max(1, n_train))
        if (epoch + 1) % 20 == 0 or epoch == 0 or epoch == args.epochs - 1:
            print(f"  epoch {epoch + 1:3d}/{args.epochs} loss={history[-1]:.4f}")
    train_seconds = time.perf_counter() - t0
    final_train_loss = float(np.mean(history[-5:])) if history else 0.0

    # In-memory probabilities (normalized inputs).
    probs5 = predict_probs_tensor(model, test5_x)
    probs_frame = predict_probs_tensor(model, frame_x)
    y_true5 = test_ws5.targets[test5_valid]
    y_pred5 = np.argmax(probs5[test5_valid], axis=1) if int(test5_valid.sum()) else np.zeros(0, dtype=np.int64)
    metrics_window = compute_metrics(y_true5, y_pred5)

    frame_pred = np.argmax(probs_frame, axis=1) if probs_frame.size else np.zeros(0, dtype=np.int64)
    frame_true_all = held_out.frame_labels[frame_ws.ends]
    metrics_frame_end = compute_metrics(frame_true_all, frame_pred)
    frame_valid = frame_ws.targets >= 0
    metrics_frame_majority = compute_metrics(
        frame_ws.targets[frame_valid], frame_pred[frame_valid]
    )

    # Export raw-input TorchScript and verify against in-memory model.
    fold_file = f"fold_{fold_idx}.pt"
    fold_path = out_dir / fold_file
    export_torchscript(model, mean, std, fold_path)
    reloaded = torch.jit.load(str(fold_path), map_location="cpu")
    probs_script = predict_probs_scripted(reloaded, frame_ws.windows)
    max_abs_diff = float(np.max(np.abs(probs_script - probs_frame))) if probs_frame.size else 0.0
    argmax_match = (
        float(np.mean(np.argmax(probs_script, axis=1) == frame_pred)) if frame_pred.size else 1.0
    )
    print(
        f"  train_time={train_seconds:.2f}s | window acc={metrics_window['accuracy']:.3f} "
        f"macroF1={metrics_window['macro_f1']:.3f} | frame acc={metrics_frame_end['accuracy']:.3f} "
        f"| export max_diff={max_abs_diff:.2e} match={argmax_match:.4f}"
    )
    if max_abs_diff > 2e-3:
        print(f"  [warn] fold {fold_idx} TorchScript parity diff is {max_abs_diff:.4e}")

    fold_info: Dict[str, object] = {
        "index": fold_idx,
        "file": fold_file,
        "held_out_session": held_out.name,
        "seed": seed,
        "epochs": int(args.epochs),
        "batch_size": int(args.batch_size),
        "lr": float(args.lr),
        "weight_decay": float(args.weight_decay),
        "dropout": float(args.dropout),
        "label_smoothing": float(args.label_smoothing),
        "augment": not bool(args.no_augment),
        "parameters": n_params,
        "train_windows": n_train,
        "train_window_counts": {
            name: int(class_counts[i]) for i, name in enumerate(CLASS_NAMES)
        },
        "class_weights": [float(v) for v in class_weights],
        "mean": [float(v) for v in mean],
        "std": [float(v) for v in std],
        "final_train_loss": final_train_loss,
        "train_loss_first": float(history[0]) if history else 0.0,
        "train_seconds": float(train_seconds),
        "metrics_window_majority": metrics_window,
        "metrics_frame_window_majority": metrics_frame_majority,
        "metrics_frame_at_window_end": metrics_frame_end,
        "test_windows": {
            "total": int(len(test_ws5)),
            "eligible": int(test5_valid.sum()),
            "ambiguous": int((~test5_valid).sum()),
            "eligible_counts": {
                name: int(v) for name, v in zip(
                    CLASS_NAMES, np.bincount(y_true5, minlength=NUM_CLASSES)
                )
            },
        },
        "export_check": {
            "max_abs_prob_diff": max_abs_diff,
            "argmax_match": argmax_match,
        },
    }
    return (
        fold_info,
        y_true5.astype(np.int64),
        y_pred5.astype(np.int64),
        frame_true_all.astype(np.int64),
        frame_pred.astype(np.int64),
        frame_ws.targets[frame_valid].astype(np.int64),
        frame_pred[frame_valid].astype(np.int64),
    )


# ---------------------------------------------------------------------------
# Report
# ---------------------------------------------------------------------------

def _md_table(headers: Sequence[str], rows: Sequence[Sequence[object]]) -> str:
    lines = ["| " + " | ".join(str(h) for h in headers) + " |",
             "| " + " | ".join("---" for _ in headers) + " |"]
    for row in rows:
        lines.append("| " + " | ".join(str(v) for v in row) + " |")
    return "\n".join(lines)


def _metrics_table(metrics: Dict[str, object]) -> str:
    rows = []
    for name in CLASS_NAMES:
        d = metrics["per_class"].get(name, {})
        rows.append([
            name, f"{d.get('precision', 0.0):.3f}", f"{d.get('recall', 0.0):.3f}",
            f"{d.get('f1', 0.0):.3f}", int(d.get("support", 0)),
        ])
    return _md_table(["类别", "precision", "recall", "F1", "support"], rows)


def _confusion_table(metrics: Dict[str, object]) -> str:
    cm = metrics["confusion_matrix"]
    rows = []
    for i, name in enumerate(CLASS_NAMES):
        rows.append([name] + [int(v) for v in cm[i]])
    return _md_table(["真实\\预测"] + list(CLASS_NAMES), rows)


def build_report_md(config: Dict[str, object], metrics: Dict[str, object]) -> str:
    lines: List[str] = []
    lines.append("# 动作识别模型训练报告")
    lines.append("")
    lines.append(f"- 生成时间：{config.get('created_at')}")
    lines.append(f"- 数据目录：`{config.get('data_dir')}`")
    lines.append(f"- 模型产物：`{config.get('out_dir')}`")
    device = metrics.get("device", {})
    lines.append(f"- 训练设备：`{device.get('used')}`"
                 + (f"（{device.get('xpu_name')}）" if device.get("xpu_name") else ""))
    lines.append(f"- PyTorch：`{metrics.get('torch_version')}`，Python：`{metrics.get('python_version')}`")
    lines.append(f"- 输入：25 Hz，因果窗 {WINDOW_FRAMES} 帧（{WINDOW_FRAMES * DT_S:.2f} s），"
                 f"训练步长 {STRIDE_FRAMES} 帧（{STRIDE_FRAMES * DT_S:.1f} s，重叠 {WINDOW_OVERLAP:.0%}），"
                 f"窗口标签纯度阈值 {LABEL_OVERLAP_THRESHOLD:.0%}")
    lines.append(f"- 模型：ActionTCN，参数量 {config.get('model', {}).get('parameters')}，"
                 f"类别：{' / '.join(CLASS_NAMES)}")
    lines.append("")
    valid_folds = config["folds"]
    skipped = config.get("skipped_folds") or config.get("training", {}).get("skipped_folds", [])
    lines.append(f"## {len(valid_folds)} 折留一交叉验证（LOSO）")
    lines.append("")
    if skipped:
        lines.append("### 未评估的留出折")
        lines.append("")
        for item in skipped:
            missing = "、".join(item.get("missing_classes", []))
            lines.append(
                f"- 会话 `{item.get('held_out_session')}`（折 {item.get('index')}）未训练："
                f"其余训练会话缺少类别 `{missing}`，无法做完整留出评估。"
            )
        lines.append("")
        lines.append("训练好的折模型（`config.json` 的 `folds`）才用于实时集成推理。")
        lines.append("")
    fold_rows = []
    for fold in config["folds"]:
        wm = fold["metrics_window_majority"]
        fm = fold["metrics_frame_window_majority"]
        fe = fold["metrics_frame_at_window_end"]
        tw = fold["test_windows"]
        fold_rows.append([
            fold["index"], fold["held_out_session"], f"{tw['eligible']}/{tw['total']}",
            f"{wm['accuracy']:.3f}", f"{wm['macro_f1']:.3f}",
            f"{fm['accuracy']:.3f}", f"{fm['macro_f1']:.3f}",
            f"{fe['accuracy']:.3f}", f"{fe['macro_f1']:.3f}",
            f"{fold['train_seconds']:.2f}s",
        ])
    lines.append(_md_table(
        ["折", "留出会话", "可用窗口", "窗准确率", "窗 macro-F1",
         "逐帧(窗多数)", "逐帧 macro-F1", "逐帧(帧真值)", "帧 macro-F1", "训练耗时"],
        fold_rows,
    ))
    lines.append("")
    lines.append("### 汇总（全部折外推结果）")
    lines.append("")
    overall = metrics["overall"]
    lines.append("| 评估口径 | 样本数 | 准确率 | macro-F1 | weighted-F1 |")
    lines.append("| --- | --- | --- | --- | --- |")
    for key, label in (
        ("window_majority", "窗口多数标签（0.2s 步长，纯度≥60%）"),
        ("frame_window_majority", "逐帧，对应当前窗多数标签（40ms 步长，纯度≥60%）"),
        ("frame_at_window_end", "逐帧，对应窗末帧真实标签（40ms 步长，含过渡延迟）"),
    ):
        m = overall[key]
        lines.append(f"| {label} | {m['samples']} | {m['accuracy']:.3f} | "
                     f"{m['macro_f1']:.3f} | {m['weighted_f1']:.3f} |")
    lines.append("")
    lines.append("### 窗口多数标签评估（0.2s 步长，全部折外推）")
    lines.append("")
    lines.append(_metrics_table(overall["window_majority"]))
    lines.append("")
    lines.append(_confusion_table(overall["window_majority"]))
    lines.append("")
    lines.append("### 逐帧评估：对应当前窗多数标签（40ms 步长，全部折外推）")
    lines.append("")
    lines.append(_metrics_table(overall["frame_window_majority"]))
    lines.append("")
    lines.append("### 逐帧评估：对应窗末帧真实标签（40ms 步长，全部折外推）")
    lines.append("")
    lines.append(_metrics_table(overall["frame_at_window_end"]))
    lines.append("")
    lines.append("### 说明")
    lines.append("")
    oof_support = {
        name: int(overall["window_majority"]["per_class"].get(name, {}).get("support", 0))
        for name in CLASS_NAMES
    }
    missing_oof = [name for name in CLASS_NAMES if oof_support[name] == 0]
    lines.append("- 每折留出一个完整会话做测试，归一化统计量与训练只使用其余会话；"
                 "不使用随机窗口切分。")
    if missing_oof:
        lines.append("- **注意**：以下类别在所有未评估的留出会话中都没有测试样本："
                     + "、".join(missing_oof)
                     + "；这些类别的跨会话泛化没有得到验证，需要补充对应会话数据后再评估。")
    if skipped:
        lines.append("- 被跳过的折是因为训练集中缺少留出会话包含的类别（没有对应类别样本）；"
                     "这些折模型不参与实时集成的概率平均。")
    coverage = "（本次汇总覆盖全部四类）。" if not missing_oof else "；没有测试样本的类别见上方“注意”。"
    lines.append("- 留出会话通常只包含一个旋转方向（顺时针或逆时针），因此单折和汇总的 macro-F1 "
                 "只在有真实样本的类别上平均" + coverage)
    lines.append("- 窗口多数标签口径衡量窗口分类本身；逐帧（窗末真值）口径包含因果窗的设计延迟："
                 "动作切换后需要约 0.48 s 才达到 60% 窗占比。")
    lines.append(f"- 实时推理集成 {len(valid_folds)} 个训练好的折模型（概率平均）；"
                 "LOSO 指标只使用未见过该会话的对应折模型，无泄漏。")
    lines.append("")
    return "\n".join(lines) + "\n"


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def parse_args(argv: Optional[Sequence[str]] = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Train Sensor Forward action TCN (LOSO)")
    parser.add_argument("--data-dir", type=Path, default=DEFAULT_DATA_DIR)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    parser.add_argument("--device", choices=["auto", "xpu", "cpu"], default="auto")
    parser.add_argument("--epochs", type=int, default=160)
    parser.add_argument("--batch-size", type=int, default=64)
    parser.add_argument("--lr", type=float, default=1e-3)
    parser.add_argument("--weight-decay", type=float, default=1e-3)
    parser.add_argument("--dropout", type=float, default=0.2)
    parser.add_argument("--label-smoothing", type=float, default=0.05)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--no-augment", action="store_true", help="关闭训练数据增强")
    parser.add_argument("--results-md", type=Path, default=None,
                        help="可选：额外输出一份 Markdown 报告到指定位置（如 ml/RESULTS.md）")
    return parser.parse_args(argv)


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = parse_args(argv)
    args.data_dir = Path(args.data_dir).resolve()
    args.out_dir = Path(args.out_dir).resolve()
    args.out_dir.mkdir(parents=True, exist_ok=True)

    session_dirs = discover_sessions(args.data_dir)
    if len(session_dirs) < 2:
        raise SystemExit(f"至少需要 2 个会话目录（每个目录含 raw.csv）：{args.data_dir}")
    sessions = [load_session(p) for p in session_dirs]
    print(f"[data] {len(sessions)} sessions from {args.data_dir}")
    for s in sessions:
        counts = np.bincount(s.frame_labels, minlength=NUM_CLASSES)
        print(f"  - {s.name}: raw={s.raw_sample_count} grid={s.grid_t.size} "
              f"dur={s.grid_t[-1]:.2f}s labels="
              + ", ".join(f"{n}:{int(c)}" for n, c in zip(CLASS_NAMES, counts)))

    # Stale fold models from earlier runs must not be picked up by ensemble loading.
    for old in args.out_dir.glob("fold_*.pt"):
        old.unlink()

    def window_classes(session: ResampledSession) -> set:
        ws = slice_windows(
            session.raw_features, session.frame_labels,
            window_frames=WINDOW_FRAMES, stride_frames=STRIDE_FRAMES,
            overlap_threshold=LABEL_OVERLAP_THRESHOLD,
        )
        valid = ws.targets[ws.targets >= 0]
        return {int(v) for v in np.unique(valid)}

    per_session_classes = [window_classes(s) for s in sessions]

    device, device_info = resolve_device(args.device)
    print(f"[device] requested={args.device} used={device.type}"
          + (f" ({device_info.get('xpu_name')})" if device_info.get("xpu_name") else ""))

    set_seed(args.seed)
    fold_infos: List[Dict[str, object]] = []
    skipped_folds: List[Dict[str, object]] = []
    oof_w_true, oof_w_pred = [], []
    oof_f_true, oof_f_pred = [], []
    oof_m_true, oof_m_pred = [], []

    for fold_idx, held_out in enumerate(sessions):
        required = per_session_classes[fold_idx]
        available = set().union(*(per_session_classes[j] for j in range(len(sessions)) if j != fold_idx))
        missing = sorted(required - available)
        if missing:
            missing_names = [CLASS_NAMES[i] for i in missing]
            skipped_folds.append({
                "index": fold_idx,
                "held_out_session": held_out.name,
                "missing_classes": missing_names,
                "reason": "training sessions have no windows of held-out class(es)",
            })
            print(f"[fold {fold_idx}] skip held_out={held_out.name}: "
                  f"training lacks class(es) {missing_names}")
            continue
        train_sessions = [s for i, s in enumerate(sessions) if i != fold_idx]
        (
            info, w_true, w_pred, f_true, f_pred, m_true, m_pred
        ) = train_fold(fold_idx, held_out, train_sessions, args, device, args.out_dir)
        fold_infos.append(info)
        oof_w_true.append(w_true); oof_w_pred.append(w_pred)
        oof_f_true.append(f_true); oof_f_pred.append(f_pred)
        oof_m_true.append(m_true); oof_m_pred.append(m_pred)

    if not fold_infos:
        raise SystemExit("没有可训练的折：每个留出折的训练集都缺少留出会话包含的类别。")

    overall = {
        "window_majority": compute_metrics(
            np.concatenate(oof_w_true), np.concatenate(oof_w_pred)
        ),
        "frame_window_majority": compute_metrics(
            np.concatenate(oof_m_true), np.concatenate(oof_m_pred)
        ),
        "frame_at_window_end": compute_metrics(
            np.concatenate(oof_f_true), np.concatenate(oof_f_pred)
        ),
    }

    created_at = datetime.now().astimezone().isoformat(timespec="seconds")
    n_params = int(fold_infos[0]["parameters"]) if fold_infos else 0
    config: Dict[str, object] = {
        "format": FORMAT_VERSION,
        "version": 1,
        "created_at": created_at,
        "data_dir": str(args.data_dir),
        "out_dir": str(args.out_dir),
        "classes": list(CLASS_NAMES),
        "colors": dict(CLASS_COLORS),
        "sample_rate_hz": float(SAMPLE_RATE_HZ),
        "dt_s": float(DT_S),
        "window_frames": int(WINDOW_FRAMES),
        "window_seconds": float(WINDOW_FRAMES * DT_S),
        "stride_frames": int(STRIDE_FRAMES),
        "stride_seconds": float(STRIDE_FRAMES * DT_S),
        "window_overlap": float(WINDOW_OVERLAP),
        "label_overlap_threshold": float(LABEL_OVERLAP_THRESHOLD),
        "gap_threshold_s": float(GAP_THRESHOLD_S),
        "feature_channels": list(FEATURE_CHANNELS),
        "normalized_channels": 4,
        "ensemble": "mean of softmax probabilities over folds",
        "model": {
            "name": "ActionTCN",
            "parameters": n_params,
            "in_channels": len(FEATURE_CHANNELS),
            "num_classes": NUM_CLASSES,
            "dropout": float(args.dropout),
            "dilations": [1, 1, 2, 4],
            "kernel_size": 5,
        },
        "training": {
            "method": "leave-one-session-out",
            "valid_folds": len(fold_infos),
            "skipped_folds": skipped_folds,
            "epochs": int(args.epochs),
            "batch_size": int(args.batch_size),
            "lr": float(args.lr),
            "weight_decay": float(args.weight_decay),
            "label_smoothing": float(args.label_smoothing),
            "seed": int(args.seed),
            "augment": not bool(args.no_augment),
            "device": device.type,
        },
        "folds": fold_infos,
    }
    metrics: Dict[str, object] = {
        "created_at": created_at,
        "device": device_info,
        "torch_version": torch.__version__,
        "python_version": platform.python_version(),
        "platform": platform.platform(),
        "sessions": [s.name for s in sessions],
        "skipped_folds": skipped_folds,
        "overall": overall,
    }

    (args.out_dir / "config.json").write_text(
        json.dumps(config, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    (args.out_dir / "metrics.json").write_text(
        json.dumps(metrics, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    report = build_report_md(config, metrics)
    (args.out_dir / "metrics.md").write_text(report, encoding="utf-8")
    if args.results_md is not None:
        results_path = Path(args.results_md)
        results_path.parent.mkdir(parents=True, exist_ok=True)
        results_path.write_text(report, encoding="utf-8")

    print("\n===== Overall out-of-fold =====")
    for key, label in (
        ("window_majority", "window majority (0.2s stride)"),
        ("frame_window_majority", "per-frame vs trailing-window majority"),
        ("frame_at_window_end", "per-frame vs frame-at-window-end truth"),
    ):
        m = overall[key]
        print(f"{label}: n={m['samples']} acc={m['accuracy']:.3f} "
              f"macroF1={m['macro_f1']:.3f} weightedF1={m['weighted_f1']:.3f}")
    print(f"\nArtifacts written to: {args.out_dir}")
    print(f"Config: {args.out_dir / 'config.json'}")
    print(f"Metrics: {args.out_dir / 'metrics.json'} / metrics.md")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
