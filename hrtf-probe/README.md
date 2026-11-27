# hrtf-probe · macOS 离线验证工具（中间产物）

> **定位**：这是 `hrtf-engine/` C++ SDK 在 **macOS 上的验证中间产物**，介于「纯 SDK」与「Android 实验 App」之间。
> **它不是最终交付物、不是 App、不是面向终端用户的产品**，也不会被 Android APK 打包。
> 目的：把第一阶段里「只能插手机才能验证」的关键问题，在 Mac 上用同一份 SDK 源码**离线跑出数值证据**。

## 为什么需要它

第一阶段的 Android 侧按约定只编译不测试，于是留下几个悬空结论：
SOFA 到底能不能被 Steam Audio 接受？方向渲染对不对？ILD/ITD 是否成立？44.1 kHz 数据集在 48 kHz 下会怎样？

`hrtf-probe` 直接复用 `hrtf-engine/` 的**同一份 C++ 源码**（`add_subdirectory`），链接 Steam Audio 官方 **macOS universal `libphonon.dylib`**，把单声道输入离线渲染成 16-bit PCM 立体声 WAV，并输出 ILD / ITD 数值表。不播放、不联网、不装机。

## 一键运行

```bash
cd <仓库根>
bash hrtf-probe/run_demo.sh
```

产出 `hrtf-probe/out/`：`report.md`（完整报告）、一圈 12 个方向的 WAV、`orbit.wav`（声源绕头一圈）、`compare_sofa.wav` / `compare_default.wav`、`selftest.txt` / `diag.txt` / `demo.log`。
脚本**不会自动播放**；试听请自行 `afplay hrtf-probe/out/orbit.wav`。

单独编译：

```bash
cmake -S hrtf-probe -B hrtf-probe/build -DCMAKE_BUILD_TYPE=Release
cmake --build hrtf-probe/build -j
```

> 若缺少 `hrtf-engine/third_party/steamaudio/lib/osx/libphonon.dylib`，CMake 会自动退化为
> `NullRenderer`（只做等功率声像），并在输出里**明确标注不是真 HRTF**，绝不冒充。
> 取包方式见 `../hrtf-engine/third_party/steamaudio/README.md`。

## 命令参考

```bash
hrtf_probe --selftest                         # 19 条坐标数学 + 仰角策略 + ITD 测量自检
hrtf_probe --diag                             # 直接读 Steam Audio 的 peakDelays
hrtf_probe --compare --sweep 30 --orbit       # 三内核对比 + 一圈扫描 + 旋转演示
hrtf_probe --backend direct --sweep 30 --orbit # 原始 HRIR 卷积（推荐，保留 ITD）
hrtf_probe --backend sofa --az 90 --source pulse --out left.wav
hrtf_probe --backend default --az 0 --blend 0 --out bypass.wav   # 干声 A/B
hrtf_probe --source wav --input voice.wav --az 45 --out out.wav  # 用自己的人声
hrtf_probe --sofa /path/other.sofa ...        # 换数据集复测

# 耳平面校准
hrtf_probe --backend direct --az 0 --lock --bias -12 --printdir --out t.wav
hrtf_probe --backend direct --az 0 --el-sweep 10 --el-from -20 --el-to 30 --outdir out-el
hrtf_probe --backend direct --az 0 --lock --bias 0 --tilt -3 --out t.wav
```

