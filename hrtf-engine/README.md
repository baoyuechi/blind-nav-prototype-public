# HRTF Engine · 通用双耳空间音频渲染引擎（C++ SDK）

> **本目录是最终交付物**：一个纯 C++ 的双耳空间音频中间件 / SDK。
> **不是一款 App，也不是面向视障用户的完整出行应用。**
> 仓库里的 `:hrtfdemo` 只是第一阶段闭环实验用的测试壳（harness），可以整目录删除而不影响本 SDK 的独立构建与第三方集成。

## 1. 第一阶段目标与闭环

实现「**极坐标系（以用户为原点）内任意世界坐标的单声道输入 → 用户（头部）坐标的立体声空间音频输出**」的完整闭环：

```
单声道 PCM + PolarPosition{方位角, 仰角, 距离}
   -> polarToWorld                      （极坐标 -> 世界笛卡尔，右手系）
   -> orientationToBasis                （听者朝向 -> 头部坐标基；阶段一恒等）
   -> 渲染后端（EngineConfig.backend 三选一，运行时可切换）
        ├─ kSofaDirect【默认/推荐】原始 HRIR 表查表 + 时域卷积，保留 ITD 与谱线索
        └─ kSteamAudio  iplCalculateRelativeDirection -> iplBinauralEffectApply
                        -> iplAudioBufferInterleave（会剥离 ITD，见诊断报告）
   -> BinauralEngine::process() 输出的交织立体声 L,R,L,R...
   -> 调用方音频 I/O（本 SDK 不负责 I/O）
```

> 2026-11-15 起默认后端是 `kSofaDirect`。Steam Audio 保留作对照内核，不再是唯一渲染路径。

阶段一听者朝向恒等（yaw=pitch=roll=0），**不接入 IMU / 传感器**；但 `setListenerOrientation()` 已完成世界→头部旋转，为后续接入头部跟踪预留。

## 2. 分层与「为什么这是中间件」

| 层 | 位置 | 平台依赖 |
|---|---|---|
| 公共 API | `include/hrtf/*.h` | **零**：不出现 `android/`、`oboe/`、`jni.h`、`phonon.h`、`IPL*` |
| 内核（坐标数学、分块、平滑、FIFO、seqlock） | `src/core/` | 零 |
| 渲染后端（默认） | `src/backend/sofadirect/` | 零，只读二进制 HRIR 表 |
| 渲染后端（对照） | `src/backend/steamaudio/` | 仅此处引用 `phonon.h` |
| 音频 I/O | **不在 SDK 内**，由调用方提供 | Oboe / AAudio / 桌面音频任选 |

第三方 C++ 工程只需：

```cmake
add_subdirectory(hrtf-engine)
target_link_libraries(your_target PRIVATE hrtf_engine)
```

并在自己的实时音频回调里调用 `BinauralEngine::process()`。SDK 不假设任何音频框架、不假设 Android、不假设 UI。

## 3. 公共 API（摘要）

```cpp
#include "hrtf/hrtf_engine.h"

// 推荐：原始 HRIR 直接卷积（保留 ITD / 前后 / 上下线索）
hrtf::EngineConfig cfg;
cfg.audio.sampleRate = 48000;
cfg.audio.frameSize  = 512;
cfg.backend          = hrtf::Backend::kSofaDirect;
cfg.hrtfTableData    = tableBytes;      // export_hrtf_table.py 生成的 hrtf_table.bin
cfg.hrtfTableSize    = tableBytesLen;   // 也可改用 hrtfTableFileName 传磁盘路径

// 对照内核：cfg.backend = hrtf::Backend::kSteamAudio;
//            cfg.sofaData = sofaBytes; cfg.sofaDataSize = sofaBytesLen;

auto engine = hrtf::BinauralEngine::create(cfg, &status);  // 重活，必须在打开音频流之前

engine->setSourcePosition({30.0f, 0.0f, 2.0f});          // 左前 30°、水平、2 m
engine->setListenerOrientation({0.0f, 0.0f, 0.0f});      // 阶段一恒等
engine->setSpatialBlend(1.0f);                            // 0 = bypass A/B

// 仅在你的实时音频回调内调用（零分配 / 零锁 / 零文件 IO）
engine->process(monoFrames, numFrames, stereoInterleaved);
```

### 3.1 耳平面校准（非个体化 HRTF 的必修课）

通用 HRTF 会让「水平面激励」被感知为偏高或偏低，而且**方向逐人不同**（有人偏高、有人偏低）。
这不是 bug，是通用耳廓谱与个体不匹配的必然结果 —— 任何一套数据都消不掉，只能校准。

