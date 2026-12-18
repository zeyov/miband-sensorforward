"""Convert the exported Sensor Forward TorchScript action model to LiteRT (.tflite).

Requires: torch (CPU), tensorflow-cpu (tested with 2.20.0), numpy.
Tested on Windows with Python 3.12.

Usage (from repo root):
    python gesture-android/tools/convert_model.py
    python gesture-android/tools/convert_model.py --torchscript host/data/models/action/model.pt \
        --config host/data/models/action/config.json \
        --out-dir gesture-android/app/src/main/assets/model
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
from typing import Dict, List, Tuple

import numpy as np
import torch


def _bn_fuse(w: np.ndarray, b: np.ndarray, gamma: np.ndarray, beta: np.ndarray,
             mean: np.ndarray, var: np.ndarray, eps: float = 1e-5) -> Tuple[np.ndarray, np.ndarray]:
    scale = gamma / np.sqrt(var + eps)
    w_fused = w * scale.reshape((-1,) + (1,) * (w.ndim - 1))
    b_fused = (b - mean) * scale + beta
    return w_fused.astype(np.float32), b_fused.astype(np.float32)


def _nfused(sd: Dict[str, torch.Tensor], prefix: str) -> Tuple[np.ndarray, np.ndarray]:
    g = lambda k: sd[f"{prefix}.{k}"].detach().cpu().numpy().astype(np.float64)
    return _bn_fuse(g("0.conv.weight"), g("0.conv.bias"), g("1.weight"), g("1.bias"),
                    g("1.running_mean"), g("1.running_var"))


def _block_weights(sd: Dict[str, torch.Tensor], prefix: str) -> Dict[str, np.ndarray]:
    g = lambda k: sd[f"{prefix}.{k}"].detach().cpu().numpy().astype(np.float64)
    dw_w, dw_b = _bn_fuse(g("depthwise.conv.weight"), g("depthwise.conv.bias"),
                          g("bn1.weight"), g("bn1.bias"), g("bn1.running_mean"), g("bn1.running_var"))
    pw_w, pw_b = _bn_fuse(g("pointwise.conv.weight"), g("pointwise.conv.bias"),
                          g("bn2.weight"), g("bn2.bias"), g("bn2.running_mean"), g("bn2.running_var"))
    res_w = g("residual.weight") if f"{prefix}.residual.weight" in sd else None
    res_b = g("residual.bias") if f"{prefix}.residual.bias" in sd else None
    return {
        "dw_w": dw_w, "dw_b": dw_b, "pw_w": pw_w, "pw_b": pw_b,
        "res_w": res_w.astype(np.float32) if res_w is not None else None,
        "res_b": res_b.astype(np.float32) if res_b is not None else None,
    }


def convert(torchscript: Path, config_path: Path, out_dir: Path) -> None:
    import tensorflow as tf

    config = json.loads(config_path.read_text(encoding="utf-8"))
    classes: List[str] = list(config["classes"])
    colors = dict(config.get("colors", {}))
    window_frames = int(config["window_frames"])
    in_channels = len(config.get("feature_channels", ["x", "y", "z", "mag", "gap"]))
    num_classes = len(classes)

    scripted = torch.jit.load(str(torchscript), map_location="cpu")
    scripted.eval()
    sd = scripted.state_dict()
    mean = sd["mean"].detach().cpu().numpy().astype(np.float32).reshape(4)
    std = sd["std"].detach().cpu().numpy().astype(np.float32).reshape(4)

    stem_w_torch, stem_b = _nfused(sd, "backbone.stem")
    stem_w = stem_w_torch.transpose(2, 1, 0).astype(np.float32)  # [k, in, out]
    stem_k = int(stem_w_torch.shape[2])

    blocks = [_block_weights(sd, f"backbone.block{i}") for i in (1, 2, 3)]
    for blk in blocks:
        blk["dil"] = None  # filled by caller
    dilations = [1, 2, 4]
    head_w = sd["backbone.head.weight"].detach().cpu().numpy().astype(np.float32)  # [out, 192]
    head_b = sd["backbone.head.bias"].detach().cpu().numpy().astype(np.float32)

    def conv1d_causal(x, w, b, dilation):
        k = int(w.shape[0])
        pad = (k - 1) * dilation
        if pad:
            x = tf.pad(x, [[0, 0], [pad, 0], [0, 0]])
        y = tf.nn.conv1d(x, w, stride=1, padding="VALID", dilations=dilation)
        return tf.nn.bias_add(y, b)

    def depthwise_causal(x, w_kc, idx, pad, b):
        # x: [B, L, C]; w_kc: [k, C]; idx: [L, k] of padded frame indices
        x_pad = tf.pad(x, [[0, 0], [pad, 0], [0, 0]])
        gathered = tf.gather(x_pad, idx, axis=1)          # [B, L, k, C]
        y = tf.reduce_sum(gathered * w_kc[None, None, :, :], axis=2)
        return y + b

    class Wrapper(tf.Module):
        def __init__(self) -> None:
            super().__init__()
            self.mean_t = tf.constant(mean.reshape(1, 1, 4))
            self.std_t = tf.constant(std.reshape(1, 1, 4))
            self.stem_w = tf.constant(stem_w)
            self.stem_b = tf.constant(stem_b)
            self.stem_k = stem_k
            self.blocks = []
            for blk, dil in zip(blocks, dilations):
                dw_torch = blk["dw_w"]                 # [C, 1, k]
                c_out, _, k = dw_torch.shape
                pad = (int(k) - 1) * int(dil)
                idx = np.array([[t + j * int(dil) for j in range(int(k))] for t in range(window_frames)], dtype=np.int32)
                self.blocks.append({
                    "dw_w": tf.constant(dw_torch.reshape(int(c_out), int(k)).T.astype(np.float32)),  # [k, C]
                    "dw_b": tf.constant(blk["dw_b"]),
                    "dw_idx": tf.constant(idx),
                    "dw_pad": int(pad),
                    "pw_w": tf.constant(blk["pw_w"].transpose(2, 1, 0)),  # [1,in,out]
                    "pw_b": tf.constant(blk["pw_b"]),
                    "res_w": tf.constant(blk["res_w"].transpose(2, 1, 0)) if blk["res_w"] is not None else None,
                    "res_b": tf.constant(blk["res_b"]) if blk["res_b"] is not None else None,
                    "dil": int(dil),
                })
            self.head_w = tf.constant(head_w.T)  # [192, out]
            self.head_b = tf.constant(head_b)

        @tf.function(input_signature=[tf.TensorSpec([1, in_channels, window_frames], tf.float32, name="raw")])
        def __call__(self, raw):
            # raw: [1, C, W] -> normalized first 4 channels + gap [1, W, C]
            x4 = tf.transpose(raw[:, :4, :], [0, 2, 1])  # [1, W, 4]
            normed = (x4 - self.mean_t) / self.std_t
            gap = tf.transpose(raw[:, 4:5, :], [0, 2, 1])
            x = tf.concat([normed, gap], axis=-1)  # [1, W, 5]
            h = tf.nn.relu(conv1d_causal(x, self.stem_w, self.stem_b, 1))
            for blk in self.blocks:
                dw = depthwise_causal(h, blk["dw_w"], blk["dw_idx"], blk["dw_pad"], blk["dw_b"])
                dw = tf.nn.relu(dw)
                pw = conv1d_causal(dw, blk["pw_w"], blk["pw_b"], 1)
                if blk["res_w"] is not None:
                    res = conv1d_causal(h, blk["res_w"], blk["res_b"], 1)
                else:
                    res = h
                h = tf.nn.relu(pw + res)
            last = h[:, -1, :]
            avg = tf.reduce_mean(h, axis=1)
            mx = tf.reduce_max(h, axis=1)
            feats = tf.concat([last, avg, mx], axis=-1)
            return tf.matmul(feats, self.head_w) + self.head_b

    wrapper = Wrapper()
    concrete = wrapper.__call__.get_concrete_function()

    # ---- Numerical parity: TorchScript vs TensorFlow wrapper ----
    rng = np.random.default_rng(1234)
    test_raw = rng.normal(size=(24, in_channels, window_frames)).astype(np.float32)
    # Add a few realistic-shaped windows (constant + sine) for sanity.
    t = np.arange(window_frames, dtype=np.float32) * 0.04
    realistic = np.zeros((4, in_channels, window_frames), dtype=np.float32)
    for i in range(4):
        realistic[i, 0] = 0.8 * np.sin(2 * np.pi * (1.0 + 0.3 * i) * t)
        realistic[i, 1] = 0.5 * np.cos(2 * np.pi * (1.0 + 0.3 * i) * t)
        realistic[i, 2] = 9.8 + 0.4 * np.sin(2 * np.pi * 2.0 * t)
        realistic[i, 3] = np.sqrt(realistic[i, 0] ** 2 + realistic[i, 1] ** 2 + realistic[i, 2] ** 2)
        realistic[i, 4] = 0.0
    test_raw = np.concatenate([test_raw, realistic], axis=0)

    with torch.inference_mode():
        torch_logits = np.concatenate([
            scripted(torch.from_numpy(test_raw[i:i + 1])).numpy() for i in range(len(test_raw))
        ], axis=0)
    tf_logits = np.concatenate([
        wrapper(tf.constant(test_raw[i:i + 1])).numpy() for i in range(len(test_raw))
    ], axis=0)
    max_diff_tf = float(np.max(np.abs(tf_logits - torch_logits)))
    print(f"[parity] PyTorch vs TensorFlow max abs diff: {max_diff_tf:.3e}")

    converter = tf.lite.TFLiteConverter.from_concrete_functions([concrete], wrapper)
    converter.target_spec.supported_ops = [tf.lite.OpsSet.TFLITE_BUILTINS]
    converter.optimizations = []
    tflite_model = converter.convert()
    print(f"[convert] tflite size: {len(tflite_model)} bytes")

    interpreter = tf.lite.Interpreter(model_content=tflite_model)
    interpreter.allocate_tensors()
    inp = interpreter.get_input_details()[0]
    out = interpreter.get_output_details()[0]
    print("[tflite] input", inp["shape"].tolist(), inp["dtype"], "output", out["shape"].tolist(), out["dtype"])
    interp_logits = []
    for i in range(len(test_raw)):
        interpreter.set_tensor(inp["index"], test_raw[i:i + 1])
        interpreter.invoke()
        interp_logits.append(interpreter.get_tensor(out["index"])[0])
    interp_logits = np.stack(interp_logits, axis=0)
    max_diff_lite = float(np.max(np.abs(interp_logits - torch_logits)))
    print(f"[parity] PyTorch vs TFLite max abs diff: {max_diff_lite:.3e}")
    if not np.isfinite(max_diff_lite) or max_diff_lite > 1e-3:
        raise SystemExit("TFLite parity check failed")

    out_dir = Path(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    model_name = "gesture_model.tflite"
    (out_dir / model_name).write_bytes(tflite_model)
    android_config = {
        "format": "sensor-forward-gesture-litert-v1",
        "classes": classes,
        "colors": colors,
        "sample_rate_hz": float(config.get("sample_rate_hz", 25.0)),
        "dt_s": float(config.get("dt_s", 0.04)),
        "window_frames": window_frames,
        "window_seconds": float(window_frames * float(config.get("dt_s", 0.04))),
        "label_window_frames": int(config.get("label_window_frames", window_frames)),
        "label_window_seconds": float(int(config.get("label_window_frames", window_frames)) * float(config.get("dt_s", 0.04))),
        "gap_threshold_s": float(config.get("gap_threshold_s", 0.15)),
        "label_overlap_threshold": float(config.get("label_overlap_threshold", 0.6)),
        "feature_channels": list(config.get("feature_channels", ["x", "y", "z", "mag", "gap"])),
        "model_file": model_name,
        "input_shape": [1, in_channels, window_frames],
        "source_torchscript": "action/model.pt",
        "training": {
            "classes": len(classes),
            "num_classes": num_classes,
        },
    }
    (out_dir / "gesture_model_config.json").write_text(
        json.dumps(android_config, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(f"[saved] {out_dir / model_name}")
    print(f"[saved] {out_dir / 'gesture_model_config.json'}")


def main() -> None:
    root = Path(__file__).resolve().parents[2]
    parser = argparse.ArgumentParser()
    parser.add_argument("--torchscript", type=Path, default=root / "host/data/models/action/model.pt")
    parser.add_argument("--config", type=Path, default=root / "host/data/models/action/config.json")
    parser.add_argument("--out-dir", type=Path, default=root / "gesture-android/app/src/main/assets/model")
    args = parser.parse_args()
    convert(args.torchscript, args.config, args.out_dir)


if __name__ == "__main__":
    main()