| 参数 | 含义 |
|---|---|
| `--backend sofa\|direct\|default` | Steam Audio SOFA / **原始 HRIR 卷积（推荐）** / 内核内置 HRTF |
| `--table PATH` | `--backend direct` 用的 HRIR 二进制表 |
| `--az --el --dist` | 方位角（0=正前、向左为正）、仰角（向上为正）、距离（米） |
| `--blend 0..1` | 0=干声 bypass，1=完全空间化 |
| `--source` | `pulse`（宽带脉冲，测 ILD 最佳）/ `pink` / `white`（测谱量用它）/ `sine` / `wav` |
| `--sweep STEP` | 按角度扫一圈，每方向出一个 WAV。仰角取 `--el` |
| `--el-sweep STEP` | 固定方位角扫仰角，范围 `--el-from` / `--el-to` |
| `--bias DEG` | 仰角偏置（增量，正=抬高） |
| `--lock` | 锁到耳平面：忽略 `--el`，只渲染 `--bias` |
| `--tilt DB` | 7.5 kHz peaking（Q=3），±6 dB。先粗调 bias 再细调它 |
| `--printdir` | 打印渲染仰角、方向向量、表覆盖范围、命中的 HRIR 索引与 `ringEl`/`ringErr` |
| `--orbit` | 方位角随时间 -180°→+180° 连续变化，检验动态参数与平滑 |
| `--compare` | 同方向分别用 SOFA / 内置 HRTF 渲染，判断 SOFA 是否真生效 |
| `--report PATH` | Markdown 报告 |

## 分析口径
- 跳过开头 `3 × frameSize` 帧（引擎 FIFO 引入 ≤1 个块的确定性延迟），取 0.5 s 稳态窗口。
- **ILD** = `20·log10(RMS_L / RMS_R)`，>0 表示左耳更强（左方声源应为正）。
- **ITD** = 归一化互相关峰值位置（±2 ms 搜索），>0 表示 L 领先 R。
- **H**（谱高度代理量）= `10·log10(7–11 kHz 平均功率 / 1.5–3.6 kHz 平均功率)`，
  Welch 平均谱（2048 点 Hann、50% 重叠、双耳功率先平均）。
- **N1** = 4–14 kHz 经 1/12 倍频程平滑后最深的局部凹陷中心频率。
- **ringEl / ringErr** = 独立解析 HRIR 表复算最近邻，得出「实际选中测量点的真实仰角」
  及它与渲染仰角的偏差。这是判断校准是否生效的**唯一无歧义**指标。
- `--selftest` 里有一条「已知 24 样本延迟 → 应测出 +0.5 ms」的自检，用来证明 ITD 测不出来不是工具 bug。

> **ILD/ITD 对仰角完全不敏感**（az=0 时任何仰角的 ILD 都是 0 dB）。判断「声音在不在耳平面」
> 必须看 `ringEl`（硬证据），`N1`/`H` 只作交叉验证，且只能在同方位、同数据集、同音源内比较。
> `N1` 在 el ≥ −10° 单调（6680→8180→9023→9492→10102 Hz），但**下半球不单调**
> （el≈−20…−30 有两个竞争陷波会互跳）—— 判「偏低」请只看 `ringEl`。

## 本次实测结论（2026-11-15，macOS / Steam Audio 4.8.1 / 48 kHz / frameSize 512）

| 项目 | 结果 |
|---|---|
| SOFA 是否被接受 | ✅ **是**。`iplHRTFCreate(SOFA)` 返回 `IPL_STATUS_SUCCESS`，运行时 `backendId()=1`；与内置 HRTF（`backendId=2`）的 ILD 明显不同（az=+90°：11.83 dB vs 15.66 dB），证明确实用的是两份不同数据 |
| 自检 | 13/13 通过，含 ITD 互相关自检 0.5 ms 精确命中 |
| ILD 方向性 | ✅ **成立且严格左右对称**：0°=0.00 dB，±30°=±8.47，±60°=±13.96，±90°=±11.83，±120°=±14.39，±150°=±6.10，±180°≈0 dB |
| ITD（Steam 后端） | ⚠️ **所有方向均为 0 ms**（pulse 与连续 pink 噪声复测一致） |
| ITD 去向 | 源 SOFA 的 HRIR 左右峰值差最大 **±45 样本 ≈ ±1.02 ms @44.1 kHz**（96% 方向非零）；但 `--diag` 显示 Steam Audio 输出缓冲的左右 IR 峰值在所有方向**都固定在同一位置**、`peakDelays` 全为 0 → 加载时 ITD 被对齐/剥离，只剩 ILD 与谱线索 |
| 影响 | 左右定位尚可，但**前后/上下分辨与外化感会变弱**；对需要精确方位的场景是实质限制 |
| 许可 | ⚠️ 该 SOFA 文件自身 `License` 属性为 **"No license provided, ask the author for permission"**，与「仅需署名」的通行表述冲突 —— 见下方合规提醒 |

