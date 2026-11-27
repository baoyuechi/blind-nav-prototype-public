#!/usr/bin/env python3
"""为每段录制预计算「判决浮在哪个框上」。

boxes PNG 是纯色绘制的透明层（BoxRenderer 用 COCO 类别色），可按颜色量化聚类 +
连通域提取每个框的外接矩形。判决文本自带方位词（左侧/右侧/前方）与类别词
（长椅/自行车/人/行李箱），据此把判决关联到触发它的框。

输出 JSON：{session: {frame_idx: {v, k, box:[x1,y1,x2,y2]}}}
只含"判决生效"的帧（dup=0 且 verdict 为实文本，直到下一帧 — 为止；同前沿用）。
供 rec_showcase.py 内嵌进网页，在判断模式下把判决标签浮到对应框上。
"""
import argparse
import csv
import json
from pathlib import Path

import numpy as np
from PIL import Image
from scipy import ndimage

ROOT = Path('/Users/Offline/WorkBuddy/recordings-20261127')
W, H = 640, 480

CLIPS = [
    ('20261127_163447', 1, 350),
    ('20261127_164258', 135, 420),
    ('20261127_165042', 228, 600),
    ('20261127_184631', 1, 329),
    ('20261127_184721', 1, 388),
]

# 类别词 -> (COCO class index, 理论颜色 RGB)；HSVToColor(i*360/80, .75, .95)
CLASS_HINT = {
    '人': (0, (242, 61, 61)),
    '自行车': (1, (242, 71, 61)),
    '长椅': (13, (242, 218, 61)),
    '椅子': (56, (80, 61, 242)),
    '行李箱': (28, (86, 242, 61)),
    '电动车': (4, (242, 152, 61)),
    '摩托车': (4, (242, 152, 61)),
}


def hsv_to_rgb(h, s, v):
    import colorsys
    return tuple(int(c * 255) for c in colorsys.hsv_to_rgb(h / 360, s, v))


def extract_boxes(path):
    im = np.array(Image.open(path).convert('RGBA'))
    a = im[:, :, 3]
    rgb = im[:, :, :3].astype(float)
    sel = a > 160
    if not sel.any():
        return []
    # 量化抗锯齿色阶后按频次取主色
    q = (rgb // 16 * 16)
    cols, counts = np.unique(q[sel], axis=0, return_counts=True)
    order = np.argsort(-counts)[:8]
    out = []
    for k in order:
        c = cols[k]
        d = np.abs(rgb - c).sum(axis=2)
        mask = (d < 90) & (a > 160)
        lab, n = ndimage.label(mask)
        if n == 0:
            continue
        sizes = ndimage.sum(mask, lab, range(1, n + 1))
        for j in np.argsort(-sizes)[:5]:
            if sizes[j] < 90:
                continue
            ys, xs = np.where(lab == j + 1)
            x1, y1, x2, y2 = int(xs.min()), int(ys.min()), int(xs.max()), int(ys.max())
            if (x2 - x1) < 12 or (y2 - y1) < 12:
                continue
            if any((x1, y1, x2, y2) == b[:4] for b in out):
                continue
            out.append((x1, y1, x2, y2, tuple(int(v) for v in c)))
    return out


def parse_hint(verdict):
    """返回 (方位, 类别颜色RGB 或 None)。"""
    side = None
    if '左侧' in verdict or '左边' in verdict:
        side = 'left'
    elif '右侧' in verdict or '右边' in verdict:
        side = 'right'
    elif '正前' in verdict or '前方' in verdict:
        side = 'front'
    target = None
    for word, (_, rgb) in CLASS_HINT.items():
        if word in verdict:
            target = rgb
            break
    return side, target


def pick_box(boxes, verdict):
    """按方位 + 类别色打分，选出触发判决的框。"""
    if not boxes:
        return None
    side, target = parse_hint(verdict)
    # 方位是强约束：单框也要校验，方位冲突时宁可不贴（避免"左侧"贴到右侧框）
    if len(boxes) == 1:
        b = boxes[0]
        cx = (b[0] + b[2]) / 2
        if side == 'left' and cx >= W * 0.5:
            return None
        if side == 'right' and cx <= W * 0.5:
            return None
        return b
    best, best_score = None, -99
    for b in boxes:
        x1, y1, x2, y2, col = b
        cx = (x1 + x2) / 2
        cy = (y1 + y2) / 2
        score = 0
        if side == 'left':
            score += 3 if cx < W * 0.42 else -3
        elif side == 'right':
            score += 3 if cx > W * 0.58 else -3
        elif side == 'front':
            score += 2 if W * 0.3 < cx < W * 0.7 else -2
        if target:
            d = sum(abs(col[i] - target[i]) for i in range(3))
            score += 2 if d < 120 else -2
            score += -0.002 * d
        # 面积大的框通常是主体
        score += min((x2 - x1) * (y2 - y1) / 40000, 1.0)
        if score > best_score:
            best, best_score = b, score
    return best


def kind(v):
    v = (v or '').strip()
    if not v or v == '—' or v == '同前':
        return 'sil'
    if v.startswith('停'):
        return 'stop'
    if v.startswith('注意'):
        return 'cau'
    return 'info'


def process(name, start, end, out_dir):
    session = ROOT / name
    rows = {}
    with open(session / 'frames.csv', newline='') as fh:
        for r in csv.DictReader(fh):
            if r.get('idx'):
                rows[int(r['idx'])] = r
    if end <= 0:
        end = max(rows)
    result = {}
    active = None  # 生效判决文本
    for i in range(start, end + 1):
        r = rows.get(i, {})
        v = (r.get('verdict') or '').strip()
        dup = r.get('dup', '')
        if v == '—':
            active = None
        elif v not in ('', '同前'):
            if dup == '0':
                active = v
        if not active:
            continue
        png = session / 'boxes' / f'{i:06d}.png'
        if not png.exists():
            continue
        boxes = extract_boxes(png)
        b = pick_box(boxes, active)
        if not b:
            continue
        result[str(i)] = {'v': active, 'k': kind(active), 'box': list(b[:4])}
    return result


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--root', type=Path, default=ROOT)
    ap.add_argument('--out', type=Path, default=None)
    a = ap.parse_args()
    all_out = {}
    for name, start, end in CLIPS:
        ov = process(name, start, end, a.root)
        all_out[name] = ov
        print(f'{name}: {len(ov)} 帧带判决浮标')
    out = a.out or a.root / 'verdict_overlay.json'
    out.write_text(json.dumps(all_out, ensure_ascii=False, separators=(',', ':')), encoding='utf-8')
    print('写入 →', out.absolute())


if __name__ == '__main__':
    main()
