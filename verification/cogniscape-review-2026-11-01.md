# Cogniscape 调研报告：实现、可借鉴点与许可边界

> 调研时间：2026-11-01　│　调研对象：GitHub `Subhashnaidudulla/Cogniscape-Android`
> 对照工程：本项目（视障步行辅助 Android 原型，CameraX + LiteRT + 米制距离判决）
> 本文所有常量均来自我逐个核对的源文件，出处已标注；推断部分在第 8 节单独列出。

---

## 0. 一句话结论

**它的导航层值得看，视觉层不值得看；代码不能抄，思路可以借。**

Cogniscape 是「导航为主、感知为辅」的结构：主体是 OSM 路网 + OSRM 路由 + C++ 空间音频信标，
障碍检测只是挂在一旁的 MobileNet-SSD。它的视觉链路比本项目落后两代，
但它在**导航层**有三个本项目没有的东西——路线级无障碍先验、按类别分级的距离阈值、模糊距离措辞。

---

## 1. 它是什么

| 项 | 值 |
|---|---|
| 身份 | 个人开源项目 + FOSS4G 2026 一次会议演讲 |
| 仓库 | `Subhashnaidudulla/Cogniscape-Android` |
| 语言 / 构建 | Kotlin、Jetpack Compose + Material 3、MVVM + Clean、Hilt、Room |
| 规模 | 274 KB、143 个文件、**单次提交**（2026-03-23 创建与推送同一天） |
| 社区 | 4 star / 1 fork |
| 声明平台 | Android（演讲声称 iOS 版亦开源，**未找到对应仓库**） |
| 不是 | 论文、公司产品、有文档站的库 |

演讲页（FOSS4G 2026）原文定位：

> "Cogniscape is an open source iOS and Android app combining OpenStreetMap pedestrian data,
> spatial audio beacons, and on device AI obstacle detection for eyes free navigation."

**演讲与仓库存在明显落差**：演讲说 GraphHopper 离线路由 + MapLibre Native + MBTiles；
仓库 `README.md` 的技术栈表写的是 `Maps: OpenStreetMap (OSMDroid)` / `Routing: OSRM`，
代码里是自研 A* + 在线 OSRM 客户端。演讲描述的是愿景，仓库是更早的实现。

---

## 2. 许可边界（先看这条，它是硬约束）

三处说法互相矛盾，全部原文：

| 来源 | 原文 |
|---|---|
| GitHub API | `"license": null` —— **仓库里没有任何 LICENSE 文件** |
| `README.md` 末尾 | `Copyright © 2024 Cogniscape Team. All rights reserved.` |
| 演讲页 / 仓库简介 | 均称 "open source" |

**结论：声称开源，但没有授予任何许可，默认即"保留所有权利"。**

**代码不可复制进本项目，只能借鉴思路。**（思想与算法本身不受版权保护，表达受保护。）
本报告引用其常量仅用于评论，未搬运实现。

---

## 3. 架构与两条数据流

```
com/cogniscape/
├── detection/     CameraAnalyzer · ObstacleDetector · ObstacleAlertService
├── audio/engine/  SpatialAudioEngine（cpp/ 下 Oboe + HRTF + beacon 生成 + JNI）
├── offline/       AStarPathfinder · AccessibilityCostCalculator · RoadNetworkGraph · OSMParser
├── routing/       HybridRoutingStrategy（在线 OSRM 优先，失败回退 A*）
├── osm/           OSRMClient · NominatimClient · OverpassClient
├── navigation/    NavigationManager · RouteFollowingService
├── location/      LocationService · CompassService · GeofenceService
├── voice/         TextToSpeechService · SpeechRecognitionService · VoskModelManager
└── service/       NavigationForegroundService · TrafficSafetyService
```

两条流**完全解耦**，只在 `ObstacleAlertService` 用 StateFlow 汇合——这是值得肯定的设计：

```
A. 导航流： GPS + 罗盘 → bearingTo/distanceTo → 双耳信标（方位角 + ≤50 m 距离衰减）
B. 障碍流： CameraX → 节流 2 FPS → SSD MobileNet → Obstacle{distance, bearing, type}
                    → 按类型冷却 → 空间音频 + 触觉 + TTS
```

---

## 4. 视觉链路：为什么落后本项目两代

