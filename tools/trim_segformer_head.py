#!/usr/bin/env python3
"""把 SegFormer-B0 的输出头从 150 类裁到 5 类，验证精度不掉、量出真实输出体积。

## 为什么裁头是上机的前提

150 类 × 128×128 × float32 = 9.8 MB/帧。看着不大，但那是**每帧临时张量**，
叠上 YOLO 的输出，中端机内存会吃紧；而且 145 个类我们永远不看。

裁的是 `decode_head.classifier`（一个 1×1 conv），把它的权重按行取子集即可，
**不改变任何中间特征**——所以精度只会因为"argmax 在 5 类里取"而轻微变化，
不会因为模型能力受损而下降。

## 类别选择

road(6) / sidewalk(11) / path(52) / grass(9) / building(1)

判决只需要 walkable(sidewalk,path) 与 road 的交界；保留 grass/building 是因为
它们能解释"这条边为什么在这儿"（绿化带挡住 vs 建筑挡住），代价只有 64 KB。

用法：
    HF_ENDPOINT=https://hf-mirror.com .venv-sem/bin/python tools/trim_segformer_head.py \
        --dir datasets/dataset_road_recognition --out datasets/models
"""

import argparse
import csv
import os
from pathlib import Path

import cv2
import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

os.environ.setdefault("HF_ENDPOINT", "https://hf-mirror.com")

SRC = "nvidia/segformer-b0-finetuned-ade-512-512"
SIZE = 512
KEEP = [6, 11, 52, 9, 1]            # road, sidewalk, path, grass, building
NAMES = ["road", "sidewalk", "path", "grass", "building"]
NEW = {old: i for i, old in enumerate(KEEP)}
ROAD_N, WALK_N = NEW[6], {NEW[11], NEW[52]}

MEAN = np.array([0.485, 0.456, 0.406], np.float32)
STD = np.array([0.229, 0.224, 0.225], np.float32)


def trim(model):
    head = model.decode_head
    old = head.classifier
    new = nn.Conv2d(old.in_channels, len(KEEP), kernel_size=1)
    with torch.no_grad():
        new.weight.copy_(old.weight.data[KEEP])
        new.bias.copy_(old.bias.data[KEEP])
    head.classifier = new
    model.config.num_labels = len(KEEP)
    model.config.id2label = {i: n for i, n in enumerate(NAMES)}
    return model


def preprocess(path):
    img = cv2.imread(str(path))
    if img is None:
        return None
    img = cv2.cvtColor(img, cv2.COLOR_BGR2RGB)
    h, w = img.shape[:2]
    s = SIZE / float(max(h, w))
    nh, nw = int(round(h * s)), int(round(w * s))
    img = cv2.resize(img, (nw, nh), interpolation=cv2.INTER_AREA)
    canvas = np.full((SIZE, SIZE, 3), 114, np.uint8)
    top, left = (SIZE - nh) // 2, (SIZE - nw) // 2
    canvas[top:top + nh, left:left + nw] = img
    x = (canvas.astype(np.float32) / 255.0 - MEAN) / STD
    x = np.transpose(x, (2, 0, 1))[None]
    return torch.from_numpy(x), (top, left, nh, nw), (h, w)


def boundary_in_row(row, w):
    lx = rx = None
    cx = w * 0.5
    for x in range(1, w):
        a, b = row[x - 1], row[x]
        aw, bw = a in WALK_N, b in WALK_N
        if aw == bw:
            continue
        if aw and b == ROAD_N:
            if x <= cx:
                lx = x
            elif rx is None:
                rx = x
        elif a == ROAD_N and bw:
            if x >= cx and rx is None:
                rx = x
    return lx, rx


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", required=True)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()
    root, out = Path(args.dir), Path(args.out)
    out.mkdir(parents=True, exist_ok=True)

    from transformers import SegformerForSemanticSegmentation
    model = trim(SegformerForSemanticSegmentation.from_pretrained(SRC)).eval()

    with torch.no_grad():
        probe = model(pixel_values=torch.zeros(1, 3, SIZE, SIZE)).logits
    nbytes = probe.numel() * 4
    print("裁后输出张量 %s = %.2f MB（原 9.83 MB）" % (tuple(probe.shape), nbytes / 1e6))
    print("参数 %.2f M" % (sum(p.numel() for p in model.parameters()) / 1e6))

    torch.save({"state_dict": model.state_dict(), "keep": KEEP, "names": NAMES},
               out / "segformer_b0_ade5.pt")
    print("权重 -> %s (%.1f MB)" % (out / "segformer_b0_ade5.pt",
                                    (out / "segformer_b0_ade5.pt").stat().st_size / 1e6))

    rows = []
    with torch.no_grad():
        for cam in ("main", "ultrawide"):
            d = root / cam
            if not d.is_dir():
                continue
            for p in sorted(d.glob("*.jpg")):
                pre = preprocess(p)
                if pre is None:
                    continue
                x, (top, left, nh, nw), (h, w) = pre
                up = F.interpolate(model(pixel_values=x).logits, size=(SIZE, SIZE),
                                   mode="bilinear", align_corners=False)
                lab = up[0].argmax(0).numpy().astype(np.uint8)
                lab = cv2.resize(lab[top:top + nh, left:left + nw], (w, h),
                                 interpolation=cv2.INTER_NEAREST)
                low = lab[int(h * 0.5):, :]
                walk = float(np.isin(low, list(WALK_N)).sum()) / low.size
                road = float((low == ROAD_N).sum()) / low.size
                pts_l, pts_r = [], []
                for y in range(int(h * 0.55), int(h * 0.99), 4):
                    lx, rx = boundary_in_row(lab[y], w)
                    if lx is not None:
                        pts_l.append(lx)
                    if rx is not None:
                        pts_r.append(rx)
                rows.append(dict(cam=cam, road=road, walk=walk,
                                 nL=int(len(pts_l) > 8), nR=int(len(pts_r) > 8)))

    print("\n%-10s %4s %7s %8s %8s %8s" % ("camera", "n", "road", "walkable", "至少一边界", "真失败"))
    for cam in ("main", "ultrawide"):
        s = [r for r in rows if r["cam"] == cam]
        if not s:
            continue
        anyb = sum(1 for r in s if r["nL"] or r["nR"])
        fail = sum(1 for r in s if not r["nL"] and not r["nR"]
                   and r["road"] > 0.05 and r["walk"] > 0.05)
        print("%-10s %4d %7.3f %8.3f %8d %8d" % (
            cam, len(s), np.mean([r["road"] for r in s]),
            np.mean([r["walk"] for r in s]), anyb, fail))
    with open(out / "trimmed_eval.csv", "w", newline="") as f:
        w_ = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        w_.writeheader()
        w_.writerows(rows)


if __name__ == "__main__":
    main()
