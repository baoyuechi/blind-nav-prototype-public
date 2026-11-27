#!/usr/bin/env python3
"""把判决状态烧进合成视频。

本机 ffmpeg 无 libass / drawtext，故用 PIL 逐帧在三层合成结果上绘制判决横幅、
统计条与判决时间轴，再以 rawvideo 管道交给 ffmpeg 编码 H.264。

开关 --verdict on|off：off 等价于 rec_preview.py export（不带判决）；
on 时画面顶部显示当前判决、底部显示累计统计与整段时间轴。

判决语义取自 frames.csv 的 verdict：
  停* -> STOP(红) / 注意* -> CAUTION(橙) / 其他非空 -> INFO(蓝)
  — / 同前 -> 沉默(灰)，表示"看见了但没说"
"""
import argparse
import csv
import subprocess
import shutil
from pathlib import Path

from PIL import Image, ImageDraw, ImageFont

FONT = '/System/Library/Fonts/STHeiti Medium.ttc'
W, H = 640, 480
COL = {'stop': (255, 91, 87), 'cau': (255, 179, 71), 'info': (111, 168, 255), 'sil': (154, 161, 178)}


def kind(v):
    v = (v or '').strip()
    if not v or v == '—' or v == '同前':
        return 'sil'
    if v.startswith('停'):
        return 'stop'
    if v.startswith('注意'):
        return 'cau'
    return 'info'


def read_rows(session):
    f = session / 'frames.csv'
    if not f.exists():
        return {}
    with open(f, newline='') as fh:
        return {int(r['idx']): r for r in csv.DictReader(fh) if r.get('idx')}


def paste_layer(base, path, alpha):
    im = Image.open(path).convert('RGBA')
    if alpha < 1.0:
        im.putalpha(im.getchannel('A').point(lambda x: int(x * alpha)))
    return Image.alpha_composite(base, im)


def draw_verdict(im, verdict, stats, pos, total, font_big, font_sm, font_num, kinds):
    d = ImageDraw.Draw(im, 'RGBA')
    k = kind(verdict)
    # 顶部判决横幅
    d.rectangle([0, 0, W, 54], fill=(8, 10, 14, 190))
    txt = '沉默 · 已忽略' if k == 'sil' else verdict
    w = d.textlength(txt, font=font_big)
    d.text(((W - w) / 2, 11), txt, font=font_big, fill=COL[k] + (255,))
    # 底部统计条
    d.rectangle([0, H - 46, W, H], fill=(8, 10, 14, 200))
    d.text((14, H - 36), f'播报 {stats["talk"]} 次', font=font_sm, fill=(235, 240, 248, 255))
    d.text((W - 190, H - 36), f'沉默 {stats["pct"]}%', font=font_sm, fill=COL['sil'] + (255,))
    # 时间轴：每帧 1px，亮=播报，灰=沉默，白线=当前
    ty = H - 52
    bw = W / total
    for j, kk in enumerate(kinds):
        c = COL[kk] if kk != 'sil' else (90, 100, 114)
        d.rectangle([j * bw, ty, (j + 1) * bw, ty + 5], fill=c + (255,))
    d.rectangle([pos * bw - 1, ty - 1, pos * bw + 1, ty + 6], fill=(255, 255, 255, 255))


def burn(session, out, start, end, fps, seg_alpha, boxes_alpha, verdict_on):
    rows = read_rows(session)
    n = len(list((session / 'plate').glob('*.jpg')))
    if end <= 0:
        end = n
    if not (1 <= start <= end <= n):
        raise SystemExit(f'帧范围 {start}-{end} 越界，本段共 {n} 帧')
    frames = list(range(start, end + 1))
    total = len(frames)
    kinds = [kind(rows.get(i, {}).get('verdict', '')) for i in frames]
    talk = sum(1 for k in kinds if k != 'sil')
    stats = {'talk': talk, 'pct': round((total - talk) / total * 100)}

    font_big = ImageFont.truetype(FONT, 30, index=0)
    font_sm = ImageFont.truetype(FONT, 18, index=0)
    font_num = ImageFont.truetype(FONT, 16, index=0)

    out.parent.mkdir(parents=True, exist_ok=True)
    cmd = [
        'ffmpeg', '-y', '-hide_banner', '-loglevel', 'error',
        '-f', 'rawvideo', '-pix_fmt', 'rgb24', '-s', f'{W}x{H}', '-r', str(fps), '-i', 'pipe:0',
        '-c:v', 'libx264', '-crf', '18', '-pix_fmt', 'yuv420p', '-r', str(fps), str(out),
    ]
    print(f'烧录 {out.name}  帧 {start}-{end}（{total} 帧 / {total/fps:.1f}s）  判决={"开" if verdict_on else "关"}  播报={talk} 沉默={stats["pct"]}%')
    p = subprocess.Popen(cmd, stdin=subprocess.PIPE)
    try:
        for j, i in enumerate(frames):
            base = Image.open(session / 'plate' / f'{i:06d}.jpg').convert('RGBA')
            base = paste_layer(base, session / 'seg' / f'{i:06d}.png', seg_alpha)
            base = paste_layer(base, session / 'boxes' / f'{i:06d}.png', boxes_alpha)
            if verdict_on:
                draw_verdict(base, rows.get(i, {}).get('verdict', ''), stats, j, total,
                             font_big, font_sm, font_num, kinds)
            p.stdin.write(base.convert('RGB').tobytes())
    finally:
        p.stdin.close()
    rc = p.wait()
    if rc != 0:
        raise SystemExit(f'ffmpeg 编码失败，退出码 {rc}')
    print('完成 →', out.absolute())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--session', required=True)
    ap.add_argument('--out', required=True)
    ap.add_argument('--start', type=int, default=1)
    ap.add_argument('--end', type=int, default=0)
    ap.add_argument('--fps', type=int, default=10)
    ap.add_argument('--seg-alpha', type=float, default=0.5)
    ap.add_argument('--boxes-alpha', type=float, default=1.0)
    ap.add_argument('--verdict', choices=['on', 'off'], default='on')
    a = ap.parse_args()
    if not shutil.which('ffmpeg'):
        raise SystemExit('找不到 ffmpeg')
    burn(Path(a.session), Path(a.out), a.start, a.end, a.fps,
         a.seg_alpha, a.boxes_alpha, a.verdict == 'on')


if __name__ == '__main__':
    main()
