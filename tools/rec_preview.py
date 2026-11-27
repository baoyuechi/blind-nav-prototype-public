#!/usr/bin/env python3
"""分层录制的预览与合成工具。

录制产物是三层同帧图 + frames.csv：

    plate/000001.jpg   原画
    boxes/000001.png   透明底：检测框 + 距离文字
    seg/000001.png     透明底：分割色块

本工具做两件事：

1) `html`：生成一个自包含预览页（图片用相对路径，CSV 数据嵌进 JS）。
   页面里可逐层开关、调透明度、拖时间轴、播放，用来定「分割层给多少透明度」这类参数。
   HTML 生成在录制根目录里，直接打开即可，不需要起服务器。

2) `export`：用 ffmpeg 把三层合成为一条 MP4，参数直接用预览页试出来的值。
   这条 MP4 用作剪辑软件里的参考轨，或给不看分层的人快速过目；
   正式剪辑仍应保留三层轨道。

用法：
    .venv-sem/bin/python tools/rec_preview.py html \\
        --root /Users/Offline/WorkBuddy/recordings-20261127

    .venv-sem/bin/python tools/rec_preview.py export \\
        --session /Users/Offline/WorkBuddy/recordings-20261127/20261127_163447 \\
        --out /tmp/preview_163447.mp4 --seg-alpha 0.5
"""
import argparse
import csv
import json
import shutil
import subprocess
from pathlib import Path


def read_rows(session: Path):
    """读 CSV；按 idx 建索引，容忍末尾几行缺失（stop() 的竞态）。"""
    f = session / "frames.csv"
    if not f.exists():
        return {}
    with open(f, newline="") as fh:
        return {int(r["idx"]): r for r in csv.DictReader(fh) if r.get("idx")}


def frame_count(session: Path) -> int:
    return len(list((session / "plate").glob("*.jpg")))


