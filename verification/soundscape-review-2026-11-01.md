# Microsoft Soundscape 调研报告：实现、与我们的差异、可拿来改什么

> 调研时间：2026-11-01　│　对象：GitHub `microsoft/soundscape`（MIT，已归档）
> 姊妹文档：`cogniscape-review-2026-11-01.md`
> 所有常量均来自核对的源文件，出处已标注；推断部分在第 8 节单列。

---

## 0. 一句话结论

**它的视觉能力是零，但它的「什么时候该说话」比我们成熟。**

Soundscape 完全不用摄像头——只用 GPS + 罗盘 + OSM。它在 2022 年由微软以 **MIT** 开源，
2023 年归档。对我们真正有价值的不是它的导航，而是 `AutoCalloutGenerator` 那套
**播报节流规则**：那里有四个做法比我们现在的 `SpaceAssessor` 更细，其中一个
直接指出了我们的一个 bug。

---

## 1. 它是什么，现在什么状态

| 项 | 值 |
|---|---|
| 出身 | 微软研究院项目（Project Soundscape，2017 起），iOS App Store 产品 |
| 核心主张 | "A map delivered in 3D sound" —— 不是转弯导航，是**环境感知** |
| 开源 | 2022-11-09 上线，**MIT 许可** |
| 现状 | **已归档（archived）**，最后推送 2023-08-29；151 star / 40 fork |
| 语言 | Swift，约 24.7 MB（含资源） |
| 开源范围 | iOS 客户端 + 数据服务（imposm3 摄入 OSM → GeoJSON）+ 路线编排 Web App |
| 明确声明 | 开源版是产品的**子集**，去掉了品牌与部分专有代码，**不是开箱即用的等价物** |

微软官方定位（MSR 产品页原文）：
> "Unlike step-by-step navigation apps, Soundscape used 3D audio cues to enrich ambient awareness
> and provided a new way to relate to the environment."

**社区接棒情况**（三条不同路线）：
- **Soundscape Community** —— 社区维护版
- **Scottish Tech Army** —— 用 Kotlin 重写的 Android 版（开源），把 iOS 原版带到安卓
- **VoiceVista** —— 闭源 fork，加了额外功能

对我们最有参考价值的是前两个：Android 版意味着**「iOS 的 HRTF 空间音频在 Android 上怎么做」已经被别人趟过一遍**。

---

## 2. 许可：这次可以合法复用

| | Soundscape | Cogniscape |
|---|---|---|
| 许可 | **MIT**（GitHub API `license.spdx_id = MIT`） | 无（`All rights reserved`） |
| 能否复用代码 | **可以**，保留版权声明即可 | 不可以 |
| 维护状态 | 归档（2023-08） | 单次提交，实质未维护 |

所以 Soundscape 是本轮调研里**唯一一份可以直接拿代码/参数来用的参考**。
但注意：它是 Swift + AVFoundation，Android 侧只能借**参数与结构**，不能借实现。

---

## 3. 与我们最根本的差异：它不用摄像头

| | 本项目 | Soundscape |
|---|---|---|
| 感知输入 | 摄像头（YOLO + 地面反投影） | **GPS + 罗盘 + OSM**，无视觉 |
| 输出粒度 | 米级、帧级（"前方 1.2 m"） | 百米级、POI 级（"右侧有家咖啡馆"） |
| 解决的问题 | **脚下有什么** | **周围是哪里** |
| 失效场景 | 弱光、反光、俯视台阶 | GPS 漂移、室内、OSM 缺数据 |

**这不是替代关系，是互补关系。** 它看不见路缘石，我们不知道自己在哪条街。
这一点比任何具体实现都重要：我们做的"前方 1.2 米有障碍物"和它的"你在 XX 路上"
可以同时成立，不冲突。

---

## 4. 架构与音频实现

```
apps/ios/GuideDogs/Code/
├── Audio/           AudioEngine(55 KB) · AudioSessionManager · Discrete/Dynamic/Continuous Player
│   ├── Audio Beacon/    信标的可选项与样式
│   ├── Sounds/ · Text To Speech/ · Engine Assets/
├── Behaviors/       "什么时候说话"的规则层
│   └── Default/         AutoCalloutGenerator(28 KB) · BeaconCallout · Intersection · Exploration
├── Sensors/         Devices/         Command Processor/       Notifications/
└── Data/            Offline/         Visual UI/               Language/
```

**分层很清楚**：`Audio` 只提供机制（怎么发声），`Behaviors/*Generator` 提供策略（何时发声），
两者通过 Callout 协议解耦。这个分层比我们"判决 + 提示"混在一个 `SpaceAssessor` 里更干净。

### 4.1 空间音频用的什么

`AudioEngine.swift` 里可以确认：

