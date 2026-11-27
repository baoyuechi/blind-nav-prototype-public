# 分层录制 → 合成预览 → 剪辑 工作流

> 目标：**让「三级判决 + 沉默策略」在视频里可被看见**，同时保留每一层的可编辑性。
> 工具：`tools/rec_preview.py`（生成预览页 / 导出合成片）

---

## 0. 为什么分层，而不是直接录屏

录屏会把统计面板、按钮、状态栏一起拍进去，而且三层一旦烧死就拆不开。
现在每帧存三张同帧号图，剪辑时可以：

- 只放原画 → 讲「看到了什么」
- 叠加分割层并调透明度 → 讲「它怎么理解地面」
- 叠加框层 → 讲「它决定对谁说话」
- 三层全开 → 讲完整判决

**原画层和两个叠加层是同尺寸（640×480）、同景别、同帧号的**，拖进时间线天然对齐。

---

## 1. 录制（手机上）

点右上角「**录制：开**」→ 走一段 → 点「录制：关」。

落到：

```
/sdcard/Android/data/com.example.yolo26n/files/rec/<时间戳>/
```

每按一次新建目录，不覆盖。`Android 11+` 文件管理器看不到这个目录，只能 `adb pull`。

**注意体积**：实测约 **1.3 MB/s**（5 分钟约 390 MB）。录之前看剩余空间。

---

## 2. 拉回本地

```bash
ADB=/Users/Offline/android-toolchain/sdk/platform-tools/adb
SER=192.168.5.32:38491          # 端口每次重开无线调试都会变
REMOTE=/sdcard/Android/data/com.example.yolo26n/files/rec

$ADB -s $SER pull "$REMOTE/20261127_163447" ./recordings-20261127/
```

本地副本建议放在**仓库外**（素材不进 git）。

### 拉取后先校验（30 秒）

```bash
python - <<'PY'
from pathlib import Path
import csv, collections
d = Path("20261127_163447")
print({s: len(list((d/s).glob("*"))) for s in ("plate","boxes","seg")})
rows = list(csv.DictReader(open(d/"frames.csv")))
dts = [int(r["dt_ms"]) for r in rows]
print("CSV", len(rows), "dt 差值", collections.Counter(b-a for a,b in zip(dts,dts[1:])))
PY
```

合格标准：
- 三层帧数相同、CSV 行数相同
- `dt_ms` 相邻差值**全是 100**（均匀 10 fps）
- `dup=1` 约占一半 —— 源分析流 5 fps，补帧是预期行为

---

## 3. 生成预览页并调参数

```bash
.venv-sem/bin/python tools/rec_preview.py html \
    --root /Users/Offline/WorkBuddy/recordings-20261127
# → <root>/preview.html
```

打开 `preview.html`（不需要起服务器）：

- 下拉框切会话，时间轴可拖动，10 fps 播放
- **逐层开关**：原画 / 分割 / 框
- **透明度滑杆**：分割层、框层
- 下方实时显示该帧的 `dt_ms / dup / dets / verdict`
- 页面底部会生成一条**与当前滑杆值一致**的导出命令

**这里要做的事就是定一个数**：分割层透明度。
建议从 **0.5** 起：低于 0.35 边界看不清，高于 0.7 原画被淹没。
框层一般保持 1.0，但车密集时会叠字——可以在剪辑里单独隐藏框的文字部分。

---

## 4. 导出合成参考片

把预览页生成的命令直接复制执行：

```bash
.venv-sem/bin/python tools/rec_preview.py export \
    --session /Users/Offline/WorkBuddy/recordings-20261127/20261127_163447 \
    --out /tmp/preview_163447.mp4 \
    --seg-alpha 0.5 --boxes-alpha 1.0
```

实现是一条 ffmpeg 链：`plate` 打底 → `seg` 按 alpha 叠加 → `boxes` 叠加，
H.264 / CRF 18 / yuv420p / 10 fps。

这条 MP4 的用途：
- 给**不开工程文件的人**快速过目
- 在 PPT / 文档里当演示片段
- 进剪辑软件当**参考轨**，对齐后仍用三层原始素材出片

---

## 5. 进剪辑软件（Premiere / 剪映）

时间线结构建议：

```
V3  boxes/*.png      （透明素材；可单独关掉文字）
V2  seg/*.png        （透明度 50%，可加淡入）
V1  plate/*.jpg      （原画）
A1  语音 / 音乐
```

**导入按 10 fps**（不是 5 fps）。录制时已把时间轴均匀化到 10 fps，
缺的槽是上一帧的字节副本，`frames.csv` 里标了 `dup=1`。

节奏建议（对应 3 分钟讲解）：

| 段 | 画面 | 讲什么 |
|---|---|---|
| 0:00–0:45 | 只放 V1 | 观众自己数「看到几样东西」 |
| 0:45–1:30 | V1+V2（分割淡入） | 它怎么区分车道与可走区域 |
| 1:30–2:15 | 三层全开 | 只对路径内那个说话 |
| 2:15–3:00 | V1 + 计数屏 | 「判决 60 · 播报 3」 |

---

## 6. 交付前检查

- [ ] 三层帧数 / CSV 行数一致（见第 2 步）
- [ ] 合成片时长 ≈ 帧数 / 10 秒
- [ ] 分割层色块贴合路缘，无系统性错位
- [ ] 计数 HUD 的数字与语音播报次数能对上
- [ ] 结尾有「还做不到的」一页（台阶 / 路缘落差 / off-course）

---

## 7. 已知问题

- **末尾两行 CSV 可能缺失**：`LayerRecorder.stop()` 先关 CSV、队列里还有帧在写。
  文件都在，只是没元数据。修法见 `HANDOFF.md` P1.5。
- **框标签在车密集时会叠字**：剪辑时单独隐藏 boxes 层的文字部分。
- **录制是 640×480 / 5 fps 源**：不适合做流畅主片；要流畅画面需另接 VideoCapture（未做）。