PAGE = """<!doctype html>
<meta charset="utf-8">
<title>分层录制预览</title>
<style>
body{font:13px/1.5 -apple-system,sans-serif;margin:20px;background:#fafafa;color:#222}
h1{font-size:17px;font-weight:600;margin:0 0 12px}
.bar{display:flex;gap:14px;align-items:center;flex-wrap:wrap;margin-bottom:12px}
select,button,input[type=range]{font:inherit}
.stage{position:relative;width:640px;height:480px;background:#000;overflow:hidden;border-radius:8px}
.stage img{position:absolute;inset:0;width:100%;height:100%;object-fit:contain}
#seg{opacity:.5} #boxes{opacity:1}
.info{margin-top:10px;font-family:ui-monospace,monospace;color:#555}
.grid{display:grid;grid-template-columns:640px 1fr;gap:20px;align-items:start}
.panel{background:#fff;border:1px solid #ddd;border-radius:8px;padding:14px}
label{display:block;margin:8px 0}
input[type=range]{width:100%}
.note{background:#fff;border-left:3px solid #888;padding:10px 14px;margin:12px 0;color:#444}
.small{font-size:12px;color:#666}
pre{white-space:pre-wrap;word-break:break-all;background:#f4f4f4;padding:8px;border-radius:6px}
</style>
<h1>分层录制预览</h1>
<div class="bar">
  <select id="ses"></select>
  <button id="play">播放</button>
  <button id="prev">◀</button><button id="next">▶</button>
  <span id="counter">1 / 1</span>
  <input id="seek" type="range" min="1" max="1" value="1" style="width:260px">
</div>
<div class="grid">
  <div>
    <div class="stage">
      <img id="plate"><img id="seg"><img id="boxes">
    </div>
    <div class="info" id="info"></div>
  </div>
  <div class="panel">
    <label><input type="checkbox" id="show_plate" checked> 原画 plate</label>
    <label><input type="checkbox" id="show_seg" checked> 分割 seg</label>
    <label><input type="checkbox" id="show_boxes" checked> 检测框 boxes</label>
    <label>分割透明度 <span id="segv">0.50</span>
      <input type="range" id="sega" min="0" max="1" step="0.05" value="0.5"></label>
    <label>框透明度 <span id="boxv">1.00</span>
      <input type="range" id="boxa" min="0" max="1" step="0.05" value="1"></label>
    <p class="small">按 10 fps 播放。导出时用下面命令里同样的 alpha 值，预览与成片就一致。</p>
    <pre class="small" id="cmd"></pre>
  </div>
</div>
<div class="note">三层是同名同帧号、同景别（640×480）。正式剪辑时保留三条轨道最灵活；
  这条 MP4 只是给「不想开工程文件的人」快速过目。</div>
<script>
const DATA = __DATA__;
const sesEl = document.getElementById('ses');
DATA.forEach((s, i) => {
  const o = document.createElement('option'); o.value = i;
  o.textContent = s.name + ' · ' + s.n + ' 帧';
  sesEl.appendChild(o);
});
let cur = 0, idx = 1, timer = null;
const imgs = {
  plate: document.getElementById('plate'),
  seg: document.getElementById('seg'),
  boxes: document.getElementById('boxes')
};
function session(){ return DATA[cur]; }
function setFrame(i){
  const s = session(); i = Math.max(1, Math.min(s.n, i)); idx = i;
  const name = String(i).padStart(6, '0');
  imgs.plate.src = s.name + '/plate/' + name + '.jpg';
  imgs.seg.src   = s.name + '/seg/'   + name + '.png';
  imgs.boxes.src = s.name + '/boxes/' + name + '.png';
  const r = s.rows[i-1];
  document.getElementById('counter').textContent = i + ' / ' + s.n;
  document.getElementById('info').textContent =
    'dt=' + r.dt + 'ms  dup=' + r.dup + '  dets=' + r.dets +
    '  seg=' + r.seg + '  ' + r.verdict;
  document.getElementById('seek').value = i;
}
function play(){
  if(timer){ clearInterval(timer); timer=null;
    document.getElementById('play').textContent='播放'; return; }
  document.getElementById('play').textContent='暂停';
  timer = setInterval(()=>{ const s=session(); setFrame(idx>=s.n?1:idx+1); }, 100);
}
sesEl.onchange = ()=>{ cur = +sesEl.value; const s=session();
  document.getElementById('seek').max=s.n; setFrame(1); };
document.getElementById('play').onclick = play;
document.getElementById('prev').onclick = ()=>setFrame(idx-1);
document.getElementById('next').onclick = ()=>setFrame(idx+1);
document.getElementById('seek').oninput = e=>setFrame(+e.target.value);
for(const k of ['plate','seg','boxes'])
  document.getElementById('show_'+k).onchange = e=>
    imgs[k].style.display = e.target.checked?'':'none';
document.getElementById('sega').oninput = e=>{
  imgs.seg.style.opacity = e.target.value;
  document.getElementById('segv').textContent = (+e.target.value).toFixed(2); updateCmd();
};
document.getElementById('boxa').oninput = e=>{
  imgs.boxes.style.opacity = e.target.value;
  document.getElementById('boxv').textContent = (+e.target.value).toFixed(2); updateCmd();
};
function updateCmd(){
  const a = document.getElementById('sega').value;
  const b = document.getElementById('boxa').value;
  document.getElementById('cmd').textContent =
    'python tools/rec_preview.py export --session ' + session().name +
    ' --out preview.mp4 --seg-alpha ' + a + ' --boxes-alpha ' + b;
}
sesEl.value='0'; document.getElementById('seek').max=DATA[0].n;
setFrame(1); updateCmd();
</script>
"""


