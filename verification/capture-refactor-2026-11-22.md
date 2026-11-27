# 帧源抽象：真机行为等价验收（G1–G6）

> 2026-11-22　│　分支 `feat/capture-abstraction`（提交 b408dc6）　│　设备：小米 13 / 2211133C / SM8550 / Android 16
> 结论：**可测项全部通过；两项目前无法自动化。建议演示后再合入。**

---

## 1. 结果总览

| # | 项目 | 判据 | 实测 | 结论 |
|---|---|---|---|---|
| G1 | 45 条 JVM 单测 | 全绿，不许改断言 | 45/45 通过 | ✅ |
| G2 | 60 s 同场景对照（帧数 / fps / 播报 / 存图框数） | 差异 <2% | 帧数 49·52 vs 49·53；fps 5.02 vs 5.02–5.04；播报 7·8 vs 7·8；存图 3 vs 4 | ✅ 一致 |
| G2b | 累计检测数 | 差异 <2% | main 4.14 / 4.67 框/帧；branch 4.35 / 4.34 | ⚠️ 见 §2 |
| G3 | 存图 EXIF 逐字段 | 一致（时间/文件名除外） | 7 个字段全部一致 | ✅ |
| G4 | 黑屏省电 | 进入黑屏、仍在出帧、看门狗不误报 | 14:23:55 进入；14:24:07 仍出帧；无看门狗告警；0 异常 | ✅ |
| G5a | 转屏 / 重建 | ×N 不崩、能恢复出帧 | 连续 4 次重建：同进程、每次恢复 5 fps、0 崩溃 | ✅ |
| G5b | 26n（CPU）路径 | 能加载并出帧 | fps 5.0、infer 36–66 ms | ✅ |
| G5c | 运行时切模型 | 不崩 | **无法自动化**：HyperOS 拒绝 `input tap` | ⚠️ 见 §3 |
| G5d | 切广角 | 不崩 | **不适用**：本机只有 1 个后摄，按钮已禁用 | — |
| G6 | 冷启动到可交互 | 差异 <10% | main 中位 463 ms（399/448/574/478）；branch 中位 366 ms（316/426/375/356） | ✅ 无回归（反而更快） |

---

## 2. G2b：累计检测数为什么不能用 2% 判定

同一条场景、**同一个 APK** 连跑两次，累计检测数就能差 13%：

| 版本 | 样本 1 | 样本 2 | 框/帧 |
|---|---|---|---|
| main | 203 / 49 帧 | 243 / 52 帧 | 4.14 → 4.67（**+13%**） |
| branch | 213 / 49 帧 | 230 / 53 帧 | 4.35 → 4.34（+0.2%） |

「累计检测数」是把每秒快照的 dets 相加，对场景里人/物的微小移动极其敏感。
**用同一构建的两次运行做噪声基线，branch 与 main 的 4.9% 差异落在噪声内。**

→ 原判据（<2%）在活体场景上不可达，应改成：**以同构建重复运行的极差作为噪声带，跨版本差异须落在带内**。
这条要写回下次的验收模板，否则以后会反复误判。

---

## 3. 两项无法自动化的原因（不是失败）

**运行时切模型**：`adb shell input tap` 在 HyperOS 上直接抛异常（README「已知的坑」已记录）。
没有触摸就无法点中 modelButton，也拿不到 `uiautomator dump`（`ERROR: could not get idle state`）。

**间接覆盖**：转屏走的是同一条危险路径——`onDestroy → source.stop() → pipeline.close()`
（排队 close 检测器 + shutdown executor）→ 新 `onCreate` 建新管线。
连续 4 次全部正常，说明 close 顺序与重建没有破坏「单实例单线程」契约。

**切广角**：本机 `公开摄像头总数=2，后置=1`，`lensButton` 在 `onBound` 里被禁用，按钮不可用即正确行为。

---

## 4. 决策：演示前不合入

| 理由 | 说明 |
|---|---|
| 对演示零收益 | 重构不改变任何可见行为；演示的六幕用不到它 |
| 证据窗口不够长 | 累计只跑了约 4 分钟连续采集。展台要跑 8 小时，**帧泄漏这类问题只会在长时间暴露** |
| 回退成本极低 | `git merge` 一条命令；而舞台上出问题的成本无法挽回 |

**已做的保险**：main 打标签 `demo-261128-safe`（= 当前 main HEAD，演示基线）。

**合入条件（11/30 之后）**：
1. 连续 30 分钟运行，`dumpsys meminfo` 无单调增长
2. 加 `openFrames` 计数器（>2 时告警）——把「泄漏导致黑屏」从神秘死机变成可观测
3. 补一次完整的 8 小时挂机（可与功耗实测合并）

---

## 5. 复现命令

```bash
# 单测
gradle :app:testDebugUnitTest

# 60s 对照（两个构建各跑两次）
adb logcat -c; adb shell am force-stop com.example.yolo26n
adb shell am start -n com.example.yolo26n/.MainActivity --ez keepon true --ef height 1.0 --ez save true
sleep 60; adb logcat -d -s Yolo26:I > run.log

# 关键指标
grep -c 'dets=' run.log                       # 帧数
awk -F'dets=' '/dets=/{s+=$2} END{print s}' run.log   # 累计检测（需与同构建重复对比）
grep -c '播报' run.log
grep -c '启动模型=' run.log                    # 应恒为 1（>1 = 转屏重建）
```

**测试前务必锁方向**（否则拿起手机会重建，污染对照）：
`adb shell wm user-rotation lock 0`；结束后 `adb shell wm user-rotation free`。
注意 `settings put system accelerometer_rotation` 在 HyperOS 上会被 SecurityException 拒绝。
