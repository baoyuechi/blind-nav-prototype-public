#!/usr/bin/env python3
"""用 TopFormer-B（ADE20K 150 类）跑同一批照片，出叠加图 + 与 SegFormer 可比的指标。

## 为什么需要 mmcv shim

官方 TopFormer 依赖 mmcv-full==1.3.14 + mmsegmentation，这在 Python 3.12 上装不了
（2021 年的 C++ 扩展编不过）。但骨干实际只用 ConvModule / build_norm_layer /
BaseModule 三样，且 ConvModule 全是 1×1 卷积——所以用最小 shim 直接跑官方模型代码，
权重键与 mmcv 命名严格对齐（零缺失、零多余），比重新实现一份更可信。

shim 目录需包含 mmcv/ 与 mmseg/ 两个包（见 tools/topformer_shim/ 或仓库外的临时目录）。

用法：
    .venv-sem/bin/python tools/eval_topformer_boundary.py \
        --dir datasets/dataset_road_recognition \
        --ckpt /tmp/tf_b.pth --shim /tmp/tfshim \
        --out datasets/dataset_road_recognition/topformer_eval
"""
import argparse
import csv
import sys
from pathlib import Path

import cv2
import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

SIZE = 512
ROAD, SIDEWALK, PATH = 6, 11, 52
WALKABLE = {SIDEWALK, PATH}
LABELS = [ROAD, SIDEWALK, PATH, 9, 1]          # 与裁头版一致的 5 类观察项

COLOR_ROAD = np.array([170, 60, 170], np.float32)
COLOR_WALK = np.array([255, 190, 40], np.float32)

CFGS = [[3, 1, 16, 1], [3, 4, 32, 2], [3, 3, 32, 1], [5, 3, 64, 2], [5, 3, 64, 1],
        [3, 3, 128, 2], [3, 3, 128, 1], [5, 6, 160, 2], [5, 6, 160, 1], [3, 6, 160, 1]]


def build_model(ckpt_path, shim_dir):
    sys.path.insert(0, shim_dir)
    from mmcv.cnn import ConvModule
    from mmseg.models.backbones.topformer import Topformer

    bb = Topformer(cfgs=CFGS, channels=[32, 64, 128, 160],
                   out_channels=[None, 256, 256, 256],
                   embed_out_indice=[2, 4, 6, 9], decode_out_indices=[1, 2, 3],
                   depths=4, num_heads=8, c2t_stride=2, drop_path_rate=0.1,
                   norm_cfg=dict(type='SyncBN')).eval()

    class SimpleHead(nn.Module):
        """对齐 mmseg 的 SimpleHead：linear_fuse(ConvModule) + conv_seg。"""

        def __init__(self, in_ch=256, num_classes=150):
            super().__init__()
            self.linear_fuse = ConvModule(in_ch, in_ch, 1,
                                          norm_cfg=dict(type='SyncBN'),
                                          act_cfg=dict(type='ReLU'))
            self.conv_seg = nn.Conv2d(in_ch, num_classes, 1)

        def forward(self, xs):
            out = xs[0]
            for p in xs[1:]:
                out = out + F.interpolate(p, size=out.shape[2:], mode='bilinear',
                                          align_corners=False)
            return self.conv_seg(self.linear_fuse(out))

    head = SimpleHead().eval()
    ck = torch.load(ckpt_path, map_location='cpu', weights_only=False)
    sd = ck.get('state_dict', ck)
    bb_sd = {k[len('backbone.'):]: v for k, v in sd.items() if k.startswith('backbone.')}
    hd_sd = {k[len('decode_head.'):]: v for k, v in sd.items() if k.startswith('decode_head.')}
    r1 = bb.load_state_dict(bb_sd, strict=False)
    r2 = head.load_state_dict(hd_sd, strict=False)
    if r1.unexpected_keys or r1.missing_keys or r2.unexpected_keys or r2.missing_keys:
        raise SystemExit(f'权重没对齐：bb 缺{len(r1.missing_keys)} 多{len(r1.unexpected_keys)} '
                         f'hd 缺{len(r2.missing_keys)} 多{len(r2.unexpected_keys)}')
    return bb, head


def letterbox(img):
    """RGB 图 → 512 方形 + 归一化，返回 (张量, 内容区, 原尺寸)。"""
    h, w = img.shape[:2]
    s = SIZE / float(max(h, w))
    nh, nw = int(round(h * s)), int(round(w * s))
    small = cv2.resize(img, (nw, nh), interpolation=cv2.INTER_AREA)
    canvas = np.full((SIZE, SIZE, 3), 114, np.uint8)
    top, left = (SIZE - nh) // 2, (SIZE - nw) // 2
    canvas[top:top + nh, left:left + nw] = small
    x = np.transpose(canvas.astype(np.float32) / 255.0, (2, 0, 1))[None]
    return torch.from_numpy(x), (top, left, nh, nw), (h, w)