```cpp
// 锁到耳平面：忽略 setSourcePosition 的 elevationDeg，只渲染 bias
engine->setHorizontalPlaneLock(true);
engine->setElevationBiasDeg(-8.0f);   // 听者抱怨偏高时就取负值，直到"和耳朵同高"

// 或者不锁，只整体平移仰角（bias 恒为增量，30 + 8 => 渲染在 38°）
engine->setElevationFollowSource(true);
engine->setElevationBiasDeg(8.0f);

// 可选：7.5 kHz peaking（Q=3）谱高度微调，±6 dB。粗调之后的细调，不是修复手段
engine->setSpectralHeightGainDb(-1.5f);

// 必须查：当前后端真正覆盖的仰角范围。超出时引擎**不会报错**，而是静默钳位到边界
float elMin = -90, elMax = 90;
engine->elevationRangeDeg(&elMin, &elMax);   // 当前 MIT KEMAR 表：-40 … +90
```

合成规则：`effEl = clamp((follow ? clamp(el) : 0) + clamp(bias), -90, 90)`。

**默认值 `bias=0 / follow=true / tilt=0` 与旧行为逐字节一致**（有 SHA256 门禁）。
**最危险的失败模式**是：请求的仰角落在表覆盖之外 → 最近邻静默钳位 → 界面显示 −60°、
实际渲染 −40°、引擎返回 `Ok`，校准"看起来生效了但根本没动"。凡是要用偏置的地方，
都必须拿 `elevationRangeDeg()` 去校对并告警。

设计取舍与实测数据见 `verification/hrtf-elevation-calibration-2026-11-15.md`。

## 2.1 渲染后端（可运行时切换）

| `Backend` | backendId | 说明 |
|---|---:|---|
| **`kSofaDirect`（推荐）** | **3** | **原始 HRIR 直接卷积**：读 `hrtf_table.bin`，球面最近邻查表 + 时域卷积，完整保留 ITD 与耳廓谱线索（前后/上下） |
| `kSteamAudio` | 1 / 2 | Steam Audio 加载 SOFA（1）或内置 HRTF（2）。实测会**剥离 ITD**、压平前后/上下线索，见诊断报告 |
| `kNull` | 0 | host 等功率声像，仅用于编译/数学验证 |
| `kAuto` | — | 编译了 Steam Audio 则用它，否则 Null（兼容旧行为） |

`hrtf_table.bin` 由 `tools/export_hrtf_table.py` 从 SOFA 的 `Data.IR` 生成（原样保留波形，
仅做 44.1→48 kHz 重采样）。通过 `EngineConfig.hrtfTableData/hrtfTableSize` 或
`hrtfTableFileName` 传入；Android 侧可直接读 assets 到内存。

> 实测：新版在 az=+90° 测出 ITD +0.729 ms（原始 HRIR +0.708 ms），
> 前后可分性 2.1×、仰角可分性 2.3×，详见
> `verification/hrtf-direction-diagnosis-2026-11-15.md`。

- `create()`：`iplContextCreate` / `iplHRTFCreate` / `iplBinauralEffectCreate` / 缓冲区预分配，**非线程安全、开销大，禁止在音频线程调用**（`kSofaDirect` 则是读表与预分配）。
- `set*()`：任意线程可调用，seqlock 双缓冲发布参数，无锁无分配。
- `process()`：仅实时音频回调；`numFrames` 不必是 `frameSize` 整数倍，内部 FIFO 分块吸收，引入 ≤1 个 `frameSize` 的确定性延迟。
- `reset()`：清空 FIFO / 尾音 / 平滑状态。**调用方必须先停止音频流**，避免与回调并发。
- `backendId()`：`0`=Null，`1`=Steam Audio SOFA，`2`=Steam Audio 内置 HRTF，`3`=原始 HRIR 卷积。绝不谎报。

## 4. 坐标约定（完整推导见 `docs/coordinate_convention.md`）

右手系 `+X = right, +Y = up, -Z = ahead`（与 Steam Audio 一致）。

- 方位角 `az`：0 = 正前，**逆时针（向左）为正**（度）。
- 仰角 `el`：**向上为正**（度）。
- 距离 `r`：米，只影响增益，不影响方向（渲染内核会归一化方向向量）。

```
d̂ = ( -cos(el)·sin(az),  sin(el),  -cos(el)·cos(az) )
P = r · d̂ ,  听者位置 L = (0,0,0)
```

## 5. 构建

### Host（macOS / Linux，纯 C++，无需 Android 工具链）

```bash
cmake -S hrtf-engine -B hrtf-engine/build-host -DCMAKE_BUILD_TYPE=Release
cmake --build hrtf-engine/build-host --target hrtf_engine
```

默认 `HRTF_ENABLE_STEAMAUDIO=OFF`，使用 `NullRenderer`（等功率声像，仅用于 host 编译与数学验证，**不是产品渲染器**）。

