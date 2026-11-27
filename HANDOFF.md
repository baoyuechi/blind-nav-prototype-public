# HANDOFF — 交接文档

> 写于 2026-11-27 17:10，交接给下一个 Agent。演示日：**11/28（明天）**。
> 读这份之前先读 `AGENTS.md`（硬规则，与本文件冲突时以 AGENTS.md 为准）。

---

## 1. 一句话定位

这不是「看见更多」的辅助，是**判决层**：决定什么时候说、什么时候闭嘴。
漏报是安全事故，误报导致的报警疲劳会直接让人弃用设备——**两者权重相同**。

对外话术边界（已定，别改）：只讲「航程内朝向保持 + 车道侵入 + 判决质量」，
**不宣称** off-course 检测、**不宣称**能测台阶/路缘落差、**不宣称** 是 LDW。

---

## 2. 三十秒上手

```bash
export JAVA_HOME="/Users/Offline/android-toolchain/jdk-17.0.21+9/Contents/Home"
export PATH="$JAVA_HOME/bin:$PATH"
ADB=/Users/Offline/android-toolchain/sdk/platform-tools/adb

./gradlew :app:testDebugUnitTest :app:assembleDebug   # 172 条单测 + APK（约 113 MB）
$ADB install -r app/build/outputs/apk/debug/app-debug.apk
$ADB shell am start -n com.example.yolo26n/.MainActivity --ez seg true
```

设备：小米 13（fuxi / SM8550 / 8 Gen 2 / Hexagon V73 / Android 16）。
无线调试已配对（`adb-601399d-...`），但**连接端口每次重开都变**，见第 8 节。

---

## 3. 现在在哪

| 项 | 值 |
|---|---|
| 分支 | `feat/guide-veering`（HEAD `b92ce95`，**已推送**，工作区干净） |
| 与 `main` 差距 | 45 个提交、183 文件、+27170 / −699 行 |
| 演示基线 | `main` 上的 tag `demo-261128-safe`（**不含**下面任何新能力） |
| APK | `app/build/outputs/apk/debug/app-debug.apk`，113 MB |
| 单测 | 172 条全绿（`:app` 127 + `:audio` 45） |

**重要**：`main` 是早期状态，veering / 分割 / 人流 / 车道 / 分层录制 / 熄屏开关
**全都只在 feat 分支上**。是否把 feat 合入 main 是**未决的产品决定**，不是技术问题。

---

## 4. 能力清单（★ = 已在真机验证）

| 能力 | 状态 | 说明 |
|---|---|---|
| 障碍判决 STOP/CAUTION/INFO | ★ | 几何三量（距离/横向/顶高），**不看类别** |
| 沉默策略（去重/TTL/间隔/8s 提醒） | ★ | `SpaceAssessor`，纯 Kotlin，单测覆盖 |
| 米制距离 1–3 m | ★ | 误差 <15 cm 的手册结论；挂脖抖动大时不报数字 |
| 航向保持 veering（连续音频） | 部分 | 逻辑与单测在，**户外长距离未验**；只能保证「相对锁定方向没偏」 |
| 车道侵入 `LaneWitness` | 仅日志 | 车在正前 1.0 m 走廊、2–10 m、持续 1.2 s → 判「你在车道上」 |
| 人流带 `CrowdWitness` | 仅日志 | ≥3 人、中位数±1.4826·MAD 成带；空人行道返回 null（不是安全） |
| 道路分割 SegFormer-B0（5 类） | ★ | **NPU 82–118 ms**，与 CPU 输出差 0.04% |
| 分割叠加显示 | ★ | 屏幕紫=车道、琥珀=可走 |
| 自适应分析帧率 | ★ | 6–12 fps，步态/转身驱动，默认关 |
| 主摄 ↔ 超广角切换 | ★ | 走逻辑相机的物理子相机 2（1.906 mm），fx 271 vs 424 |
| 自动熄屏开关 | ★ | 默认**关**，开启后静置 8 s 进黑屏 |
| 分层录制（原画/框/分割） | ★ | 真机拉回验证：帧数/时间轴/三层对齐全过，见 §9 |
| 判决/播报计数 HUD | 未验 | 左下角「判决 N · 播报 M」，长按清零 |

