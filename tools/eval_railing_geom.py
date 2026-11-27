"""栏杆「横穿 vs 平行」的几何判据离线证伪（README 9.7 的判据表）。

背景：COCO / ADE20K / YOLOE / PIDNet 四条语义路线全部失败后，剩下的路是不认类别、
只看几何——「底边横穿走廊 = 阻挡（STOP）」「平行且在走廊外侧 = 扶手（INFO）」。
空间判决层落地后，米制距离/横向偏移/顶边高度已经能算了，所以这张表第一次可以执行。

本脚本只做**证伪**，不做验证。理由：素材里两根真实栏杆都是「横穿」方向，
没有任何「平行扶手」的正样本。所以能回答的只有一半问题——
「横穿的东西会不会被判成 STOP」，回答不了「平行扶手会不会被误判成 STOP」。
在拿到干净的正样本之前，把这里的结论说成"验证通过"是不诚实的。

素材限制（README 7.2 记过同一个坑）：
  rail_g08_wbeam.jpg / rail_g16_hoarding.jpg / neg_g17_bikes.jpg 都是 1920×864（2.22:1）
  的手机截图，带状态栏、统计面板、按钮，而且画面已经画了上一轮的检测框。
  这里按「4:3 原帧的中心裁剪」处理：中心裁剪不改变主点位置（仍在画面中心）、
  不改变像素焦距，只是丢掉了上下各 20% 的视野。所以 cx=W/2、cy=H/2、fy=fx 仍然成立。
  —— 这是**假设**，不是实测；如果原帧不是 4:3，距离会整体偏。

用法：
  .venv-sem/bin/python tools/eval_railing_geom.py
  .venv-sem/bin/python tools/eval_railing_geom.py --height 1.1 --pitch 5
"""
import argparse
import glob
import os

import cv2
import numpy as np
from PIL import Image

ROOT = "/Users/Offline/WorkBuddy/2026-10-25-14-36-17"
MODEL = os.path.join(ROOT, "app", "src", "main", "assets", "yolo26s_w8a32.tflite")

SIZE = 640
PAD = 114
CONF = 0.35
IOU = 0.45
MAX_DET = 25

# 小米 13 / iQOO Neo 11 实测：传感器 8.192mm 宽、焦距 5.43–5.56mm
FOCAL_MM = 5.5
SENSOR_W_MM = 8.192

COCO = [
    "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
    "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat",
    "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack",
    "umbrella", "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball",
    "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket",
    "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
    "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair",
    "couch", "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse",
    "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink",
    "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier",
    "toothbrush",
]

# 与 ObstacleProjector 保持一致的逐类离地高度
LIFT = {13: 0.45, 56: 0.45, 57: 0.35, 59: 0.35, 60: 0.70}
LIFT_DEFAULT = 0.60
ON_GROUND = {0, 1, 2, 3, 5, 7, 11, 15, 16, 17, 18, 19, 27, 28, 58}

IMAGES = [
    ("护栏-波形梁", "verification/pidnet/rail_g08_wbeam.jpg", True),
    ("护栏-铁马", "verification/pidnet/rail_g16_hoarding.jpg", True),
    ("对照-自行车", "verification/pidnet/neg_g17_bikes.jpg", True),
    ("楼梯-近距俯视", "verification/ade20k/stair/s1_step_close_low.jpg", False),
    ("楼梯-栏杆俯拍", "verification/ade20k/stair/s2_rail_overhead.jpg", False),
    ("楼梯-阶面俯视", "verification/ade20k/stair/s3_step_close_top.jpg", False),
    ("楼梯-地铁口正面", "verification/ade20k/stair/s4_metro_exit_front.jpg", False),
    ("楼梯-室内扶梯", "verification/ade20k/stair/s5_indoor_stair_escalator.jpg", False),
    ("楼梯-水泥台阶", "verification/ade20k/stair/s6_stalls_concrete.jpg", False),
]


def load_model():
    from ai_edge_litert.interpreter import Interpreter
    it = Interpreter(model_path=MODEL, num_threads=4)
    it.allocate_tensors()
    return it


