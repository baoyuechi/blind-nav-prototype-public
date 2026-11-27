# 耳平面校准 · 验证报告

> 日期：2026-11-15
> 工作区：`/Users/Offline/WorkBuddy/2026-10-25-14-36-17`
> 对应计划：`~/.workbuddy/plans/cosmic-aurora-lovelace-J34wvx3q.md`
> 范围：macOS 离线数值 + 静态代码审查。**不含主观听感结论，不含 Android 真机。**

---

## 0. 结论摘要

| 项 | 结果 |
|---|---|
| 默认参数零行为变化 | ✅ 三组静态方向 WAV 与改动前 **逐字节相同**（SHA256 见 §2） |
| SDK 自检 | ✅ **19/19**（原 13 条 + 新增 6 条仰角策略断言） |
| 耳平面锁定 | ✅ 四种不同输入仰角（−45/−12/0/+45/+80）输出**完全一致** |
| 偏置生效 | ✅ `ringEl` 精确命中目标测量环，量化误差 ≤5° |
| 下半球钳位 | ✅ 已从「静默」变为**显式告警**（`elevationRangeDeg()` + probe FAIL） |
| 交叉淡入 | ✅ 从约 1 个采样修复为 20 ms（代码层确认，见 §5） |
| 左右定位未受损 | ✅ el=0 时 ILD ±11.78 dB / ITD ±0.729 ms，与改动前一致 |
| DF 均衡 | ⚠️ 可用，但实测**代价是 ILD 从 11.78 降到 6.70 dB** → 默认关闭 |
| SADIE II 实数据 | ❌ **未完成**：本机代理拦截 zenodo.org（CONNECT 502），脚本与文档已就绪 |

---

## 1. 问题定性（代码层已排除「引擎把声音抬高」）

逐层核对，全部否定：

| 层 | 位置 | 结论 |
|---|---|---|
| API 默认值 | `hrtf-engine/include/hrtf/types.h:18` | `elevationDeg = 0` |
| 坐标数学 | `src/core/math.cpp:58` | 仅 `clamp(±90)`，无偏移 |
| 导出脚本 | `tools/export_hrtf_table.py:97-102` | 只有 `sin(el)`，无旋转/偏移 |
| HRIR 表本身 | `dirs` 的 el=0 环 | `y` 严格 = 0 |
| 雷达拖拽 | `hrtf-live/web/index.html` `pointerToPos()` | 只改 az/dist，不碰 el |
| Android | `MainActivity.kt:61` | `el = progress − 90`，直通 JNI |

数据侧也自证清白：`el=0` 的耳廓陷波落在 8.18 kHz，`el=+20` 抬到 9.49 kHz，阶梯单调 —— 说明表的仰角轴是准的。

**因此「偏高/偏低」来自非个体化 HRTF 的固有仰角偏差，且随人不同。** 文献里这叫
「水平面激励被感知为仰角升高」，是通用 HRTF 的经典混淆。解法只有两条：换一套更贴耳的数据
（降低平均值），或每人校准（消掉个体差）。

---

## 2. 零行为门禁（最硬的一条）

改动前后各渲染三组静态方向（`--backend direct --source pink --seconds 2`），逐字节比对：

| 用例 | SHA256 | 结果 |
|---|---|---|
| az=0, el=0 | `42f1085ca6cc886ef8923b8e2529f1261ab7c8bb35bb47b25b065ae00c052300` | ✅ 相同 |
| az=90, el=0 | `7150a9ad93b993d235253b2065a668c87de8d97384065d632aca8e9fb6ce5e7e` | ✅ 相同 |
| az=0, el=30 | `3166e60344c1ee11ea0e8c99238b61c19c83f4f421a43f12370995b7b7a99d9b` | ✅ 相同 |

导出脚本同样验证：默认参数重跑 `export_hrtf_table.py`，
输出与仓库内 `hrtf_table.bin` **逐字节相同**
（`160588d8d9190f8019bf213bb0945db6ea56981ca349c3ae89bdd9f82132ca57`）。

> 注意：`--orbit` / `--sweep` 的输出**不纳入**字节门禁 —— 修好交叉淡入后它们必然变化。
> 静态方向下 `prevIdx_ = -1`、淡入从不启用，所以静态文件仍然逐字节一致。这个拆分是刻意的。

---

## 3. 锁定的有效性

固定 `--lock --bias -12`，改变输入仰角：

| 输入 el | 渲染 el | 命中索引 | ringEl | ringErr | RMS_L / RMS_R | N1 |
|---:|---:|---:|---:|---:|---|---:|
| −45° | −12° | 188 | −10° | 2.0° | 0.174318 / 0.174318 | 7242 Hz |
| 0° | −12° | 188 | −10° | 2.0° | 0.174318 / 0.174318 | 7242 Hz |
| +45° | −12° | 188 | −10° | 2.0° | 0.174318 / 0.174318 | 7242 Hz |
| +80° | −12° | 188 | −10° | 2.0° | 0.174318 / 0.174318 | 7242 Hz |