**四条判据类能力（车道/人流/分割边界/航向）都还没有真实街道数据标定。**
这是当前最大的空白，见第 10 节 G1。

---

## 5. 明天演示的三条硬约束

1. **`main` 不动**（AGENTS.md 第 4 条）。现场出问题第一反应是切备份，不是改代码。
2. 当前 feat 版**没有经过户外验证**：分割只在自己屋里跑过（室内判出来几乎全是 grass），
   旋转后的画面**没被物理转动验证过**（我这边无法转动机身）。
3. 现场如果演分割，**别当实时能力讲**：它是 300 ms 间隔、约 3 Hz 的辅助叠加。

---

## 6. 踩过的坑（按「再踩一次会很贵」排序）

### 6.1 GPU delegate 会静默算错（最贵）
同一份模型、同一张图：CPU `road=2908`，GPU `road=467`，**换一张图还是 467**——
输出与输入无关、不抛异常、不回落。NCHW / NHWC 两种布局都一样。
**判据只能是「与 CPU/Python 对齐」，不能是「没报错」。**
现在默认走 QNN，`--es segbe gpu` 仅作反面实验保留。

### 6.2 QNN 接入四道坎（都要一次做对）
1. 只加 `qnn-litert-delegate` 不够，还要 `qnn-runtime`（241 MB / 18 个 .so）；
   用 packaging excludes 只留 HTP + **V73** 的 stub/skel（换机型要改）。
2. `libQnnHtpV73Stub.so` 依赖 `/vendor/lib64/libcdsprpc.so`，Android 12+ 必须
   在 **`<application>` 内**（不是 `<manifest>` 下）声明 `<uses-native-library>`。
3. .so 必须**解压**到 `nativeLibraryDir`（`jniLibs.useLegacyPackaging = true`）+
   显式 `setSkelLibraryDir(...)`，否则 `Failed to load skel, error: 1002`。
4. HTP 只有 FP16 / 量化，**没有 FP32**；fp32 权重上去按 fp16 算。

### 6.3 分割掩码的 letterbox 没裁
模型输入是 512×512 letterbox（4:3 时上下各 16% 灰边）。早期把整张 128×128
拉满预览框 → 色块纵向被压 1.33 倍并偏移。现在按内容区裁到 128×96。
**屏幕看着"差不多"是错觉**，分层导出才对不上。

### 6.4 `readIntrinsics` 读的是字段 `config`，不是本次 bind 的 `cfg`
挂物理超广角时内参仍取逻辑相机 → fx 差 1.56 倍、所有距离系统性偏低，且不报错。
已修（传 `cfg`），但**这类"配置在两处各有一份"的写法要警惕**。

### 6.5 旋转：只加 `configChanges` 会重现 180° 倒转
Activity 不重建时 CameraX 的 `targetRotation` 不跟随，`rotationDegrees` 给出错值，
整帧倒置、框退化成竖线。必须同时调 `onDisplayRotationChanged`。
这条因果关系写在 `AndroidManifest.xml` 注释里，**别把那段删了**。

### 6.6 分析流只有 5–6 fps
任何"要不要逐帧做 X"的想法都先算这个数。分割 328 ms（CPU）/ 90 ms（NPU），
所以放在**独立线程 + 间隔控制**，绝不能在分析线程同步跑（实测掉到 1.4 fps）。

### 6.7 GPU delegate 的 GL 上下文绑定创建线程
创建与 invoke 必须同线程（`FramePipeline.loadSegmenterAsync`），跨线程会让
相机管线整个停摆：无异常、CPU 3%、分析帧归零。

---

## 7. 代码地图

```
MainActivity.kt            组装 + UI + 命令行开关 + 低功耗黑屏
capture/
  CameraXFrameSource.kt    相机绑定、物理子相机、内参、targetRotation
  FramePipeline.kt         单帧处理编排：检测 → 空间 → 分割派发 → 录制
  SpaceRunner.kt           空间层入口，串 assessor / lane / crowd
  LayerRecorder.kt         分层录制（plate/boxes/seg + frames.csv）
  AnalysisRate.kt          自适应分析帧率（纯 Kotlin）
space/                     **纯 Kotlin、无 Android 依赖、可 JVM 单测**（本项目唯一能脱机验的部分）
  SpaceAssessor.kt         判决 + 沉默策略 + 判决/播报计数
  ObstacleProjector.kt     检测框 → 世界坐标候选
  GroundProjection.kt      单水平面反投影
  LaneWitness.kt / CrowdWitness.kt   两条并行判据（只出日志）
  Heading*.kt / GaitDetector / Attitude
seg/Segmenter.kt           分割：NCHW/NHWC 自动判别，qnn/gpu/cpu 三后端 + 回落
OverlayView.kt / BoxRenderer.kt     叠加层（注意 6.3 的绘制坑）
SnapshotSaver.kt / SnapshotMeta.kt 单帧留证（EXIF 带模型/芯片/指标）
audio/ 模块               HRTF 空间音频 + Oboe（native 配置都在这里）
```

