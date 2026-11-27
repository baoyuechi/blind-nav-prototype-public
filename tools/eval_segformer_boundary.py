#!/usr/bin/env python3
"""SegFormer-B0（ADE20K 150 类）在夜行人行道照片上的边界可用性评估。

## 为什么跑这一版

上一轮已经确认：PIDNet-S(Cityscapes) 把人行道整个吞进 road（road 56% / sidewalk 3.8%），
而 ADE20K 训的 YOLO26n-sem 分得开（road 28% / sidewalk 29%，真失败仅 3/54）。
也就是说**关键在训练集，不在架构**。

那还剩一个没回答的问题：**在同一个 ADE20K 上，换更好的分割架构会不会更准？**
本脚本用 SegFormer-B0（MiT 编码器 + 全 MLP 解码器，3.75M 参数）跑同一批照片，
指标函数与 tools/eval_ade20k_boundary.py 逐行一致，保证两组数字可直接对比。

## 输入的取舍

* 512×512 letterbox 补边，不裁剪——裁掉的正是两侧边界
* 归一化用 ImageNet 均值方差（SegFormer 官方 ADE20K 配置就是这套）
* 输出是 1/4 分辨率的 logits（128×128），双线性上采样后再取 argmax

用法：
    HF_ENDPOINT=https://hf-mirror.com .venv-sem/bin/python tools/eval_segformer_boundary.py \
        --dir datasets/dataset_road_recognition --out datasets/dataset_road_recognition/segformer_eval
"""

import argparse
import csv
import os
from pathlib import Path

import cv2
import numpy as np
import torch
import torch.nn.functional as F

os.environ.setdefault("HF_ENDPOINT", "https://hf-mirror.com")

MODEL_ID = "nvidia/segformer-b0-finetuned-ade-512-512"
SIZE = 512

ROAD, SIDEWALK, PATH = 6, 11, 52
WALKABLE = {SIDEWALK, PATH}
LABELS = {6: "road", 11: "sidewalk", 52: "path", 13: "earth", 9: "grass", 1: "building"}
COLORS = {
    6: (128, 64, 128), 11: (0, 215, 255), 52: (0, 165, 255),
    9: (60, 140, 60), 13: (100, 100, 60), 1: (80, 80, 80),
}
MEAN = np.array([0.485, 0.456, 0.406], np.float32)
STD = np.array([0.229, 0.224, 0.225], np.float32)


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


