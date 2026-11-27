# 实验日志与实测数据

> 原 `README.md` 全文（约 1000 行）：依赖、模型契约、真机实测、四次语义证伪、功耗、空间判决层、踩坑记录。
> 入口文档见仓库根的 `README.md`。

> 本文所有文件路径均相对**仓库根目录**（本文档位于 `docs/`，路径写法沿用根目录口径）。

摄像头实时预览 → letterbox 预处理 → LiteRT Interpreter 推理 → xyxy 解析 + 手动 NMS → Overlay 绘制。
只做可行性验证，单模型 / 单摄像头 / 固定 COCO 80 类。

---

## 1. 依赖

| 项 | 版本 | 说明 |
|---|---|---|
| AGP / Kotlin | 8.7.3 / 2.0.21 | JDK 17 |
| Gradle | 8.9 | |
| compileSdk / minSdk / targetSdk | 35 / 26 / 35 | |
| build-tools | 35.0.0 | 必须在 `app/build.gradle.kts` 里显式指定 |
| CameraX | 1.4.1 | camera-core / camera2 / lifecycle / view |
| LiteRT | `com.google.ai.edge.litert:litert:1.4.2` | 原 TFLite，`org.tensorflow.lite.Interpreter` 包名不变 |

> 已核实：litert 1.4.2 的 classes.jar 内确实存在 `org/tensorflow/lite/Interpreter.class`，
> AAR manifest 为 `minSdkVersion=21`、Java 8 字节码，无 `minCompileSdk` 约束。
> CameraX 1.4.1 中被用到的符号（`RATIO_4_3_FALLBACK_AUTO_STRATEGY`、`ResolutionStrategy(...)`、
> `ImageProxy.toBitmap()`、`Preview.Builder.setResolutionSelector()`）也已逐个在 classes.jar 中确认存在。

## 2. 模型

- 路径：`app/src/main/assets/yolo26n.tflite`
- 来源：`john-rocky/LiteRT-Models` release v1，9,794,584 B（9.3 MiB）
- sha256：`6ba8341e4b7c3f2886e3fd36ec908e44c3c71d7cebb05b1a80f06a845f26c7e0`

**实测张量契约（不是猜的，用 Interpreter 读出来的）**

```
input  [1, 384, 384, 3]  float32   RGB, /255, 无 ImageNet mean/std
output [1, 84, 3024]     float32   84 = 4 bbox + 80 类分数，无 objectness
bbox   归一化 xyxy(左上/右下)，实测取值可越界（-0.14 ~ 1.37），必须 clamp
```

注意两点和常见教程不一样：**输入是 384 不是 640**；**输出是 [1,84,N] 通道优先，不是 [1,N,6]**。
代码里 `inputSize` / `numAnchors` / `numClasses` 全部从张量 shape 读，并在 init 处用 `require` 校验；
shape 不符直接抛错退出，不做静默兜底。

## 3. 文件清单

```
settings.gradle.kts / build.gradle.kts / gradle.properties / gradle/wrapper/gradle-wrapper.properties
app/build.gradle.kts
app/proguard-rules.pro
app/src/main/AndroidManifest.xml
app/src/main/res/layout/activity_main.xml
app/src/main/res/values/{strings,themes}.xml
app/src/main/assets/yolo26n.tflite            john-rocky 版，384/NHWC/xyxy
app/src/main/assets/yolo26s_w8a32.tflite      官方版，640/NCHW/xywh
app/src/main/java/com/example/yolo26n/
  MainActivity.kt      CameraX 绑定 + 权限 + 单线程推理 + FPS/耗时统计 + 镜头/阈值/模型/后端切换
  Yolo26Detector.kt    ModelSpec + Backend(CPU/GPU) + 预处理(NHWC/NCHW) + 推理 + 解码(xyxy/xywh) + NMS
  OverlayView.kt       归一化框 → FILL_CENTER 视图坐标 → 画框与标签
  Detection.kt         Detection / FrameResult
  CocoLabels.kt        80 类标签 + 配色
  space/               空间判决层（纯 Kotlin，无 Android 依赖，见 9.11）
    GroundProjection.kt  内参 + 挂载高度 + 俯仰角 → 米制距离 / 横向偏移 / 离地高度
    ObstacleProjector.kt 检测框 → 米制候选（含悬空物体的保守下界）
    SpaceAssessor.kt     STOP/CAUTION/INFO 判决 + 沉默策略
app/src/test/java/com/example/yolo26n/space/   26 个 JVM 单测（gradle :app:testDebugUnitTest）
tools/run-on-device.sh   装机 + N 秒日志采集（--model/--backend，自动打印委托比例）
tools/inspect_models.py  模型 I/O 契约与 bbox 格式的实测脚本（换模型先跑这个）
tools/export_yoloe.py    YOLOE detect-only 导出（暂停的开放词表路线，见第 9 节）
tools/gate_yoloe.py      YOLOE 零样本场景门禁
tools/probe_vocab.py     词表同义词探针
tools/fetch_mobileclip.py 断点续传下载 MobileCLIP 文本编码器
models/                  模型暂存（未打包）
verification/            真机截图 + 误报现场图 + 四份分析文档
```

> APK 现在 **55 MB**：两个模型（19 MB）+ CameraX + LiteRT + GPU delegate 的四个 ABI `.so`。

> **注意**：`tools/` 里三个 YOLOE 脚本（`export_yoloe.py` / `gate_yoloe.py` / `probe_vocab.py`）
> 依赖的 `yoloe-26n-seg.pt`（11 MB）与 `mobileclip2_b.ts`（242 MB）已在 2026-10-31 的工作区清理中删除。
> 开放词表路线目前暂停；若日后恢复，先跑 `python tools/fetch_mobileclip.py` 断点续传取编码器，
> 再按脚本内的 URL 取权重。这些脚本不影响构建。

## 4. 运行

### 4.1 已装好的最小工具链（无需 Android Studio）

全部装在 `~/android-toolchain`，不污染系统路径，删目录即卸载：

| 组件 | 路径 |
|---|---|
| JDK 17 (Temurin 17.0.21+9) | `~/android-toolchain/jdk-17.0.21+9/Contents/Home` |
| Android SDK（platform-tools 37.0.1 / platform 35 / build-tools 35.0.0） | `~/android-toolchain/sdk` |
| Gradle 8.9 | `~/android-toolchain/gradle-8.9` |

`local.properties` 已写入 `sdk.dir`（不要提交）。

### 4.2 编译

```bash
export JAVA_HOME="$HOME/android-toolchain/jdk-17.0.21+9/Contents/Home"
export ANDROID_HOME="$HOME/android-toolchain/sdk"
cd <项目根>
./gradlew :app:assembleDebug --console=plain
# 产物：app/build/outputs/apk/debug/app-debug.apk（55 MB，含 n/s 两个模型 + GPU delegate）
```

### 4.3 上真机

手机侧：设置 → 关于手机 → 连点「MIUI 版本」7 次开开发者选项 → 打开「USB 调试」→ 插线 → 弹窗点「允许」。

**小米 / HyperOS 必看**：默认会拦 `INSTALL_FAILED_USER_RESTRICTED`（adb 侧改不了，`adb_install_need_confirm`
是 `null` 且 `settings put` 报 SecurityException）。两条路：

1. 设置 → 更多设置 → 开发者选项 → 打开「USB 安装」（HyperOS 要求登录小米账号 + 插 SIM 卡），
   同时打开「USB 调试（安全设置）」。之后 `./tools/run-on-device.sh` 直接可用。
2. 不想登账号：APK 已推到手机 `/sdcard/Download/Yolo26n-debug.apk`，在「文件管理」里点它手动安装
   （本地安装不受这条 USB 策略限制）。装完仍可用 `adb logcat -s Yolo26` 看日志。

```bash
./tools/run-on-device.sh                                      # 默认 26n-384 + CPU
./tools/run-on-device.sh --model 26s-640 --backend gpu         # 指定模型与后端
SECS=60 ./tools/run-on-device.sh --model 26s-640 --backend gpu  # 改采样时长
# 日志存 /tmp/yolo26-<model>-<backend>.log，脚本会自动打印后端分布与 GPU 委托比例
```

手动等价命令：

```bash
ADB="$ANDROID_HOME/platform-tools/adb"
"$ADB" devices -l                                        # 应看到 device 而不是 unauthorized
"$ADB" install -r app/build/outputs/apk/debug/app-debug.apk
"$ADB" logcat -c && "$ADB" logcat -s Yolo26
```

**要看的日志长这样**（第一行 init 打一次，后面每秒一行）：

```
I Yolo26: model=yolo26n.tflite bytes=9794584 input=[1, 384, 384, 3] output=[1, 84, 3024] classes=80 anchors=3024 pre=RGB/255/letterbox(pad=114) bbox=xyxy(normalized) nms=manual
I Yolo26: fps=21.4 pre=9.3ms infer=28.6ms post=1.7ms dets=3
```

## 5. 关键实现点

1. **预处理**：letterbox（等比缩放 + 居中灰边 114），`Bitmap → Canvas → getPixels → RGB float/255`。
   不做拉伸 resize，否则框会有系统性形变；不做 mean/std 归一化。