---

## 8. 调试开关（全是 intent extra）

```bash
adb shell am start -n com.example.yolo26n/.MainActivity [flags]
```

| 开关 | 类型 | 作用 |
|---|---|---|
| `--ez seg true` | bool | 启动即开分割 |
| `--es segbe qnn\|gpu\|cpu` | str | 分割后端（默认 qnn，失败自动回落） |
| `--es segmodel nchw` | str | 换回 NCHW 模型（默认 NHWC） |
| `--ei segms 300` | int | 分割最小间隔（默认 300 ms） |
| `--ez segdump true` | bool | 分割诊断日志 + 掩码转储 |
| `--es segimg <path>` / `--ez segloop true` | str/bool | 用指定图片替代相机帧（跨后端比数的唯一可靠办法） |
| `--ez screenoff true` | bool | 启动即开自动熄屏（默认关） |
| `--ez keepon true` | bool | 强制禁用熄屏 |
| `--ez ultrawide true` | bool | 启动即用超广角 |
| `--ez rate true` / `--ei fps N` | bool/int | 自适应 / 固定分析帧率（互斥，固定优先） |
| `--ei anres 1280` | int | 分析流宽度（默认 640，4:3 不变） |
| `--es backend gpu\|cpu` | str | 检测后端 |
| `--ez forcegpu true` | bool | 跳过 GPU 白名单判定 |
| `--ez save true` | bool | 启动后自动存一张留证图 |

无线调试（**端口每次重开都会变**）：
```bash
adb pair <ip>:<配对端口> <6位码>      # 只需一次
adb connect <ip>:<连接端口>          # 每次手机重开无线调试后要重连
```

---

## 9. 录制素材落在手机哪里（分层录制）

### 路径

```
/storage/emulated/0/Android/data/com.example.yolo26n/files/rec/<yyyyMMdd_HHmmss>/
```

等价写法 `/sdcard/Android/data/com.example.yolo26n/files/rec/...`。
**每按一次「录制：开」新建一个时间戳目录，不覆盖上一段。**

目录内：

```
plate/000001.jpg   原画，无任何叠加（JPEG q92）
boxes/000001.png   透明底：检测框 + 类别 + 米制距离
seg/000001.png     透明底：仅 road(紫) / walkable(琥珀)
frames.csv         逐帧时间轴
README.txt         同内容的说明（给剪辑软件旁边放着看）
```

`frames.csv` 列：`idx, dt_ms, wall_ms, dets, verdict, seg, dup`
- `idx` 与文件名一致，从 000001 连续
- `dt_ms` 是该帧在时间轴上的位置；**已按 10 fps（100 ms）均匀化**
- `dup=1` 表示补帧（内容复制自上一帧，不是新数据；此行的 `dets=-1`、`verdict=同前`）

### 怎么取出来

```bash
adb pull /sdcard/Android/data/com.example.yolo26n/files/rec/ ./rec/
```

**Android 11 之后，手机自带「文件」App 看不到 `Android/data` 下的内容**，
MTP 也进不去——`adb pull` 是唯一方便的路。

### 两个必须知道的

1. **体积（已实测）**：`20261127_164037` 段 131 帧 / 13.1 s / 17 MB
   → **约 1.3 MB/s，5 分钟约 390 MB**。分层成本：plate 114 KB/帧、
   boxes 10 KB/帧、seg 6 KB/帧。录之前先看剩余空间。
2. **应用私有**：卸载 App 会连目录一起删；重启不会。**录完先拉走。**

### 实测验证（2026-11-27 16:40 的 `20261127_164037` 段）