### 4.1 测距：框宽 × 类别先验

`ObstacleDetector.kt` 的做法是单目宽度除法：

```
distance = realWidth × 214 / boxWidthPx        // 截断到 [0.5, 30] m
```

- `FOCAL_LENGTH_PX = 214f`、`CAMERA_FOV_DEGREES = 70f` 是**硬编码**，不从 `CameraCharacteristics` 读
- `OBJECT_WIDTH_PRIORS` 只有 13 条：person 0.5 / car 1.8 / bicycle 0.6 / bus 2.5 / dog 0.4 …
- 未命中一律按 0.5 m 宽处理
- 方位角 `bearing = (boxCenterX − 0.5) × 70°`，用线性近似替代 `atan`

**需要纠正一个常见误判**：预处理确实用 `createScaledBitmap(bitmap, 300, 300, true)`
把任意宽高比压成正方形，但这**并不会**导致测距失真。算术上是自洽的：

- 正确式：`d = W · fx₀ / (w_norm · 640)`，其中 640 px 对应 70° 时 `fx₀ ≈ 457`
- 它写：`d = W · 214 / (w_norm · 300)`
- 而 `457/640 = 0.714`，`214/300 = 0.713` —— **两者等价**

同理方位角：`u = 0.75` 时线性给 17.5°，`atan` 给 19.3°，最大误差约 2°。
所以拉伸与线性近似的实际影响都很小。

**真正的短板是范式本身**：用「检测框宽度 × 类别真实宽度」推距离，
依赖物体朝向、姿态、遮挡，且没命中的类别直接退回 0.5 m。
本项目用的是**真内参 + IMU 俯仰角的地面反投影**（`GroundProjection.kt`），
对任何"接地"物体都成立、不依赖类别——这是不该回退的方向。

### 4.2 一场空：40+ 种障碍类型，13 种能检测到

`Obstacle.kt` 里 `ObstacleType` 枚举了 40+ 种，包括
`RAILINGS` / `CURB` / `STAIRS` / `POLE` / `POTHOLE` / `PIT` / `SPEED_BUMP` ——
**这正是盲人最需要的那批**。

但 `ObstacleDetector.mapCocoLabelToObstacleType()` 实际只映射 13 类：
person / car / bicycle / motorcycle / bus / truck / dog / cat / cow /
traffic light / stop sign /（chair|couch|bed|dining table → FURNITURE）/ potted plant（→ BARRIER）。
其余一律 `return null` 被丢弃。

**那些类型是死枚举——永远不可能被构造出来。**
这与本项目 README 7 节"四次语义方案证伪"的结论完全一致：
换更大的类别表解决不了，因为**模型不认识的词，加进枚举也没用**。

### 4.3 一个细节：每帧做一次 JPEG 编解码

`CameraAnalyzer.imageToBitmap()` 的路径是
`YUV_420_888 → NV21 → compressToJpeg(quality=80) → BitmapFactory.decodeByteArray`。

绕一圈 JPEG 只是为了拿到一个 Bitmap。本项目用 `ImageProxy.toBitmap()` 直接转 ARGB。
它 2 FPS 所以看不出代价，但这条路径反映了整体实现水平。

---

## 5. 四处值得借鉴（核心）

### 5.1 路线级无障碍先验 —— 最有价值的一条

`AccessibilityCostCalculator.kt` 把「对盲人友不友好」编码成 A* 的边代价乘子：

| 条件（用户偏好开启时） | 乘子 | 原文注释 |
|---|---|---|
| 有楼梯且要避开 | **× 5.0** | "5x penalty - makes stairs very undesirable" |
| 路口复杂度 > 4 | × 1.0 + (复杂度−4)×0.2 | 5 岔 1.2×、6 岔 1.4×、7+ 1.6× |
| 有信号灯过街 | × 0.8 | "20% discount" |
| 且带语音提示 | 再 × 0.7 | 合计 0.56（原文注 "total 44% off"） |
| 有盲道 | × 0.7 | "30% discount" |
| 无非机动车道/人行道 | × 1.3 | — |
| 车流 HIGH / MEDIUM | × 1.2 / × 1.1 | — |
| 路面 gravel/dirt/unpaved/sand | × 1.4 | — |