### Android

由 `hrtfdemo/` 的 CMake 打开 `HRTF_ENABLE_STEAMAUDIO=ON` 并 `add_subdirectory(hrtf-engine)`，链接 Oboe Prefab 与 Steam Audio 预编译 `libphonon.so`。详见 `hrtfdemo/README.md`。

## 6. 数据来源与许可

- 渲染内核：[Valve Steam Audio 4.8.1](https://github.com/ValveSoftware/steam-audio)，**Apache-2.0**（商标另受 `TRADEMARK_RIGHTS.md` 约束）。
- 音频 I/O（仅 harness 使用）：[Google Oboe 1.9.3](https://github.com/google/oboe)，**Apache-2.0**。
- 测试 HRTF 数据：MIT KEMAR normal pinna（44.1 kHz / 512 taps / 1.12 MB），**仅限本机技术验证**。
  ⚠️ 该文件自身 `License` 属性写「No license provided, ask the author for permission」，
  与「仅需署名」的通行表述冲突 —— **正式分发前需取得授权或改用 SADIE II（Apache-2.0）**。
- SDK 自有代码：**Apache-2.0**（`LICENSE`）。完整第三方归属见 `THIRD_PARTY_NOTICES.md`，选型与许可矩阵见 `SELECTION.md`。

代码链路 **零 GPL / 零 LGPL**；HRTF 数据文件的许可需单独处理。

## 6.1 macOS 离线验证工具（中间产物）

`../hrtf-probe/` 复用本 SDK 的同一份 CMake/源码，链接官方 macOS `libphonon.dylib`，
可离线渲染 WAV 并输出 ILD/ITD 数值报告。**它不是最终交付物，也不会打进 Android APK**。

```bash
bash hrtf-probe/run_demo.sh
```

2026-11-15 实测结论：SOFA **被 Steam Audio 接受**（`backendId=1`）；ILD 方向性成立且左右对称；
但 **ITD 被剥离**（源 HRIR 含 ±1 ms ITD，输出 IR 峰值左右对齐、`peakDelays` 全 0）。
详见 `hrtf-probe/README.md` 与 `hrtf-probe/out/report.md`。

## 7. ⚠️ 验证状态（务必区分 Mac 侧与 Android 侧）

### 已在 macOS 侧离线验证（`hrtf-probe`，2026-11-15）

- ✅ SOFA 被 Steam Audio 接受（`backendId=1`），与内置 HRTF 的 ILD 明显不同。
- ✅ 坐标数学与 ITD 测量自检 13/13 通过。
- ✅ ILD 方向性成立、左右严格对称（±30°=±8.47 dB，±90°=±11.83 dB，正前 0 dB）。
- ⚠️ **Steam Audio 后端会剥离 ITD**：输出 IR 峰值左右对齐、`peakDelays` 全 0，前后/上下线索被压平 → 前后混淆、声像内化。
  **已修复**：新增 `kSofaDirect` 原始 HRIR 卷积后端（ITD +0.729 ms、前后 2.1×、上下 2.3×），
  并设为 Mac GUI 与 Android harness 的默认后端。详见诊断报告第 5 节。
- ⚠️ 内置 SOFA 文件存在许可表述冲突，正式分发前必须处理。

### 仍**未验证**（不能宣称通过）

- **Android 侧全链路**：Oboe 输出、SOFA 从 assets 内存加载、HyperOS 静音、
  真机延迟与 CPU —— 按约定第一阶段只编译 APK、未装机、未运行、未听音。
- 主观听感、外化感、前后/上下定位 —— 需戴耳机人工试听（`hrtf-probe` 不自动播放）。
- 44.1 kHz → 48 kHz 重采样对音色的具体影响；换用 SADIE II 后 ITD 是否恢复。

**首次真机人工听音才是 Android 侧的真正验证** —— 由用户在插上手机后进行。
在此之前请勿把本 SDK 当作已验收的音频产品使用。

## 8. 目录

```
include/hrtf/       公共 API（types / math / renderer / hrtf_engine）
src/core/           内核：坐标数学、分块 FIFO、平滑、seqlock、NullRenderer
src/backend/steamaudio/   Steam Audio 后端（唯一引用 phonon.h 的地方）
src/backend/sofadirect/   原始 HRIR 卷积后端（推荐，不依赖 phonon）
tools/              export_hrtf_table.py：SOFA -> 二进制 HRIR 表
third_party/steamaudio/   官方 phonon.h + 版本头 + 取包脚本
tests/              host 测试源码（本阶段只编译不运行）
docs/               坐标约定
LICENSE / THIRD_PARTY_NOTICES.md / SELECTION.md
```
