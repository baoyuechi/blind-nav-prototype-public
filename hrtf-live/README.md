# hrtf-live · 实时双耳监听台（macOS 中间验证工具）

> **定位**：给测试人员用的**动态实测界面**——手动调音源方位、戴耳机实时听渲染效果。
> 它仍是**中间产物**：不是最终交付物、不是面向终端用户的 App、不进 Android APK。
> 最终交付物是 `hrtf-engine/` 下的 C++ SDK。

## 运行

```bash
bash hrtf-live/run_live.command
# 或在 Finder 里双击 hrtf-live/run_live.command
```

> **若 Finder 双击提示「没有正确的访问权限」**：说明文件缺可执行位（新建脚本默认 644），执行
> `chmod +x hrtf-live/run_live.command` 即可；本仓库已修好为 755。
> 也可以直接用 `bash hrtf-live/run_live.command`，这种方式不依赖 x 位。
> 若提示「来自身份不明的开发者」（多见于从网络下载的文件），右键 →「打开」，
> 或执行 `xattr -d com.apple.quarantine hrtf-live/run_live.command`。

脚本会编译并启动本地服务，然后自动打开浏览器 `http://127.0.0.1:8787`（端口占用则自动 +1）。
**默认不发声** —— 戴上耳机、在「输出设备」里选中耳机、点「开始监听」才会出声。`Ctrl+C` 退出。

```bash
# 手动方式 / 可选参数
./hrtf-live/build/hrtf_live --port 8787 --no-browser
./hrtf-live/build/hrtf_live --sofa /path/other.sofa
./hrtf-live/build/hrtf_live --selfcheck     # 静音自检：不启动服务、不播放
```

| 参数 | 说明 |
|---|---|
| `--port N` | 本地端口，默认 8787 |
| `--sofa PATH` | 换 SOFA 数据集（仅 Steam 内核用） |
| `--table PATH` | 原始 HRIR 二进制表（默认内核用） |
| `--web DIR` | GUI 页面目录 |
| `--sr / --frame` | 采样率 / 回调块大小，默认 48000 / 512 |
| `--no-browser` | 不自动打开浏览器 |
| `--selfcheck` | 只检查 SOFA / 引擎 / AudioQueue / 设备枚举是否就绪，**不播放声音** |

## 界面能做什么

- **俯视雷达**：点击或拖拽直接设定方位角与距离（上方=正前 0°，左侧=正方位角，离中心越远越远）。
- **滑杆**：方位角 −180…180°、仰角 −90…90°、距离 0.1…20 m、主音量。
- **预设**：正前 / 正左 / 正右 / 正后 / 正上，一键 A/B。
- **自动绕圈**：方位角连续 −180°→+180°，感受声像移动与参数平滑。
- **Bypass A/B**：`spatialBlend` 1↔0，干声与空间化即时对比。
- **音源**：脉冲串（最易辨方向）/ 粉噪 / 白噪 / 正弦 440 Hz。
- **渲染内核切换**（三选一，默认「原始 HRIR」）：
  `原始 HRIR 卷积（保留 ITD）` / `Steam SOFA（ITD 被剥离）` / `内置 HRTF`，可即时 A/B 对比。
- **输出设备选择**：列出所有 ≥2 通道输出设备，插上耳机后可直接选，不必改系统默认。
- **耳平面校准（新增，建议每次换耳机都做一次）**：
  - **仰角偏置** −20…+20°：把渲染仰角整体挪到「听起来和耳朵同高」的位置。
  - **锁定水平面**（默认开）：忽略仰角滑杆，只用偏置值。`el=0` 时与旧行为完全等价，
    但能防止误拖仰角掉进下半球钳位陷阱。
  - **谱高度微调** ±6 dB：7.5 kHz peaking，粗调之后的细调。
  - **实际渲染仰角 / 后端仰角覆盖**：如实显示引擎真正用了多少度、当前表支持到哪儿。
    超出覆盖范围会红字告警 —— 否则引擎会静默钳位，让人以为校准生效了。
  - 校准方法：戴耳机 → 点「正前」→ 播粉红噪声 → 拖偏置直到"和耳朵同高"。
    **偏高就往左（负值），偏低往右。** 正左 / 正右各再确认一次。
- **实时状态**：输出设备、渲染后端 `backendId`、回调帧数/次数、实时 ILD、当前参数、错误提示。
- **快捷键**：`←/→` 方位 ±5°，`↑/↓` 仰角 ±5°（**锁定时改为调偏置 ±1°**），
  `L` 切换锁定，`空格` 播放/停止，`B` Bypass。

## 架构