- 三层各 **131 帧**，文件名 000001–000131 连续；CSV **131 行**
- `dt_ms` 相邻差值 **130 个全部 = 100 ms**，时间轴确实均匀（10 fps）
- `dup=1` 有 65 帧 / 66 帧真帧——源分析流约 5 fps，所以约一半槽位是补帧，
  **这是预期行为**，不是丢帧
- 三层尺寸一致（640×480），seg 与 boxes 均为带 alpha 的 RGBA
- 合成后人工检查：紫色贴车道、琥珀贴左侧人行道、边界落在路缘石附近，
  **没有系统性错位或压扁**（6.3 的 letterbox 修复有效）
- 已知观感问题：车密集时 `boxes` 层的标签会互相叠字。后期可单独隐藏该层标签，
  不影响框的位置

手机里现有 7 段（16:34–16:55）：163447(799帧/111MB)、164037(131/17MB)、
164116(411/61MB)、164246(95/12MB)、164258(433/62MB)、165042(619/43MB)、
165515(641/76MB)。

### 电脑上的副本

已把 5 段较长素材拷到仓库外（**不在 git 里**）：

```
/Users/Offline/WorkBuddy/recordings-20261127/
  20261127_163447/  799 帧 / 79.8 s / 111 MB   OK
  20261127_164116/  411 帧 / 41.0 s /  62 MB   OK
  20261127_164258/  433 帧 / 43.3 s /  62 MB   OK
  20261127_165042/  619 帧 / 61.9 s /  41 MB   OK
  20261127_165515/  641 帧 / 63.9 s /  75 MB   CSV 少末 2 行（见下）
                                      合计 351 MB
```

短的两段（164037 131 帧、164246 95 帧）留在手机上没拷。

**第二批（2026-11-27 晚间夜间素材）**，同样拷到上面的目录：

```
20261127_184631/  329 帧 / 32.9 s / 37 MB   OK
20261127_184721/  447 帧 / 44.6 s / 43 MB   OK
20261127_184806/   14 帧 /  1.5 s / 1.2 MB  OK（很短，像误触）
20261127_185143/  177 帧 / 17.7 s / 20 MB   OK
20261127_190059/  531 帧 / 53.0 s / 42 MB   OK
```

5 段全部通过完整性校验（三层帧数一致、CSV 行数一致、`dt_ms` 差值恒为 100）。
抽帧确认：夜间、路灯照明、地砖与人行道边界清晰，无过曝或明显运动模糊。

现在 `preview.html` 已重建，**10 段 / 4401 帧**都能在预览页里切换；
本地素材合计 **499 MB**。

**已知缺陷（待修）**：`165515` 段三层各有 641 帧、文件完好，但 `frames.csv`
只有 639 行——缺 640、641 两行。原因：`LayerRecorder.stop()` 先把 csv 关了，
队列里还有两帧在写。修法：`stop()` 里先 `exec.shutdown()` +
`awaitTermination(5, TimeUnit.SECONDS)`，**再** flush/close csv。
这段素材按 639 帧用即可（末尾 0.2 s 无元数据，不影响演示）。

### 顺带：其他诊断产物也在这个 files/ 目录下

| 文件 | 来源 | 说明 |
|---|---|---|
| `files/mask.png` | `--ez segdump true` | 最近一次的 128×96 分割掩码（裁过 letterbox） |
| `files/test640.jpg` | 手动 push | 端到端对照用的固定输入图（跨后端比数用） |

---

## 10. 待办（按优先级，每条带验收标准）

### P0 — 演示前
- [ ] **物理转动手机验证旋转**：横过来画面是否跟随、框是否跑到画面外。验收：横屏下框贴合目标。
- [ ] **户外验证分割**：白天人行道，紫/琥珀是否贴合路缘。验收：肉眼无系统性偏移。
- [x] ~~验证分层录制~~ **已完成**（见 §9）。剩余：在剪辑软件里按 10 fps 拖三层走一遍。

### P1 — 演示后，性价比最高
- [ ] **int8 量化现有 SegFormer**：只用 54 张标定，目标 328→150 ms（CPU）/ 90→40 ms（NPU）。
      验收：与 fp32 的 argmax 一致率 >99%。