**为什么这条对我们最有价值**：本项目现在是**纯逐帧感知**，
没有任何"这段路本该有什么"的先验。而我们刚证伪出来的缺口正是
**检测器召回不足**（铁马那一张，最高假设 `bed 0.16`）。

OSM 先验能补的恰好是这个缺口：系统知道前方 10 m 应有一个路缘下降/盲道/斑马线，
若视觉没有看到，就报「预期-观测不一致」——**这条通道不依赖检测器召回**，
是唯一能在目标检测失效时仍然报警的信息源。

**借鉴时必须避开它自身的两个缺陷**：
1. **乘子连乘**会过度压低代价（0.8×0.7=0.56），多项奖励叠加后一条"完美路线"几乎免费；
   应改为**加法惩罚 + 上限**。
2. **5.0× 的楼梯惩罚**在长距离上会被"多绕 4 倍距离"绕过，可能产生荒谬绕路；
   应加硬约束（不可通行）而不是软代价。

### 5.2 按类别分级的距离阈值

`Obstacle.kt` 的 `dangerLevel(distance)` 按**类别**给不同阈值，不是一刀切：

| 类别 | HIGH | MEDIUM |
|---|---|---|
| MOVING（人、车、动物） | < 2 m | < 5 m |
| GROUND_HAZARD（坑、井盖、路缘、水洼） | < 1 m | < 3 m |
| MAINTENANCE（施工、锥桶、围挡） | — | < 2 m |
| ROAD（交通设施） | — | < 2 m |
| INDOOR（墙、扶梯、门、楼梯） | — | < 1 m（楼梯 < 2 m） |
| UNKNOWN | — | — |

**我们的现状**：STOP 统一 `2.0 m`、CAUTION 统一 `3.5 m`（`SpaceAssessor.kt`），
一辆车和一块路缘石同等待遇。

**差在哪**：阈值应该跟「这物体移动多快、体积多大」挂钩。
一个人 1.2 m/s 迎面走来，2 m 只剩 1.7 s；一块路缘石不会自己移动，1 m 提醒都嫌早。
**若要借**：在 `SpaceAssessor` 里按候选类别给不同的 `stopDistanceM`，
而不是全局一个常量——注意是**分档常量**，不是引入新模型。

### 5.3 模糊距离词，不报精确数字

`Obstacle.spokenDescription()` 原文：

```
distanceText: <1 "very close" | <2 "close" | <4 "nearby" | <8 "ahead" | "in the distance"
directionText: bearing < −30 "to your left" | > 30 "to your right" | "ahead"
返回 "$typeText $distanceText $directionText"        // "vehicle very close to your right"
```

**我们的现状**：`"停，前方 1.2 米障碍物"`。

**差在哪**：我们报了两位小数的米数。而距离估计的误差预算是 2 m 处 ±7.5 cm/°，抖动 ±5° 时 ±38 cm——
**报「1.2 米」是一种假精确**。我们已经用 `precise` 参数在抖动大时降级，
但"合适的时候仍报数字"本身值得重新讨论：五档模糊词可能在任何时候都更合适。

**若要借**：把 `textOf()` 的数字分支改成档位词，与已有的 `precise` 门控合并成一套措辞策略。

### 5.4 方位死区

`bearing` 在 ±30° 之间一律说 "ahead"，**不区分左右**。

**为什么有用**：正前方的目标在 0° 附近抖动时，若用硬阈值分左右，会反复横跳成"左"、"右"、"左"。
本项目用横向偏移 `±0.4 m` 分左右，同样有这个问题——一个 1.2 m 处的目标抖 ±5 cm 就会换边。

**若要借**：给左右判定加**迟滞**（hysteresis）：进入用 ±0.4 m，退出用 ±0.6 m，
而不是同一个阈值进出。这比它的"死区"更彻底，因为我们有连续量可用。

---

## 6. 我们比它强在哪（也写，避免单向崇拜）