四组输出**位级相同**。锁定后源仰角被完全忽略，只剩 bias 决定渲染仰角。

`ringErr = 2°` 是最近邻量化误差（表是 10° 网格，−12° 落到 −10° 环），属正常。

---

## 4. 仰角谱指标与独立性交叉验证

本工具新增的 `N1`（耳廓陷波中心）与另一路独立的离线分析（直接读 SOFA 做 FFT，
不经过引擎）对比：

| 仰角 | 本工具 N1（引擎渲染后） | 独立离线分析（直接读 SOFA） | 差异 |
|---:|---:|---:|---:|
| −10° | 7242 Hz | 7300 Hz | 0.8% |
| 0° | 8180 Hz | 8190 Hz | 0.1% |
| +10° | 9023 Hz | 8990 Hz | 0.4% |
| +20° | 9492 Hz | 9450 Hz | 0.4% |
| +40° | 11063 Hz | 10750 Hz | 2.9% |

两条完全独立的链路给出同一组数值 —— 既证明工具没编，也证明**引擎渲染的确实是目标方向的 HRIR**
（即计划里「矩阵 4：音频确实是该环的 HRIR」）。

### 仰角扫描全表（az=0，`--el-sweep 10 --el-from -20 --el-to 30`）

| el 请求 | el 渲染 | ringEl | H (dB) | N1 (Hz) |
|---:|---:|---:|---:|---:|
| −20 | −20 | −20 | −12.10 | 6680 |
| −10 | −10 | −10 | −14.21 | 7242 |
| 0 | 0 | 0 | −14.69 | 8180 |
| +10 | +10 | +10 | −13.02 | 9023 |
| +20 | +20 | +20 | −10.72 | 9492 |
| +30 | +30 | +30 | −9.17 | 10102 |

**N1 在 el ≥ −10 严格单调**；H 在 −10 与 0 之间有 0.5 dB 起伏，只作辅证。

---

## 5. 两个确定性缺陷的修复

### 5.1 交叉淡入失效（`sofa_direct_renderer.cpp:120`）

原代码：

```cpp
const float step = n / std::max(1.0f, 0.008f * sampleRate_);  // 8 ms
const float w = std::min(1.0f, fade_ + step * i);            // i 是「每采样」
```

`step` 是「每块」量（512/384 = 1.333），却被当成每采样增量 → 第 1 个采样就到权重 1，
**所谓 8 ms 淡入实际只有约 0.02 ms**。换仰角环等于硬切。

改为 `step = 1/(0.020*sr)`（20 ms），并加了注释说明为什么是这个量纲。
影响：`--orbit` / 动态拖拽的输出会变化（变平滑），静态方向不受影响（见 §2 门禁拆分）。

### 5.2 下半球静默钳位

表只覆盖 −40°…+90°。请求 −60° 时最近邻返回 −40° 的 HRIR，**引擎仍返回 `Ok`**。

修复不是"凭空造出下半球"（那需要真实测量数据），而是**让它无法被忽视**：

- `Renderer::elevationRangeDeg()` 虚拟接口（默认 `{-90,90}`，`kSofaDirect` 返回真实范围）
- `BinauralEngine::elevationRangeDeg()` 公共查询
- probe：`--printdir` 打印范围 + `⚠️` 告警，`ringErr > 5.5°` 额外标注
- live / Android：状态栏显示「后端仰角覆盖」并在越界时红字告警

实测证据（`--lock --bias −40` vs `−60`）：

| bias | 渲染 el | ringEl | ringErr | WAV SHA256（前 16 位） |
|---:|---:|---:|---:|---|
| −40 | −40° | −40° | 0.0° | `8237b993d399d755` |
| −60 | −60° | −40° | **20°** | `8237b993d399d755` ← **完全相同** |

两个不同的请求产生**同一个音频**，这正是"静默钳位"的铁证；现在诊断行会直接标出来。

---

## 6. 偏置不破坏左右定位

| 条件 | az=−90 ILD / ITD | az=0 ILD / ITD | az=+90 ILD / ITD |
|---|---|---|---|
| el=0（默认） | −11.78 dB / −0.729 ms | 0 dB / 0 ms | +11.78 dB / +0.729 ms |
| el=20 | −9.40 dB / −0.625 ms | 0 dB / 0 ms | +9.40 dB / +0.625 ms |

左右严格对称、符号正确。el=20 时 ILD 幅值按 `cos` 趋势收缩 —— 这是**物理正确**的
（声源偏离水平面后头部遮挡的横向投影变小），不是回归。

---

## 7. 数据集侧：DF 均衡的实测代价（重要）

`--df-eq` 已实现（最小相位公共滤波器，128 tap，1 kHz 基准，±12 dB 限幅）。
在 MIT KEMAR 表上实测：