- [ ] **补齐分割的户外/白天数据**：现在 54 张全是夜间。验收：白天 20 张，真失败率不高于夜间。

### P1.5 — 录制器数据完整性
- [ ] 修 `LayerRecorder.stop()` 的竞态：等写盘队列排空再关 CSV（5 s 上限）。
      验收：录 10 s 立刻停，`frames.csv` 行数 == plate 目录帧数。

### P2 — 结构性
- [ ] **G1 真值采集**（长期空白）：人行道横向偏移的真值。没有它，LDW-lite 的阈值全是猜的。
- [ ] **LDW-lite**：分割→边界→横向量（米）→ 滞回 → 「离边界 <0.3 m 且正在靠近」才响。
      前提是分割跑到 ≥5 Hz（现在 3 Hz）且有真值标定。
- [ ] **车道/人流接入发声**：目前只有日志。接之前必须先测真实场景假阳性率。

### 明确不做（已论证过）
- 台阶 / 路缘**落差**检测：160×90 depth-from-motion 的 SNR 不够；市面能做的都用了专用深度硬件。
- 跟随盲道：中国盲道 60% 不可用，跟线会把用户导向障碍物。最多做「间歇性交叉校验」。

---

## 11. 数据与离线脚本（都不入库）

| 位置 | 内容 | 是否 gitignored |
|---|---|---|
| `datasets/dataset_road_recognition/` | 54 张夜巡（main 35 + ultrawide 19）+ 各评估目录 | 是 |
| `datasets/models/` | `segformer_b0_ade5.tflite`(NCHW) / `_nhwc.tflite` | 是 |
| `/tmp/tf_b.pth` | TopFormer-B 官方权重（61 MB，从 Google Drive 直下） | 临时 |
| `app/src/main/assets/` | 4 个模型：yolo26n / yolo26s_w8a32 / segformer NCHW / segformer NHWC（共 49 MB，**入库**） | 否 |

关键脚本：
- `tools/eval_segformer_boundary.py` / `eval_ade20k_boundary.py` / `eval_pidnet_boundary.py` — 边界评估
- `tools/eval_topformer_boundary.py` + `tools/topformer_shim/` — TopFormer（mmcv 装不上，用 shim）
- `tools/render_segformer_overlays.py` — 全量出图 + index.html
- `tools/trim_segformer_head.py` / `export_segformer_edgetorch.py` — 裁头与导出（ONNX 路线已废弃，原因写在文件头）

**TopFormer 结论**（别再花时间）：快 2.7×（249→92 ms 同环境），但 road 占比 28%→41.7%，
绿化带被判成可走。**速度是真收获，边界质量不是。**

---

## 12. 未验证清单（最重要的一段）

以下都**没有**真机/户外证据，下一个人不要当成已知事实：

1. 旋转行为（`fullSensor` + `configChanges` + targetRotation）——只编译过。
2. ~~分层录制的实际产物~~ **已验证**（帧数/时间轴/三层对齐，见 §9）。
3. 计数 HUD 的位置与可读性（尤其投到大屏后）。
4. 分割在**户外白天**的表现（现有 54 张全是夜间）。
5. 车道侵入 / 人流带的真实假阳性率（只有代码与单测）。
6. QNN 的编译缓存（`cacheDir` 只存了 2.9 KB 元数据，实测未命中，每次启动重编 3 s）。
7. veering 引导在长距离（>10 m）与绕障场景下的表现。

---

## 13. 协作规则（摘自 AGENTS.md，别违反）

1. **后台任务必须先获批**（`run_in_background`、轮询、定时任务一律先问）。
2. **归因不能靠推断**：`adb devices` 为空只说明此刻没设备，不能推「USB 有故障」。
3. **调试注入点不产生副作用**：调试开关必须做到不发声、不建额外实例。
4. **演示主线 `main` 不动**。
5. 许可边界：仓库无 LICENSE；HRTF 数据不入库；`verification/` 里有第三方实拍照片。

---

## 14. 一句话交接

**判决层是资产，感知层是负债。**
这一版真正立住的是「什么时候不说」——三档判决、沉默策略、报告计数、分层录制都是围绕它。
分割/NPU 是这周才打通的加速通道，能用但没标定；veering 是唯一「新增感官」的东西，
却也是最容易把人带偏的东西。**演示讲前者，别赌后者。**