2. **xyxy 解析**：`raw[0..3][i]` 直接当左上/右下用，`(v*inputSize - pad) / drawSize` 反 letterbox 回原图归一化，
   再 `coerceIn(0,1)`。
3. **NMS**：模型已去掉 top-k，Kotlin 层自己做置信度过滤 + 贪心 NMS（conf 0.25 / IoU 0.45，同类才互相抑制，上限 25 框）。
4. **坐标映射**：OverlayView 用与 PreviewView `FILL_CENTER` 相同的规则反算，前提是 Preview 与
   ImageAnalysis 都锁 4:3（代码里用同一个 `AspectRatioStrategy`）。
5. **线程**：`newSingleThreadExecutor` 串行分析，`KEEP_ONLY_LATEST` 背压；检测结果 `runOnUiThread` 再绘制；
   Interpreter 首次访问发生在分析线程，不在主线程初始化。
6. **imageProxy.close()**：放在 `analyze()` 的 `finally`，推理结束后必然关闭，任何异常路径也不会漏。
7. **横竖屏**：**不要锁 `screenOrientation`**。锁竖屏后 `display rotation` 恒为 0，即使手机横着拿，
   CameraX 交付的仍是「竖屏正立」图，整个场景在画面里转了 90°——YOLO 对旋转 90° 的目标近乎失效，
   表现就是「横着放啥也检测不出来」。放开后 Activity 跟随旋转重建，每帧按
   `imageInfo.rotationDegrees` 摆正，Overlay 的 `srcAspect` 自动跟着变，无需额外代码。
8. **镜头选择**：`CameraSelector.DEFAULT_BACK_CAMERA` 永远是主摄。超广角用
   `addCameraFilter` 按 `LENS_INFO_AVAILABLE_FOCAL_LENGTHS` 升序排，焦距最小的即超广角；
   后置摄像头不足 2 个时按钮直接置灰显示「无超广角」，不假装能切。

## 6. 实测结果（小米 13 / fuxi / HyperOS 3.0 / Android 16）

### 6.1 竖屏基线

32 秒连续采集，26 个采样点（首秒含启动瞬态，统计时已剔除）：

```
fps   avg 22.9   min 19.5   max 24.9   （首秒 26.2）
pre   avg 1.18 ms
infer avg 37.6 ms   -> 理论天花板 26.6 FPS
post  avg 0.48 ms
帧周期 43.6 ms = infer 37.6 + 其他 6.0 ms（YUV→Bitmap、旋转、Overlay 绘制、UI 更新）
检测  dets 最高 11，26 帧里 23 帧有检出
```

**结论：端到端 23 FPS，超过 15–20 FPS 的验收线；瓶颈在推理（占帧周期 86%），预处理和后处理都可以忽略。**

### 6.2 横屏（修复后）

`adb shell cmd window user-rotation lock 1` 强制转屏验证：Activity 重建（新 pid）、重新绑定、
`infer 43.1 ms / fps 20.3 / dets 4`，框与画面完全对齐（`person 0.44`、`laptop 0.52`、`person 0.38`）。
证据 `verification/device_landscape_4dets.png`。

修复前该场景 `dets` 恒为 0。

### 6.3 热特性（重要）

连续跑十余分钟后 `infer` 从 37.6 ms 升到 43–51 ms、FPS 掉到 16–17；停 App 冷却 1 分钟可回到 37–38 ms / 24 FPS。
**长时间运行要按降频后的数字做判断**，别拿刚启动的峰值当稳态。

### 6.4 超广角：本机不可得

```
I Yolo26: 公开摄像头总数=2，后置=1（HAL 层有 11 个，超广角/长焦被厂商对第三方隐藏）
I Yolo26: back camera id=0 focals=[5.43] sensor=8.19x6.14mm HFOV=74.1°
```

`dumpsys media.camera` 显示 HAL 有 11 个 device，但 `CameraManager` 公开给第三方 app 的只有主摄（id=0，
74.1° HFOV）和前置。HyperOS 把超广角/长焦从第三方相机列表里摘掉了。

- 代码里的超广角选择路径已实现（按焦距排序），遇到**暴露辅助摄像头的机型**（多数原生/部分国产）可直接用。
- 本机要拿超广角，只能走 `Camera2 setPhysicalCameraId` 或厂商私有 tag —— 属于本阶段明确禁止的范围，未做。

实拍证据（`adb exec-out screencap` 抓的真机画面，不是 PC 合成）：
- `verification/device_portrait_9dets.png` — 竖屏，9 个框：`person / backpack 0.41 / chair 0.56`
- `verification/device_landscape_4dets.png` — 横屏，`person 0.44 / laptop 0.52 / person 0.38 / bed 0.38`
- `verification/device_xiaomi13_boxes.png` — 3 个纸箱，`suitcase 0.51 / 0.36`
- `verification/device_xiaomi13_poster.png` — 对着海报，`dets 0`，无虚警

> 计时口径提醒：`pre` 只覆盖 `Yolo26Detector.detect()` 内部的 letterbox + 像素转换，
> 不含 `analyze()` 里的 `image.toBitmap()` 和旋转——那部分落在上面“其他 6.0 ms”里。
> 想让 `pre` 反映真实预处理成本，把 `t0` 提到 `analyze()` 开头即可（本次没改，功能闭环优先）。

### 6.5 精度问题诊断（误报：冰箱 / suitcase）

现场截图（`verification/fp_*.jpg`）里的框和置信度：

| 误报 | 置信度 | 场景 |
|---|---|---|
| keyboard ×2 | 0.29 / 0.29 | 大面积蓝色海报面板 |
| book | 0.34 | 海报面板 |
| refrigerator | 0.32 | 橙色钣金储物柜 |
| **suitcase** | **0.82** | 黑色塑料凳 |

对照同期**正确**的检测：person 0.27 / 0.31 / 0.38、suitcase（纸箱）0.36、backpack 0.41。

**结论一：误报和正确检测的置信度区间重叠（0.29–0.34 vs 0.27–0.41），没有干净的分割点。**
所以把阈值拉到 0.40 会砍掉 `suitcase 0.36` 这种对的框，却留着 `suitcase 0.82` 那种错的——
这是我在改之前专门核对过的一点，别指望调阈值修精度。实测 0.35 才是分界点：
能压掉全部四个已知误报，又保住 0.36/0.38 的正确框。**默认值已改为 0.35**，
右上角按钮现场循环 `0.25 / 0.35 / 0.50 / 0.65`，stats 与 Logcat 都会显示当前阈值。

**结论二：`suitcase 0.82` 落在塑料凳上，阈值救不了。**
COCO 80 类里没有「储物柜 / 塑料凳 / 海报面板」，模型只能把先验外的东西强行映射到形状最像的类
（柜子→refrigerator，板子→book/keyboard，凳子→suitcase）。再叠加这个模型是 **384×384 的 nano**
（输入分辨率是导出时定死的，改不了），错判是必然的，不是管线 bug。

**要真解决，只有四条路，全部超出本阶段范围**（详见第 9 节）：
更高输入分辨率重导出、换 yolo26s/m、域内微调、量化后精度回归。
一个不越界的中间选项是**类别白名单**（只保留你关心的类，其余框直接丢）——这能消掉
keyboard/book 这类干扰，但改不了 refrigerator/suitcase 的错判。需要的话说一声，十几行的事。

### 6.6 两个模型的失败方式不同（真机对照）

同一台设备、同样 conf 0.35，两个模型在两个场景里各错各的：

| 场景 | 26n-384 | 26s-640 |
|---|---|---|
| STEAM 立体字牌 | `toilet` ×5，**0.48–0.70** | **dets 0** ✅ |
| 橙色两门储物柜 | **dets 0** ✅ | `refrigerator` **0.79** |

证据：`verification/cmp_letters_*.jpg`、`verification/cmp_locker_*.jpg`

**表面看是「S 认字牌强、N 认柜子强」，实际上不是同一回事：**

1. **字牌这张，S 是真的赢。** 同一块牌子，N 在 384 下把它切碎成 5 个 `toilet`，
   而且置信度高达 0.48–0.70——不是贴着阈值线的抖动，是"很确信地错"。
   S 在 640 下一个都不报。这是分辨率 + 模型容量带来的判别力差距，不是阈值能解释的。

2. **柜子这张，N 没有"更准"，只是"更犹豫"。** 同一台柜子，N 历史给出的分数是 **0.32**，
   被 0.35 的阈值挡在门外；S 给 **0.79**。把阈值调到能挡住 S 的 0.79，就会同时砍掉
   它自己的 `laptop 0.77`、`person 0.60 / 0.63`——**没有任何阈值能把 0.79 的错和 0.77 的对分开。**

3. **根因还是类别体系。** COCO 80 类里没有"储物柜"，一个两门高柜只能映射到 `refrigerator`。
   S 映射得更自信，N 映射得更含糊。**换模型改变的是"错得多自信"，不是"会不会错"**
   —— 这也解释了为什么 S 在字牌上更强（那是判别力问题），却在柜子上更显眼（那是类别缺失问题）。

4. **附带发现：S 的耗时抖动比 N 大得多。** 字牌场景 `infer` 冲到 **408 ms / 3.8 FPS**，
   柜子场景 172 ms。N 同期是 67 ms（也是热降频态，基线 44）。S 在热状态下退化更剧烈。

