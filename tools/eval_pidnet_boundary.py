#!/usr/bin/env python3
"""PIDNet-S（Cityscapes 19 类）在夜行人行道照片上的边界可用性评估。

## 为什么换模型

经典 CV 版本（tools/validate_corridor_edges.py）在 54 张上双边界只有 5 张。
单张打点调试证明峰值充足（最多 31 个/帧）、但逐行跟踪持续断裂——
**根因不是检测不到边，是没有任何先验决定哪条边才是走廊边界**：
墙、铁栅栏、车道线、地砖缝全是"长直线"，几何上无法区分。

而 `road` 与 `sidewalk` 的交界**就是路缘**。这是 Cityscapes 里出现频率最高的边界，
也是语义模型最不缺监督信号的地方——与之前失败的 `fence`（域差极大）完全不同性质。

## 已知风险（先写下来，避免事后自欺）

- Cityscapes 是**白天、欧洲城市**；本批数据是**夜间、中国城市**。域差主要来自曝光与路灯色温。
- 输入固定 1024×1024 且不支持 resize（XNNPACK reshape 失败），
  4:3 只能 letterbox 上下补边，不能裁剪（裁剪会切掉左右边缘，正是我们要找的东西）。
- 输出只有 128×128（1/8 下采样），边界量化误差约 8 输入像素。
  折算到 640 宽约 5 px ≈ 2 m 处 2 cm，够用；但近距离（<1 m）会糊。

用法：
    .venv-sem/bin/python tools/eval_pidnet_boundary.py \
        --dir datasets/dataset_road_recognition --out datasets/dataset_road_recognition/pidnet_eval
"""

import argparse
import csv
from pathlib import Path

import cv2
import numpy as np
from ai_edge_litert.interpreter import Interpreter

MODEL = "pidnet_s.tflite"
SIZE = 1024
MEAN = np.array([0.485, 0.456, 0.406], dtype=np.float32)
STD = np.array([0.229, 0.224, 0.225], dtype=np.float32)

CLASSES = ["road", "sidewalk", "building", "wall", "fence", "pole",
           "traffic light", "traffic sign", "vegetation", "terrain", "sky",
           "person", "rider", "car", "truck", "bus", "train",
           "motorcycle", "bicycle"]
ROAD, SIDEWALK, TERRAIN, BUILDING = 0, 1, 9, 2

PALETTE = np.array([
    (128, 64, 128), (244, 35, 232), (70, 70, 70), (102, 102, 156),
    (190, 153, 153), (153, 153, 153), (250, 170, 30), (220, 220, 0),
    (107, 142, 35), (152, 251, 152), (70, 130, 180), (220, 20, 60),
    (255, 0, 0), (0, 0, 142), (0, 0, 70), (0, 60, 100),
    (0, 80, 100), (0, 0, 230), (119, 11, 32),
], dtype=np.uint8)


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
    x = canvas.astype(np.float32) / 255.0
    x = (x - MEAN) / STD
    x = np.transpose(x, (2, 0, 1))[None]
    return x.astype(np.float32), (top, left, nh, nw), (h, w), canvas


def infer(it, x):
    i = it.get_input_details()[0]
    o = it.get_output_details()[0]
    it.set_tensor(i["index"], x)
    it.invoke()
    logits = it.get_tensor(o["index"])[0]           # 19 × 128 × 128
    return logits.argmax(0).astype(np.uint8)        # 128 × 128


