# 开源复用调研与选型记录

> 用户要求「务必首先进行调研，避免重复造轮子」「找到优质开源代码大胆直接复用，注意授权许可类型」。
> 本文记录 2026-11-15 的调研结论、复用清单、许可矩阵，以及**为什么最终没有使用用户最初指定的 libspatialaudio**。
> 标注：【确认】= 一手源码/官方文档；【推断】= 多源交叉；【未找到】= 无法核实。

## 1. 结论速览

| 问题 | 结论 |
|---|---|
| 能否直接复用现成代码完成「任意极坐标单声道 -> 双耳立体声」 | **能**。Steam Audio 官方 Getting Started 就有几乎逐字对应的示例 |
| 最终渲染内核 | **Valve Steam Audio 4.8.1（Apache-2.0）** |
| 音频 I/O | **Google Oboe 1.9.3（Apache-2.0）**，仅 harness 使用 |
| 公开 HRTF 数据 | **MIT KEMAR normal pinna**（1.12 MB）用于本机技术验证；**⚠️ 该文件自身 `License` 属性写「No license provided, ask the author for permission」，与通行表述冲突，正式分发前必须取得授权或改用 SADIE II（Apache-2.0）** |
| 整体代码许可 | **零 GPL / 零 LGPL**；但 HRTF 数据文件的许可需单独处理（见 `THIRD_PARTY_NOTICES.md` 第 3 节） |
| libspatialaudio | **放弃，不进代码**（LGPL-2.1-or-later，中间件合规成本） |

## 2. 用户原始指定库：libspatialaudio

- 仓库（已迁至 videolan）：https://github.com/videolan/libspatialaudio ；旧址 `videolabs/libspatialaudio` 会重定向。
- 版本 0.4.1（2026-07-14）。**许可证 = LGPL-2.1-or-later + 商业双授权**【确认，仓库 LICENSE 原文】。
- 0.4 起 API/ABI 破坏性改名：`CAmbisonic*` → `spaudio::Ambisonic*`、`CBFormat` → `BFormat`、`PolarPoint` → `PolarPosition`。
- 官方 `docs/AmbisonicBinauralization.md` 确有一段几乎逐字对应本阶段闭环的示例：
  `AmbisonicEncoder::Process(mono, ...)` → `BFormat` → `AmbisonicBinauralizer::Process(..., L/R)`。
- SOFA 支持依赖 `libmysofa`：编译期 `SPATIALAUDIO_SUPPORTS_SOFA=1`，且 `Configure(..., HRTFPath)` 必须传 `.sofa`；内置 MIT HRTF 仅支持 1 阶、仅 4 个采样率。
- 依赖：zlib、内置 `kiss_fft`（BSD），**无 fftw / HDF5 / Eigen**。纯 C++14，理论上可交叉编译 Android，但**未找到官方 Android 构建脚本**【确认检索无果】。

### 放弃理由（关键）

本项目交付物是**会被第三方集成的 C++ 中间件**。LGPL-2.1+ 要求：动态链接可被闭源程序使用，但必须提供源码获取途径、允许替换/重链接、保留声明与修改说明；**静态并入闭源 SDK 风险高**。作为中间件把这个合规负担转嫁给所有下游集成方并不合适。此外它走「Ambisonics 编码 → 虚拟扬声器 → HRTF 卷积」的**间接路径**，对「单声源 + 任意方向」这一阶段目标属于绕路。

用户已明确拍板：**libspatialaudio 不进代码**，仅在本文档记录对比与理由。

## 3. 最终选用：Steam Audio 4.8.1【确认，官方一手】

- https://github.com/ValveSoftware/steam-audio ，Release v4.8.1（2026-02-11），**Apache-2.0**（自 4.5.2 全量开源），商标另受 `TRADEMARK_RIGHTS.md` 约束。
- SDK 包内含 `include/phonon.h`、`lib/android-armv8/libphonon.so` 等预编译库；官方 Getting Started 确认支持 Android 5.0+ / NDK r10e+。
- 关键 API（均从随包 `phonon.h` 核对，见 `hrtf-engine/third_party/steamaudio/include/phonon.h`）：
  - `iplContextCreate(IPLContextSettings*, IPLContext*)`
  - `iplHRTFCreate(IPLContext, IPLAudioSettings*, IPLHRTFSettings*, IPLHRTF*)`
    - `IPLHRTFSettings{type, sofaFileName, sofaData, sofaDataSize, volume, normType}`；`IPL_HRTFTYPE_SOFA` 支持**内存加载** `sofaData + sofaDataSize`（可直接读 Android assets，不落盘）。
  - `iplBinauralEffectCreate` / `iplBinauralEffectApply(effect, params, &in, &out)`
    - `in` 1 或 2 声道，`out` 2 声道，**不能 in-place**；`IPLBinauralEffectParams{direction, interpolation, spatialBlend, hrtf, peakDelays}`；`spatialBlend=0` 输出干声（正好做 bypass A/B）。
  - `iplCalculateRelativeDirection(ctx, sourcePosition, listenerPosition, listenerAhead, listenerUp) -> IPLVector3`
    —— **正是「世界坐标 → 用户坐标」的官方实现**，直接复用。
  - `iplAudioBufferAllocate` / `iplAudioBufferInterleave` / `iplAudioBufferFree`
    —— `IPLAudioBuffer{numChannels, numSamples, float** data}` 恒为 deinterleaved；`Interleave` 正好把平面立体声转成 Oboe 需要的交织格式。
  - `IPLAudioSettings{samplingRate, frameSize}`；`IPLAudioBuffer` **没有** `sampleRate` 字段。