**能做的和不能做的**：类别白名单（只保留关心的类）能消掉 `toilet` / `refrigerator` 这类干扰，
这是本阶段唯一有效的手段；真正的修法是域内微调（给"储物柜/字牌"负样本），属越界范围。

### 6.7 整批真机抽样（2026-10-27 夜巡 18 张）

逐张标注与分析见 **`verification/batch-2026-10-27-analysis.md`**（已按用户现场纠正修订）。要点：

- 约 44 个框：✅ 25 ｜ ◯ 7（电动车→motorcycle、小便池→toilet 这类合理映射）｜ ❌ 11 ｜ ? 1
- 严格准确率 ≈ 57%，含合理映射 ≈ 73%
- **三种失败模式必须分开处理**：
  - **A 类别缺口误报（10/11）**：静态广告牌/灯箱→`tv` **5 个**（最大单一来源）、护栏→`bench`/`bed` 3、远楼→`airplane` 1
  - **B 类别混淆（1/11）**：夜间行人剪影→`fire hydrant 0.63`。`person` 明明在类表里，是逆光低纹理导致结构特征丢失，代价是「一误报 + 一漏检」
  - **C 任务缺口（静默不输出）**：人行横道、楼梯、电梯、手扶梯——模型连错框都不给，**没有任何信号**。COCO 是"物体"体系，没有这类结构/场景元素，属任务错配，调参无解
- 误报分数 0.44–**0.93** 与正确框 0.37–0.93 完全重叠；`tv 0.93` 是本批错得最自信的一个
- 待查：同一辆车上出现 `car 0.61` + `car 0.44` 两个框，疑似 IoU 略低于 0.45 没被抑制

### 6.8 模型到底标定了什么（官方类别表核对）

完整 80 类清单与数据集对照见 **`verification/coco80-official-classes.md`**（来源：Ultralytics
`coco.yaml` / `ade20k.yaml` / Cityscapes 官方定义）。

- YOLO26 检测 = **COCO 80 类**，全是「可数物体」，**没有任何场景/结构类**
  （没有 building、road、sidewalk、sky、wall、floor、tree、grass、window、door）
- 用户关心的四类：`stairs` / `escalator` 在 **ADE20K 150** 里有，`crosswalk` 和 `elevator`
  **在所有主流数据集都没有**
- 这解释了实测两个误报：远楼→`airplane`（无 building 类，亮窗最像舷窗）、广告牌→`tv`（无 billboard 类）
- 若要楼梯/扶梯：官方 `ade20k.yaml` 给了 `yolo26n-sem-ade20k.pt` 这条路——但那是**语义分割**，
  输出像素掩码不是框，Overlay/NMS/坐标映射全要重写

## 7. 验收清单

| 验收项 | 状态 |
|---|---|
| 编译通过（assembleDebug） | ✅ 产物 32 MB |
| App 正常预览、无崩溃、无黑屏 | ✅ 真机 32s 无 FATAL，截图见上 |
| 框贴合、无系统性偏移 | ✅ 真机截图框贴合纸箱；算法侧另有 `verification/detected_*.jpg` |
| 同一物体只出一个框（NMS 生效） | ✅ PC 侧：zidane 5 候选 → 3 框；真机侧未见重复框 |
| 30s 不出现分析器饥饿/卡死 | ✅ 26 次采样 fps 从未归零，min 19.5 |
| Logcat 有 shape / 耗时 / FPS | ✅ 每秒一行 |
| 端到端 ≥15–20 FPS | ✅ 竖屏 22.9、横屏 20.3 |
| 横屏可用 | ✅ 已修（原锁 portrait 导致场景旋转 90°），横屏 dets 4 / 20.3 FPS |
| 超广角 | ❌ 本机不可得：HyperOS 只向第三方公开主摄（id=0, HFOV 74.1°） |
| 误报可控 | ⚠️ conf 默认 0.35（现场可调），能压掉 0.29–0.34 那批；0.82 那种高置信错判修不了，属模型能力 |

## 8. 已知问题 / 边界

- **精度天花板在模型，不在管线**：384×384 的 nano 模型对 COCO 先验外物体（储物柜、海报、塑料凳）
  会强行归类。调阈值只能减噪，不能纠错，详见 6.5。已抓到的典型误报存于 `verification/fp_*.jpg`。
- **超广角在本机拿不到**：公开摄像头只有 1 个后置。要突破只能走 `Camera2 setPhysicalCameraId`
  或厂商私有 tag，两者都在本阶段禁止范围内。`tools` 里的选择逻辑对暴露辅助摄像头的机型有效。
- 横屏/竖屏切换会重建 Activity（未加 `configChanges`），重建时模型会重新加载约 0.5 s；
  这是为了少写一套手动 `targetRotation` 同步代码，属于有意的取舍。
- 切换镜头会 `unbindAll` 后重绑，预览会闪一下，属预期。
- `pre` 计时不含 `image.toBitmap()` 与旋转（见第 6 节口径提醒），别拿它当预处理真实成本。
- `buildToolsVersion` 必须显式写 `35.0.0`：AGP 8.7.3 默认找 34.0.0，会去自动下载然后失败。
- Kotlin 2.0.21 下，字符串模板里写位运算（`"${PAD & 0xFF}"`）会报语法错误 `Expecting '}'`，
  用常量替代即可。日志里本来也不该做位运算。
- `targetSdk 35` 在 Android 15+ 强制 edge-to-edge，root 需要 `fitsSystemWindows="true"`，
  否则统计文字和镜头按钮会被状态栏压住。
- 持续运行会热降频：`infer` 37.6 → 43–51 ms（FPS 24 → 16）。评估性能请用降频后的数字。
- `image.toBitmap()` 每帧一次 YUV→ARGB 拷贝（640×480 约 1.2 MB），是当前最大的一处内存抖动来源。
- 分析流固定 640×480，远处小目标召回会低于 1280×960（但 letterbox 到 384 后差别不大）。
- 只有 COCO 80 类；换模型需同步 `CocoLabels.NAMES` 与 `require` 里的 84。
- **GPU 是跨厂商加速通道，不等于所有 GPU 都兼容**：LiteRT GPU delegate 会按设备选择 OpenCL / OpenGL，
  Adreno、Mali、Xclipse 的驱动能力和量化支持并不一致。判断是否真正生效必须同时看 `be=`
  实际后端和 TFLite 的 `Replacing N out of M` 委托统计，不能只看界面请求了 GPU。

## 9. 更大模型与 QNN 调研

### 9.1 已接入 yolo26s（官方 w8a32），双模型可切换

john-rocky 只发布了 n，没有 s。找到的可用资源是 **Ultralytics 官方 yolo-flutter-app v0.7.0 release**，
里面有 `yolo26{n,s,m,l,x}_w8a32.tflite`。选 w8a32 的原因：**int8 权重 + FP32 激活**，
输入输出仍是 float32，不用处理量化参数。

实测契约（`tools/inspect_models.py`，不是猜的）：

| 文件 | 输入 | 输出 | bbox | 大小 |
|---|---|---|---|---|
| `yolo26n.tflite`（john-rocky） | `[1,384,384,3]` **NHWC** | `[1,84,3024]` | **xyxy**，稀疏（NMS 头 top-k 已摘） | 9.3 MB |
| `yolo26s_w8a32.tflite`（官方） | `[1,3,640,640]` **NCHW** | `[1,84,8400]` | **xywh**，稠密（经典头） | 10.1 MB |

两个模型在 bus.jpg 上的置信度对比（同一预处理、conf 0.35、同类 NMS 0.45）：

```
26n： bus 0.90  person 0.88 / 0.83 / 0.78 / 0.43      PC CPU 29.9 ms
26s： bus 0.94  person 0.92 / 0.88 / 0.80 / 0.46      PC CPU 53.2 ms  (1.78x)
```

代码层面把差异收敛成 `ModelSpec(asset, label, layout, boxFormat)`：预处理按 `layout` 决定
交错写还是三平面写，后处理按 `boxFormat` 决定直接取 xyxy 还是从 cx/cy/w/h 解算。
新增模型只需加一行 spec，不改主流程。App 右上角按钮现场切换。

**真机实测（小米 13，CPU / 4 线程）**：

| 模型 | infer | FPS | post | 结论 |
|---|---|---|---|---|
| `26n-384` | 34–43 ms | **21–24** | 0.4–0.6 ms | 可用 |
| `26s-640` | 154–230 ms（均 182） | **5.0–5.9** | 2–7 ms | 不可用 |

`s` 的 post 也变慢了（0.5 → 2–7 ms），因为候选从 3024 涨到 8400，类别扫描多了 2.8 倍。

**s 的精度确实有提升**：同一场景 26s 给出 `laptop 0.77`，26n 只有 `0.52`；
`person 0.91 / 0.63` 也高过 26n 的对应值。框位置完全贴合，说明 NCHW 输入 + xywh 解码 + 反 letterbox 三段都对。
证据：`verification/device_26s640_dets.png`、`device_26n384_dets.png`。

**结论：s 模型在 CPU 上不可用（5.5 FPS），要它有用必须先解决加速。**

### 9.2 QNN：成本已查清，但收益不解决误报

