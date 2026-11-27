# 坐标约定与变换推导

## 1. 坐标系

与 [Steam Audio](https://valvesoftware.github.io/steam-audio/doc/capi/geometry.html) 官方一致：

- **右手系**
- `+X` = right（右）
- `+Y` = up（上）
- `-Z` = ahead（正前），即 `+Z` 指向后方

`IPLCoordinateSpace3` 的 `right/up/ahead/origin` 对应关系：`right = +x`, `up = +y`, `ahead = -z`。

> ⚠️ 如果上游引擎用 `+Z` 作 forward 或为左手系，必须先转换到本约定再传入 SDK。

## 2. 声源极坐标（世界坐标，听者为原点）

`PolarPosition{azimuthDeg, elevationDeg, distanceM}`：

| 量 | 约定 |
|---|---|
| `azimuthDeg` | 0 = 正前；**逆时针（向左）为正**；建议 `[-180, 180]` |
| `elevationDeg` | **向上为正**；建议 `[-90, 90]` |
| `distanceM` | 米，必须 > 0 |

令 `α = azimuthDeg·π/180`、`ε = elevationDeg·π/180`（`ε` 会被 clamp 到 ±90°）：

```
d̂.x = -cos(ε) · sin(α)
d̂.y =  sin(ε)
d̂.z = -cos(ε) · cos(α)

P = r · d̂            // 世界坐标下的声源位置
L = (0, 0, 0)        // 听者位置
```

归一化校验：`cos²ε·(sin²α + cos²α) + sin²ε = 1`。

校验点：

| (az, el) | `d̂` | 含义 |
|---|---|---|
| (0, 0) | `(0, 0, -1)` | 正前 |
| (90, 0) | `(-1, 0, 0)` | 正左 |
| (-90, 0) | `(1, 0, 0)` | 正右 |
| (0, 90) | `(0, 1, 0)` | 正上 |
| (180, 0) | `(0, 0, 1)` | 正后 |

## 3. 听者朝向（世界 → 头部基底）

`ListenerOrientation{yawDeg, pitchDeg, rollDeg}`：

- `yaw` 绕世界 `+Y`，**左转为正**（与方位角同号）；
- `pitch` 绕旋转后的 `right` 轴，**抬头为正**；
- `roll` 绕旋转后的 `ahead` 轴，头向右倾为正。

从规范基底 `ahead₀=(0,0,-1), up₀=(0,1,0), right₀=(1,0,0)` 出发，按 **yaw → pitch → roll** 顺序做 Rodrigues 旋转：

```
R(axis, θ)·v = v·cosθ + (axis × v)·sinθ + axis·(axis·v)·(1 - cosθ)
```

随后 Gram-Schmidt 正交化：

```
ahead = normalize(ahead)
right = normalize(cross(ahead, up))
up    = normalize(cross(right, ahead))
```

**恒等朝向 (0,0,0)**：`ahead=(0,0,-1)`, `up=(0,1,0)`, `right=(1,0,0)`。

yaw 校验：`R_y(θ)·(0,0,-1) = (-sinθ, 0, -cosθ)`，θ>0 → 前向偏 `-X`（左）✓。

## 4. 世界坐标 → 用户（头部）坐标

SDK 的 `SteamAudioRenderer` 直接复用官方函数（签名以随包 `phonon.h` 为准）：

```cpp
IPLVector3 dir = iplCalculateRelativeDirection(
    ctx, sourcePosition, listenerPosition, listenerAhead, listenerUp);
```

返回值是**听者坐标系中「从听者指向声源」的单位向量**，直接作为 `IPLBinauralEffectParams.direction`。

`src/core/math.cpp` 里给出纯 C++ 等价实现（供 host / NullRenderer 使用）：

```
f = normalize(ahead)
r = normalize(cross(f, up))
u = cross(r, f)
d = normalize(sourceWorld - listenerPos)
dir = ( dot(d, r), dot(d, u), dot(d, -f) )       // 局部 +Z = -f（后）
```

恒等校验：`P=(0,0,-r) → dir=(0,0,-1)`；`P=(r,0,0) → dir=(1,0,0)`。

**注意**：`iplCalculateRelativeDirection` 内部会归一化 `P - L`，所以 `r`（距离）**不影响方向**；距离只通过 §6 的增益模型作用于单声道幅度。

## 4.5 仰角偏置与耳平面锁定（施加顺序很重要）

`setElevationBiasDeg()` / `setHorizontalPlaneLock()` **不改变本文件的任何公式**，
它们在极坐标层、`polarToWorld()` **之前**、方向平滑**之前**合成一个有效仰角：

```
effEl = clamp( (followSource ? clamp(el, -90, 90) : 0) + clamp(bias, -90, 90), -90, 90 )
P     = polarToWorld({az, effEl, r})        // 方位与距离原样
```

三条必须遵守的顺序约束：

1. **在 `polarToWorld()` 之前**，不要改 `polarToWorld()` 自身语义 ——
   它被 `math.h` 的公开契约、13+ 条自检和本文件的所有校验点依赖。
2. **在方向平滑之前**。放在平滑之后需要一个额外的平滑器，而且会让 `reset()` 后的第一块
   从"未偏置方向"滑向"偏置方向"，短窗测量会读到过渡态。
3. **`resetSmoothingTo()` 必须用同一个合成公式**，否则 `reset()` 后第一块方向与稳态不一致。

`bias` **恒为增量**；`followSource=false` 只是把源仰角项置 0，不让同一个数值在两种模式下
改变含义（这是刻意避开的 API 歧义，详见 `hrtf_engine.h` 注释）。

**非恒等朝向的边界**：bias 定义在「源极坐标的仰角」上，保证的是相对**世界水平面**。
若将来接 IMU 且要求"相对头部耳平面"，正确做法是在 `worldToHeadDirection()` 之后绕头部 +X
轴旋转 bias，并在控制线程预计算 `sin/cos` 后把结果放进 `Params` —— 不要在音频线程调
`std::sin`。

## 5. 参数平滑（去 zipper noise / 方位角跨界）

方向在**头部坐标的单位向量**上做 one-pole 平滑，而不是对角度平滑 —— 这样天然规避 `azimuth` 在 ±180° 处的跳变：

```
v = smoothDir + α·(targetDir - smoothDir)
若 |v|² < 1e-6 则 smoothDir = normalize(targetDir)   // 反向跳变时直接吸附
否则 smoothDir = normalize(v)
```

`gain`、`spatialBlend` 同样做 one-pole 平滑。`α` 由 15 ms 时间常数按「块数/秒」换算：

```
blocksPerSecond = sampleRate / frameSize
τ_blocks        = 0.015 · blocksPerSecond
α               = 1 - exp(-1 / τ_blocks)
```

平滑后的头部方向经 `headDirToWorld()` 逆变换回世界方向，再乘 `r` 得到平滑后的世界声源位置，送入渲染内核。这样既完成了平滑，又仍然由官方 `iplCalculateRelativeDirection` 做世界→用户坐标变换。

## 6. 距离增益

只用 binaural effect，不使用 `iplDirectEffect` 的距离衰减，因此增益在 SDK 内核里乘到单声道输入上：

```
d = clamp(r, 0, maxDistanceM)
g = 1                                                  若 d ≤ refDistanceM
g = refDistanceM / (refDistanceM + rolloff·(d - refDistanceM))   否则
g *= clamp((maxDistanceM - d) / (0.1·maxDistanceM), 0, 1)   // 远端 10% 线性淡出
g  = clamp(g, 0, 1)
```

`EngineConfig.distanceGainEnabled = false` 时 `g ≡ 1`。默认 `refDistanceM=1`, `rolloffFactor=1`, `maxDistanceM=100`。

## 7. 音频缓冲布局

- Steam Audio 的 `IPLAudioBuffer{numChannels, numSamples, float** data}` 恒为 **deinterleaved（平面）**。
- Oboe 回调给的是 **interleaved（交织）** `float*`，每帧 2 个 float。
- SDK 用 `iplAudioBufferAllocate()` 预分配 2 通道平面输出，`iplAudioBufferInterleave()` 转成交织立体声；两者都在 `create()` / 回调外或回调内的预分配缓冲上完成，回调内零分配。
- `iplBinauralEffectApply` **不能 in-place**，输入单声道平面缓冲与输出平面缓冲不同址。
- 回调 `numFrames` 不必等于 `frameSize`：内核用 FIFO 按 `frameSize` 分块并在不足时补零，输出按 `numFrames` 弹出，引入 ≤1 个 `frameSize` 的确定性延迟。
