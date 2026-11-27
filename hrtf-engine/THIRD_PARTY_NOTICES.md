# Third-Party Notices · HRTF Engine

本文件列出 SDK 与实验 harness 中使用的第三方组件、版本、版权人、许可证与署名要求。
SDK 自有代码采用 **Apache-2.0**（见 `LICENSE`）。

---

## 1. Steam Audio SDK 4.8.1（渲染内核）

- 项目：https://github.com/ValveSoftware/steam-audio
- Release：https://github.com/ValveSoftware/steam-audio/releases/tag/v4.8.1 （2026-02-11）
- 包：`steamaudio_4.8.1.zip`，181,171,027 B，sha256 `4a0aa5ec1176f38f0b0993a37c2259d9e86f27e22d5e24f83ec4c3cb9a1d5449`
- **许可证：Apache License 2.0**（自 4.5.2 起全量开源）
- 版权：Copyright 2017-2023 Valve Corporation
- 随本仓库保留的文件（均出自官方 SDK 包）：
  - `include/phonon.h`（199,903 B）
  - `include/phonon_version.h`（源自官方 `fmod/include/phonon/phonon_version.h`）
  - `libphonon.so`（Android arm64 / `SDKROOT/lib/android-armv8/libphonon.so`，二进制不入库，由 `fetch.sh` 复现）
  - `libphonon.dylib`（macOS universal x86_64+arm64 / `SDKROOT/lib/osx/libphonon.dylib`，
    仅 `hrtf-probe` 的 Mac 离线验证使用，二进制不入库；install name 为 `@rpath/libphonon.dylib`）
- **商标**：Steam Audio 名称与商标另受官方 `TRADEMARK_RIGHTS.md` 约束。本仓库仅在事实性描述中引用该名称，不宣称任何背书或从属关系。

## 2. Google Oboe 1.9.3（仅 harness 的音频 I/O）

- 项目：https://github.com/google/oboe
- **许可证：Apache License 2.0**
- 以 Prefab AAR `com.google.oboe:oboe:1.9.3` 引入，SDK 本身不依赖 Oboe。

## 3. MIT KEMAR HRTF（测试用公开 SOFA 数据集）— ⚠️ 许可表述冲突

- 文件：`MIT_KEMAR_normal_pinna.sofa`，1,173,158 B
- 来源：https://raw.githubusercontent.com/hoene/libmysofa/main/share/MIT_KEMAR_normal_pinna.sofa
- sha256：`2768ac841213a7ae11d1ea7fd0f25a69b39216102dc5dd913ea6ba0f0dc57e28`
- 实测元数据（2026-11-15 用 `h5py` 读全局属性）：HDF5 / `SimpleFreeFieldHRIR` / `FIR` /
  `Data.IR=(710,2,512)` / `Data.SamplingRate=44100` / `Data.Delay=[[0,0]]`
- 参数：44.1 kHz / 512 taps / 710 个方向 / radius 1.4 m

**⚠️ 许可冲突（必须处理）**：该文件自身的全局属性写的是

> `License = "No license provided, ask the author for permission"`

而此前记录的「free with no restrictions on use, provided the authors are cited」来自
Gardner & Martin 原始数据声明以及 libmysofa 仓库的说明。**两者不一致，因此不能再宣称
「仅需署名、可商用」。**

署名（仍建议保留）：
> Gardner, W.G. and Martin, K.D., *HRTF Measurements of a KEMAR Dummy-Head Microphone*,
> MIT Media Lab Perceptual Computing Technical Report #280, May 1994.

**正式分发前必须二选一**：① 取得权利人的明确书面授权；或 ② 替换为许可清晰的公开数据集，
推荐 **SADIE II（Apache-2.0，© 2018 University of York，引用 `10.3390/app8112029`）**。
当前文件仅用于本机第一阶段技术验证，不得据此推定已获得再分发许可。

- ⚠️ `libmysofa` 仓库里的 `share/default.sofa` 只有 27 字节，是占位文件，**绝不可用于渲染**。

## 4. zlib（Steam Audio / libmysofa 生态的链路依赖）

- Zlib license（MIT-like）。本 SDK 未直接链接 zlib；Android NDK 自带 `libz`。

## 5. 未纳入本 SDK 的组件（仅调研对比，未复制代码）

| 组件 | 许可证 | 未采用原因 |
|---|---|---|
| libspatialaudio 0.4.1 | LGPL-2.1-or-later | 中间件被第三方集成时合规成本高；详见 `SELECTION.md` |
| 3DTI AudioToolkit / BRT | GPL-3.0 | 强 copyleft |
| IEM Plugin Suite / ambiX / ADT | GPL / AGPL | 强 copyleft |
| OpenAL Soft | LGPL-2.0-or-later | 整体链接风险 |
| FFTW | GPL-2.0+（双授权） | 强 copyleft；本方案不使用 FFTW |
| Resonance Audio | Apache-2.0 | 已归档、不含 SOFA |
| Microsoft Soundscape-Android 音频引擎 | 含 FMOD EULA（非商业限定） | 专有许可，不可复制 |

---

## 6. 残留风险

- 仓库中原有的 `:app`（视障步行辅助视觉原型）**目前没有 LICENSE**。本 SDK 的 `LICENSE` 只覆盖 `hrtf-engine/` 自有代码，**不越界替旧模块补许可**。若整个仓库要对外分发，需单独处理。
- **Steam Audio 的 `IPL_HRTFTYPE_SOFA` 具体支持哪些 SOFA conventions，官方文档仍未列出。**
  但 2026-11-15 已用 `hrtf-probe` 在 macOS 上实测：内置 MIT KEMAR SOFA **确实被接受**
  （`iplHRTFCreate` 返回 `IPL_STATUS_SUCCESS`，运行时 `backendId()=1`），ILD 方向性成立；
  代价是 **ITD 被剥离**（源 HRIR 含 ±1 ms ITD，输出 IR 峰值左右对齐、`peakDelays` 全 0），
  并压平前后/上下谱线索。因此 SDK 已新增 `kSofaDirect` 原始 HRIR 卷积后端作为默认路径，
  绕过 Steam Audio 的 HRTF 加载（仍保留 Steam Audio 作可切换对照）。
  详见 `hrtf-probe/README.md`、`verification/hrtf-direction-diagnosis-2026-11-15.md`
  与 `hrtf-probe/out/report.md`。
  **Android 侧**从 assets 内存加载与 Oboe 输出仍需真机确认；代码保留降级兜底。
- 当前 demo 用的 MIT KEMAR SOFA 文件存在**许可表述冲突**（见第 3 节），正式分发前必须处理。