def boundary_in_row(lab_row, w):
    left_x, right_x = None, None
    cx = w * 0.5
    for x in range(1, w):
        a, b = lab_row[x - 1], lab_row[x]
        aw, bw = a in WALKABLE, b in WALKABLE
        if aw == bw:
            continue
        if aw and b == ROAD:
            if x <= cx:
                left_x = x
            elif right_x is None:
                right_x = x
        elif a == ROAD and bw:
            if x >= cx and right_x is None:
                right_x = x
    return left_x, right_x


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", required=True)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()
    root, out = Path(args.dir), Path(args.out)
    out.mkdir(parents=True, exist_ok=True)

    from transformers import SegformerForSemanticSegmentation
    model = SegformerForSemanticSegmentation.from_pretrained(MODEL_ID).eval()
    id2 = model.config.id2label
    print("类别核对：", {k: id2.get(k, "?") for k in (1, 6, 9, 11, 52)})

    rows, thumbs = [], {"main": [], "ultrawide": []}
    with torch.no_grad():
        for cam in ("main", "ultrawide"):
            cam_dir = root / cam
            if not cam_dir.is_dir():
                continue
            for p in sorted(cam_dir.glob("*.jpg")):
                pre = preprocess(p)
                if pre is None:
                    continue
                x, (top, left, nh, nw), (h, w) = pre
                logits = model(pixel_values=x).logits          # 1×150×128×128
                up = F.interpolate(logits, size=(SIZE, SIZE), mode="bilinear", align_corners=False)
                lab = up[0].argmax(0).numpy().astype(np.uint8)
                lab = lab[top:top + nh, left:left + nw]
                lab_full = cv2.resize(lab, (w, h), interpolation=cv2.INTER_NEAREST)

                low = lab_full[int(h * 0.5):, :]
                frac = {k: float((low == k).sum()) / low.size for k in LABELS}
                walk = float(np.isin(low, list(WALKABLE)).sum()) / low.size

                xs_left, xs_right = [], []
                for y in range(int(h * 0.55), int(h * 0.99), 4):
                    lx, rx = boundary_in_row(lab_full[y], w)
                    if lx is not None:
                        xs_left.append((lx, y))
                    if rx is not None:
                        xs_right.append((rx, y))

                def x_at85(pts):
                    if len(pts) < 8:
                        return ""
                    ys = np.array([q[1] for q in pts], float)
                    xs = np.array([q[0] for q in pts], float)
                    a, b = np.polyfit(ys, xs, 1)
                    return "%+.3f" % ((a * (h * 0.85) + b) / w - 0.5)

                rows.append(dict(
                    file=p.name, cam=cam,
                    road="%.3f" % frac[ROAD], sidewalk="%.3f" % frac[SIDEWALK],
                    path="%.3f" % frac[PATH], walkable="%.3f" % walk,
                    both=int(frac[ROAD] > 0.05 and walk > 0.05),
                    L_x85=x_at85(xs_left), R_x85=x_at85(xs_right),
                    nL=int(len(xs_left) > 8), nR=int(len(xs_right) > 8),
                ))

                vis = cv2.cvtColor(cv2.resize(cv2.imread(str(p)), (w, h)), cv2.COLOR_BGR2RGB)
                overlay = vis.copy()
                for k, c in COLORS.items():
                    overlay[lab_full == k] = c
                vis = cv2.addWeighted(vis, 0.45, overlay, 0.55, 0)
                vis = cv2.cvtColor(vis, cv2.COLOR_RGB2BGR)
                for (lx, y) in xs_left[::3]:
                    cv2.circle(vis, (int(lx), int(y)), 2, (0, 255, 255), -1)
                for (rx, y) in xs_right[::3]:
                    cv2.circle(vis, (int(rx), int(y)), 2, (255, 128, 0), -1)
                thumbs[cam].append(vis)

    with open(out / "segformer_eval.csv", "w", newline="") as f:
        wr = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        wr.writeheader()
        wr.writerows(rows)

    print("%-10s %4s %7s %8s %8s %8s %8s %8s %8s" %
          ("camera", "n", "road", "sidewalk", "path", "walkable", "两类并存", "至少一边界", "真失败"))
    for cam in ("main", "ultrawide"):
        sub = [r for r in rows if r["cam"] == cam]
        if not sub:
            continue
        anyb = sum(1 for r in sub if r["nL"] or r["nR"])
        real_fail = sum(1 for r in sub
                        if not r["nL"] and not r["nR"]
                        and float(r["road"]) > 0.05 and float(r["walkable"]) > 0.05)
        print("%-10s %4d %7.3f %8.3f %8.3f %8.3f %8d %8d %8d" % (
            cam, len(sub),
            np.mean([float(r["road"]) for r in sub]),
            np.mean([float(r["sidewalk"]) for r in sub]),
            np.mean([float(r["path"]) for r in sub]),
            np.mean([float(r["walkable"]) for r in sub]),
            sum(r["both"] for r in sub), anyb, real_fail,
        ))

    for cam, items in thumbs.items():
        if not items:
            continue
        cw = 220
        cells = [cv2.resize(v, (cw, int(cw * v.shape[0] / v.shape[1])),
                            interpolation=cv2.INTER_AREA) for v in items]
        ch, cols = cells[0].shape[0], 6
        rr = (len(cells) + cols - 1) // cols
        canvas = np.zeros((rr * ch, cols * cw, 3), np.uint8)
        for k, c in enumerate(cells):
            r, cc = divmod(k, cols)
            canvas[r * ch:(r + 1) * ch, cc * cw:(cc + 1) * cw] = c
        cv2.imwrite(str(out / ("segformer_%s.jpg" % cam)), canvas, [cv2.IMWRITE_JPEG_QUALITY, 85])
        print("拼图：%s" % (out / ("segformer_%s.jpg" % cam)))


if __name__ == "__main__":
    main()
