# 视障步行辅助原型 · Android

> **一句话**：挂在胸前、只用一颗单目摄像头，回答「前方多远有东西挡路」。
> 检测 → 米制距离 → 停止/注意/仅方位三档判决已经跑通并在两台真机上实测；
> **台阶与栏杆仍然识别不出**，这是唯一的产品级卡点。

**现在能做什么**

| 能力 | 状态 | 实测 |
|---|---|---|
| 实时目标检测（COCO 80 类） | ✅ | 26s@640 GPU · 6 FPS · infer 79–85 ms |
| 米制距离 / 横向偏移 / 离地高度 | ✅ | 真内参 + IMU 俯仰的地面反投影，2 m 处误差 <15 cm |
| 三档判决（STOP / CAUTION / INFO） | ✅ | 45 条 JVM 单测，无需真机 |
| 沉默策略（防报警疲劳） | ✅ | 45 s 静止场景播报 5 条 → 2 条 |
| 挂脖黑屏省电 | ✅ | 发光面积 92% → **0.35%**，CPU −29% |
| 存图 + EXIF 完整元数据 | ✅ | 可批量回溯分析 |
| 语音播报 / 震动 | ⚠️ 代码完整但**默认关闭** | `--ez voice true` 开启；见「已知的坑」 |
| 台阶、栏杆、路缘 | ❌ | 四次语义路线 + 一次几何路线全部证伪 |

**支持设备**：小米 13（SM8550 / HyperOS 3.0 / Android 16）、iQOO Neo 11（SM8750 / Android 16）。
minSdk 26 / targetSdk 35。

> **关于本仓库**：这是把各实验分支（`feat/capture-abstraction`、`feat/arcore-probe`、
> `feat/audio-merge`、`feat/guide-veering`）的能力合并后的公开快照，代码来自
> `feat/guide-veering` 超集分支。内部开发仓库另存有 11-28 演示基线
> （标签 `demo-261128-safe`）与完整历史。
>
> 本快照包含：采集栈抽象（`capture/`）、ARCore 深度探针（`arcore-probe/`）、
> HRTF 空间音频（`audio/`、`hrtf-engine/`、`hrtfdemo/`、`hrtf-probe/`、`hrtf-live/`）、
> 车道/人流判据与航向保持（`space/`）、分层录制与展示工具（`tools/rec_*.py`）。
>
> **注意**：部分能力仍处于实验阶段（例如车道/人流判据只有日志未接发声、
> 航向保持户外长距离未验证、分割无白天真值标定），详见各 `verification/*.md`
> 与 `HANDOFF.md`。第三方模型权重、实拍图像与 HRTF 数据不随本仓库公开，见下文「数据与许可」。

---

## 30 分钟跑起来

### 前置

- JDK 17、Android SDK（API 35）、一台 Arm64 安卓机
- 不需要 Android Studio，命令行即可

```bash
# 1. 指向 SDK
export JAVA_HOME=$(/usr/libexec/java_home -v 17)        # macOS；Linux 用你的 JDK 17 路径
export ANDROID_HOME=$HOME/Library/Android/sdk
echo "sdk.dir=$ANDROID_HOME" > local.properties          # 该文件已被 .gitignore 忽略

# 2. 编译（首次会下载 Gradle 8.9 与依赖）
./gradlew :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk（约 54 MB，含两个模型 + GPU delegate 四 ABI）

# 3. 跑单测（45 条，纯 JVM，不需要手机）
./gradlew :app:testDebugUnitTest

# 4. 装机 + 采日志
./tools/run-on-device.sh
```

### 常用启动参数

```bash
adb shell am start -S -n com.example.yolo26n/.MainActivity \
  --es model 26s-640 \        # 26s-640（默认，GPU）| 26n-384（CPU，更快更省）
  --es backend cpu \          # 临时覆盖后端，做 A/B 用
  --ez forcegpu true \        # 跳过 LiteRT 的机型白名单，强行挂 GPU delegate
  --ef height 1.35 \          # 镜头离地高度（米）—— 距离的绝对尺度，**必须按实际姿势给**
  --ez keepon true \          # 禁用自动黑屏（演示用）
  --ez voice true \           # 打开语音 + 震动（默认关）
  --ez save true              # 启动后自动存一张无 UI 的检测图
```

> `--ez` 是布尔、`--ef` 是浮点、`--es` 是字符串。传错类型不会报错，只会静默失效——踩过。

---

## 代码结构