- **引擎**：`AVAudioEngine` + **`AVAudioEnvironmentNode`**（iOS 内置 HRTF 空间化节点）
- **节点图**：每个采样率一个环境节点（因为环境节点必须匹配输入采样率），
  3D 播放器 → 环境节点 → 主混音器；**2D 播放器直接接主混音器**
- **听者朝向**：`environment.listenerAngularOrientation = AVAudio3DAngularOrientation(yaw: heading, pitch: 0, roll: 0)`，
  随定位朝向变化持续更新
- **距离衰减**：`distanceAttenuationParameters.referenceDistance = 2.0`（米）
- **单声道回退**：当输出是单声道、或系统「单声道音频」辅助功能开启时，
  即使 `player.is3D` 为真也直连主混音器——**这个无障碍细节值得学**

### 4.2 信标不是实时合成的

`AudioEngine` 只提供 `DynamicSound.play(_:heading:)` 这类接口，注释说明动态资产
会「用传入的 heading 对象在任意时刻**选择要播放的动态资产组件**」。

即：**信标是若干段预渲染音频，按朝向/距离在它们之间切换**，而不是现场合成。

对我们有直接启发：我们现在的 `ToneGenerator` 是实时合成、只能在预置音色里选，
频率和节奏都不可控。改成「预渲染几段 PCM，按距离切换」，可控性和音质都会好得多。

---

## 5. 播报规则引擎（`AutoCalloutGenerator.swift`，28 KB）

这是本轮调研最有价值的部分。它解决的问题和我们一模一样：**感知一直在出结果，但人不能一直听**。

### 5.1 三重节流，层层收紧

| 层 | 机制 | 参数（原文） |
|---|---|---|
| 1. 更新门 | 位置变化不足就不重算 | `LocationUpdateFilter(minTime: 10.0, minDistance: 50.0)`；POI 用 `5.0 s / 5.0 m` |
| 2. 历史抑制 | 同一 POI 播过就压住 | `automaticCalloutTimeInterval` 返回 **60.0 秒** |
| 3. 距离门 | 按类别给不同触发半径 | `poi.category.triggerRange(context:)`，类别定义在 `SuperCategory` |

外加两个细节：
- **候选上限 `maxLength: 10`**（只取最近的 10 个 POI，排序是纯直线距离）
- **同名去重**：以 `poi.keyForTracking` 为键 reduce，同一路口不会连说四次"人行横道"

### 5.2 组内间隔 0.75 秒

`calloutDelay = 0.75` —— 一个 CalloutGroup 内多条播报之间的间隔。
比我们的 3 s 全局间隔短得多，因为它一次要报一串（"前方路口，有斑马线，有信号灯"）。

### 5.3 「被打断不算数」——这一条直接命中我们的 bug

```swift
func calloutFinished(_ callout: ..., completed: Bool) {
    if !completed {
        history.removeAll(where: { $0.callout.id == callout.id })   // 从抑制列表里移除
    }
}
```

**语义是：只有完整播完的播报才算"送达"，被打断的要从抑制列表里撤掉，让它有机会重播。**

我们的问题：`SpaceAssessor` 在 `assess()` 返回的那一刻就把 `lastSpokeAtMs` 置位，
而 `Speaker` 对 STOP 用 `QUEUE_FLUSH`。所以一条 CAUTION 可能刚说到一半就被 STOP 打断，
但我们在判决层已经认为它"说过了"——**信息没送达，却不会被重播**。
这是本轮调研抓到的、可以立刻修的一个真实缺陷。

### 5.4 按类别开关，而不是全局开关

`configureCalloutCategories()` 把五类感知分别绑定到独立设置项：
`places` / `information` / `mobility` / `safety` / `landmarks`（+ `authoredActivity` 恒开）。

用户可以只关掉"商铺播报"但保留"安全播报"。**这是比我们全局 mute 更精细的防疲劳手段**，
而且和我们已有的 INFO/CAUTION/STOP 三档正好能对上——比如允许用户关掉 INFO 档。

### 5.5 一个反面：它完全不看朝向

`filterAnnounceablePOIs` 只按直线距离排序，**没有任何 heading / 角度容差判断**。
落在身后的 POI 一样会被播报。

对"环境感知"这是合理的（公园在身后也值得知道），但**对障碍告警就是错的**——
这也是我们比它多出来的一层：横向偏移 + 路径判定。不要因为它是微软的产品就照搬。

---

## 6. 与我们 `SpaceAssessor` 的逐项对照

