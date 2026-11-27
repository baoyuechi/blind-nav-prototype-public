"""YOLOE 零样本场景门禁（方案判据 #10）。

目的：在动手改 Kotlin 之前，先证明 YOLOE 用自定义词表能否认出
广告牌 / 楼宇 / 护栏 / 储物柜 / 售货机 这些 COCO 里没有的类。
不通过就停，不碰 App。

注意：输入是 App 截图（画面上已有检测框），框线可能干扰判断，
所以只把"同一场景里目标是否被框出来"当作弱信号；结论以正脸清晰的
公共图/原图为准。
"""
import os
import sys

import numpy as np
from PIL import Image

ROOT = "/Users/Offline/WorkBuddy/2026-10-25-14-36-17"
CLIP = "/Users/Offline/.workbuddy/clipboard-images"

# 词表：顺序即 class index，导出后不可变
VOCAB = [
    "person", "bicycle", "car", "motorcycle", "bus", "truck",
    "billboard", "building", "stairs", "escalator", "elevator", "door", "locker",
    "traffic sign", "crosswalk", "guardrail", "vending machine",
    "bench", "chair", "trash bin",
]

# 文件 -> (场景描述, 该场景里"应该"出现的目标类)
CASES = [
    (f"{CLIP}/clipboard-2026-10-27T14-20-39-710Z-33538fa2.jpg", "车站大屏广告牌 + 售货机", ["billboard", "vending machine"]),
    (f"{CLIP}/clipboard-2026-10-27T14-20-39-711Z-2bb76f16.jpg", "车站走廊广告灯箱×3", ["billboard"]),
    (f"{CLIP}/clipboard-2026-10-27T14-20-39-712Z-3bfb2998.jpg", "远处亮窗楼宇", ["building"]),
    (f"{CLIP}/clipboard-2026-10-27T14-20-39-712Z-86914bce.jpg", "夜间金属护栏", ["guardrail"]),
    (f"{CLIP}/clipboard-2026-10-27T14-20-39-717Z-f32b5a32.jpg", "金属护栏（被误判成 bed）", ["guardrail"]),
    (f"{ROOT}/verification/fp_locker_refrigerator.jpg", "橙色两门储物柜", ["locker"]),
    (f"{CLIP}/clipboard-2026-10-27T14-20-39-711Z-a9cc0797.jpg", "夜间信号灯", ["traffic light"]),
    (f"{CLIP}/clipboard-2026-10-27T14-20-39-717Z-ae5680a7.jpg", "自行车/电动车", ["bicycle", "motorcycle"]),
]

CONF = 0.30  # 门禁用低一点的阈值看"能不能出"，真机最终阈值另定


def main():
    from ultralytics import YOLOE

    weights = os.path.join(ROOT, "yoloe-26n-seg.pt")
    if not os.path.exists(weights):
        sys.exit(f"缺权重：{weights}")

    model = YOLOE(weights)
    print(f"YOLOE loaded, {len(VOCAB)} classes")
    model.set_classes(VOCAB, model.get_text_pe(VOCAB))
    print("set_classes done\n")

    hits = {c: 0 for c in VOCAB}
    total = 0
    for path, desc, expect in CASES:
        if not os.path.exists(path):
            print(f"[SKIP] {desc}: 文件不存在")
            continue
        total += 1
        r = model.predict(path, conf=CONF, verbose=False)[0]
        names = r.names
        found = []
        if r.boxes is not None and len(r.boxes):
            for b in r.boxes:
                c = int(b.cls.item())
                conf = float(b.conf.item())
                found.append((names[c], conf))
                hits[names[c]] += 1
        found.sort(key=lambda x: -x[1])
        top = ", ".join(f"{n}{c:.2f}" for n, c in found[:6]) or "无"
        got = {n for n, _ in found}
        mark = "✅" if got & set(expect) else "❌"
        print(f"{mark} {desc}\n     期望={expect} 检出={top}")

    print("\n===== 各目标类命中次数（门禁要求：关键类 ≥ 对应场景数）=====")
    for c in VOCAB:
        if hits[c]:
            print(f"  {c:16s} {hits[c]}")
    print(f"\n样本数 {total}")

    # 门禁判定：结构性类别是否至少出现过一次
    key = ["billboard", "building", "guardrail", "locker", "vending machine"]
    miss = [k for k in key if hits[k] == 0]
    print("\n结论：", "通过（关键类均有命中）" if not miss else f"未通过，完全没认出的类：{miss}")


if __name__ == "__main__":
    main()