def mask_ui(img_rgb, w, h):
    """把截图上的 UI 区域涂成中灰，避免状态栏/按钮被当成物体。"""
    for x0, y0, x1, y1 in [
        (0, 0, w, int(0.055 * h)),                 # 状态栏
        (0, 0, int(0.135 * w), int(0.45 * h)),     # 左上统计面板
        (int(0.895 * w), 0, w, int(0.40 * h)),     # 右上按钮
        (0, int(0.75 * h), int(0.10 * w), int(0.92 * h)),  # 左下角图标
    ]:
        img_rgb[y0:y1, x0:x1] = 114
    return img_rgb


def letterbox(img_rgb):
    h, w = img_rgb.shape[:2]
    scale = min(SIZE / w, SIZE / h)
    dw, dh = int(round(w * scale)), int(round(h * scale))
    pad_x, pad_y = (SIZE - dw) // 2, (SIZE - dh) // 2
    canvas = np.full((SIZE, SIZE, 3), PAD, dtype=np.uint8)
    resized = cv2.resize(img_rgb, (dw, dh), interpolation=cv2.INTER_LINEAR)
    canvas[pad_y:pad_y + dh, pad_x:pad_x + dw] = resized
    # NCHW / RGB / 255
    tensor = canvas.transpose(2, 0, 1)[None].astype(np.float32) / 255.0
    return tensor, pad_x, pad_y, dw, dh


def infer(it, tensor):
    inp = it.get_input_details()[0]
    out = it.get_output_details()[0]
    it.set_tensor(inp["index"], tensor)
    it.invoke()
    return it.get_tensor(out["index"])[0]  # [84, 8400]


def decode(raw, pad_x, pad_y, dw, dh, img_w, img_h):
    scores_all = raw[4:, :]
    cls = scores_all.argmax(axis=0)
    score = scores_all.max(axis=0)
    keep = score >= CONF
    cx, cy, bw, bh = raw[0][keep], raw[1][keep], raw[2][keep], raw[3][keep]
    sc, cl = score[keep], cls[keep]

    def unpad(v, pad, d, full):
        return np.clip((v * SIZE - pad) / d, 0, 1) * full

    x1 = unpad(cx - bw / 2, pad_x, dw, img_w)
    y1 = unpad(cy - bh / 2, pad_y, dh, img_h)
    x2 = unpad(cx + bw / 2, pad_x, dw, img_w)
    y2 = unpad(cy + bh / 2, pad_y, dh, img_h)

    boxes = []
    for i in range(len(sc)):
        if x2[i] - x1[i] < 4 or y2[i] - y1[i] < 4:
            continue
        boxes.append([x1[i], y1[i], x2[i], y2[i], float(sc[i]), int(cl[i])])
    return [b for b in boxes if b[4] >= CONF]


def nms(boxes):
    boxes.sort(key=lambda b: -b[4])
    kept = []
    for b in boxes:
        dup = False
        for k in kept:
            if k[5] != b[5]:
                continue
            ix = max(0.0, min(b[2], k[2]) - max(b[0], k[0]))
            iy = max(0.0, min(b[3], k[3]) - max(b[1], k[1]))
            inter = ix * iy
            union = (b[2] - b[0]) * (b[3] - b[1]) + (k[2] - k[0]) * (k[3] - k[1]) - inter
            if union > 0 and inter / union > IOU:
                dup = True
                break
        if not dup:
            kept.append(b)
        if len(kept) >= MAX_DET:
            break
    return kept


def project(box, img_w, img_h, height_m, pitch_deg):
    """与 GroundProjection 同一套公式（见 app/.../space/GroundProjection.kt）。"""
    fx = FOCAL_MM / SENSOR_W_MM * img_w
    fy = fx
    cx, cy = img_w / 2.0, img_h / 2.0
    th = np.radians(pitch_deg)
    cos_t, sin_t = np.cos(th), np.sin(th)

    u = (box[0] + box[2]) / 2.0
    tv = (box[3] - cy) / fy
    tu = (u - cx) / fx
    denom = tv * cos_t + sin_t
    if denom <= 1e-4:
        return None
    k = denom / (cos_t - tv * sin_t)
    if k <= 1e-6:
        return None
    s = height_m / k
    lateral = height_m * tu / denom
    tv_top = (box[1] - cy) / fy
    k_top = (tv_top * cos_t + sin_t) / (cos_t - tv_top * sin_t)
    top_h = height_m - s * k_top
    return s, lateral, top_h