| 项 | 结论 |
|---|---|
| 支持度 | SM8550（8 Gen 2）在官方支持列表，对应 HTP **v73** |
| Maven 依赖 | `litert:2.3.0` + `litert-npu-runtime-qualcomm:2.3.0` |
| 那个 Maven 包内容 | **只有 498 KB，两个插件 so**（`libLiteRtCompilerPlugin_Qualcomm.so` / `libLiteRtDispatch_Qualcomm.so`） |
| 还缺什么 | QNN 本体 7 个 so（`libQnnHtp.so`、`libQnnHtpV73Skel.so` 等），来自 **Qualcomm QAIRT，约 2.35 GB** |
| 额外要求 | `packaging { jniLibs { useLegacyPackaging = true } }`，API 31+，arm64-v8a |
| 最大坑 | 官方明示 **NPU 失败是静默的**：直接回退 CPU，只表现为一个"看起来正常"的 CPU 数字。必须靠日志里 `DispatchDelegate` vs `TfLiteXNNPackDelegate` 判断 |
| 收益 | 只有速度。**对 toilet-0.80 这类错判毫无帮助** |

**2026-10-31 补充核实**：`litert-npu-runtime-qualcomm` 与 `litert-npu-runtime-mediatek` 都已发布 **2.3.2**，
两个包都只有 2 个 `.so`、体积 510 KB / 336 KB —— 也就是说它们只是**编译插件**，
底下仍要各自的厂商 SDK（Qualcomm QAIRT / MediaTek NeuroPilot）。Samsung 的包尚未发布。

这修正了之前"QNN 只能覆盖骁龙"的说法：走 LiteRT 2.x 的 CompiledModel API，Qualcomm 与 MediaTek
是同一套接口、两个 runtime 包；但每多云一家厂商，就多一份 SDK 与实测成本。

顺带发现：Ultralytics 同一个 release 里还有 `yolo26s_v73_qnn.onnx`——但那是给 QNN EP / ONNX Runtime 用的，
LiteRT 走的是自己的 compiler plugin，不能直接吃。

### 9.3 GPU Delegate vs QNN（决策用对比）

前置事实：`26s-640` 在 CPU 上 154–230 ms / 5.5 FPS，**必须加速**。两条路都只提速度，都不改精度。

| 维度 | GPU Delegate | QNN / HTP |
|---|---|---|
| 依赖 | `litert-gpu:1.4.2`（AAR 约 20 MB） | `litert:2.3.0` + `litert-npu-runtime-qualcomm` + **Qualcomm QAIRT 2.35 GB** |
| 额外下载 | 无（走 gradle） | 2.35 GB，一次性 |
| 代码改动 | ~15 行：建 delegate、`addDelegate`、失败回退 | 重写推理层：`Interpreter` → `CompiledModel`，输入输出改成 buffer API，量化参数要自己处理 |
| APK 体积 | +约 20 MB | +约 104 MB / 每个 SoC 代 |
| 构建配置 | 无 | `jniLibs { useLegacyPackaging = true }`，API 31+，arm64-v8a |
| 首次启动 | 毫秒级 | **JIT 编译约 3 秒**（官方 real-esrgan 实测 2906 ms），之后走缓存 |
| 本模型适配风险 | 模型是 **NCHW**，而 GPU delegate 偏爱 NHWC，可能自动插 transpose 吃掉收益 | w8a32 是 int8 权重 + **fp32 激活**，HTP 需要在图里插量化/反量化，**很可能只部分落到 NPU** |
| 预期 infer（估） | 20–40 ms | 5–20 ms（全落 HTP）；部分回退则可能不优于 GPU |
| 失败表现 | 一般明确（delegate 创建/委托失败有日志） | **静默回退 CPU**，只能靠 `DispatchDelegate` vs `TfLiteXNNPackDelegate` 分辨 |
| 精度影响 | fp16 运算，通常 <1% | 若要转 int8 激活，需校准集 + 精度回归 |
| 回退成本 | 删几行 | 换掉整个推理层 |
| 对 `26n-384` 的收益 | 38 ms → 预计 10 ms 级 | 同样，但 26n 已经够用 |

**决策建议（按顺序）**：

1. **先 GPU**。它其实是 QNN 的前置实验——先用最小代价回答「s 到底能不能跑起来」，
   拿到一个可回退的基线。GPU 失败的信号也清楚，不像 QNN 那样静默。
2. **同时消除 NCHW 这个包袱**。导出环境已就绪，用 `YOLO("yolo26s.pt").export(format="litert", imgsz=640)`
   可以拿到 NHWC 版，GPU/CPU 都不用再插 transpose。这比换后端更便宜，且两条后端都受益。
3. **GPU 之后 s 若仍 <10 FPS，再上 QNN**。那时候花 2.35 GB 是有依据的，而不是赌。

## 9.4 GPU delegate（已接线，待真机验证）

已按方案实现。**代码完成、编译通过、GPU 库已进 APK，但真机 STOP GATE 尚未执行**（当时设备未连接）。

### 依赖与体积
- `com.google.ai.edge.litert:litert-gpu:1.4.2`（AAR 4.0 MB；arm64 的 `.so` 2.53 MB）
- APK 从 44.4 MB → **57.3 MB**（四个 ABI 的 `libtensorflowlite_gpu_jni.so` 都被打进去了；
  若只发 arm64，可加 `abiFilters` 省约 7 MB，但那会改构建契约，暂未做）

### 关键实现（三处不这么做就会崩）
1. **句柄释放顺序**：`interpreter.close()` → `gpuDelegate.close()` → `compatList.close()`。
   `CompatibilityList` 自己也 implements `Closeable`，是第三个 native 句柄。
2. **onDestroy 不再赌时间**：原先是 `awaitTermination(500ms)` 后强关；GPU 冷启动首帧可能编译 1–2 s，
   超时就会在 `interpreter.run()` 还在 native 里跑时释放句柄 → SIGSEGV。
   改成「先 `execute { det.close() }` 排队，再 `shutdown()`」，close 必然排在手头那一帧之后、同一线程执行。
3. **`quantizedModelsAllowed` 必须显式打开**：`yolo26s_w8a32` 是 int8 权重（图内有 DEQUANTIZE），
   显式设为 `true`，使行为不依赖 LiteRT 版本间的默认值差异。

另外：`GpuDelegate.Options` 在 1.4.2 已是废弃空壳，真正的开关全在 `GpuDelegateFactory.Options`；
`analyze()` 补了 catch，避免分析线程静默死亡把画面冻住；init 里做 2 次 warm-up，把 shader 编译关在构造函数内。

### 用法
```bash
./tools/run-on-device.sh --model 26s-640 --backend gpu
SECS=60 ./tools/run-on-device.sh --model 26s-640 --backend gpu   # 拉长采样
```
`--es backend` 与 `--es model` 正交。脚本会断言每条 `fps=` 都带实际后端字段；GPU 模式下，
缺少 `Replacing`、`Replacing 0 out of M` 或出现 `Failed to apply delegate` 都会以非零状态退出。

### 判据（STOP GATE，尚未执行）
logcat 里 tag `tflite` 必须出现：
```
I/tflite: Replacing 183 out of 186 node(s) with delegate (TfLiteGpuDelegateV2) node, ...
```
| 观测 | 动作 |
|---|---|
| N/M ≥ 0.97 | 继续做 A/B |
| 有该行但 N/M < 0.97 | 继续，记录差额 |
| **没有该行 / `0 out of M` / `Failed to apply delegate`** | **停下汇报**（用户要求：不自行重导出、不换模型顶替） |

注意 `be=gpu` 只是「请求了 GPU」，不等于「跑在 GPU」。若 `be=gpu` 但 `infer` 与 CPU 组无差别，一律判未生效。

### 实测结果（2026-10-31，已执行）

**STOP GATE 通过，而且是满分委托**：

```
I/tflite: Replacing 414 out of 414 node(s) with delegate (TfLiteGpuDelegateV2) node, yielding 1 partitions
be=gpu delegate=ok warmup=166ms
```
`quantizedModelsAllowed(true)` 确实是关键——26s 的 int8 权重没有触发整图拒绝。

**四组 A/B（小米 13，热态，每组 45–55 秒，剔除前 5 行）**：

| 组合 | n | FPS 均值 | FPS 最低 | infer 中位 | pre | post | dets 均值 |
|---|---|---|---|---|---|---|---|
| 26n-384 / cpu | 47 | 20.7 | 15.8 | 43.3 ms | 1.4 | 0.5 | 1.6 |
| 26n-384 / gpu | 46 | **30.0** | 29.7 | **19.4 ms** | 2.0 | 1.0 | **0.1** ⚠️ |
| 26s-640 / cpu | 31 | 5.8 | 5.6 | 166.5 ms | 2.1 | 2.2 | 4.1 |
| 26s-640 / gpu | 36 | **10.7** | 10.2 | **81.2 ms** | 4.2 | 6.4 | 4.1 |

| 模型 | infer 提速 | FPS 提升 | 精度 |
|---|---|---|---|
| 26n-384 | 2.23× | 1.45×（撞到管线天花板） | **回退：`person 0.78→0.52`，`tv` 完全消失，dets 1.6→0.1** |
| 26s-640 | **2.05×** | **1.84×** | **保持：`tv 0.92→0.94`、`person 0.76→0.75`、dets 均为 4** |

证据：`verification/gpu_ab_26{n,s}_{cpu,gpu}.png`

