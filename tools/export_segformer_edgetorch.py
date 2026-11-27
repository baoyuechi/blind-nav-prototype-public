#!/usr/bin/env python3
"""SegFormer-B0（5 类）→ TFLite，走 ai-edge-torch（直接 PyTorch，不经 ONNX）。

## 为什么放弃 onnx2tf

ONNX 那条路本身是通的——导出后 onnxruntime 与 PyTorch 的最大误差 1.76e-05、
argmax 逐像素 100% 一致。卡在 ONNX→TF 的转换上，两次不同的失败：
  1. opset 17：LayerNorm 融合算子让 keras 初始化器拿到 (None,) 形状，直接 TypeError
  2. opset 16：退化成基础算子后，`stages.0/blocks.0/mlp/fc1/Add` 出现
     [?,16384,128] 与 [1,128,1] 的广播不兼容（TF 与 ONNX 的广播规则差异）
这两条都不是参数能绕开的，是转换器对这类 ViT 结构的已知短板。

ai-edge-torch 是 Google 自己的 PyTorch→LiteRT 路径，用 torch.export 而不是 ONNX，
不经过上面两个坑。

用法：
    HF_ENDPOINT=https://hf-mirror.com .venv-sem/bin/python tools/export_segformer_edgetorch.py \
        --out datasets/models
"""

import argparse
import os
import time
from pathlib import Path

import numpy as np
import torch
import torch.nn as nn

os.environ.setdefault("HF_ENDPOINT", "https://hf-mirror.com")

SRC = "nvidia/segformer-b0-finetuned-ade-512-512"
SIZE = 512
KEEP = [6, 11, 52, 9, 1]


class Logits(nn.Module):
    """把 HF 的 ModelOutput 拆成裸张量，导出器只认张量。"""

    def __init__(self, m):
        super().__init__()
        self.m = m

    def forward(self, x):
        return self.m(pixel_values=x).logits


def build():
    from transformers import SegformerForSemanticSegmentation
    m = SegformerForSemanticSegmentation.from_pretrained(SRC).eval()
    head = m.decode_head
    old = head.classifier
    new = nn.Conv2d(old.in_channels, len(KEEP), 1)
    with torch.no_grad():
        new.weight.copy_(old.weight.data[KEEP])
        new.bias.copy_(old.bias.data[KEEP])
    head.classifier = new
    return Logits(m).eval()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    ap.add_argument(
        "--nhwc", action="store_true",
        help="用 litert_torch.to_channel_last_io 转成 NHWC 输入/输出（GPU delegate 需要）",
    )
    args = ap.parse_args()
    out = Path(args.out)
    if not out.exists():
        out.mkdir(parents=True)
    name = "segformer_b0_ade5_nhwc.tflite" if args.nhwc else "segformer_b0_ade5.tflite"
    tfl = out / name

    model = build()
    dummy_nchw = torch.randn(1, 3, SIZE, SIZE)
    with torch.no_grad():
        ref = model(dummy_nchw).numpy()
    print("PyTorch 输出", ref.shape)

    import litert_torch   # ai-edge-torch 已更名为 litert-torch

    # NCHW 是 PyTorch 的布局，但 TFLite 的 conv 只认 NHWC，GPU delegate 更是硬要求。
    # to_channel_last_io 会把模型包一层并把 conv 等算子改写成 NHWC（不是套 transpose），
    # 输入输出随之变成 NHWC——这是让它能在 GPU 上跑通的前提。
    if args.nhwc:
        model = litert_torch.to_channel_last_io(model, args=[0], outputs=[0])
        dummy = torch.randn(1, SIZE, SIZE, 3)
        print("已转 NHWC：输入", tuple(dummy.shape))
    else:
        dummy = dummy_nchw

    print("转换中…")
    t0 = time.time()
    edge = litert_torch.convert(model, (dummy,))
    edge.export(str(tfl))
    print("耗时 %.0fs -> %s (%.1f MB)" % (
        time.time() - t0, tfl, os.path.getsize(tfl) / 1e6))

    from ai_edge_litert.interpreter import Interpreter
    it = Interpreter(model_path=str(tfl))
    it.allocate_tensors()
    inp, outp = it.get_input_details()[0], it.get_output_details()[0]
    print("输入", inp["shape"], inp["dtype"], "| 输出", outp["shape"])

    x = dummy.numpy()
    # dummy 可能已经是 NHWC（--nhwc 路径），只在确实是 NCHW 时才转
    if x.ndim == 4 and x.shape[1] == 3 and inp["shape"][-1] == 3:
        x = np.transpose(x, (0, 2, 3, 1))
    it.set_tensor(inp["index"], x.astype(inp["dtype"]))
    it.invoke()
    t = it.get_tensor(outp["index"])
    if t.shape[-1] == len(KEEP):
        t = np.transpose(t, (0, 3, 1, 2))
    print("TFLite 最大误差 %.2e | argmax 一致率 %.4f%%" % (
        np.abs(t - ref).max(), (t.argmax(1) == ref.argmax(1)).mean() * 100))

    for _ in range(2):
        it.set_tensor(inp["index"], x.astype(inp["dtype"]))
        it.invoke()
    t0 = time.time()
    for _ in range(5):
        it.set_tensor(inp["index"], x.astype(inp["dtype"]))
        it.invoke()
    print("TFLite CPU 单张 %.0f ms" % ((time.time() - t0) / 5 * 1000))


if __name__ == "__main__":
    main()