def line_stats(img_bgr, box):
    """框内主导线段方向。横穿栏杆的三根横杆应给出大量近水平线段。"""
    x1, y1, x2, y2 = [int(v) for v in box[:4]]
    x1, y1 = max(0, x1), max(0, y1)
    roi = img_bgr[y1:y2, x1:x2]
    if roi.size == 0 or roi.shape[0] < 12 or roi.shape[1] < 12:
        return None
    gray = cv2.cvtColor(roi, cv2.COLOR_BGR2GRAY)
    gray = cv2.GaussianBlur(gray, (3, 3), 0)
    edges = cv2.Canny(gray, 60, 160)
    lines = cv2.HoughLinesP(edges, 1, np.pi / 180, threshold=28,
                            minLineLength=max(14, int(roi.shape[1] * 0.12)),
                            maxLineGap=6)
    if lines is None:
        return None
    angles, weights = [], []
    # HoughLinesP 在不同 OpenCV 版本下返回 (N,1,4) 或 (N,4)，统一压平
    for l in lines.reshape(-1, 4):
        dx, dy = l[2] - l[0], l[3] - l[1]
        length = float(np.hypot(dx, dy))
        a = abs(np.degrees(np.arctan2(dy, dx)))
        if a > 90:
            a = 180 - a
        angles.append(a)
        weights.append(length)
    angles = np.array(angles)
    weights = np.array(weights)
    horiz = float(weights[angles < 20].sum() / weights.sum())
    diag = float(weights[(angles >= 20) & (angles < 70)].sum() / weights.sum())
    return float(np.average(angles, weights=weights)), horiz, diag, len(angles)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--height", type=float, default=1.35)
    ap.add_argument("--pitch", type=float, default=0.0)
    args = ap.parse_args()

    it = load_model()
    print(f"装配高度 h={args.height} m，俯仰 {args.pitch}°，conf={CONF}\n")
    print(f"{'图':16s}{'框':>3s} {'类别':11s}{'分数':>5s} {'距离':>6s}{'横向':>7s}{'顶高':>6s}"
          f"{'安全距':>7s} {'线段角':>6s}{'水平%':>7s}{'斜%':>6s} {'判决'}")
    print("-" * 108)

    for name, rel, is_shot in IMAGES:
        path = os.path.join(ROOT, rel)
        if not os.path.exists(path):
            print(f"{name:16s} 缺失 {rel}")
            continue
        pil = Image.open(path).convert("RGB")
        img = np.array(pil)
        h, w = img.shape[:2]
        if is_shot:
            img = mask_ui(img.copy(), w, h)
        bgr = cv2.cvtColor(img, cv2.COLOR_RGB2BGR)

        tensor, px, py, dw, dh = letterbox(img)
        raw = infer(it, tensor)
        boxes = nms(decode(raw, px, py, dw, dh, w, h))

        if not boxes:
            print(f"{name:16s}  0  （没有任何检测框）")
            continue

        rows = []
        for b in boxes[:6]:
            p = project(b, w, h, args.height, args.pitch)
            if p is None:
                continue
            s, lat, top_h = p
            lift = 0.0 if b[5] in ON_GROUND else LIFT.get(b[5], LIFT_DEFAULT)
            safe = s * (args.height - lift) / args.height
            in_path = abs(lat) <= 0.4
            if in_path and safe <= 2.0:
                verdict = "STOP"
            elif in_path and s <= 3.5:
                verdict = "CAUTION"
            elif abs(lat) <= 1.5 and safe <= 2.0:
                verdict = "INFO"
            else:
                verdict = "-"
            ls = line_stats(bgr, b)
            rows.append((b, s, lat, top_h, safe, ls, verdict))

        rows.sort(key=lambda r: r[1])
        for b, s, lat, top_h, safe, ls, verdict in rows:
            an = f"{ls[0]:5.0f}" if ls else "   --"
            hp = f"{ls[1] * 100:6.0f}%" if ls else "    --"
            dp = f"{ls[2] * 100:5.0f}%" if ls else "    --"
            print(f"{name:16s}{1:3d} {COCO[b[5]]:11s}{b[4]:5.2f} {s:6.2f}{lat:7.2f}{top_h:6.2f}"
                  f"{safe:7.2f} {an}{hp}{dp} {verdict}")
        print()


if __name__ == "__main__":
    main()