**两个结论**：

1. **26s 是这次 GPU 的真正赢家**——2 倍提速且精度无损。NCHW 输入并没有像先前担心的那样吃掉收益。
2. **26n 上 GPU 会坏精度**：置信度整体下移、边缘目标消失。同样是 100% 委托（392/392），
   说明不是"没生效"，而是**数值精度问题**——`setPrecisionLossAllowed(false)` 没能阻止 fp16 计算。
   26n 是 john-rocky 的 fp32 导出（head 被改过），动态范围比 w8a32 的 26s 更敏感。
   **结论：26n 不要开 GPU；或需要单独查 fp32 强制路径。**

**未达验收线**：方案要求 26s GPU `fps ≥ 15`，实测 **10.7**（infer 81 ms 落在 60–100 ms 灰区）。
加速是真的，但还不足以让叠加层滞后降到可忽略。
另外 26s CPU 本轮测得 249 ms（前几次 154–230），属长测后的热降频，A/B 的绝对值受影响、比值仍可参考。

**排障记录（两个都会导致"采不到数据"）**：
- 屏幕 2 分钟无操作即 dozing，CameraX 停投帧 → 整组 fps 行数为 0。`svc power stayon` 在本机无效，
  需要 `adb shell dumpsys deviceidle disable`；脚本已加 stayon，但仍建议长测前手动确认屏幕常亮。
- bash 里 `$BACKEND，`（中文逗号紧贴变量）会被当成变量名，`set -u` 下报 unbound。变量后接中文必须用 `${}`。


## 9.5 ADE20K 150 语义分割（已评估，结论：仅适合低频旁路）

`yolo26n-sem-ade20k.pt`：1.64M 参数 / 4.5 GFLOPs / ADE20K val mIoU **38.8**，导出 LiteRT 后 **6.1 MB**。

### 离线效果（真实场景）

| 场景 | 主要分割结果 |
|---|---|
| 街景（干净图） | `bus 30.3%`、`sidewalk 29.7%`、`building 20.6%`、`person 13.9%`、`tree 3.7%` |
| 车站走廊 | `floor 25.8%`、`ceiling 23.7%`、`wall 21.9%`、**`signboard 11.6%`**、**`bulletin board 4.3%`** |
| 夜间金属护栏 | `tree 36.4%`、`earth 24.6%`、`wall 15.3%`、**`bench 2.4%`** ← 和 COCO 一样的错 |
| 另一张护栏 | `wall 66.3%`、`signboard 9.1%`、`building 7.5%` |

- ✅ **`signboard` / `bulletin board` / `poster` 是 ADE20K 独有的类**，正好对症「广告牌→tv」
- ❌ **护栏仍然认不出**（给 `bench`）。词表里有 `railing` 不等于认得出——这条推翻了"换个数据集就能修误报"的预期
- ⚠️ `stairs` / `escalator` **已用 6 张实拍图验证**，见 9.5.1

### 9.5.1 楼梯 / 扶梯实拍验证（6 张，2026-10-31）

完整判定：`verification/ade20k-stair-2026-10-31.md`

| # | 视角 | 结果 |
|---|---|---|
| s4 地铁出口 | **正面平视，能看见踢面** | ✅ `stairs 20.6%`（另 `signboard 3.1%`、`building 15.4%`） |
| s6 烧烤摊台阶 | **正面平视，能看见踢面** | ✅ `stairs 8.1%`（另 `fence 5.9%`、`sidewalk 3.5%`） |
| s1 石阶仰视近距 | 只剩踏面底部条纹 | ⚠️ `stairway 18.9%` 与 `grandstand 44.9%` 拉锯 |
| s2 地铁楼梯俯视 | 俯视，整屏踏面 | ❌ `floor 46.8%` |
| s3 石阶俯视近距 | 俯视，整屏踏面 | ❌ `road 60.7%` |
| s5 站内楼梯+扶梯 | 正面俯视 | ❌ `floor 41.8%`，`escalator` 仅 **1.4%** 且掩码涂到墙上 |

**成败由视角决定，不由场景决定。** 台阶的判别线索是「踢面与踏面交替形成的水平明暗条纹」；
俯视时看不见踢面，只剩防滑横纹，纹理上就是地砖/路面。三个俯视样本 **3/3 全失败**。

**这个视角依赖与使用场景是冲突的**——巡检时最需要判断的时刻（走近、低头看台阶上有没有人摔倒）
恰好是俯视，正好落在失败区间。

掩码的另一个硬限制：原生 80×80，**一个格子 = 8×8 像素**。画面里一个人占 40×90 像素 → 只有 5×11 个格子。
够判断"这里有人"，不够判断"姿态 / 是否跌倒"。

### 契约与耗时（这是硬约束）

```
IN  [1, 3, 640, 640] float32
OUT [1, 150, 640, 640] float32   = 6144 万元素 = 234.4 MB / 帧
```

| 项 | PC（M2 / 4 线程） | 推算手机 |
|---|---|---|
| invoke | 72 ms | 约 60–90 ms |
| 全量 argmax | **146.6 ms** | 300–500 ms ❌ |
| **1/8 步长采样 argmax → 80×80** | **2.9 ms** | 8–10 ms ✅ |

**关键洞察**：模型在 1/8 分辨率上分类，再上采样 8 倍到 640 输出——那 8 倍是纯浪费。
按步长 8 取样即可拿到原生 80×80 类别图，后处理从"不可用"变成"可忽略"。

但 **234 MB 的输出缓冲仍然是每帧都要分配并写入的**，无法通过采样绕过（除非改模型图把上采样砍掉）。

### 结论

1. 单独跑：约 11–16 FPS（推算），**占用远超检测器**，无法与检测同时跑
2. 现实定位是**低频旁路**（每 10 帧跑一次、1–2 FPS），用于区域/结构理解，不参与实时框选
3. 它不解决三件事：护栏认不出、没有 `crosswalk`、没有 `elevator`

**最终判断：不建议接入 App。** 净收益核算——

| 待修问题 | ADE20K 能否修 |
|---|---|
| 广告牌 → `tv`（5 个，占误报 45%） | ✅ 能（`signboard`） |
| 远楼 → `airplane`（1 个） | ✅ 能（`building`） |
| 护栏 → `bench`/`bed`（3 个，最顽固） | ❌ 不能，同一个错 |
| 楼梯 / 扶梯是否存在 | ⚠️ 2–3/6，且视角依赖 |
| 人行横道 / 电梯 | ❌ 无此类 |
| 通畅性 / 跌倒判断 | ❌ 80×80 + 语义分割的任务形态不匹配 |

**为修 6 个误报，要背一条 234 MB/帧、半条帧预算的第二推理管线，而最顽固的护栏它照样修不了。**

替代方案（都不需要 ADE20K）：
- 误报 → **类别白名单**（零成本，修 9/11）
- 楼梯/扶梯「是否有人、是否拥堵」→ **`person` 检测 + 人工框定 ROI**：只用检测器（10.7 FPS 够用）、
  不依赖视角、阈值可解释。固定机位下 ROI 是常量，比逐帧分割可靠得多
- 「跌倒」判断 → 姿态模型（关键点）+ 几何规则（躯干夹角、关键点高度骤降），是另一个任务

### 9.6 PIDNet-S 栏杆验证（2026-10-31）——判定 no-go

尝试用 Cityscapes 的 `fence` 类解决护栏识别（PIDNet-S，MIT / 30 MB / 7.6 M 参数 / mIoU 78.8，
litert-community 已验证 GPU 全委托、Pixel 8a 17 FPS）。完整判定：`verification/pidnet-fence-2026-10-31.md`

| 图 | 实际内容 | fence（下 1/3） | 被判成 |
|---|---|---|---|
| `rail_g08_wbeam.jpg` | 绿色波形梁护栏（占画面中间 1/3 宽） | **0.00%** | `vegetation 65%` |
| `rail_g16_hoarding.jpg` | COMING SOON 施工围挡 + 金属栏杆 | **0.00%** | `truck 62.3%` |
| `a9cc0797` | 夜间路口（无护栏） | **4.78% 误报** | 路缘/绿化带边缘 |

**两次漏检 + 一次误报，方向相反，阈值无解。**

机理是**结构性域差**，不是精度不足：中国波形梁护栏常漆成绿色，与绿植同色，被并进 `vegetation`；
施工围挡是大面积高饱和色块，被判成 `truck`。Cityscapes 的 `fence` 指欧洲路边金属栅栏（细杆、浅色）。

**至此语义分类路线四次全败**：COCO（无此词）→ ADE20K（`bench 2.4%`）→
YOLOE（6 个词全失效）→ PIDNet（两次真护栏 0%）。**不该再试第五个预训练数据集。**

#### 附带的方法论警示：预处理敏感度 65×

同一模型、同一张无护栏的自行车图，仅换预处理：

| 预处理 | fence 占比 | 说明 |
|---|---|---|
| stretch 到 1024×1024 | **56.53%** ❌ | 压扁 2.2× 后车架/车轮变成"栅栏状"，纯假阳性 |
| 保持比例中心裁剪 | 0.87% ✅ | 正常 |