```
app/src/main/java/com/example/yolo26n/          14 个文件 / ~2900 行
├── MainActivity.kt        893  CameraX 绑定、单线程推理调度、帧率与功耗节流、黑屏、存图
├── Yolo26Detector.kt      435  ModelSpec 契约、Interpreter + GPU delegate、预处理/解码/NMS
├── Speaker.kt             314  TTS + 震动 + 进程内提示音（默认关闭）
├── ImuPitch.kt            186  俯仰角：四元数 + 加速度计双路估计、EMA 低通、抖动度量
├── SnapshotSaver.kt       124  帧+框合成、EXIF 写入
├── SnapshotMeta.kt        106  元数据模型与 JSON 序列化
├── BoxRenderer.kt          75  框与标签绘制（屏幕与存图共用，防样式漂移）
├── OverlayView.kt          59  FILL_CENTER 坐标映射
├── CocoLabels.kt           25  COCO 80 类名与配色
├── Detection.kt            22  Detection / FrameResult
└── space/                      ★ 空间判决层：纯 Kotlin，无 Android 依赖，可离线单测
    ├── GroundProjection.kt  201  内参 + 挂载高度 + 俯仰 → 距离/横向/高度
    ├── SpaceAssessor.kt     260  三档判决 + 沉默策略
    ├── ObstacleProjector.kt 154  检测框 → 米制候选（含悬空物体的保守下界）
    └── Attitude.kt           41  姿态 → 俯仰角（纯函数）

app/src/test/java/.../space/      4 个测试类 / 45 条用例
tools/                            9 个 Python 脚本 + 2 个 shell（装机、功耗、各类离线评估）
verification/                     6 份专题分析 + 2 份竞品调研 + 全部证据图
docs/experiments-log.md           全部实测数据与决策过程（原 README，1000+ 行）
```

---

## 四个值得先看懂的设计

**1. 距离不是"估"的，是算的。**
用 `CameraCharacteristics` 读真实焦距与传感器尺寸得到内参，再用 IMU 俯仰角做地面反投影：
`s = h·(cosθ − t·sinθ) / (sinθ + t·cosθ)`。误差预算是解析式 `h + s²/h`——1 m 处 3.6 cm/°，2 m 处 7.5 cm/°。
**这就是"2 m 内报数字、3 m 外只报档位"的定量依据。**
详见 `space/GroundProjection.kt` 与 `docs/experiments-log.md` §9.11。

**2. 语义由几何决定，不由分类器决定。**
分类器把护栏判成 `bench 0.24` 不影响结论——只要框的位置对，几何照样判得出"横穿走廊 → 停"。
这条路线是为了绕开"类别表缺词"那个死结（COCO 里根本没有 railing / stairway）。

**3. 沉默策略和报警同等重要。**
漏报是安全事故，但**报警疲劳会直接导致弃用**。所以：同一处危险只说一次、STOP 每 8 s 提醒、
两次播报间隔 ≥3 s、档位升级必打断。见 `SpaceAssessor`。

**4. 双降帧 + 黑屏是两个最大的省电杠杆。**
相机采集 15 FPS、分析 6 FPS（步行 1.2 m/s 时帧间只走 20 cm）；挂脖时预览整屏纯黑只留一个状态徽标。

---

## 文档索引

| 想了解 | 读 |
|---|---|
| **全部实测数据与决策过程** | `docs/experiments-log.md` |
| 阶段全貌快照 | `PROGRESS_261101_01.md` |
| **下一步：栏杆检测怎么测** | `PLAN_261108_railing-test.md` |
| 18 张夜巡图逐张标注（44 框） | `verification/batch-2026-10-27-analysis.md` |
| 11 个误报的逐条归因 | `verification/fp-root-cause-analysis.md` |
| 26n vs 26s 同场景 A/B | `verification/small-vs-nano-2026-10-30.md` |
| 楼梯的视角-成败规律 | `verification/ade20k-stair-2026-10-31.md` |
| 栏杆：几何判据证伪 | `verification/railing-geom-2026-11-01.md` |
| 栏杆：PIDNet no-go | `verification/pidnet-fence-2026-10-31.md` |
| COCO/ADE20K/Cityscapes 类别对照 | `verification/coco80-official-classes.md` |
| 竞品调研：Cogniscape（无许可） | `verification/cogniscape-review-2026-11-01.md` |
| 竞品调研：Microsoft Soundscape（MIT） | `verification/soundscape-review-2026-11-01.md` |

---

## 已知的坑（省你两天）