- 坐标系（官方 geometry 文档）：**右手系 +X=right, +Y=up, −Z=ahead**。
- 官方示例「Spatializing an audio clip」（单声道 wav → HRTF → 立体声 raw）的初始化序列被直接复用。

> 二手笔记曾把 `iplCalculateRelativeDirection` 写成带 `&dir` 出参的 6 参数形式，把 `IPLAudioBuffer` 写出 `sampleRate` 字段 —— **均为错误**，已用官方 `phonon.h` 逐行纠正。

## 4. 其他候选（对比后未采用）

| 项目 | URL | 许可证 | 结论 |
|---|---|---|---|
| libmysofa | https://github.com/hoene/libmysofa | BSD-3-Clause | 质量极高、只依赖 zlib、自带 1.12 MB SOFA、有 Android 编译脚本。若自研卷积内核它会是首选；本方案直接用 Steam Audio，故只借其数据集 |
| Google Resonance Audio | https://github.com/resonance-audio/resonance-audio | Apache-2.0 | 2023-11 已归档、不含 SOFA，不用 |
| 3DTI AudioToolkit | https://github.com/3DTune-In/3dti_AudioToolkit | GPL-3.0 | 功能最全但强 copyleft，只参考 |
| BRT / IEM / ambiX / ADT | 见 THIRD_PARTY_NOTICES.md | GPL / AGPL | 强 copyleft，只参考 |
| OpenAL Soft | https://github.com/kcat/openal-soft | LGPL-2.0-or-later | 整体链接风险，只参考 |
| Spatial Audio Framework (SAF) | https://github.com/leomccormack/Spatial_Audio_Framework | 核心 ISC | 许可友好，但依赖 CBLAS/LAPACK，Android 交叉编译不划算 |
| Microsoft Soundscape（iOS） | https://github.com/microsoft/soundscape | MIT | 用系统 `AVAudioEnvironmentNode`，无 Android 代码 |
| Soundscape-Android | https://scottish-tech-army.github.io/Soundscape-Android/ | 含 FMOD EULA（非商业限定） | 音频内核专有许可，不可复制 |
| CogniScape | — | 【未找到】 | 两轮检索未找到同名公开仓库/论文，不作依据 |

**【未找到】**「Android + Oboe + SOFA」三合一的完整开源 demo —— 本 SDK 有填补空白的价值，但需自行拼装分层。

## 5. 公开 SOFA 数据集许可矩阵

| 数据集 | 体积 | 许可 | 结论 |
|---|---|---|---|
| **MIT KEMAR normal pinna** | **1.12 MB** | ⚠️ **表述冲突**：文件自身 `License="No license provided, ask the author for permission"`；通行说法是「仅需署名 Gardner & Martin 1994」 | **仅用于本机技术验证**；正式分发前需授权或替换 |
| SADIE II（`H10` 9.6 MB / `D1` 38.2 MB，48 kHz） | 9.6–38 MB | **Apache-2.0**（© 2018 Univ. of York，引用 `10.3390/app8112029`） | **推荐正式采用**，许可最干净、48 kHz 与引擎一致 |
| ARI / LISTEN / TH Köln | 2–387 MB | CC BY-SA 3.0/4.0 | ShareAlike 传染，不用 |
| CIPIC | ~180 MB | 许可表述互相冲突 | 不用 |
| HUTUBS | 大 | CC BY 4.0 | 体积大，不用 |
| `libmysofa/share/default.sofa` | **27 B** | 占位文件 | **绝不可用** |

SOFA 兼容口径（AES69 / `SimpleFreeFieldHRIR` / `GeneralFIR`、DataType=FIR、R=2、E=1）。
**Steam Audio 官方至今未列出其 SOFA loader 支持哪些 convention**；但这份 MIT KEMAR
`SimpleFreeFieldHRIR` 已在 macOS 侧实测被 `iplHRTFCreate` 接受（见第 9 节），
Android 侧仍待真机确认。代码保留 `IPL_HRTFTYPE_DEFAULT` 降级兜底，且降级时 `backendId()=2`
如实上报，绝不假装 SOFA 生效。

## 6. 「可直接复制」清单