**本批 18 张全是 1920×864（2.22:1）手机截图**，三条预处理路都不成立：
stretch 引入变形假阳性；letterbox 补 55% 灰边把 CNN 上下文毁掉（整图塌成 `bus 100%`）；
中心裁剪不变形但左右各丢 27.5%，两侧护栏被裁掉。
→ **这类素材不能用于定量结论，需要干净原图（正常宽高比、无 UI 叠加）。**

#### 栏杆只剩两条路

1. **自训**：Mapillary Vistas（独立 `Guard Rail`/`Fence`/`Curb` 标注，CC BY-NC-SA）预训练
   + 现场 200–400 张域内微调
2. **几何**：宽度 / 高度 / 横向位置 + 地面接触线，不依赖语义类别
   （「底边横穿走廊 = 阻挡」/「平行且在走廊外侧 = 扶手」，见 9.7）

### 9.7 产品定位：视障人群步行出行辅助（2026-10-31 澄清）

此前按「巡检/留证」设计，实际用途是**给视障人群的步行出行辅助，非商业**。这让设计目标整体转向：

**输出形态变了。** 不是「检测到 railing 0.78」，而是「**前方 1.2 米，台阶向下**」——
盲人用听觉，句首两个字决定他停不停。类别标签对他没有行动含义。

**栏杆的语义由几何决定，不由分类器决定。** 这是绕开四次语义失败的办法：

| 判据 | 扶手（安全 / 引导，`INFO`） | 护栏（阻挡，`STOP`） |
|---|---|---|
| 底边 vs 行进方向 | 夹角 < 30°（平行） | 夹角 > 60°（横穿） |
| 横向偏移 | \|x\| ∈ [0.4, 1.5] m（走廊外侧） | \|x\| < 0.4 m（落在路径上） |
| 顶边离地高度 | 0.7–1.2 m | 0.4–1.3 m |

**即使分类器把护栏判成 `bench 0.24`，只要框的底边位置对，几何照样判出「横穿走廊 → 停止」。**

**距离从哪来。** ARCore 虽给毫米级深度，但**与 CameraX 不可共存**（一个相机只能一个 client），
要整条采集链重写。主路改用**相机高度 + IMU 俯仰角的地面反投影**：

```
t = (v - cy) / fy
s = h · (cosθ − t·sinθ) / (sinθ + t·cosθ)
```
误差：俯仰角差 1° → 2 m 处 7.6 cm；高度差 15 cm → 2 m 处 24 cm。
**2 m 内报数字，3 m 外只报档位**；同时输出尺度无关的 TTC（`v / (dv/dt)`）作兜底。
`θ` 用 `TYPE_GAME_ROTATION_VECTOR`（不用 `TYPE_ROTATION_VECTOR`——靠金属栏杆时磁力计被干扰）。

**两条与常规 CV 相反的验收原则**：
1. **漏报是安全事故，误报是体验问题。** 「该报没报」必须为 0，宁可多报。
2. **报警疲劳会直接导致弃用。** 静止时不报、同危险 2 s 内不重复、危险消失时不播报——
   这些"沉默策略"和检测精度同等重要。

CV 只能辅助，不能替代导盲杖。弱光、玻璃、反光金属（不锈钢扶手正是最难材质）都会失效，
必须有诚实的降级播报（"光线不足，请放慢"），而不是静默失败。

### 9.8 交互与可用性（2026-10-31 实装）

#### 模型选择跨生命周期保留

模型选的是 **label 字符串**而不是数组下标（`prefs` 键 `model_label`）。
原因：`MODELS` 顺序调整过（26s 现在排第一），存下标会错位成另一个模型。

启动优先级：**命令行 `--es model` > 上次的选择 > 默认**。
命令行只影响本次运行，不写盘——避免调试把用户的选择冲掉。

#### 旋转为什么交给系统重建（一次踩坑记录）

曾经在 Manifest 里加过 `configChanges="orientation|screenSize"` 想让旋转不重建 Activity。
结果是**横屏整体错乱**：

| | 竖屏 | 横屏 |
|---|---|---|
| 画面 | 正 | **倒置 180°** |
| 检测框 | 准确 | **退化成贯穿画面的竖线** |

根因：Activity 不重建 → CameraX 的 `targetRotation` 不跟随 display 更新 →
`imageInfo.rotationDegrees` 给出错值 → 整帧方向错、框映射全错。

**所以已移除 configChanges，交还给系统重建。** 实测双向旋转（竖→横→竖）画面与框均正确。
「模型不丢」由 SharedPreferences 保证，不依赖「不重建」这件事。

代价要说清楚：每次旋转会走一遍 `onCreate → unbindAll → bind`，
**相机黑一下、模型重新加载，约 2 秒**（26s GPU warmup 160 ms + 加载 10 MB）。
如果以后要抹掉这 2 秒，正确做法是在 `onConfigurationChanged` 里手动更新两个 UseCase 的
`targetRotation` **并验证 PreviewView 的 transform 是否跟着刷新**——但那是另一条待验证的路，
当前版本按「正确优先」处理。

#### 后端跟模型绑定，不再由人决定

| 模型 | 后端 | infer | FPS | 依据 |
|---|---|---|---|---|
| `26s-640` | **GPU** | 79–85 ms | 10.7–11.9 | 2.05× 提速且精度无损（`tv 0.92→0.94`、`person 0.76→0.75`） |
| `26n-384` | **CPU** | 37.7–43.7 ms | 21–25 | 开 GPU 会**崩精度**：`person 0.78→0.52`、`tv` 消失、`dets 1.6→0.1` |

写在 `ModelSpec.backend` 里，跟着模型走。命令行 `--es backend cpu/gpu` 仍可临时覆盖（A/B 用），
GPU 运行期抛异常也会自动降级到 CPU——两者都是临时覆盖，切模型时重置回 spec 默认。

#### 一键存图（无 UI，仅判断框）

右上角「存图」按钮。存的是**从分析流 Bitmap 重新合成的图**，不是截屏——
截屏会把统计面板、按钮、状态栏一起拍进去，而这张图的用途是留证/复查。

- 分辨率 = 分析流（640×480），不是预览分辨率
- 框的绘制与屏幕共用 `BoxRenderer`，位置/颜色/标签格式完全一致；
  差别只在映射方式（整帧直接映射 vs FILL_CENTER 裁剪）
- 输出 `Pictures/Yolo26/yolo26_<时间戳>.jpg`（API 29+ 走 MediaStore，免权限；
  API 26–28 落到应用外部目录，避免引入存储权限流程）
- 合成与写盘在分析线程同步执行，约 20–60 ms，会吃掉一帧，但这是用户主动触发的一次性动作
- 脚本化：`am start --ez save true` 启动后第 14 帧自动存一张（注意是 `--ez` 不是 `--es`，
  后者传的是 String，`getBooleanExtra` 会拿不到）

样例：`verification/snapshot_sample.jpg`（640×480，`person 0.53` / `tv 0.84` / `couch 0.89`，画面内无任何 UI）

#### 元数据写进 EXIF（不是画在图上）

图上画字会遮挡像素，而这批图的用途是分析检测质量——要看的是框和物体，不是水印。
所以现场信息全部塞进 JPEG 的 EXIF，图保持干净，`exiftool` / Pillow 一行就能批量读出来。

| EXIF 字段 | 内容 | 示例 |
|---|---|---|
| `Make` | **SoC 厂牌 + 型号**（故意不用手机厂商，这份记录关心的是跑在什么芯片上） | `QTI SM8550` |
| `Model` | 设备型号 | `2211133C` |
| `Software` | `YOLO26 assistive demo` | — |
| `ImageDescription` | 一行摘要，文件管理器直接可读 | `26s-640/gpu fps=11.2 infer=83.6ms pre=2.0 post=5.8 dets=0 conf=0.35` |
| `UserComment` | **完整 JSON**，供脚本解析 | 见下 |
| `DateTimeOriginal` | 拍照时间 | `2026:10:31 19:49:32` |

```json
{"model":"26s-640","backend":"gpu","fps":11.2,"conf":0.35,"pre_ms":2,"infer_ms":83.6,
 "post_ms":5.8,"detections":0,"width":480,"height":640,
 "soc_manufacturer":"QTI","soc_model":"SM8550","device":"2211133C",
 "android":"16 (API 36)","timestamp_ms":1793447372272,"timestamp":"2026-10-31T19:49:32.272+0800"}
```

实现要点：
- 先压到 `cacheDir` 的中转文件 → 在那里写 EXIF → 再按**字节**复制到 MediaStore。
  这样 APP1 段原样保留，也不用去碰 MediaStore 的可写 fd（那条路在不同 ROM 上行为不一致）
- `fps` 用的是**分析线程自己的 400 ms 窗口**，不是 UI 线程那个每秒才更新的值。
  否则存图发生在第 0.8 秒时 fps 还是 0，写进去就是一条废数据（第一版就踩了这个坑）
- 浮点先格式化成一位小数再转 JSON，否则 `3.2f` 会写成 `3.200000047683716`

批量读取：`tools/read_exif.py`

```bash
adb pull /sdcard/Pictures/Yolo26 ./snapshots
.venv-sem/bin/python tools/read_exif.py ./snapshots            # 逐张 + 按 模型/后端/SoC 分组统计
.venv-sem/bin/python tools/read_exif.py ./snapshots --csv o.csv  # 导出 CSV
```

样例：`verification/snapshot_with_exif.jpg`