```
浏览器 GUI（web/index.html，纯 HTML/CSS/JS，无外部依赖）
   │  GET /api/set?az=..&el=..&dist=..&src=..&backend=..&device=..
   │  GET /api/start | /api/stop | /api/status | /api/devices
   ▼
本地 HTTP 服务（只绑定 127.0.0.1，手写 BSD socket，无第三方库）
   │  std::atomic 参数（零锁）
   ▼
CoreAudio AudioQueue 回调（512 帧 / 48 kHz，交织 float32 立体声）
   │  实时回调内：零分配 / 零锁 / 零文件 IO
   ▼
hrtf-engine SDK（同一份 C++ 源码，add_subdirectory 复用）
   │  默认 kSofaDirect：读 hrtf_table.bin -> 查表 -> 时域卷积（保留 ITD/谱线索）
   │  可选 kSteamAudio：Steam Audio 4.8.1 macOS libphonon.dylib（ITD 被剥离）
   ▼
CoreAudio 输出设备 -> 耳机
```

关键实时约束：SOFA 加载、HRTF 创建、缓冲区分配**全部在启动时完成**；回调里只做参数读取、单声道合成、`BinauralEngine::process()` 与音量缩放。切换 HRTF 后端或输出设备时，先同步停流，重建后再按需恢复播放，回调不会碰到半初始化的对象。

## 为什么要有「输出设备」这一项

本机启动时检测到默认输出是 **MacBook Air 扬声器**。双耳渲染靠左右耳差异，外放会把两声道混在一起、几乎听不出定位。程序会在终端打印提醒，界面顶部也有常驻提示；请务必选中耳机（有线/蓝牙均可）。

## 已知限制与本次修复（来自 hrtf-probe 的离线实测）

用户反馈「连续旋转时声像横跳」「上下分不清、声音在头顶」后做了完整诊断，结论是
**不是角度阈值 bug，也不是坐标映射错误**（5° 扫描 ILD 最大相邻跳变仅 2.18 dB，
谱包络确认正前对应正前），而是 **Steam Audio 加载这份 SOFA 时把 HRIR 做了峰值对齐/
最小相位化，ITD 归零、前后/上下谱线索被压平**，只剩 ILD 一个线索 → 前后混淆、声像内化。

**已新增 `kSofaDirect` 原始 HRIR 卷积后端并设为默认**（复测数据）：

| 指标 | Steam Audio SOFA | 默认的新后端 |
|---|---:|---:|
| ITD（az=+90°） | 0 ms | **+0.729 ms** |
| 前后可分性 | 0.185 | **0.382**（2.1×） |
| 仰角可分性 | 0.210 | **0.473**（2.3×） |
| 旋转最大相邻 ILD 跳变 | 2.18 dB | 2.81 dB（仍平滑） |

完整数据见 `verification/hrtf-direction-diagnosis-2026-11-15.md`。
界面里切到 `Steam SOFA` 可立刻对比「ITD 被剥离」的旧效果。

**仍需你戴耳机主观确认**：横跳与头顶感是否消除、外化感是否改善。
音效主观质量按你的要求本轮不处理。

内外数据许可：内置 SOFA 文件自身 `License = "No license provided, ask the author for permission"`，
与「仅需署名」的通行表述冲突。**本机技术验证可用，正式分发前必须取得授权或换成 SADIE II（Apache-2.0）**。
详见 `hrtf-engine/THIRD_PARTY_NOTICES.md`。

## 边界与安全

- 只监听 `127.0.0.1`，不接受外部连接；无账号、无持久化、不上传任何数据。
- 不自动播放；启动后必须人工点「开始监听」。
- 不安装任何东西：只用 macOS 自带 `AudioToolbox` / `CoreAudio` / `CoreFoundation` + 本机已有的 clang/cmake。
- **Android 侧**（Oboe 输出、assets 内存加载、HyperOS 静音、真机延迟与 CPU）仍未验证，仍需插手机测。
- 本工具只验证「实时可听」这一层，不替代主观听感评估与真机性能测量。

## 目录

```
hrtf-live/
├─ CMakeLists.txt          复用 ../hrtf-engine，链接系统音频框架
├─ run_live.command        一键编译 + 启动 + 打开浏览器
├─ README.md               本文
├─ src/
│  ├─ live_state.h         控制面/数据面共享状态（全 atomic）
│  ├─ audio_output.*       CoreAudio AudioQueue + 设备枚举/切换 + 流式音源
│  ├─ http_server.*        极简本地 HTTP 服务
│  └─ main.cpp             引擎生命周期、路由、JSON 状态
├─ web/index.html          图形界面（雷达拖拽 + 滑杆 + 状态）
└─ build/                  构建产物（gitignore）
```