def boundary_in_row(lab_row, w):
    """walkable 与 road 的相邻边界，返回左右两侧最靠中心的位置（与 ADE20K 脚本同一定义）。"""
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
    ap.add_argument('--dir', required=True)
    ap.add_argument('--out', required=True)
    ap.add_argument('--ckpt', default='/tmp/tf_b.pth')
    ap.add_argument('--shim', default='tools/topformer_shim')
    ap.add_argument('--threads', type=int, default=8)
    ap.add_argument('--outw', type=int, default=1600, help='叠加图长边')
    args = ap.parse_args()

    torch.set_num_threads(args.threads)
    root, out = Path(args.dir), Path(args.out)
    if not out.exists():
        out.mkdir(parents=True)
    for cam in ('main', 'ultrawide'):
        d = out / cam
        if not d.exists():
            d.mkdir(parents=True)

    bb, head = build_model(args.ckpt, args.shim)

    rows, index = [], {c: [] for c in ('main', 'ultrawide')}
    with torch.no_grad():
        for cam in ('main', 'ultrawide'):
            cam_dir = root / cam
            if not cam_dir.is_dir():
                continue
            for p in sorted(cam_dir.glob('*.jpg')):
                img = cv2.imread(str(p))
                if img is None:
                    continue
                rgb = cv2.cvtColor(img, cv2.COLOR_BGR2RGB)
                x, (top, left, nh, nw), (h, w) = letterbox(rgb)

                logits = head(bb(x))                      # 1×150×(SIZE/8)
                up = F.interpolate(logits, size=(SIZE, SIZE), mode='bilinear',
                                   align_corners=False)[0]
                lab = up.argmax(0).numpy().astype(np.uint8)
                lab = lab[top:top + nh, left:left + nw]
                lab = cv2.resize(lab, (w, h), interpolation=cv2.INTER_NEAREST)

                low = lab[int(h * 0.5):, :]
                frac = {k: float((low == k).sum()) / low.size for k in LABELS}
                walk = float(np.isin(low, list(WALKABLE)).sum()) / low.size

                xs_left, xs_right = [], []
                for y in range(int(h * 0.55), int(h * 0.99), 4):
                    lx, rx = boundary_in_row(lab[y], w)
                    if lx is not None:
                        xs_left.append((lx, y))
                    if rx is not None:
                        xs_right.append((rx, y))

                def x_at85(pts):
                    if len(pts) < 8:
                        return ''
                    ys = np.array([q[1] for q in pts], float)
                    xs = np.array([q[0] for q in pts], float)
                    a, b = np.polyfit(ys, xs, 1)
                    return '%+.3f' % ((a * (h * 0.85) + b) / w - 0.5)

                rows.append(dict(
                    file=p.name, cam=cam,
                    road='%.3f' % frac[ROAD], sidewalk='%.3f' % frac[SIDEWALK],
                    path='%.3f' % frac[PATH], walkable='%.3f' % walk,
                    both=int(frac[ROAD] > 0.05 and walk > 0.05),
                    L_x85=x_at85(xs_left), R_x85=x_at85(xs_right),
                    nL=int(len(xs_left) > 8), nR=int(len(xs_right) > 8)))

                vis = cv2.cvtColor(rgb, cv2.COLOR_RGB2BGR).astype(np.float32)
                m_road = (lab == ROAD)[..., None]
                m_walk = np.isin(lab, list(WALKABLE))[..., None]
                vis = np.where(m_road, vis * 0.45 + COLOR_ROAD[::-1] * 0.55, vis)
                vis = np.where(m_walk, vis * 0.45 + COLOR_WALK[::-1] * 0.55, vis)
                vis = vis.astype(np.uint8)

                sc = args.outw / max(w, h)
                vis = cv2.resize(vis, (int(w * sc), int(h * sc)), interpolation=cv2.INTER_AREA)
                cv2.imwrite(str(out / cam / p.name), vis, [cv2.IMWRITE_JPEG_QUALITY, 90])
                index[cam].append((p.name, f'{cam}/{p.name}'))

    with open(out / 'topformer_eval.csv', 'w', newline='') as f:
        wr = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        wr.writeheader()
        wr.writerows(rows)

    # 汇总
    print('\n=== TopFormer-B / ADE20K（与 SegFormer 同一判定口径）===')
    for cam in ('main', 'ultrawide'):
        s = [r for r in rows if r['cam'] == cam]
        if not s:
            continue
        n = len(s)
        anyb = sum(1 for r in s if r['nL'] or r['nR'])
        both = sum(1 for r in s if r['nL'] and r['nR'])
        fail = sum(1 for r in s if not r['nL'] and not r['nR']
                   and float(r['road']) > 0.05 and float(r['walkable']) > 0.05)
        pr = sum(float(r['road']) for r in s) / n
        pw = sum(float(r['walkable']) for r in s) / n
        print(f'[{cam}] n={n}  road {pr:.1%}  walkable {pw:.1%}  '
              f'至少一条边界 {anyb}  双边界 {both}  真失败 {fail}')

    def page(cam, items):
        cells = '\n'.join(
            f'<a href="{h}"><figure><img src="{h}" loading="lazy"><figcaption>{n}</figcaption>'
            f'</figure></a>' for n, h in items)
        return f'<h2>{cam}（{len(items)}）</h2><div class="grid">{cells}</div>'

    html = f"""<!doctype html><meta charset="utf-8"><title>TopFormer-B 叠加图</title>
<style>
body{{font:14px/1.5 -apple-system,sans-serif;margin:24px;background:#fafafa;color:#222}}
h1{{font-size:18px;font-weight:600}} h2{{font-size:15px;margin:28px 0 10px}}
.grid{{display:grid;grid-template-columns:repeat(auto-fill,minmax(300px,1fr));gap:10px}}
figure{{margin:0;background:#fff;border:1px solid #ddd;border-radius:8px;overflow:hidden}}
img{{width:100%;display:block}} figcaption{{padding:6px 8px;font-size:12px;color:#666}}
.note{{background:#fff;border-left:3px solid #999;padding:10px 14px;margin:12px 0;color:#444}}
</style>
<h1>TopFormer-B（ADE20K）· 54 张</h1>
<div class="note">紫 = road，琥珀 = sidewalk/path，其余不着色。判定与配色与 SegFormer 那批完全一致，
可直接逐张对照。</div>
{page('main', index['main'])}{page('ultrawide', index['ultrawide'])}
"""
    (out / 'index.html').write_text(html, encoding='utf-8')
    print('\n叠加图 →', (out / 'index.html').absolute())


if __name__ == '__main__':
    main()