def boundary_in_row(lab_row, w, walkable):
    """在给定行里找 walkable 与 road 的相邻边界，返回左右两侧最靠近中心的位置。"""
    left_x, right_x = None, None
    cx = w * 0.5
    for x in range(1, w):
        a, b = lab_row[x - 1], lab_row[x]
        if (a in walkable) == (b in walkable):
            continue
        if a in walkable and b == ROAD:      # 从人行道走向车道
            if x <= cx:
                left_x = x
            elif right_x is None:
                right_x = x
        elif a == ROAD and b in walkable:    # 从车道走向人行道
            if x >= cx and right_x is None:
                right_x = x
    return left_x, right_x


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--limit", type=int, default=0)
    args = ap.parse_args()

    root = Path(args.dir)
    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)

    it = Interpreter(model_path=MODEL)
    it.allocate_tensors()

    rows, thumbs = [], {"main": [], "ultrawide": []}
    for cam in ("main", "ultrawide"):
        cam_dir = root / cam
        if not cam_dir.is_dir():
            continue
        files = sorted(cam_dir.glob("*.jpg"))
        if args.limit:
            files = files[:args.limit]
        for p in files:
            pre = preprocess(p)
            if pre is None:
                continue
            x, (top, left, nh, nw), (h, w), canvas = pre
            lab = infer(it, x)
            lab = lab[top // 8: (top + nh) // 8, left // 8: (left + nw) // 8]
            lab_full = cv2.resize(lab, (w, h), interpolation=cv2.INTER_NEAREST)

            low = lab_full[int(h * 0.5):, :]
            total = float(low.size)
            frac = {c: float((low == k).sum()) / total for k, c in enumerate(CLASSES)}

            walkable = {SIDEWALK}
            xs_left, xs_right = [], []
            for y in range(int(h * 0.55), int(h * 0.99), 4):
                lx, rx = boundary_in_row(lab_full[y], w, walkable)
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
                road="%.3f" % frac["road"], sidewalk="%.3f" % frac["sidewalk"],
                terrain="%.3f" % frac["terrain"],
                both=int(frac["road"] > 0.05 and frac["sidewalk"] > 0.05),
                L_x85=x_at85(xs_left), R_x85=x_at85(xs_right),
                nL=int(len(xs_left) > 8), nR=int(len(xs_right) > 8),
            ))

            # 可视化：语义着色 + 边界点
            # 注意 lab 已经裁掉 letterbox 补边，只能贴回内容区，不能拉伸回 1024×1024
            vis = canvas.copy()
            overlay = vis.copy()
            colored = cv2.resize(PALETTE[lab], (nw, nh), interpolation=cv2.INTER_NEAREST)
            overlay[top:top + nh, left:left + nw] = colored
            vis = cv2.addWeighted(vis, 0.55, overlay, 0.45, 0)
            sx, sy = nw / float(w), nh / float(h)
            for (lx, y) in xs_left[::3]:
                cv2.circle(vis, (int(lx * sx) + left, int(y * sy) + top), 2, (0, 255, 255), -1)
            for (rx, y) in xs_right[::3]:
                cv2.circle(vis, (int(rx * sx) + left, int(y * sy) + top), 2, (255, 128, 0), -1)
            thumbs[cam].append(vis)

    with open(out / "pidnet_eval.csv", "w", newline="") as f:
        wr = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        wr.writeheader()
        wr.writerows(rows)

    print("%-10s %4s %8s %8s %8s %10s %10s" %
          ("camera", "n", "road均", "sidewalk", "两者并存", "有左边界", "有右边界"))
    for cam in ("main", "ultrawide"):
        sub = [r for r in rows if r["cam"] == cam]
        if not sub:
            continue
        n = len(sub)
        print("%-10s %4d %8.3f %8.3f %8d %10d %10d" % (
            cam, n,
            np.mean([float(r["road"]) for r in sub]),
            np.mean([float(r["sidewalk"]) for r in sub]),
            sum(r["both"] for r in sub),
            sum(r["nL"] for r in sub),
            sum(r["nR"] for r in sub),
        ))

    for cam, items in thumbs.items():
        if not items:
            continue
        cw = 220
        cells = []
        for v in items:
            hh, ww = v.shape[:2]
            cells.append(cv2.resize(v, (cw, int(cw * hh / ww)), interpolation=cv2.INTER_AREA))
        ch = cells[0].shape[0]
        cols = 6
        rr = (len(cells) + cols - 1) // cols
        canvas = np.zeros((rr * ch, cols * cw, 3), np.uint8)
        for k, c in enumerate(cells):
            r, cc = divmod(k, cols)
            canvas[r * ch:(r + 1) * ch, cc * cw:(cc + 1) * cw] = c
        cv2.imwrite(str(out / ("pidnet_%s.jpg" % cam)), canvas, [cv2.IMWRITE_JPEG_QUALITY, 85])
        print("拼图：%s" % (out / ("pidnet_%s.jpg" % cam)))


if __name__ == "__main__":
    main()