### 9.9 能效优化（2026-11-01）

#### 先定位，别猜

不用电量百分比——1% 的精度在几分钟内看不出差异，噪声比信号大。用两个更灵敏的代理指标：

```bash
./tools/power-bench.sh 12 6 3      # 自动唤醒屏幕 + 三档对比
```

- **进程 CPU**：`/proc/<pid>/stat` 的 utime+stime 增量 → 单核百分比
- **推理占空比**：`fps × infer_ms / 1000`，直接反映 GPU 负载比例
- **相机实际帧率**：logcat 里 HAL 打的 `CAM-PERF: preview fps is X`

#### 两个发现（都和直觉相反）

**1. GPU 不是主要耗电项，CPU 才是。** `infer` 明明在 GPU 上（80 ms），进程却稳定占 **40% 单核**。
这 40% 不是推理，是每帧固定的图像转换：`toBitmap()` 做 YUV→ARGB、旋转、`getPixels`、再逐像素填 FloatBuffer——
而这些**全都不在 `preMs` 的计时范围内**（它只量 detect 里的 letterbox）。

**2. 相机在跑 26 FPS，而分析只要 6 帧。** HAL 日志：`preview fps is 26.1`。
中间 20 帧的传感器读出、ISP、合成全是白烧的，而且**这部分不受分析侧限帧影响**——
限帧只是丢掉「已经采好」的帧，采集成本早就付掉了。

#### 三项改动

| 项 | 改动 | 依据 |
|---|---|---|
| 相机采集帧率 | 26 → **15 FPS** | `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES` 在本机最低就是 15-15；用 `Camera2Interop` 设 `CONTROL_AE_TARGET_FPS_RANGE` |
| 预览分辨率 | 默认（传感器最大）→ **1280×960** | 视障场景这块屏用户看不见，高分辨率只换来 ISP 和合成功耗 |
| 分析节流 | 全吃 → **6 FPS** | 步行 1.2 m/s，6 FPS 时相邻帧只前进 20 cm，足够 |

#### 效果（小米 13，屏幕 Awake，每档采 6 秒）

| 配置 | 采集 | 分析 | 实测 FPS | 进程 CPU |
|---|---|---|---|---|
| 原始 | 26 | 10.2 | 10.2 | **43.7%** |
| **现在（默认）** | **15** | 5.0 | 5.0 | **23.8%** |
| 极限档 | 15 | 2.7 | 2.7 | 17.7% |

**CPU 降 45%，且采集帧率由 HAL 实测确认（26.1 → 15.0）。**

#### 一个反直觉的副作用

降帧后 **`infer` 反而从 80 ms 涨到 88–90 ms**——帧率降下来 GPU 跟着降频。
这不影响结论（占空比 `5 FPS × 88 ms = 44%` 仍远低于原来的 `10 × 80 = 80%`），但看单帧耗时会误以为变慢了。

#### 剩下还能省的（按杠杆大小排序）

| 手段 | 预估收益 | 代价 |
|---|---|---|
| **屏幕**（调到最暗 / 关屏） | **最大单项**，屏幕通常占整机 30–40% | 视障用户本来看不见屏，但要改架构：关屏后 CameraX 会随 lifecycle 暂停，得用前台服务保活 |
| 输入尺寸 640→480 | infer 约 88→55 ms，GPU 功耗再降 ~40% | 要重导模型，小目标精度会掉 |
| 静止场景降帧（帧差自适应） | 固定放置时收益大 | 手持走动时画面一直在变，收益有限，暂不做 |

**没有做**：屏幕与前台服务保活——那是架构级改动，需要先确认产品形态（挂脖/手持/固定）。

### 9.10 低功耗黑屏（挂脖 + OLED，2026-11-01）

产品形态确认为**挂在脖子上**，于是屏幕成了纯浪费：用户看不见它，而它是整机最大的耗电项。

做法参考运动相机的"小屏只显示工作状态"：

| 项 | 做法 |
|---|---|
| 屏幕主体 | 整块 `#FF000000` 覆盖层 |
| 唯一保留 | 一行状态徽标：`26s-640  5.0fps  3` |
| 防烧屏 | 徽标每 **20 s** 平移到 ±12dp / ±8dp 内的随机位置 |
| 进入 | 启动后 **8 s** 无操作自动进入；任何按钮点按都会重新计时 |
| 退出 | 点屏幕上任意位置 |

#### 三个关键设计判断

**1. 为什么是纯黑覆盖，而不是调低亮度。**
OLED 上 `#000000` 的像素**完全不发光**，所以大面积黑才真正省电。调亮度只影响亮点——
而徽标那点面积可以忽略，调亮度对黑区没有任何额外收益。

**2. 为什么必须解绑预览，而不是盖一层黑。**
`PreviewView` 默认实现是 **SurfaceView**，它位于应用窗口**下面**，普通 View 盖不住；
即便盖住了，预览管线仍在采集、转换、参与合成，只是不出画面。
所以黑屏时对 `Preview` 这条 use case 执行 `provider.unbind(preview)`，让相机**只为分析流采集**。

**3. 为什么要写自愈看门狗。**
`unbind` 预览在个别机型上可能把整个 session 停掉，分析流跟着断——
那样就变成"为了省电把自己搞瞎了"。
所以进入黑屏后挂一个 3 s 的看门狗：若 2.5 s 内没有新帧，就恢复预览、
Toast 提示一句、并**永久停用本进程的自动黑屏**。宁可多耗电，不能黑屏即失明。

#### 实测结果（2026-11-01，小米 13）

| 项 | 结果 |
|---|---|
| **解绑预览后分析流是否继续** | ✅ **继续**。09:50:50 进入黑屏后 `fps=4.7–5.2` / `dets=4` 持续输出，看门狗未触发 |
| 屏幕发光像素占比 | **0.35%**（正常预览约 92%） |
| 进程 CPU（黑屏） | **17.0%**（预览时 23.8%） |
| 点击退出后预览恢复 | ✅ 发光 0.4% → **84.2%**，画面/按钮全部回来，无残留遮挡 |
| 退出后自动再进入 | ✅ 09:51:33 退出 → 09:51:42（8 s 后）自动进入 |
| 恢复预览时 `bind` 是否报错 | ✅ 无 `恢复预览失败` 日志 |

**注意 CPU 只降了 29%（23.8→17.0），黑屏的主要收益不在 CPU，而在屏幕。**
剩下的 17% 几乎全是每帧固定的图像转换（`toBitmap` → FloatBuffer），
要再降只能动那条链路或继续降帧。

证据：`verification/lowpower_black.jpg`、`verification/lowpower_restored.jpg`

#### 演示时避免黑屏

```bash
adb shell am start -S -n com.example.yolo26n/.MainActivity --ez keepon true
```

#### 如果某机型不支持（看门狗会自己退）

`unbind` 预览在个别机型上可能把整个 session 停掉。真出现时日志会有：

```
Yolo26 : 黑屏后 2.5s 无分析帧：该机型解绑预览会连累分析，恢复预览并停用自动黑屏
```

此时它会自动恢复预览、Toast 提示、并在本进程内**永久停用自动黑屏**——
宁可多耗电，也不能黑屏即失明。遇到这种情况就要退回到「保留预览 + 仅盖黑层」的方案。

### 9.11 空间判决层（2026-11-01）

前面十节把工程面收干净了，但有个事实一直没变：**产品对使用者现在的价值是 0**——
框画在一块视障用户看不见的屏上，而且没有一句可行动的话。

台阶/栏杆（待办 #1）和可行动提示（待办 #2）看起来是两件事，实际卡在同一个缺口上：

| 要做的事 | 需要什么 | 现在有吗 |
|---|---|---|
| 判「该不该停」 | 米制距离、横向偏移、离地高度 | ❌ 全是 0 |
| 栏杆 vs 扶手（9.7 那张表） | 同上（表里每个判据都是米制量） | ❌ |
| 播报「前方 1.2 米」 | 同上 | ❌ |
| 类别白名单（待办 #4，提了三轮没做） | 用「中心带 2 m 内」代替手写名单 | ❌ |

所以这一层先落地：**把归一化像素坐标翻译成米制空间**。它一处建成，上面四件事同时解锁。

#### 三个模块

| 文件 | 职责 | 能不能离线验 |
|---|---|---|
| `GroundProjection.kt` | 内参 + 挂载高度 + 俯仰角 → 距离/横向/高度 | ✅ 纯函数，单测 12 条 |
| `ObstacleProjector.kt` | 检测框 → 米制候选 | ✅ 纯函数 |
| `SpaceAssessor.kt` | STOP/CAUTION/INFO 判决 + 沉默策略 | ✅ 纯函数，单测 14 条 |

三个都不 import Android，所以 `gradle :app:testDebugUnitTest` 直接跑，不需要真机。
这是本项目唯一能脱离手机验证的部分，也是它值得单独抽包的理由。

#### 公式与它的误差预算

反投影用 README 9.7 的式子，符号约定「俯仰角向下为正」：

```
denom = t_v·cosθ + sinθ            t_v = (v − cy) / fy
距离  s = h·(cosθ − t_v·sinθ) / denom
横向  X = h·t_u / denom
高度  Y = h − s·(t_v·cosθ + sinθ)/(cosθ − t_v·sinθ)
```