| 条件 | az=+90 ILD | ITD |
|---|---:|---:|
| 原始表 | **+11.78 dB** | +0.708 ms |
| `--df-eq` | **+6.70 dB** | +0.729 ms |

**DF 均衡把 ILD 削掉了 5.1 dB。** 原因清楚：它把 2–4 kHz 压低（该段 DF 平均高出 1 kHz
达 +13.7 dB），而头部遮蔽最强的正是这一段。

结论：**默认不要加 `--df-eq`。** 左右定位是本项目当前唯一可靠的线索（交接文档记录
ILD 曲线 "−17.4…+17.4 dB，左右定位原本就是对的"），不值得为音色平坦去换。

`--tilt` 单独作用（应只改 H、不改方向）：

| tilt | H (dB) | N1 |
|---:|---:|---:|
| 0 dB | −14.69 | 8180 Hz |
| +6 dB | −12.59 | 8414 Hz |
| −6 dB | −16.11 | 8109 Hz |

H 单调变化、方向未变 —— 这正是计划风险 #2「谱代理被 EQ 欺骗」的实证。**H 永远不能单独
作为「方向正确」的证据，必须与 `ringEl` 联读。**

---

## 8. 已知限制（不要过度宣称）

1. **N1 在下半球不单调。** 实测 `bias=−20` 给 6680 Hz，而 `bias=−30` 反而给 10945 Hz。
   与独立离线分析一致：本数据集在 el≈−20…−30 存在两个竞争陷波（10.01 / 11.07 / 11.29 kHz），
   检测器会在其间跳。**判断"偏低"方向请只看 `ringEl`。**
2. **表只有 10° 仰角网格**，最近邻量化误差最大 5°。标量 bias 的目标是消掉系统性偏移，
   残余落在量化噪声内即可。
3. **所有结论都是离线数值，不是主观听感。** 「听起来在耳平面」只能靠人耳 A/B（矩阵 #9）。
4. **Android 未装机。** 只做了编译 + `nm` 静态确认 JNI 符号
   （`nativeSetCalibration` / `nativeGetCalibration` 已编入 `libhrtf_jni.so`）。
5. **SADIE II 未接入。** 本机代理拦截 zenodo.org（`CONNECT tunnel failed, response 502`），
   直连亦不可达。`fetch_sadie.sh` 与导出命令已就绪，见 §9。
6. 本次未处理「音色主观质量」（用户已有自己的方案，交接文档 §9.2-6 明确本轮不动）。

---

## 9. 复现命令

```bash
cd /Users/Offline/WorkBuddy/2026-10-25-14-36-17
cmake --build hrtf-probe/build -j6
cmake --build hrtf-live/build -j6

# 自检（19 条）
./hrtf-probe/build/hrtf_probe --selftest

# 零行为门禁
./hrtf-probe/build/hrtf_probe --backend direct --source pink --seconds 2 \
  --az 0 --el 0 --out /tmp/a0.wav
shasum -a 256 /tmp/a0.wav   # 应为 42f1085c...

# 锁定验证：四种输入仰角应给出完全相同的结果
for el in -45 0 45 80; do
  ./hrtf-probe/build/hrtf_probe --backend direct --source white --seconds 1 \
    --az 0 --el $el --lock --bias -12 --printdir --out /tmp/lk_$el.wav
done
shasum -a 256 /tmp/lk_*.wav    # 四个哈希应完全一致

# 仰角扫描
./hrtf-probe/build/hrtf_probe --backend direct --source white --seconds 2 \
  --az 0 --el-sweep 10 --el-from -20 --el-to 30 --outdir /tmp/elsweep

# 越界钳位告警
./hrtf-probe/build/hrtf_probe --backend direct --source white --seconds 1 \
  --az 0 --el 0 --lock --bias -60 --printdir --out /tmp/clamp.wav

# SADIE II（需先能访问 zenodo）
bash hrtf-engine/tools/fetch_sadie.sh
.venv-sem/bin/python hrtf-engine/tools/export_hrtf_table.py \
  --input hrtf-engine/data/sadie/D1_HRIR_SOFA.sofa \
  --output hrtfdemo/src/main/assets/hrtf_table_sadie_d1.bin \
  --strip-delay --rings 45
```

---

## 10. 仍需用户完成

1. **戴耳机跑一次三点校准**（live 或 Android）：az=0 / +90 / −90，各调一次 bias，
   记录 `bias_median` 与 `spread`。`spread > 5°` 说明标量 bias 不够，需要 v2 的方位相关偏置。
2. **收集 5–8 位受试者的校准值**，看分布是双峰（真是逐个分裂）还是单峰偏一侧
   （可以定出厂默认）。
3. **主观 A/B**：确认「头顶感」是否消失、外化感是否改善。
4. **Android 真机**：插手机安装 APK，验证 Oboe 输出与校准持久化。
5. **SADIE II**：在能访问 zenodo 的网络里跑 `fetch_sadie.sh`，然后 A/B 两套表。