| 维度 | 本项目 | Soundscape | 谁更好 |
|---|---|---|---|
| 触发依据 | 距离 + **横向偏移 + 高度** | 仅距离（按类别阈值） | **我们**（它会把身后的人当危险） |
| 单条抑制 | 活跃集合 TTL 1.5 s | 60 s / 同一 POI | 各适其职（见下） |
| 重复提醒 | STOP 每 8 s | 无（60 s 内不再提） | 看场景，见下 |
| 全局播报间隔 | 3 s | 无全局限制，靠组内 0.75 s | 我们更稳 |
| 同类多目标 | 身份 = 档位 + 左右，同类会互相压制 | 按 `keyForTracking` 逐个区分 | **它更好** |
| 送达确认 | ❌ 返回即算送达 | ✅ 被打断则撤回 | **它更好** |
| 防疲劳手段 | 全局开关 | 五类独立开关 | **它更好** |
| 文案 | 报米数（2 m 内）或档位 | 由 Callout 类型渲染 + 本地化键 | 平手 |

**关于 8 s 与 60 s 的差异要说清**：这不是谁对谁错。它是**环境播报**——
"这条街上有家银行"说一次就够；我们是**安全播报**——"前面有东西挡路"必须在你还在往前走的时候反复提醒。
所以 60 s 不能照搬，但它提示我们：**INFO 档的抑制时长可以远长于 STOP 档**，
而现在我们对所有档位用的是同一套节奏。

---

## 7. 可以拿来改我们代码的四点（按性价比排序）

1. **送达确认**（最高优先，是 bug）——把 `lastSpokeAtMs` 的置位从"判决返回时"挪到
   "TTS `onDone` 回调时"；被打断（`onError` / 被 FLUSH）则不置位，让它有机会重播。
   我们的 `Speaker` 已经有 `UtteranceProgressListener`，接上即可。
2. **分档抑制时长** —— STOP 保持 8 s，INFO 提到 30–60 s。我们现在的 `stopReminderMs`
   只对 STOP 生效，但 INFO 的重播条件挂在"消失再出现"上，实际也可能偏频繁。
3. **按档位开关** —— 让用户能单独关掉 INFO（"旁边有长椅"这类），保留 STOP/CAUTION。
   对应它的五类开关思想，但更贴合我们的三档模型。
4. **预渲染音频替代 ToneGenerator** —— 参考它"按 heading/distance 切换预渲染组件"的做法，
   做 3–5 段渐变节奏的 PCM，按距离切换。这比实时合成可控，也绕开了我们遇到的
   TTS 引擎缺失 / 被 AudioHardening 静音的问题。

**另有一条不必改但要记住**：它的分层（Audio 只提供机制 / Behaviors 只提供策略）
说明我们现在的 `SpaceAssessor` 把"判"和"说"混在一起，长远看会限制复用。
现在不必重构，但不要再往里加东西。

---

## 8. 证据等级

**原文可核对**
- GitHub API：`license.spdx_id = "MIT"`、`archived: true`、`pushed_at: 2023-08-29`、
  `stargazers_count: 151`、`forks_count: 40`、`size: 24742`、`language: Swift`
- `README.md`：MIT 开源范围说明、"a subset of Microsoft Soundscape product"、
  三个组件（iOS 客户端 / 数据服务 / 编排 Web App）
- `docs/Client.md`：仅指向 Xcode 工程与 onboarding 文档（无架构细节）
- `Audio/AudioEngine.swift`：`AVAudioEngine` + `AVAudioEnvironmentNode`、
  `listenerAngularOrientation(yaw:pitch:roll:)`、`referenceDistance = 2.0`、单声道回退分支
- `Behaviors/Default/AutoCalloutGenerator.swift`：`LocationUpdateFilter(10.0, 50.0)`、
  `MotionActivityUpdateFilter(5.0, 5.0)`、`automaticCalloutTimeInterval → 60.0`、
  `maxLength: 10`、`calloutDelay = 0.75`、`canInterrupt = false`、
  `calloutFinished(completed:)` 的撤回逻辑、五类开关
- MSR 产品页：项目定位原文、"reached its conclusion"、开源声明

**我的推断（附依据）**
- 信标是"预渲染组件按 heading/distance 切换"而非实时合成：依据 `AudioEngine` 注释
  对 `DynamicSound` 的描述，以及 `ClassicBeacon.swift` / `V2Beacon.swift` 被列为资产实现
- 60 s 抑制针对的是"环境播报"而非"安全告警"：依据其候选集全是 POI（place/information/
  mobility/safety 五类），且无朝向过滤

**未能验证**
- 信标的具体节奏/音高/距离分段常量（在 `ClassicBeacon.swift` / `V2Beacon.swift`，
  本次未定位到文件路径）
- Scottish Tech Army 的 Android 重写版实现细节（只确认存在且开源，未读代码）
- 用户实测效果、弃用率等运营数据（无公开来源）