`|ds/dθ| = h + s²/h`，随距离**平方**增长，单测把这个式子钉成了可执行断言：

| 距离 | 俯仰角差 1° 的代价 |
|---|---|
| 1 m | 3.6 cm |
| 2 m | **7.5 cm** ← 9.7 说的 7.6 cm，复核通过 |
| 3 m | 14 cm |

这就是「2 m 内报数字、3 m 外只报档位」的定量依据，不是拍脑袋。

#### 一个必须提前说的风险：挂脖摆动

按上式反推，2 m 处 ±5° 的俯仰抖动 = **±38 cm**，比整个路径半宽（0.4 m）还大。
人走路时胸口俯仰摆动就是 ±3–5°。

所以这一层的精度天花板不在公式，在 IMU。三条对策（第 2、3 条待真机）：
1. 判决用保守下界而非估计值（已实现，见下）
2. pitch 必须低通滤波，不能直接喂瞬时值
3. pitch 方差大的时候降级成「三米内注意」，不报数字

#### 悬空物体：唯一一个必须特殊处理的偏差

反投影默认「框底边 = 物体与地面的接触点」。人、车、路缘石成立；
**护栏底横杆离地 0.4–0.6 m，底边射线会继续往下打到更远的地面**，
于是 1.5 m 的护栏被算成 2.3 m —— 这是「把危险说远」，方向最危险。

处理方式不是修公式（单目无解），而是给这类物体一个**保守下界**
（假设底边悬空最多 0.9 m），STOP 判决只用下界，播报时说「不到 2.3 米」而不是「2.3 米」。
宁可含糊，不要假精确。

哪些类算悬空，是一张**物理属性表**（底边能不能当接地线），不是语义白名单——
表里没有的类一律按悬空处理。**类别只影响措辞，不影响判决**：
分类器把护栏判成 `bench 0.24`，几何照样判得出「横穿走廊 → 停」。

#### 沉默策略为什么写在这一层

9.7 的两条验收原则是相反的（漏报是事故 / 疲劳导致弃用），
所以「什么时候闭嘴」和「什么时候报」是同一件事，不能分两个模块互相甩锅：

- 危险消失 → 不播报（"现在安全了"是纯噪音，还会挤掉下一句真话）
- 同一处危险 → 2 s 内不重复
- 任意两次播报 → 至少隔 3 s
- **档位升级（INFO→STOP）→ 必须打断以上两条**

最后一条是「漏报=事故」的直接体现。`reset()` 里 `lastSpokeAtMs` 用 `null` 而不是
`Long.MIN_VALUE`——后者会让 `nowMs - MIN_VALUE` 整型溢出成负数，
表现为「reset 之后所有播报都被静默挡住」，属于最难查的一类 bug（单测已覆盖）。

#### 单测抓到的真 bug

`CameraIntrinsics.fromHorizontalFov()` 最初把 `tan` 写成了 `atan`。
后果是「只知道 FOV、拿不到焦距」的机型 fx 偏大 28%，距离整体偏近 22%——
在真机上表现为「所有东西都比你感觉的更近」，肉眼几乎不可能发现。
往返自洽的断言（焦距法 → FOV → 视场角法 → 回到同一个 fx）把它当场抓到。

这正是这层值得先离线做的理由：**公式错得很平滑，只有自洽性检查能发现。**

#### 真机实测（2026-11-01，小米 13）

**真内参**（`dumpsys media.camera` 读到的，不是估的）：

| 项 | 值 |
|---|---|
| 焦距 | 5.43 mm |
| 传感器 | 8.192 × 6.144 mm（精确 4:3） |
| 640×480 分析流 | fx = fy = **424.2** |
| 水平视场角 | 2·atan(8.192/2/5.43) = **74.06°**（与第 8 节记的 74° 吻合） |
| 竖屏 480×640 | cx=240、cy=320（主点换轴） |

**抓到的三个问题，全部是"不崩不报错"的那一类：**

1. **四元数符号写反。** `game` 报 −88.2°、`accel` 报 +88.2°，差 176°。
   手机平放桌面时相机朝下，正确值是 +90°，所以是四元数那条取反取错了。
   镜像错误在平视时（0° 附近）几乎看不出来，只有**两路交叉验证**能发现——
   这也是当初同时挂两个传感器的唯一理由，第一次开机就还本了。
2. **悬空修正系数一刀切太狠。** 统一按"底边悬空 0.9 m"算，结果 4.1 m 外的椅子
   也被判成 STOP。改成逐类离地高度（长椅 0.45、桌子 0.70、未知 0.60）。
3. **左右两个目标互抢"最严重者"。** 两个 INFO 目标距离只差几厘米，
   选中的身份逐帧翻转，被当成"新危险"，于是每 3 s 播一句、来回换边，说了 40 秒。
   改成"活跃危险集合"（TTL 1.5 s）：持续在场的永远是旧的，只有消失后再现才算新。
   **45 s 静止场景播报从 5 条降到 2 条。**

**一个必须记住的教训：74° 广角下人眼对米数的直觉极不可靠。**
我看那张存证图时判断"笔记本就在 0.8 m 处"，实际按几何算 1.4 m；
反过来也把 3 m 的门洞看成 6 m。所以校验不能用眼睛，只能用 t（顶边离地高度）：
站立的人应该是 1.6–1.75 m，门框 2.0 m。日志里现在每条候选都带 `t`。

**h 是唯一的绝对尺度来源，而且严格线性**：
同一场景 `h=1.35` 时笔记本 2.5 m，`h=0.75` 时 1.4 m，比值 0.56 = 0.75/1.35。
所以挂脖（h≈1.35）与桌面测试（h≈0.75）得到的是两套数，**换姿势必须换 `--ef height`**。

**仍未被验证的**：绝对精度。桌面测试场景里所有东西都摆在桌上或坐在桌后，
没有一个是"脚踩地面"的干净参照，所以只能确认链路自洽（横向、排序、线性），
不能确认"1.2 m 是不是真的 1.2 m"。这一步需要一次带卷尺的标定，或者戴在身上实测。

#### 跨机型：iQOO Neo 11（vivo V2520A / SM8750 / Android 16，2026-11-01）

**结论：除 GPU 白名单外，全部开箱即通；而 GPU 白名单是错的。**

| 项 | 小米 13（SM8550） | iQOO Neo 11（SM8750） |
|---|---|---|
| 焦距 / 传感器 | 5.43 mm / 8.192×6.144 | **5.56 mm** / 8.192×6.144 |
| fx=fy @640 | 424.2 | **434.4** |
| 视场角 | 74.06° | **72.8°** |
| AE 可用帧率 | 15-15 … 30-30（最低 15） | **5-7**, 10-10, 15-15 … 30-30（**最低 5**） |
| 公开后置摄像头 | 1 个 | 1 个（同样隐藏超广角） |
| 俯仰角符号 | 一致（平放 = +90°） | 一致 |

内参、旋转、俯仰、判决层都是**零改动**跑通的，说明这层抽象是对的。

**但 `CompatibilityList` 判定这台 Adreno 830 不支持 GPU delegate，26s 静默回落到 CPU。**
代价极大：

| 26s-640 后端 | infer | 进程单核占用 |
|---|---|---|
| CPU（系统自动落回） | 119 ms | **107%** |
| GPU（`--ez forcegpu true` 强行） | **42–52 ms** | **12%** |

强行挂载的结果是 **414/414 节点全部委托、45 s 无异常无回落、infer 稳定不热退化**。
所以那张白名单只是**没跟上新 GPU**，不是真的跑不动——`CompatibilityList` 本质是
一张保守的机型表，只能用实测覆盖，不能用它下结论。

**⚠️ 精度尚未做干净 A/B。** 两次存图（GPU / CPU）都是 8 个框，但取景被挪动了，
不是同一帧；其中前景那个人 GPU 给 0.87、CPU 给 0.54，差异大到不能忽略。
在小米 13 上已经吃过一次"26n 开 GPU 掉精度"的教训，所以**在固定机位做一次
逐框对比之前，不能把强制 GPU 设成默认**。

**另一个待优化点**：这台机器采集帧率能到 **5-7 FPS**，而分析只要 6 FPS。
`CAPTURE_FPS = 15` 是硬编码的，在这台上仍然取高了约 2 倍——
但硬编码本身在"只支持 30-30"的机型上会直接 bind 失败，应该改成从
`CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES` 里取最小值。

## 10. 后续优化（本阶段不实施）

实测帧周期 43.6 ms 里推理占 37.6 ms（86%），所以**只有动推理才有意义**：

0. **GPU Delegate（最便宜的下一步）**：`litert-gpu` 加依赖 + 十几行，不需要 QAIRT。
   如果目标是让 `26s-640` 可用，这条路比 QNN 便宜两个数量级，应该先试这个再考虑 NPU。
1. INT8 量化：`26s_w8a32` 已经是 int8 权重版本，可作为对照基线。
2. QNN：见第 9.2，2.35 GB QAIRT + CompiledModel 重写，收益仅速度。
3. 去掉 Bitmap 中间层：`ImageProxy` 的 YUV plane 直接采样进 FloatBuffer（属于那 6.0 ms 的“其他”）。
4. 分析流用 `2` 个 buffer 的 ring + 跳过帧策略。
