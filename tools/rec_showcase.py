#!/usr/bin/env python3
"""生成面向展厅观众的分层录制展示页。

三个观看模式：原片 / 叠加（物体识别、分割可分别开关）/ 判断。
判决层把 frames.csv 的 verdict 画成时间轴：亮条=播报，灰条=沉默，
让「看见了但没说」在画面上直接可见。

CSV 数据内嵌、图片走相对路径，单文件自包含，直接打开无需服务器。
片段范围是 2026-11-27 用户为 11/28 展示选定的 5 段。
"""
import argparse
import csv
import json
import re
from pathlib import Path


def normalize_verdict(v: str) -> str:
    """检测器类别不可信（实测自行车被认成 bench），播报只保留档位/方位，
    具体物体词一律泛化为"障碍物"。人保留（最可靠且是核心告警对象）。"""
    if '人' in v:
        return v
    v = re.sub(r'长椅|自行车|行李箱|椅子|汽车|电动车|摩托车|障碍物', '障碍物', v)
    return re.sub(r'(?<!有)障碍物', '有障碍物', v)

ROOT = Path('/Users/Offline/WorkBuddy/recordings-20261127')

CLIPS = [
    ('20261127_163447', '日间 · 有障碍物', 1, 350),
    ('20261127_164258', '日间 · 普通', 135, 420),
    ('20261127_165042', '日间 · 涵洞', 228, 600),
    ('20261127_184631', '夜间 · 有障碍物', 1, 329),
    ('20261127_184721', '夜间 · 普通', 1, 388),
]

