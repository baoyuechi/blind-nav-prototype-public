# 超广角可访问性实测（2026-11-24，小米 13）

> 结论先行：**超广角可以拿到，而且是 HAL 真换流，不是"接受参数但偷偷用主摄"。**
> 视场 74.1° → 99.4°，同场景检测数 2.7 → 4.0，fps 不变。
> 代价：边缘桶形畸变未建模，大角度处的横向偏移会有偏差；换机型不一定成立。

## 一、起点：硬件有，公开 API 没有

`dumpsys media.camera` 里 HAL 有 11 个 camera device。按 `f/sensor` 反算视场角：

| HAL id | f (mm) | 传感器 (mm) | HFOV | 35mm 等效 | 判定 |
|---|---|---|---|---|---|
| 0 / 3 / 5 / 6 | 5.43 | 8.192×6.144 | 74.1° | ≈24 mm | 主摄 |
| **2** | **1.906** | 4.498×3.378 | **99.4°** | **≈15 mm** | **超广角** |
| 1 / 7 / 8 | 2.83 | 4.583×3.437 | 78.0° | ≈21 mm | 另一颗广角（非超广） |
| 4 | 7.06 | 3.856×2.912 | 30.5° | ≈63 mm | 长焦 |

但 `ProcessCameraProvider.availableCameraInfos` 只有 **1 个后摄**（主摄）。
厂商对第三方只暴露逻辑相机，超广/长焦不在 `getCameraIdList()` 里。

**关键线索**：逻辑相机的 `android.logicalMultiCamera.physicalIds = [2, 3]`
—— 它自己就是「超广 + 主摄」的组合，物理子相机的 id 是公开写在特征里的。

> 顺带纠正：最初按"f 最小就是超广"猜成了 id 1（2.83 mm）。按视场角算，
> id 1 只有 78°，**真正的超广是 id 2（1.906 mm / 99.4°）**。
> 用焦距排序会挑错，必须用 `f` 和 `sensor` 一起算视场角。

## 二、做法

三处改动，全部走 `--es physical <id>` 开关，默认路径不变：

1. `SourceConfig.physicalCameraId: String?`
2. `Camera2Interop.Extender(builder).setPhysicalCameraId(id)` —— 预览与分析两个 use case 都要加
3. **内参必须从物理相机读**：`CameraManager.getCameraCharacteristics(id)` 取
   `LENS_INFO_AVAILABLE_FOCAL_LENGTHS` 与 `SENSOR_INFO_PHYSICAL_SIZE`。
   若沿用 `CameraInfo`（逻辑相机），fx 仍是 424，而实际是 271 ——
   **所有距离会变成 1.56 倍，且不报任何错**。

## 三、证据：HAL 真换流了

运行中 `dumpsys media.camera`：

```
android.logicalMultiCamera.activePhysicalId = 2
Latest received frame for physical camera 2
Physical camera id: 2
```

画面侧（同一机位、同一场景）：

| | 门洞宽度 | 可见内容 |
|---|---|---|
| 默认（74°） | ≈120 px | 右侧只剩衣柜边缘 |
| physical=2（99°） | ≈85 px | 多出右墙吊灯饰物、更多天花板、画面底部椅子 |

宽度比 1.41–1.56，与 `fx 424 → 271` 的预期（1.56）一致。

## 四、收益与代价

| | 平均 dets | fps | infer |
|---|---|---|---|
| 默认 74° | 2.7 | 5.1 | 89 ms |
| 超广 99° | **4.0** | 5.1 | 95 ms |

- **收益**：同场景多抓 43% 的目标；视场接近 biped 的 170° 的一半以上，是这个项目最大的硬件短板
- **代价 1（未解决）**：超广的桶形畸变没有建模。针孔反投影在画面边缘会偏，
  横向偏移在大角度处可能差几十厘米。要修得加畸变系数（`LENS_DISTORTION`）并改写 `GroundProjection`
- **代价 2**：远处物体像素更少，`640` 输入下同一目标可能掉到检测下限以下
- **代价 3**：换机型不保证。物理 id 是厂商内部的，iQOO 上未测

## 五、现在的状态

- 代码已落地，开关 `--es physical 2`，默认行为完全不变
- 演示（11/28）**不启用**：这是新能力，未经多场景验证，且畸变未建模
- 下一步（若要用）：① iQOO 上试同一套 id；② 加畸变模型后重测横向精度；③ 评估"超广 + 主摄"双流

## 六、复现

```bash
adb shell am start -n com.example.yolo26n/.MainActivity \
  --ez keepon true --ef height 1.35 --es physical 2
adb shell dumpsys media.camera | grep -i activePhysicalId   # 应显示 2
```
