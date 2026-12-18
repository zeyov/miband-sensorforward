"""Small causal TCN for 25 Hz wrist motion action classification."""
from __future__ import annotations

import copy
from pathlib import Path
from typing import Tuple

import torch
import torch.nn as nn

from .data import FEATURE_CHANNELS, NUM_CLASSES


class CausalConv1d(nn.Module):
    """Conv1d with left-only padding: output[t] only sees inputs <= t."""

    def __init__(
        self,
        in_channels: int,
        out_channels: int,
        kernel_size: int = 5,
        dilation: int = 1,
        groups: int = 1,
    ) -> None:
        super().__init__()
        self.padding = (kernel_size - 1) * dilation
        self.conv = nn.Conv1d(
            in_channels,
            out_channels,
            kernel_size,
            padding=self.padding,
            dilation=dilation,
            groups=groups,
        )

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        y = self.conv(x)
        # Conv1d padded both sides; keep the first L outputs so only left
        # (past) padding contributes.
        return y[:, :, : x.size(2)]


class TCNBlock(nn.Module):
    """Depthwise-separable causal residual block."""

    def __init__(
        self,
        in_channels: int,
        out_channels: int,
        kernel_size: int = 5,
        dilation: int = 1,
        dropout: float = 0.1,
    ) -> None:
        super().__init__()
        self.depthwise = CausalConv1d(
            in_channels, in_channels, kernel_size, dilation, groups=in_channels
        )
        self.bn1 = nn.BatchNorm1d(in_channels)
        self.relu1 = nn.ReLU()
        self.drop1 = nn.Dropout(dropout)
        self.pointwise = CausalConv1d(in_channels, out_channels, 1, 1)
        self.bn2 = nn.BatchNorm1d(out_channels)
        self.residual = (
            nn.Conv1d(in_channels, out_channels, 1)
            if in_channels != out_channels
            else nn.Identity()
        )
        self.relu2 = nn.ReLU()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        h = self.relu1(self.bn1(self.depthwise(x)))
        h = self.drop1(h)
        h = self.bn2(self.pointwise(h))
        return self.relu2(h + self.residual(x))


class ActionTCN(nn.Module):
    """Causal TCN operating on normalized [x, y, z, |a|, gap] windows."""

    def __init__(
        self,
        in_channels: int = len(FEATURE_CHANNELS),
        num_classes: int = NUM_CLASSES,
        dropout: float = 0.1,
    ) -> None:
        super().__init__()
        self.stem = nn.Sequential(
            CausalConv1d(in_channels, 32, kernel_size=5, dilation=1),
            nn.BatchNorm1d(32),
            nn.ReLU(),
        )
        self.block1 = TCNBlock(32, 48, kernel_size=5, dilation=1, dropout=dropout)
        self.block2 = TCNBlock(48, 64, kernel_size=5, dilation=2, dropout=dropout)
        self.block3 = TCNBlock(64, 64, kernel_size=5, dilation=4, dropout=dropout)
        self.head_dropout = nn.Dropout(0.2)
        self.head = nn.Linear(64 * 3, num_classes)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
        h = self.block3(self.block2(self.block1(self.stem(x))))
        last = h[:, :, -1]
        avg = h.mean(dim=2)
        mx = h.max(dim=2)[0]
        out = torch.cat([last, avg, mx], dim=1)
        return self.head(self.head_dropout(out))


class RawInputClassifier(nn.Module):
    """TorchScript-friendly wrapper: raw features in, logits out.

    The first 4 channels are normalized with fold statistics stored as
    buffers; the gap flag (channel 4) is passed through unchanged.
    """

    def __init__(
        self,
        backbone: nn.Module,
        mean: Tuple[float, ...] | torch.Tensor,
        std: Tuple[float, ...] | torch.Tensor,
    ) -> None:
        super().__init__()
        self.backbone = backbone
        mean_t = torch.as_tensor(mean, dtype=torch.float32).reshape(1, 4, 1).clone()
        std_t = torch.as_tensor(std, dtype=torch.float32).reshape(1, 4, 1).clone()
        self.register_buffer("mean", mean_t)
        self.register_buffer("std", std_t)

    def forward(self, raw: torch.Tensor) -> torch.Tensor:
        normed = (raw[:, :4, :] - self.mean) / self.std
        merged = torch.cat([normed, raw[:, 4:5, :]], dim=1)
        return self.backbone(merged)


def count_parameters(model: nn.Module) -> int:
    return int(sum(p.numel() for p in model.parameters()))


def export_torchscript(
    model: nn.Module,
    mean: Tuple[float, ...] | torch.Tensor,
    std: Tuple[float, ...] | torch.Tensor,
    path: Path,
) -> torch.jit.ScriptModule:
    """Export a trained normalized-input ActionTCN as a raw-input TorchScript."""
    backbone = copy.deepcopy(model).to("cpu").eval()
    wrapper = RawInputClassifier(backbone, mean, std).eval()
    scripted = torch.jit.script(wrapper)
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    scripted.save(str(path))
    return scripted


__all__ = [
    "CausalConv1d",
    "TCNBlock",
    "ActionTCN",
    "RawInputClassifier",
    "count_parameters",
    "export_torchscript",
]