PAGE = r'''<!doctype html>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>视障出行辅助 · 人行通道识别 — 实机演示</title>
<style>
:root{
  --bg:#f5f6f8; --panel:#ffffff; --panel2:#eef0f4; --line:#d9dde3;
  --txt:#1f2430; --mut:#5b6472; --dim:#8a93a0;
  --stop:#c62e29; --cau:#9a5b00; --info:#1f5aa6; --sil:#626c7a; --brand:#5a45b8;
}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--txt);
  font:13px/1.45 -apple-system,BlinkMacSystemFont,"Segoe UI","PingFang SC",sans-serif;
  padding:14px 20px 16px}
.shell{max-width:none;margin:0 auto}
header{display:flex;align-items:baseline;gap:12px;flex-wrap:wrap;margin-bottom:2px}
h1{font-size:19px;font-weight:600;margin:0;letter-spacing:.3px}
.tagline{color:var(--brand);font-size:13px}
.disclaimer{color:var(--dim);font-size:11px;margin:4px 0 10px;line-height:1.45}
.scenes{display:flex;gap:6px;flex-wrap:wrap;margin-bottom:10px}
.chip{background:var(--panel);color:var(--mut);border:1px solid var(--line);
  border-radius:999px;padding:5px 12px;cursor:pointer;font-size:12px;transition:.15s}
.chip:hover{border-color:var(--dim);color:var(--txt)}
.chip.on{background:#ebe8f7;border-color:var(--brand);color:#4a37a0}
.wrap{display:flex;gap:16px;justify-content:center;align-items:flex-start}
.wrap>.left{width:min(calc(100vw - 340px), 1200px, calc(72vh * 4 / 3));min-width:0}
.stage{position:relative;width:100%;aspect-ratio:4/3;background:#dfe2e7;
  border-radius:0;overflow:hidden;border:1px solid var(--line)}
.stage img{position:absolute;inset:0;width:100%;height:100%;object-fit:contain}
#seg{opacity:0.5}
.verdict-tag{position:absolute;z-index:5;pointer-events:none;white-space:nowrap;
  font:600 15px/1.3 -apple-system,"PingFang SC",sans-serif;padding:3px 9px;border-radius:6px;
  transform:translate(-50%,-100%);opacity:0;transition:opacity .12s}
.verdict-tag.on{opacity:1}
.verdict-tag:after{content:"";position:absolute;left:50%;bottom:-6px;transform:translateX(-50%);
  border:6px solid transparent;border-top-color:inherit}
.v-stop{background:var(--stop);color:#fff;border-color:var(--stop)}
.v-cau{background:var(--cau);color:#fff;border-color:var(--cau)}
.v-info{background:var(--info);color:#fff;border-color:var(--info)}
.panel{background:var(--panel);border:1px solid var(--line);border-radius:8px;padding:12px;width:270px;flex:none}
.panel h2{font-size:12px;font-weight:600;color:var(--mut);margin:0 0 7px;
  text-transform:none;letter-spacing:.2px}
.modes{display:grid;gap:6px;margin-bottom:12px}
.mode{background:var(--panel2);border:1px solid var(--line);color:var(--mut);
  border-radius:7px;padding:7px 10px;cursor:pointer;text-align:left;transition:.15s}
.mode:hover{border-color:var(--dim)}
.mode.on{border-color:var(--brand);background:#ebe8f7;color:#3d2d8a}
.mode b{display:block;font-size:13px;font-weight:600}
.mode span{display:block;font-size:11px;color:var(--mut);margin-top:1px}
.mode.on span{color:#6a58ad}
.sw{display:flex;align-items:center;gap:10px;padding:5px 0;cursor:pointer;
  font-size:12px;color:var(--txt)}
.sw input{appearance:none;width:36px;height:20px;border-radius:999px;
  background:#c7ccd4;position:relative;cursor:pointer;transition:.15s;flex:none}
.sw input:after{content:"";position:absolute;top:3px;left:3px;width:14px;height:14px;
  border-radius:50%;background:#ffffff;transition:.15s}
.sw input:checked{background:var(--brand)}
.sw input:checked:after{left:19px;background:#fff}
.sw.off{opacity:.35;cursor:not-allowed}
.legend{margin-top:8px;padding-top:8px;border-top:1px solid var(--line);
  font-size:11px;color:var(--mut);line-height:1.55}
.dot{display:inline-block;width:8px;height:8px;border-radius:2px;margin-right:6px}
.ctrl{display:flex;align-items:center;gap:10px;margin-top:10px;flex-wrap:wrap}
.btn{background:var(--panel2);border:1px solid var(--line);color:var(--txt);
  border-radius:6px;padding:5px 10px;cursor:pointer;font-size:12px}
.btn:hover{border-color:var(--dim)}
.btn.play{min-width:62px;background:#ebe8f7;border-color:var(--brand);color:#3d2d8a}
.seek{flex:1;min-width:120px;accent-color:var(--brand)}
.count{font:11px ui-monospace,monospace;color:var(--mut);white-space:nowrap}
.judge{margin-top:12px;background:var(--panel);border:1px solid var(--line);
  border-radius:8px;padding:12px}
.judge-head{display:flex;justify-content:space-between;align-items:baseline;margin-bottom:8px}
.judge-head h2{font-size:12px;font-weight:600;color:var(--mut);margin:0}
.hint{color:var(--dim);font-size:11px}
.cap{font-size:20px;font-weight:600;min-height:28px;line-height:1.3;margin-bottom:8px}
.tl{width:100%;height:34px;display:block;border-radius:4px;cursor:pointer}
.metrics{display:grid;grid-template-columns:repeat(3,1fr);gap:10px;margin-top:10px}
.metric{background:var(--panel2);border-radius:6px;padding:7px 11px}
.metric .l{font-size:11px;color:var(--mut)}
.metric .v{font-size:18px;font-weight:600;line-height:1.3}
.foot{color:var(--dim);font-size:11px;margin-top:10px;border-top:1px solid var(--line);padding-top:8px;line-height:1.55}
.foot a{color:var(--brand);text-decoration:none}
@media(max-width:900px){.wrap{flex-direction:column;align-items:center}.wrap>.left,.panel{width:100%;max-width:560px}}
</style>
<div class="shell">
<header><h1>视障出行辅助 · 人行通道识别</h1><span class="tagline">实机演示</span></header>
<div class="disclaimer">以下为五段实机演示录像，涵盖多种出行场景，旨在展示该系统在复杂环境下准确识别人行通道，从而为后续将推出的航向保持功能提供数据支撑的潜力。您可自由切换不同图层或随时按下暂停键，从而观察系统运作的准确性。</div>
<div class="scenes" id="scenes"></div>
<div class="wrap">
  <div class="left">
    <div class="stage" id="stage"><img id="plate"><img id="seg"><img id="boxes">
      <div class="verdict-tag" id="vtag"></div>
    </div>
    <div class="ctrl">
      <button class="btn play" id="play">播放</button>
      <button class="btn" id="prev">◀</button>
      <button class="btn" id="next">▶</button>
      <input class="seek" id="seek" type="range" min="1" max="1" value="1">
      <span class="count" id="count">1 / 1</span>
    </div>
  </div>
  <div class="panel">
    <h2>看什么</h2>
    <div class="modes">
      <button class="mode on" data-mode="raw"><b>原片</b><span>只有摄像头看到的画面</span></button>
      <button class="mode" data-mode="overlay"><b>叠加</b><span>识别框与分割层可分别开关</span></button>
      <button class="mode" data-mode="judge"><b>判断</b><span>它看见了多少，说出了多少</span></button>
    </div>
    <h2>图层</h2>
    <label class="sw off" id="lbPlate"><input type="checkbox" id="cbPlate" checked disabled> 原画（始终显示）</label>
    <label class="sw off" id="lbBox"><input type="checkbox" id="cbBox"> 物体识别框</label>
    <label class="sw off" id="lbSeg"><input type="checkbox" id="cbSeg"> 道路分割</label>
    <label style="display:block;margin-top:10px;font-size:13px;color:var(--mut)">分割透明度（对齐 MP4 的 0.5） <span id="segv">0.50</span>
      <input class="seek" id="sega" type="range" min="0" max="1" step="0.05" value="0.5" style="width:100%;margin-top:4px"></label>
    <div class="legend">
      <div><i class="dot" style="background:var(--stop)"></i>停 · STOP</div>
      <div><i class="dot" style="background:var(--cau)"></i>注意 · CAUTION</div>
      <div><i class="dot" style="background:var(--info)"></i>方位 · INFO</div>
      <div><i class="dot" style="background:var(--sil)"></i>沉默 · 已忽略</div>
    </div>
  </div>
</div>
<div class="judge" id="judge">
  <div class="judge-head"><h2>判决时间轴</h2><span class="hint" id="frameInfo"></span></div>
  <div class="cap" id="cap">切换到「判断」模式，看它说了什么</div>
  <canvas class="tl" id="tl"></canvas>
  <div class="metrics">
    <div class="metric"><div class="l">播报</div><div class="v" id="mTalk">—</div></div>
    <div class="metric"><div class="l">沉默帧</div><div class="v" id="mSil">—</div></div>
    <div class="metric"><div class="l">沉默占比</div><div class="v" id="mPct">—</div></div>
  </div>
</div>
<div class="foot">
<div>项目仓库：<a href="https://github.com/baoyuechi/blind-nav-prototype-public" target="_blank" rel="noopener">https://github.com/baoyuechi/blind-nav-prototype-public</a></div>
<div>免责声明：本页展示内容为研究原型在受限场景下的实机录像回放，仅用于技术交流与功能演示，不代表产品化状态。系统存在检测误差与能力边界（例如尚不支持台阶、栏杆及路缘落差识别），判决结果不应被视为真实环境中的行动依据，亦不构成对视障人士的导航建议。画面为离线回放而非实时处理；涉及第三方素材与数据的权属及许可，以项目仓库中的说明为准。</div>
</div>
</div>
<script>
const DATA = __DATA__;
const OV = __OV__;
const C = {stop:'#c62e29',cau:'#9a5b00',info:'#1f5aa6',sil:'#626c7a'};
let cur=0, fi=0, timer=null, mode='raw';
const $=id=>document.getElementById(id);
const S=()=>DATA[cur];
const pad=i=>String(i).padStart(6,'0');

DATA.forEach((s,i)=>{
  const b=document.createElement('button');
  b.className='chip'+(i===0?' on':''); b.textContent=s.label;
  b.onclick=()=>{cur=i;fi=0;document.querySelectorAll('.chip').forEach((x,j)=>x.classList.toggle('on',j===i));render();};
  $('scenes').appendChild(b);
});

function kind(v){
  v=(v||'').trim();
  if(!v||v==='—'||v==='同前') return 'sil';
  if(v.startsWith('停')) return 'stop';
  if(v.startsWith('注意')) return 'cau';
  return 'info';
}
function frame(){return S().frames[fi];}
function showLayers(){
  const on = mode!=='raw';
  $('cbBox').disabled=!on; $('cbSeg').disabled=!on;
  $('lbBox').classList.toggle('off',!on); $('lbSeg').classList.toggle('off',!on);
  const boxOn=on&&$('cbBox').checked, segOn=on&&$('cbSeg').checked;
  $('plate').style.display=''; $('boxes').style.display=boxOn?'':'none';
  $('seg').style.display=segOn?'':'none';
}
function setFrame(i){
  const fs=S().frames; fi=Math.max(0,Math.min(fs.length-1,i));
  const f=frame();
  $('plate').src=S().name+'/plate/'+pad(f.i)+'.jpg';
  $('boxes').src=S().name+'/boxes/'+pad(f.i)+'.png';
  $('seg').src=S().name+'/seg/'+pad(f.i)+'.png';
  $('count').textContent=(fi+1)+' / '+fs.length;
  $('seek').max=fs.length; $('seek').value=fi+1;
  $('frameInfo').textContent='帧 '+f.i+' · dt='+f.dt+'ms · dets='+f.dets+(f.dup==='1'?' · 补帧':'');
  if(mode==='judge'){
    const k=kind(f.verdict);
    $('cap').textContent = k==='sil' ? '—— 沉默（未播报）' : f.verdict;
    $('cap').style.color = k==='sil' ? C.sil : C[k];
  }
  updateTag();
  drawTimeline();
}
function drawTimeline(){
  const cv=$('tl'), dpr=window.devicePixelRatio||1, w=cv.clientWidth||600, h=46;
  cv.width=w*dpr; cv.height=h*dpr;
  const g=cv.getContext('2d'); g.scale(dpr,dpr); g.clearRect(0,0,w,h);
  g.fillStyle='#e8eaee'; g.fillRect(0,0,w,h);
  const fs=S().frames, bw=w/fs.length;
  fs.forEach((f,j)=>{
    const k=kind(f.verdict);
    g.fillStyle=C[k];
    g.globalAlpha=k==='sil'?0.35:0.95;
    const bh=k==='sil'?8:42;
    g.fillRect(j*bw,h-bh,Math.max(0.7,bw-0.3),bh);
  });
  g.globalAlpha=1;
  g.fillStyle='#1f2430'; g.fillRect(Math.floor((fi+0.5)*bw)-1,0,2,h);
}
function updateTag(){
  const tag=$('vtag'), ov=(OV[S().name]||{})[frame().i];
  if(mode!=='judge'||!ov){
    tag.classList.remove('on'); tag.style.color=''; return;
  }
  tag.textContent=ov.v;
  tag.className='verdict-tag v-'+ov.k+' on';
  tag.style.color='#fff';
  const r=$('stage').getBoundingClientRect();
  const x=(ov.box[0]+ov.box[2])/2/640*r.width;
  const y=ov.box[1]/480*r.height;
  tag.style.left=x+'px';
  tag.style.top=Math.max(4,y-2)+'px';
}
function render(){
  showLayers();
  const fs=S().frames;
  let talk=0,sil=0;
  fs.forEach(f=>kind(f.verdict)==='sil'?sil++:talk++);
  $('mTalk').textContent=talk; $('mSil').textContent=sil;
  $('mPct').textContent=Math.round(sil/fs.length*100)+'%';
  if(mode==='judge'){ $('cap').style.display=''; setFrame(fi); }
  else { $('cap').style.display=''; $('cap').textContent='切换到「判断」模式，看它说了什么'; $('cap').style.color='var(--dim)'; drawTimeline(); }
}
document.querySelectorAll('.mode').forEach(b=>b.onclick=()=>{
  mode=b.dataset.mode;
  document.querySelectorAll('.mode').forEach(x=>x.classList.toggle('on',x===b));
  if(mode==='overlay'||mode==='judge'){ $('cbBox').checked=true; $('cbSeg').checked=true; }
  if(mode==='raw'){ $('cbBox').checked=false; $('cbSeg').checked=false; }
  render();
});
$('cbBox').onchange=showLayers; $('cbSeg').onchange=showLayers;
$('sega').oninput=e=>{
  const v=+e.target.value;
  $('seg').style.opacity=v;
  $('segv').textContent=v.toFixed(2);
};
$('play').onclick=()=>{
  if(timer){clearInterval(timer);timer=null;$('play').textContent='播放';return;}
  $('play').textContent='暂停';
  timer=setInterval(()=>setFrame(fi+1>=S().frames.length?0:fi+1),100);
};
$('prev').onclick=()=>setFrame(fi-1); $('next').onclick=()=>setFrame(fi+1);
$('seek').oninput=e=>setFrame(+e.target.value-1);
$('tl').onclick=e=>{
  const r=$('tl').getBoundingClientRect();
  setFrame(Math.floor((e.clientX-r.left)/r.width*S().frames.length));
};
window.addEventListener('resize',()=>{drawTimeline();updateTag();});
render();
</script>
'''