def build_html(root: Path, out: Path):
    sessions = []
    for d in sorted(root.iterdir()):
        if not d.is_dir() or not (d / "plate").is_dir():
            continue
        rows = read_rows(d)
        n = frame_count(d)
        if n == 0:
            continue
        sessions.append({
            "name": d.name,
            "n": n,
            "rows": [
                {
                    "i": i,
                    "dt": int(rows.get(i, {}).get("dt_ms", i * 100)),
                    "dup": rows.get(i, {}).get("dup", "?"),
                    "dets": rows.get(i, {}).get("dets", "?"),
                    "verdict": rows.get(i, {}).get("verdict", ""),
                    "seg": rows.get(i, {}).get("seg", "?"),
                }
                for i in range(1, n + 1)
            ],
        })
    if not sessions:
        raise SystemExit(f"没有找到录制会话：{root}")

    data = json.dumps(sessions, ensure_ascii=False, separators=(",", ":"))
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_text(PAGE.replace("__DATA__", data), encoding="utf-8")
    print(f"预览页 → {out.absolute()}")
    print(f"会话 {len(sessions)} 个，共 {sum(s['n'] for s in sessions)} 帧")
    return out


def export_mp4(session: Path, out: Path, seg_alpha: float, boxes_alpha: float, fps: int,
               start: int = 1, end: int = 0):
    if not shutil.which("ffmpeg"):
        raise SystemExit("找不到 ffmpeg")
    n = frame_count(session)
    if end <= 0:
        end = n
    if not (1 <= start <= end <= n):
        raise SystemExit(f"帧范围 {start}-{end} 越界：本段共 {n} 帧（1-{n}）")
    count = end - start + 1
    out.parent.mkdir(parents=True, exist_ok=True)
    cmd = [
        "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
        "-framerate", str(fps), "-start_number", str(start), "-i", str(session / "plate" / "%06d.jpg"),
        "-framerate", str(fps), "-start_number", str(start), "-i", str(session / "seg" / "%06d.png"),
        "-framerate", str(fps), "-start_number", str(start), "-i", str(session / "boxes" / "%06d.png"),
        "-filter_complex",
        (
            f"[1:v]format=rgba,colorchannelmixer=aa={seg_alpha}[sg];"
            f"[0:v][sg]overlay=0:0:format=auto[base];"
            f"[2:v]format=rgba,colorchannelmixer=aa={boxes_alpha}[bx];"
            f"[base][bx]overlay=0:0:format=auto[v]"
        ),
        "-map", "[v]", "-c:v", "libx264", "-crf", "18",
        "-pix_fmt", "yuv420p", "-r", str(fps), "-frames:v", str(count), str(out),
    ]
    print("导出 %s（帧 %d-%d，%d 帧 / %.1f s，seg α=%.2f，boxes α=%.2f）" %
          (out, start, end, count, count / fps, seg_alpha, boxes_alpha))
    subprocess.run(cmd, check=True)
    print("完成 →", out.absolute())


def main():
    ap = argparse.ArgumentParser()
    sub = ap.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("html", help="生成自包含预览页")
    p.add_argument("--root", required=True, help="录制根目录（含若干会话子目录）")
    p.add_argument("--out", default=None, help="输出 HTML 路径，默认 <root>/preview.html")

    p = sub.add_parser("export", help="合成 MP4")
    p.add_argument("--session", required=True)
    p.add_argument("--out", required=True)
    p.add_argument("--seg-alpha", type=float, default=0.5)
    p.add_argument("--boxes-alpha", type=float, default=1.0)
    p.add_argument("--fps", type=int, default=10)
    p.add_argument("--start", type=int, default=1, help="起始帧号（含），默认 1")
    p.add_argument("--end", type=int, default=0, help="结束帧号（含），默认 0=到末帧")

    args = ap.parse_args()
    if args.cmd == "html":
        root = Path(args.root)
        build_html(root, Path(args.out) if args.out else root / "preview.html")
    else:
        export_mp4(Path(args.session), Path(args.out),
                   args.seg_alpha, args.boxes_alpha, args.fps, args.start, args.end)


if __name__ == "__main__":
    main()