**改进/复测路径**：`--backend direct` 用原始 HRIR 直接卷积（保留 ITD）；换 SADIE II
(Apache-2.0) 用 `--sofa` 复测；`--diag` 查看 Steam Audio 的 peakDelays。

## 修复后复测（`--backend direct`）

用户反馈「旋转横跳 / 上下分不清 / 声音在头顶」后新增了 `kSofaDirect` 后端
（`hrtf-engine/tools/export_hrtf_table.py` 导出原始 `Data.IR`，不做对齐、不做插值）。
用同一套指标复测：

| 指标 | Steam SOFA | `--backend direct` |
|---|---:|---:|
| az=+90° ITD | 0 ms | **+0.729 ms** |
| ITD 非零比例（72 方向） | 0% | **97%** |
| 前后可分性（波形差均值） | 0.185 | **0.382**（2.1×） |
| 仰角可分性 | 0.210 | **0.473**（2.3×） |
| 旋转最大相邻 ILD 跳变 | 2.18 dB | 2.81 dB（仍平滑） |

`--compare` 现在一次对比 `sofa / direct / default` 三种内核；`run_demo.sh` 额外生成
`out-direct/` 的方向扫描与旋转 WAV，可直接 `afplay` 与旧版 A/B 试听。
完整诊断见 `verification/hrtf-direction-diagnosis-2026-11-15.md`。

## ⚠️ 合规提醒（重要）

用 `h5py` 读取 `hrtfdemo/src/main/assets/MIT_KEMAR_normal_pinna.sofa` 的全局属性，实际得到：

```
Conventions      = SOFA 1.0
SOFAConventions  = SimpleFreeFieldHRIR
DataType         = FIR
Data.IR          = (710, 2, 512)      710 个方向 / 双耳 / 512 taps
Data.SamplingRate= 44100
Data.Delay       = [[0, 0]]           全为 0
License          = "No license provided, ask the author for permission"
```

也就是说：**文件自身并未授予明确许可**。此前记录的「free with no restrictions, provided the authors are cited」来自 Gardner & Martin 原始数据声明与 libmysofa 仓库的说明，两者不一致。
**正式分发前必须**：① 取得权利人明确授权，或 ② 替换为许可清晰的公开数据集（推荐 **SADIE II，Apache-2.0**）。已同步修正 `THIRD_PARTY_NOTICES.md` 与 `SELECTION.md`，不再宣称「仅需署名、可商用」。

## 仍未验证（不能据本报告宣称通过）

- Android 侧 Oboe 输出、SOFA 从 assets 内存加载、HyperOS 静音、真机延迟与 CPU —— **仍需用户插手机后验证**。
- 主观听感、外化感、前后/上下定位 —— 需戴耳机人工试听（脚本不自动播放）。
- 44.1 kHz → 48 kHz 重采样对音色的具体影响。
- 换用 SADIE II 后 ITD 是否恢复。

## 目录

```
hrtf-probe/
├─ CMakeLists.txt          复用 ../hrtf-engine 的 CMake，自动检测 macOS dylib
├─ run_demo.sh             一键编译 + 自检 + 诊断 + 扫描 + 报告
├─ README.md               本文
├─ src/
│  ├─ main.cpp             CLI / 渲染流程 / 报告生成
│  ├─ wav_io.*             最小 RIFF/WAVE 读写（PCM16 / float32，无外部依赖）
│  ├─ source_gen.*         单声道合成（pulse/pink/white/sine）
│  ├─ analysis.*           RMS / ILD / ITD 互相关与结论
│  └─ phonon_diag.*        --diag：直接读 peakDelays 与 IR 峰值
├─ build/                  构建产物（gitignore）
└─ out/ out-pink/          生成的 WAV 与报告（gitignore）
```