def build(root: Path, out: Path):
    sessions = []
    for name, label, start, end in CLIPS:
        d = root / name
        f = d / 'frames.csv'
        rows = {}
        if f.exists():
            with open(f, newline='') as fh:
                rows = {int(r['idx']): r for r in csv.DictReader(fh) if r.get('idx')}
        if end <= 0:
            end = max(rows) if rows else 0
        frames = []
        for i in range(start, end + 1):
            r = rows.get(i, {})
            frames.append({
                'i': i,
                'dt': int(r.get('dt_ms') or i * 100),
                'dup': r.get('dup', '?'),
                'dets': r.get('dets', '?'),
                'verdict': normalize_verdict(r.get('verdict', '')),
            })
        sessions.append({'name': name, 'label': label, 'frames': frames})
    data = json.dumps(sessions, ensure_ascii=False, separators=(',', ':'))
    ov_path = root / 'verdict_overlay.json'
    ov = json.loads(ov_path.read_text(encoding='utf-8')) if ov_path.exists() else {}
    for sess in ov.values():
        for item in sess.values():
            item['v'] = normalize_verdict(item['v'])
    ov_data = json.dumps(ov, ensure_ascii=False, separators=(',', ':'))
    out.parent.mkdir(parents=True, exist_ok=True)
    html = PAGE.replace('__DATA__', data).replace('__OV__', ov_data)
    out.write_text(html, encoding='utf-8')
    print(f'展示页 → {out.absolute()}')
    print(f'{len(sessions)} 段 / {sum(len(s["frames"]) for s in sessions)} 帧 / 判决浮标 {sum(len(v) for v in ov.values())} 个')


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--root', type=Path, default=ROOT)
    ap.add_argument('--out', type=Path, default=None)
    a = ap.parse_args()
    build(a.root, a.out or a.root / 'showcase.html')


if __name__ == '__main__':
    main()
