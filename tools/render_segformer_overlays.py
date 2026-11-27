#!/usr/bin/env python3
"""用上机的 TFLite 模型跑全部照片，输出叠加图与索引页，供人工逐张判断。

只上色两类：road（紫）与 walkable=sidewalk|path（琥珀）。其余类保持原图，
目的是让人一眼看清"人行道和车道分没分对"，不被其它颜色干扰。

刻意不做的事：不画边界线、不给置信度、不筛图。这些都带有算法观点，
会干扰人工判断——判断权交给看的人。

用法：
    .venv-sem/bin/python tools/render_segformer_overlays.py \
        --dir datasets/dataset_road_recognition \
        --model datasets/models/segformer_b0_ade5.tflite \
        --out datasets/dataset_road_recognition/overlays
"""

import argparse
import html
from pathlib import Path

import cv2
import numpy as np
from ai_edge_litert.interpreter import Interpreter

SIZE = 512
OUT_W = 1600                       # 输出宽度：够看边界，又不至于 54 张占几个 G
NAMES = ["road", "sidewalk", "path", "grass", "building"]
ROAD_N, WALK_N = 0, {1, 2}         # 裁头后的通道序
MEAN = np.array([0.485, 0.456, 0.406], np.float32)
STD = np.array([0.229, 0.224, 0.225], np.float32)

COLOR_ROAD = np.array([170, 60, 170], np.float32)      # RGB
COLOR_WALK = np.array([255, 190, 40], np.float32)


def run(it, inp, outp, path):
    img = cv2.imread(str(path))
    if img is None:
        return None, None
    rgb = cv2.cvtColor(img, cv2.COLOR_BGR2RGB)
    h, w = rgb.shape[:2]
    s = SIZE / float(max(h, w))
    nh, nw = int(round(h * s)), int(round(w * s))
    small = cv2.resize(rgb, (nw, nh), interpolation=cv2.INTER_AREA)
    canvas = np.full((SIZE, SIZE, 3), 114, np.uint8)
    top, left = (SIZE - nh) // 2, (SIZE - nw) // 2
    canvas[top:top + nh, left:left + nw] = small
    x = ((canvas.astype(np.float32) / 255.0 - MEAN) / STD).transpose(2, 0, 1)[None]

    it.set_tensor(inp["index"], x.astype(inp["dtype"]))
    it.invoke()
    logits = it.get_tensor(outp["index"])[0]           # 5×128×128
    # 上采样到 512 再裁补边，等价于 PyTorch 里 F.interpolate 后再裁
    up = np.stack([cv2.resize(logits[c], (SIZE, SIZE), interpolation=cv2.INTER_LINEAR)
                   for c in range(logits.shape[0])])
    lab = up.argmax(0)[top:top + nh, left:left + nw]
    lab = cv2.resize(lab.astype(np.uint8), (w, h), interpolation=cv2.INTER_NEAREST)
    return img, lab


def overlay(img, lab, alpha=0.55):
    m_road = lab == ROAD_N
    m_walk = np.isin(lab, list(WALK_N))
    out = img.astype(np.float32).copy()
    bgr_road = COLOR_ROAD[::-1]
    bgr_walk = COLOR_WALK[::-1]
    for m, c in ((m_road, bgr_road), (m_walk, bgr_walk)):
        out[m] = out[m] * (1 - alpha) + c * alpha
    return out.astype(np.uint8)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", required=True)
    ap.add_argument("--model", required=True)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    root, out = Path(args.dir), Path(args.out)
    for sub in ("main", "ultrawide"):
        d = out / sub
        if not d.exists():
            d.mkdir(parents=True)

    it = Interpreter(model_path=args.model)
    it.allocate_tensors()
    inp, outp = it.get_input_details()[0], it.get_output_details()[0]

    cards = []
    total = 0
    for cam in ("main", "ultrawide"):
        src = root / cam
        if not src.is_dir():
            continue
        for p in sorted(src.glob("*.jpg")):
            img, lab = run(it, inp, outp, p)
            if img is None:
                continue
            vis = overlay(img, lab)
            rel = "%s/%s" % (cam, p.name)
            dst = out / rel
            if vis.shape[1] != OUT_W:
                nh = int(round(vis.shape[0] * OUT_W / vis.shape[1]))
                vis = cv2.resize(vis, (OUT_W, nh), interpolation=cv2.INTER_AREA)
            cv2.imwrite(str(dst), vis, [cv2.IMWRITE_JPEG_QUALITY, 90])
            cards.append((cam, p.name, rel))
            total += 1
            print("  %s" % rel, flush=True)

    rows = []
    for cam in ("main", "ultrawide"):
        sub = [c for c in cards if c[0] == cam]
        if not sub:
            continue
        rows.append('<h2>%s（%d 张）</h2><div class="grid">' % (cam, len(sub)))
        for _, name, rel in sub:
            rows.append(
                '<figure><a href="%s" target="_blank"><img src="%s" loading="lazy"></a>'
                '<figcaption>%s</figcaption></figure>' % (rel, rel, html.escape(name))
            )
        rows.append("</div>")

    page = """<!doctype html><meta charset="utf-8">
<title>SegFormer 走廊分割 · 人工核对</title>
<style>
body{font:14px/1.6 -apple-system,BlinkMacSystemFont,"PingFang SC",sans-serif;
     margin:24px;background:#fafafa;color:#222}
h1{font-size:18px;font-weight:500}h2{font-size:15px;font-weight:500;margin-top:28px}
.legend span{display:inline-block;padding:1px 8px;margin-right:10px;border-radius:3px;font-size:13px}
.grid{display:grid;grid-template-columns:repeat(3,1fr);gap:14px}
figure{margin:0;background:#fff;border:1px solid #e3e3e3;border-radius:8px;overflow:hidden}
img{width:100%%;display:block}
figcaption{padding:6px 8px;font-size:12px;color:#666;font-family:ui-monospace,monospace}
p.note{color:#666;font-size:13px}
</style>
<h1>SegFormer-B0（裁到 5 类，TFLite）· 走廊分割人工核对</h1>
<p class="legend">
<span style="background:#aa3caa;color:#fff">road 车道</span>
<span style="background:#ffbe28;color:#222">walkable 人行道/通道</span>
其它类不着色，保持原图。
</p>
<p class="note">点击任意图可看原尺寸。这是上机用的 TFLite 产物跑的，不是 PyTorch 版本。</p>
%s
""" % "\n".join(rows)

    idx = out / "index.html"
    idx.write_text(page, encoding="utf-8")
    print("\n共 %d 张 -> %s" % (total, idx))


if __name__ == "__main__":
    main()
