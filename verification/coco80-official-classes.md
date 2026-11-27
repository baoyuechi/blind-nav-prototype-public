# YOLO26 到底标定了哪些类？

来源：
- **COCO 80 类**：Ultralytics 官方 `ultralytics/cfg/datasets/coco.yaml`（YOLO26 检测权重的训练类别表），
  经 https://docs.ultralytics.com/datasets/detect/coco/ 核对
- **ADE20K 150 类**：`ultralytics/cfg/datasets/ade20k.yaml` + HuggingFace `pictograph/ade-20k`
- **Cityscapes 19 类**：Cityscapes 官方定义

YOLO26 检测模型 = COCO 80 类，**全部 80 个，一个不多一个不少**。

## COCO 80 类完整清单（原文顺序 + id）

| id | 名称 | id | 名称 | id | 名称 | id | 名称 |
|---|---|---|---|---|---|---|---|
| 0 | person | 20 | elephant | 40 | wine glass | 60 | dining table |
| 1 | bicycle | 21 | bear | 41 | cup | 61 | toilet |
| 2 | car | 22 | zebra | 42 | fork | 62 | tv |
| 3 | motorcycle | 23 | giraffe | 43 | knife | 63 | laptop |
| 4 | airplane | 24 | backpack | 44 | spoon | 64 | mouse |
| 5 | bus | 25 | umbrella | 45 | bowl | 65 | remote |
| 6 | train | 26 | handbag | 46 | banana | 66 | keyboard |
| 7 | truck | 27 | tie | 47 | apple | 67 | cell phone |
| 8 | boat | 28 | suitcase | 48 | sandwich | 68 | microwave |
| 9 | traffic light | 29 | frisbee | 49 | orange | 69 | oven |
| 10 | fire hydrant | 30 | skis | 50 | broccoli | 70 | toaster |
| 11 | stop sign | 31 | snowboard | 51 | carrot | 71 | sink |
| 12 | parking meter | 32 | sports ball | 52 | hot dog | 72 | refrigerator |
| 13 | bench | 33 | kite | 53 | pizza | 73 | book |
| 14 | bird | 34 | baseball bat | 54 | donut | 74 | clock |
| 15 | cat | 35 | baseball glove | 55 | cake | 75 | vase |
| 16 | dog | 36 | skateboard | 56 | chair | 76 | scissors |
| 17 | horse | 37 | surfboard | 57 | couch | 77 | teddy bear |
| 18 | sheep | 38 | tennis racket | 58 | potted plant | 78 | hair drier |
| 19 | cow | 39 | bottle | 59 | bed | 79 | toothbrush |

## 按大类归并

| 分类 | 数量 | 类别 |
|---|---|---|
| 人 | 1 | person |
| 车/船/飞机 | 8 | bicycle car motorcycle airplane bus train truck boat |
| 街道设施 | 5 | traffic light fire hydrant stop sign parking meter bench |
| 动物 | 10 | bird cat dog horse sheep cow elephant bear zebra giraffe |
| 随身物 | 5 | backpack umbrella handbag tie suitcase |
| 运动器材 | 10 | frisbee skis snowboard sports ball kite baseball bat glove skateboard surfboard tennis racket |
| 餐具 | 7 | bottle wine glass cup fork knife spoon bowl |
| 食物 | 10 | banana apple sandwich orange broccoli carrot hot dog pizza donut cake |
| 家具/卫浴 | 6 | chair couch potted plant bed dining table toilet |
| 电子 | 6 | tv laptop mouse remote keyboard cell phone |
| 家电 | 5 | microwave oven toaster sink refrigerator |
| 杂项 | 7 | book clock vase scissors teddy bear hair drier toothbrush |

## 你要的四类，在哪都不在 COCO 里

| 需求 | COCO 80 | ADE20K 150 | Cityscapes 19 |
|---|---|---|---|
| 人行横道 crosswalk | ❌ | ❌（有 `sidewalk` 人行道、`path` 小径，**没有**斑马线） | ❌（有 `sidewalk`） |
| 楼梯 stairs | ❌ | ✅ `stairs`(53)、`stairway`(59)、`step`(121) | ❌ |
| 手扶梯 escalator | ❌ | ✅ `escalator`(96) | ❌ |
| 电梯 elevator | ❌ | ❌（ADE20K 也没有） | ❌ |

**关键结论：这四类里三个在 ADE20K 有，一个（电梯/人行横道）在任何主流数据集都没有。**

## 还有一批"背景类"根本不在检测体系里

COCO 80 全是**可数的物体（things）**，没有任何**场景/结构类（stuff）**：

`building` `road` `sidewalk` `sky` `wall` `floor` `tree` `grass` `window` `door` —— 这些一个都没有。

这直接解释了实测里的两个误报：
- 远处**亮窗楼宇** → `airplane`：因为 `building` 不在表里，而"横向大块 + 一排亮窗"最像飞机舷窗
- **广告牌** → `tv`：因为 `billboard` 不在表里，而"大面积发光矩形"最像电视

模型不是瞎猜，是**用有限的词描述无限的世界**——词汇表里没有的词，只能拿最近的顶替。

## 想要楼梯/扶梯，官方有现成链路

`ade20k.yaml` 官方示例直接给了这条：

```
yolo semantic train data=ade20k.yaml model=yolo26n-sem-ade20k.pt
```

即 YOLO26 的**语义分割**头可以在 ADE20K 150 类上跑，能给出 `stairs` / `stairway` / `escalator` /
`step` / `sidewalk` / `railing` / `streetlight` 这些。

代价要说清楚：
1. 输出是**像素掩码**，不是检测框 —— Overlay、NMS、坐标映射那套全部要改
2. 它回答的是"这块像素属于什么"，不是"这里有一个 X 物体"
3. **电梯和人行横道还是没有**，别指望换个数据集就全解决

> 注：`yolo26n-sem-ade20k.pt` 这个命名出自官方 yaml 的示例行，实际权重是否已发布可直接下载，
> 需要现场 `YOLO("yolo26n-sem-ade20k.pt")` 试一次确认。
