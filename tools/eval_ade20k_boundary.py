#!/usr/bin/env python3
"""ADE20K 分割模型（yolo26n-sem-ade20k.tflite）在夜行人行道照片上的边界可用性评估。

## 为什么要跑这一遍

PIDNet-S（Cityscapes）在同一批照片上把人行道整个吞进 `road`：
下半幅 road 56%、sidewalk 3.8%，54 张里只有 3 张能同时判出两类。
两种可能：
  (a) Cityscapes 的 `sidewalk` 类在中国夜间铺装上不迁移；
  (b) 这个任务本身在夜间不可做。

换一个**训练集完全不同**的模型跑同一批数据，就能把两者分开：
  ADE20K 也有 sidewalk(11) / road(6) / path(52)，但标注风格与采集来源都不同。
  它能分出来 → 是 Cityscapes 的锅，换数据集即可，不用训练。
  它也分不出来 → 是场景域差，必须本地微调。

## 模型 I/O（实测）

  input  (1, 3, 640, 640) float32，NCHW，预处理只做 /255（无 mean/std）
  output (1, 150, 640, 640) float32 —— 单帧 245 MB，所以必须逐张处理并立即释放
  推理 0.20 s/张（CPU），比 PIDNet 的 0.70 s 快 3.5 倍，且输出是全分辨率（边界更准）

4:3 的图必须 **letterbox 补边**，不能裁剪——裁掉的正是两侧的边界。

用法：
    .venv-sem/bin/python tools/eval_ade20k_boundary.py \
        --dir datasets/dataset_road_recognition --out datasets/dataset_road_recognition/ade20k_eval
"""

import argparse
import csv
from pathlib import Path

import cv2
import numpy as np
from ai_edge_litert.interpreter import Interpreter

MODEL = "verification/ade20k/yolo26n-sem-ade20k.tflite"
SIZE = 640

# ADE20K 150 类里与我们相关的几个（索引即输出通道序）
ROAD, SIDEWALK, PATH, EARTH, GRASS, FLOOR, BUILDING = 6, 11, 52, 13, 9, 3, 1
WALKABLE = {SIDEWALK, PATH}
LABELS = {6: "road", 11: "sidewalk", 52: "path", 13: "earth", 9: "grass", 1: "building"}

# 只画我们关心的几类，其余压暗，避免整幅图五颜六色看不清
COLORS = {
    6: (128, 64, 128),    # road  紫
    11: (0, 215, 255),    # sidewalk 橙黄
    52: (0, 165, 255),    # path 橙
    9: (60, 140, 60),     # grass 绿
    13: (100, 100, 60),   # earth
    1: (80, 80, 80),      # building 灰
}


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
    x = np.transpose(canvas.astype(np.float32) / 255.0, (2, 0, 1))[None]
    return x.astype(np.float32), (top, left, nh, nw), (h, w)


def boundary_in_row(lab_row, w):
    """walkable 与 road 的相邻边界，返回左右两侧最靠中心的位置。"""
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

    it = Interpreter(model_path=MODEL)
    it.allocate_tensors()
    inp, outp = it.get_input_details()[0], it.get_output_details()[0]

    rows, thumbs = [], {"main": [], "ultrawide": []}
    for cam in ("main", "ultrawide"):
        cam_dir = root / cam
        if not cam_dir.is_dir():
            continue
        for p in sorted(cam_dir.glob("*.jpg")):
            pre = preprocess(p)
            if pre is None:
                continue
            x, (top, left, nh, nw), (h, w) = pre
            it.set_tensor(inp["index"], x)
            it.invoke()
            lab = it.get_tensor(outp["index"])[0].argmax(0).astype(np.uint8)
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

            # 可视化：只给关心的类上色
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

    with open(out / "ade20k_eval.csv", "w", newline="") as f:
        wr = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        wr.writeheader()
        wr.writerows(rows)

    print("%-10s %4s %7s %8s %8s %8s %8s %8s" %
          ("camera", "n", "road", "sidewalk", "path", "walkable", "两者并存", "有双边界"))
    for cam in ("main", "ultrawide"):
        sub = [r for r in rows if r["cam"] == cam]
        if not sub:
            continue
        print("%-10s %4d %7.3f %8.3f %8.3f %8.3f %8d %8d" % (
            cam, len(sub),
            np.mean([float(r["road"]) for r in sub]),
            np.mean([float(r["sidewalk"]) for r in sub]),
            np.mean([float(r["path"]) for r in sub]),
            np.mean([float(r["walkable"]) for r in sub]),
            sum(r["both"] for r in sub),
            sum(1 for r in sub if r["nL"] and r["nR"]),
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
        cv2.imwrite(str(out / ("ade20k_%s.jpg" % cam)), canvas, [cv2.IMWRITE_JPEG_QUALITY, 85])
        print("拼图：%s" % (out / ("ade20k_%s.jpg" % cam)))


if __name__ == "__main__":
    main()