| 维度 | 本项目 | Cogniscape |
|---|---|---|
| **距离来源** | 真内参（`CameraCharacteristics` 读焦距与传感器尺寸）+ IMU 俯仰的地面反投影 | 框宽 × 类别先验 × 硬编码 FOV |
| **路径判定** | 有横向偏移，「在不在我的路上」 | 只看距离，**左侧 1.9 m 的人和正前方 1.9 m 的人同等对待** |
| **沉默策略** | 活跃危险集合 + 3 s 全局播报间隔 + STOP 每 8 s 提醒 + 升级必打断 | 仅按 `ObstacleType` 冷却（HIGH 2 s / 其余 5 s），**同类多目标互相压制**，且**一帧内可能多条 TTS 同时排队**（无全局间隔） |
| **类别依赖** | 几何判决不依赖类别（成文于 README 9.7） | 完全绑定 13 类映射，未命中即丢弃 |
| **验证方式** | 40 条 JVM 单测 + 两机真机实测 + 数值化证据链 | 无测试可查，无基准数据 |

它的 `ObstacleAlertService.kt` 里 `lastAlertTimes[obstacle.type] = now` 写在遍历循环内，
对所有通过冷却的条目都执行——所以三个同类目标只有一个能出声。
这一点我们的 `SpaceAssessor` 已经处理得更好。

---

## 7. 结论：借什么、不借什么

**值得借（思路层面，需自己实现）**
1. 路线级无障碍先验：OSM 标签 → 预期模型 → 与视觉结果做一致性校验（补召回缺口）
2. 按类别分档的距离阈值（MOVING / GROUND_HAZARD / INDOOR 分开）
3. 五档模糊距离词替代精确米数
4. 左右判定的迟滞 / 死区

**只借思路，不借代码**
- 空间音频信标范式（源自 Microsoft SoundScape 研究）；其 HRTF 是 25 项查表插值的
  「简化近似」，`hrtf_processor.cpp` 自述 "production would use measured HRTF data"
- 距离量化的隐式节流（`<10 m` 报整数米、`<1000 m` 报 10 m 步进）

**明确不要**
- 框宽 × 类别先验测距（我们已有更好的地面反投影）
- 六分类危险度表里的**具体数值**（无文献、无用户实验支撑，只有量级可参考）
- 乘子连乘的代价模型（应改加法 + 上限）
- 任何代码复制（许可不允许）

---

## 8. 证据等级

**原文可核对**（本次逐个核对过源文件）
- `README.md`：许可语句、技术栈表、"ML | TensorFlow Lite (planned)"、目录树
- `ObstacleDetector.kt`：`INPUT_SIZE=300`、`NUM_DETECTIONS=10`、`CONFIDENCE_THRESHOLD=0.5f`、
  `FOCAL_LENGTH_PX=214f`、`CAMERA_FOV_DEGREES=70f`、`estimateDistance()`、
  `createScaledBitmap(...,300,300,true)`、13 类映射、`models/ssd_mobilenet_v2.tflite`
- `Obstacle.kt`：六分类 `dangerLevel()` 阈值、`spokenDescription()` 模板、40+ 枚举、`isImmediate()`（≤2 m 且 HIGH）
- `ObstacleAlertService.kt`：`ALERT_COOLDOWN_MS=5000L`、`CRITICAL_COOLDOWN_MS=2000L`、按类型冷却、三档输出
- `CameraAnalyzer.kt`：`ANALYSIS_INTERVAL_MS=500L`、NV21 → JPEG(80) → Bitmap 的转换路径
- `AccessibilityCostCalculator.kt`：全部乘子与优先级

**我的推断（附依据）**
- 项目为 AI 生成的低成熟度原型：单次提交、274 KB、提交信息含 `Co-Authored-By: Claude Sonnet 4.6`
- 检测链路实际不可运行：`assets/models/` 下只有 `coco_labels.txt`，无 `.tflite`；
  `initialize()` 加载失败返回 false，`detect()` 直接返回空列表
- 乘子连乘会过度压低代价：依据其注释 "total 44% off"（0.8×0.7=0.56）与 5.0× 楼梯惩罚的交互

**未能验证**
- iOS 版是否真的开源（演讲声称，未找到仓库）
- A* 5 km ≈ 2 s 的性能数据（只有文档自述，无基准代码可复现）
- 4 star 是否含刷量

---

## 附：与本次调研同时得出的一个本项目结论

它「40+ 枚举、13 类可达」的结构，从侧面印证了本项目 README 7 节的判断：
**换更大的类别表解决不了识别问题**——模型不认识的词，加进枚举也是死代码。
而它用 A* 边代价绕开感知的思路，则提示了一条我们还没走的路：
**当感知不可靠时，用地图先验独立报警。**