| 内容 | URL | 许可前提 |
|---|---|---|
| Steam Audio 4.8.1 `phonon.h` + Android arm64 `libphonon.so` | https://github.com/ValveSoftware/steam-audio/releases/tag/v4.8.1 | Apache-2.0 + NOTICE + 商标约束 |
| 官方 Getting Started 初始化/渲染序列 | https://valvesoftware.github.io/steam-audio/doc/capi/getting-started.html | Apache-2.0 |
| `iplCalculateRelativeDirection`（世界→用户坐标） | 官方 `phonon.h` / geometry 文档 | Apache-2.0 |
| Oboe 1.9.3 Prefab AAR + `AudioStreamBuilder` 骨架 | https://github.com/google/oboe | Apache-2.0 |
| MIT KEMAR SOFA 数据 | https://github.com/hoene/libmysofa | ⚠️ 许可表述冲突，仅限本机验证；正式分发需授权或换 SADIE II |

## 7. 「只参考不复制」清单

libspatialaudio（LGPL）、3DTI / BRT / IEM / ambiX / OpenAL Soft / FFTW（GPL/LGPL）、Resonance Audio（归档且无 SOFA）、Soundscape-Android 音频引擎（FMOD EULA 非商业限定）、FFmpeg `af_sofalizer.c`（LGPL/GPL 依构建配置）、SAF（CBLAS 依赖）。

## 8. 许可结论

**Steam Audio (Apache-2.0) + Oboe (Apache-2.0) + SDK 自有代码 (Apache-2.0) → 零 GPL / 零 LGPL**，代码层可作为中间件被第三方集成。

**但数据层需单独处理**：当前 demo 内置的 MIT KEMAR SOFA 文件自身标注
`License = "No license provided, ask the author for permission"`，与「仅需署名」的通行表述冲突。
正式分发前必须取得明确授权，或替换为 **SADIE II（Apache-2.0）**。逐项归属见 `THIRD_PARTY_NOTICES.md`。

## 9. 后续在 macOS 上的实测补充（2026-11-15）

`hrtf-probe/`（Mac 侧验证中间产物）用同一份 SDK 源码链接官方 macOS `libphonon.dylib` 做了离线验证：

- **SOFA 确实被接受**：`iplHRTFCreate(SOFA)` 返回 `IPL_STATUS_SUCCESS`，`backendId()=1`；
  与内置 HRTF（`backendId=2`）的 ILD 明显不同，证明用的是两份不同数据。
- **ILD 方向性成立**：±30°=±8.47 dB、±60°=±13.96 dB、±90°=±11.83 dB，正前 0 dB，严格左右对称。
- **ITD 被剥离**：源 HRIR 含 ±45 样本（≈±1.02 ms）左右峰值差，但输出 IR 峰值在所有方向对齐、
  `peakDelays` 全 0。这是 Steam Audio 对该数据集的处理特性，不是 SDK 坐标/闭环错误。
  → 若产品需要强前后/上下分辨与外化感，需换数据集（SADIE II）或改用
  `libmysofa` 直接卷积原始 HRIR 以保留 ITD。
- 详见 `hrtf-probe/README.md` 与 `hrtf-probe/out/report.md`。

## 10. 由此新增的第四个组件：`kSofaDirect` 原始 HRIR 卷积后端

因为 Steam Audio 会剥离 ITD、压平前后/上下线索（见第 9 节），SDK 新增了一个自研后端，
**不再依赖 Steam Audio 的 HRTF 加载**，但仍保留 Steam Audio 作为可切换的对照内核：

- 数据：`tools/export_hrtf_table.py` 把 SOFA 的 `Data.IR` **原样**导出为二进制表
  （710 点 / 576 taps / 48 kHz / 3.28 MB），只做 44.1→48 kHz 重采样，
  不做峰值对齐、不做最小相位化、不做方向插值。
  **刻意不做时域插值**：不同方向 HRIR 的到达延迟不同，插值会把 ITD 平均掉。
- 渲染：C++ 侧球面最近邻查表 + 时域卷积（历史环形缓冲）+ 方向切换 8 ms 输出交叉淡入。
  **零新增 C++ 第三方依赖**（不引入 libmysofa / HDF5 / FFTW），host 与 Android 均可编译。
- 许可：仍使用同一份 MIT KEMAR 数据，许可冲突不变（见 `THIRD_PARTY_NOTICES.md` 第 3 节）；
  换 SADIE II 时只需重跑导出脚本。
- 复测：ITD 从 0 → +0.729 ms、前后可分性 2.1×、仰角可分性 2.3×，
  旋转仍平滑（最大相邻 ILD 跳变 2.81 dB）。详见
  `verification/hrtf-direction-diagnosis-2026-11-15.md` 第 5 节。

**结论更新**：最终 SDK 的推荐渲染路径是 `kSofaDirect`；Steam Audio 保留作对照与后续备选，
不再是唯一渲染内核。Oboe 仍为 Android 音频 I/O。