**构建 / 设备**
- `local.properties` 必须存在或设 `ANDROID_HOME`，否则 Gradle 报 "SDK location not found"
- 不要把 `configChanges` 写进 Manifest：Activity 不重建 → CameraX 的 `targetRotation` 失同步 → 横屏整帧倒置、框退化成竖线
- vivo / iQOO **锁屏状态下 `adb install` 会静默失败**（`INSTALL_FAILED_ABORTED: User rejected permissions`），解锁即可
- 小米 HyperOS 拒绝 `input keyevent` / `input tap`，只能用 `monkey --pct-touch`

**模型 / 推理**
- 两个模型的张量契约完全不同（26n: NHWC/xyxy；26s: NCHW/xywh），换模型前先跑 `tools/inspect_models.py`
- `quantizedModelsAllowed` 默认 false，26s 的 int8 权重不显式打开会被整图拒绝
- **`CompatibilityList` 是保守的机型白名单**：它判定 iQOO Neo 11（Adreno 830）不支持 GPU，
  实测强行挂载后 414/414 节点委托、infer 119 ms → 42–52 ms、单核 CPU 107% → 12%。
  用 `--ez forcegpu true` 可以跳过白名单，但**精度 A/B 尚未做**，别直接设成默认
- 26n 开 GPU 会**崩精度**（fp16 损失）：`person 0.78→0.52`、`tv` 消失。所以它被硬绑定到 CPU
- GPU 下 `onDestroy` 里 `awaitTermination(500ms)` 必崩（首帧编译 1–2 s），要改成排队停机

**测量 / 评估**
- 每档测量前必须 `logcat -c`，否则混入上一档日志
- YUV→Bitmap→FloatBuffer 的成本**不在** `preMs` 计时内，会严重低估 CPU
- **评估前先查素材宽高比**：2:1 以上的截图喂方形模型，三种预处理会给出相反结论（实测敏感度 65×）

**语音**
- 这台 HyperOS 装了 TTS 引擎但没设默认（`tts_default_synth=null`），初始化直接返回 −1；
  需要在 Manifest 里声明 `<queries>` 才能枚举引擎
- 即使初始化成功，日志会出现 `AudioHardening background playback would be muted`——
  系统把第三方 TTS 引擎当后台播放静音了
- 震动**必须带 `USAGE_ACCESSIBILITY`**，否则会被用户的"触感强度=OFF"吃掉，且不报错

---

## 下一步

1. **台阶 / 栏杆**（唯一的产品卡点）——测试方案已写好：`PLAN_261108_railing-test.md`。
   先做 1.5 小时的 Stage 0 前置证伪，**不要先训练**。
2. **语音层恢复**——需先解决媒体音量与 HyperOS 的后台播放静音，否则代码全对也没声音。
3. `CAPTURE_FPS` 从硬编码 15 改成读 `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES` 取最小值
   （iQOO 上能到 5–7，等于白烧两倍采集电；而且硬编码在只支持 30-30 的机型上会直接 bind 失败）。

---

## 数据与许可

本仓库自有代码以 **Apache-2.0** 授权，见根目录 `LICENSE`。`hrtf-engine/` 亦为 Apache-2.0
（其第三方依赖与数据许可见 `hrtf-engine/THIRD_PARTY_NOTICES.md`）。

以下资产**不随仓库公开**，需自行获取后放到对应本地目录（已被 `.gitignore` 排除）：

- **模型权重** `app/src/main/assets/*.tflite`（约 49 MB）：
  - `yolo26n.tflite` —— john-rocky/LiteRT-Models，384/NHWC/xyxy
  - `yolo26s_w8a32.tflite` —— Ultralytics 官方 yolo-flutter-app release，640/NCHW/xywh
  - `segformer_b0_ade5.tflite` / `_nhwc.tflite` —— 由公开权重导出，导出脚本见 `tools/`
  - 第三方模型的再分发许可请遵循各自上游；本仓库仅记录用法与实测结论。
- **实拍/验证图像** `verification/` 下约 96 张：含第三方场所与可能可识别的人物，仅本地留存。
  分析结论与实测数据完整保留在同目录的 `.md` 文档中，不依赖图像即可阅读。
- **HRTF 数据**（SOFA / `hrtf_table.bin`）：许可表述冲突，见 `hrtf-engine/THIRD_PARTY_NOTICES.md`；
  用 `hrtf-engine/tools/fetch_kemar.sh` 复现，正式分发前换 SADIE II。

工具链：AGP 8.7.3 / Kotlin 2.0.21 / Gradle 8.9 / JDK 17 ·
CameraX 1.4.1 · LiteRT 1.4.2（litert + litert-gpu）· exifinterface 1.3.7
