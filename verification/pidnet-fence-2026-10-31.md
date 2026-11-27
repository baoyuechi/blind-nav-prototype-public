# PIDNet-S 栏杆识别验证（2026-10-31）

模型：`pidnet_s.tflite`（litert-community，MIT，30 MB / 7.6 M 参数 / Cityscapes 19 类 / mIoU 78.8）
输入 `[1,3,1024,1024]` NCHW + ImageNet 归一化，输出 `[1,19,128,128]` logits
脚本：`tools/eval_pidnet_fence.py`；素材：`verification/pidnet/`

---

## 判定：**no-go**

两次真实护栏场景，`fence` 命中 **0.00%**。

| 图 | 实际内容 | fence（下 1/3） | 被判成什么 |
|---|---|---|---|
| `rail_g08_wbeam.jpg` | **绿色波形梁护栏**，占画面中间约 1/3 宽 | **0.00%** | `vegetation 65%`、`building 16%`、`truck 11.1%` |
| `rail_g16_hoarding.jpg` | **COMING SOON 施工围挡 + 下方金属栏杆** | **0.00%** | `truck 62.3%`、`building 22.2%` |
| `neg_g17_bikes.jpg`（对照，无护栏） | 自行车/电动车停放 | 0.00% | `car 40.9%`、`person 36.1%` |
| `a9cc0797`（对照，无护栏） | 夜间路口斑马线 | **4.78%（误报）** | 把路缘/绿化带边缘判成 fence |

**两次漏检 + 一次误报，且方向相反 → 没有任何阈值能分开。**

### 两种失败的具体机理

1. **绿色波形梁护栏 → `vegetation`**
   中国的波形梁护栏常漆成绿色，与周围绿植颜色近似。Cityscapes 的 `fence` 指欧洲路边的金属栅栏/铁艺栏杆（细杆、浅色），
   **域差（domain gap）是结构性的，不是精度问题**。

2. **施工围挡 → `truck`**
   围挡是大面积高饱和色块（本次是蓝白色 COMING SOON 板），形态上更像货车的箱体。Cityscapes 没有 `hoarding`/`billboard` 类。

---

## 方法论警示：预处理敏感度 65 倍（本次最重要的副产品）

同一模型、同一张图，仅换预处理方式：

| 图 | stretch（压扁到 1024×1024） | crop（保持比例中心裁剪） | 倍差 |
|---|---|---|---|
| `neg_g17_bikes`（自行车，无护栏） | **fence 56.53%** ❌ 纯假阳性 | fence 0.87% ✅ | **65×** |
| `rail_g08_wbeam`（真护栏） | fence 5.30% | fence 0.00% | — |

看 `neg_g17_bikes_STRETCH_falsepos.png`：压扁后自行车被判成 `fence`——**变形把细长的车架/车轮变成了"栅栏状"纹理**。

**结论：任何用 2.22:1 横屏截图 + 方形输入模型的评估，结果都不可信。**
本批 18 张全是 1920×864 的手机截图（2.22:1，且带 App UI 叠加），
- stretch 保留内容但引入变形假阳性
- letterbox 补 55% 灰边直接把 CNN 上下文毁掉（整图塌成 `bus 100%`）
- center-crop 不变形但左右各丢 27.5%，两侧护栏被裁

**三条预处理都不可靠 → 这批素材不能用于定量结论。**

---

## 影响：语义分类路线第四次失败

| 尝试 | 结果 |
|---|---|
| COCO 80 | 无 `railing`/`guardrail` 词，护栏→`bench`/`bed` |
| ADE20K 150 | 有 `railing`/`bannister` 词，但给 `bench 2.4%` |
| YOLOE 开放词表 | `guardrail`/`fence`/`railing`/`metal barrier`/`handrail`/`bollard` **6 词全失效** |
| **PIDNet-S (Cityscapes)** | 有 `fence` 类 + MIT + 已验证 GPU 全委托，**两次真护栏 0.00%** |

**四次、四套不同数据体系、四种表示方式，全部失败。** 这条路的证伪已经足够充分，不该再试第五个预训练数据集。

**栏杆只剩两条路**：
1. **自训**（域内数据）——用 Mapillary Vistas（有独立 `Guard Rail`/`Fence`/`Curb` 标注，CC BY-NC-SA）或纯自标 200–400 张做微调
2. **几何**——宽度/高度/横向位置 + 地面接触线，不依赖语义类别

楼梯同理（见 `ade20k-stair-2026-10-31.md` 与 `radiant-forging-einstein-FOWTazeO.md`）。

---

## 局限（如实标注）

1. **真实护栏样本只有 2 张，且都是夜间**（20:31、20:55）。不足以断言"PIDNet 在任何场景都不行"，
   但 `0.00%` 是"完全没看见"而非"精度差一点"，2 张已能定性。
2. 无白天护栏样本。若需补强，应拍**白天**的波形梁护栏、铁艺栏杆、临时铁马各 2 张。
3. 未测 PIDNet 在 Adreno 740 上的实际速度（本次判定在模型能力层就 no-go，无需上机）。
4. 用 `PIL.BILINEAR` resize，未对比 `LANCZOS` 等其他插值对结果的影响。

---

## 复现命令

```bash
cd /Users/Offline/WorkBuddy/2026-10-25-14-36-17
.venv-sem/bin/python tools/eval_pidnet_fence.py \
  verification/pidnet/rail_g08_wbeam.jpg \
  verification/pidnet/rail_g16_hoarding.jpg \
  verification/pidnet/neg_g17_bikes.jpg
```
