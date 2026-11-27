# hrtfdemo · 第一阶段闭环实验台（harness）

> **本模块不是产品。**
> 它仅是 `hrtf-engine/`（纯 C++ SDK / 双耳空间音频中间件）在第一阶段的**实验测试壳**，
> 不是面向任何终端用户的 App，不含任何业务逻辑、不是视障出行应用。
> 最终交付物是 `hrtf-engine/` 下的 C++ SDK。
>
> **本模块可整目录删除**，不影响 SDK 的独立构建、单元测试与第三方集成。

## 它做什么

把「极坐标（方位角 / 仰角 / 距离）+ 单声道音源 + 公开 SOFA 数据」灌给 SDK，
借 Android Oboe 在低延迟输出回调里拿到交织立体声，供真机人工听音验证闭环：

```
UI 滑杆 -> HrtfNative.nativeSetSource -> BinauralEngine::setSourcePosition
        -> polarToWorld -> iplCalculateRelativeDirection -> iplBinauralEffectApply
        -> iplAudioBufferInterleave -> Oboe onAudioReady -> 耳机
```

UI 控件：

| 控件 | 作用 |
|---|---|
| 方位角 `-180..180°` | 0=正前，向左为正 |
| 仰角 `-90..90°` | 向上为正 |
| 距离 `0.1..50 m` | 只影响增益，不影响方向 |
| 音源 | 正弦 440 Hz / 粉红噪声 / 脉冲（脉冲最易听出方向） |
| HRTF 内核 | **原始 HRIR 卷积（默认，保留 ITD）** / Steam Audio SOFA（ITD 被剥离） / Steam Audio 内置 HRTF，三选一即时 A/B |
| Bypass | `spatialBlend` 1 ↔ 0 的干湿 A/B |
| 播放 / 停止 | 开关 Oboe 输出流 |
| **仰角偏置 `-20..+20°`** | 耳平面校准：把渲染仰角挪到「听起来和耳朵同高」。偏高往左、偏低往右 |
| **锁定水平面（默认开）** | 忽略仰角滑杆，只用偏置值。锁定时仰角滑杆会灰掉并提示 |
| 状态栏 | 采样率、实际回调帧数、**实际渲染后端**、引擎错误码、媒体音量自检、**el 输入 / el 渲染 / 表覆盖范围 / 越界告警** |

**耳平面校准**：通用 HRTF 会让水平方向的声音被感知为偏高或偏低，且方向逐人不同
（有人偏高、有人偏低）。校准值存 `SharedPreferences("hrtf_cal")`，重建引擎后由
`applyAllParams()` 自动补发，下次启动自动恢复。

校准方法：戴耳机 → 方位选正前 → 播粉红噪声 → 拖「仰角偏置」直到听起来和耳朵同高；
再切正左 / 正右各确认一次。

> ⚠️ 表只覆盖 `-40°…+90°`。若把渲染仰角设到比 −40° 更低，引擎会**静默钳位**到 −40°，
> 状态栏会红字提示。这不是 bug，是数据没有下半球；解决要换 SADIE II（见
> `hrtf-engine/tools/fetch_sadie.sh`）。

**媒体音量自检**：照搬旧项目 `Speaker.kt` 的做法，读 `STREAM_MUSIC` 音量；
音量 ≤1 时红字提示「请按音量键调高」，并保持界面在前台（部分 ROM 会静音后台播放）。
只报警，**不擅自修改系统音量**。

## 关键工程约束（都已落实）

- **零权限**：纯输出不需要 `RECORD_AUDIO` 或任何其他权限。
- `System.loadLibrary("hrtf_jni")`；JNI 只做生命周期与参数转发。
- **`nativeCreate` 阶段完成 HRIR 表 / SOFA 加载 / HRTF 创建 / 缓冲预分配**，
  `nativeStart` 才 `openStream()`，回调内零分配、零锁、零文件 IO。
- 默认后端 `kSofaDirect`：`hrtf_table.bin` 从 assets 读入内存，经
  `EngineConfig.hrtfTableData/Size` 传给 SDK 做原始 HRIR 查表 + 时域卷积，**不落盘、保留 ITD**。
  切到 Steam 内核时才走 `IPLHRTFSettings.sofaData`。
- `Exclusive` 打开失败时优雅降级 `Shared`。
- **Steam 内核的 SOFA 是否被接受仍为 Android 侧未验证项**：若 `iplHRTFCreate` 失败，自动降级
  `IPL_HRTFTYPE_DEFAULT`，状态栏显示「内置 HRTF」并打 WARN 日志，**绝不谎报**；
  默认后端不依赖此路径。
- 仅打 `arm64-v8a`：只提供该 ABI 的 `libphonon.so`。

## 依赖

| 组件 | 版本 | 许可证 |
|---|---|---|
| [Google Oboe](https://github.com/google/oboe) | 1.9.3（Prefab AAR） | Apache-2.0 |
| [Valve Steam Audio](https://github.com/ValveSoftware/steam-audio) | 4.8.1（`libphonon.so`） | Apache-2.0 |
| MIT KEMAR normal pinna SOFA | 1.12 MB | 仅需署名 Gardner & Martin 1994 |
| `hrtf-engine` | 本仓库 | Apache-2.0 |

完整归属见 `../hrtf-engine/THIRD_PARTY_NOTICES.md`；选型与许可对比见 `../hrtf-engine/SELECTION.md`。

## ⚠️ 本阶段验证状态

**第一阶段只完成源码编写与 APK 编译，未运行任何程序、未装机、未进行听音验证。**

以下均**未经验证**：HRTF 方向正确性、双耳输出、SOFA 是否被接受、tail / 平滑听感、
不同机型的延迟与 CPU 表现。**首次真机人工听音才是真正的验证** —— 需要用户插上手机后进行。

> 按约定：程序编译完成后即停止工作，提示用户插上手机；不自行 adb install、不自行运行、不自行测试。

## 目录

```
build.gradle.kts        Gradle 模块配置（prefab / externalNativeBuild / ndkVersion / abiFilters）
src/main/AndroidManifest.xml  零权限
src/main/java/.../HrtfNative.kt   JNI 薄层
src/main/java/.../MainActivity.kt UI + 音量自检 + 状态栏
src/main/res/            layout / strings / themes
src/main/assets/         MIT_KEMAR_normal_pinna.sofa + hrtf_table.bin（均入库）
src/main/cpp/            CMakeLists / hrtf_jni / oboe_stream / mono_source
src/main/jniLibs/arm64-v8a/libphonon.so   预编译二进制（不入库，由 ../hrtf-engine/third_party/steamaudio/fetch.sh 复现）
```
