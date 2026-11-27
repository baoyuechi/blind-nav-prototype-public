"""ADE20K 语义分割离线评估。

目的：在动 App 之前，先回答两个问题
1) yolo26n-sem-ade20k 在真实场景里到底能分割出什么
2) 我们关心的那几类（stairs / escalator / railing / sidewalk / building）出现频率如何

只读，不改工程文件。输出：每张图的类别占比 + 着色叠加图（存 verification/ade20k/）。
"""
import os
import sys

import numpy as np
from PIL import Image

ROOT = "/Users/Offline/WorkBuddy/2026-10-25-14-36-17"
OUT = os.path.join(ROOT, "verification", "ade20k")

# 关心的类别（ADE20K 的类名精确匹配）
TARGET = ["stairs", "stairway", "step", "escalator", "sidewalk", "railing",
          "bannister", "building", "road", "path", "streetlight", "signboard",
          "poster", "person", "car", "tree", "sky", "wall", "floor", "ceiling",
          "door", "cabinet", "bench", "screen", "monitor", "television receiver"]

IMAGES = [
    # 干净街景（ultralytics 官方示例，无任何叠加框）
    "/tmp/ade20k_bus.jpg",
    "/tmp/ade20k_zidane.jpg",
    # 真机场景（App 截图，带细框，仅作室内参考）
    f"{ROOT}/verification/gpu_ab_26s_cpu.png",
    f"{ROOT}/verification/cmp_locker_26n_zero.jpg",
    f"{ROOT}/verification/fp_posters_keyboard_book.jpg",
]


def palette(n=256):
    rs = np.random.RandomState(42)
    p = rs.randint(40, 230, size=(n, 3), dtype=np.uint8)
    p[0] = (40, 40, 40)
    return p


def main():
    from ultralytics import YOLO

    os.makedirs(OUT, exist_ok=True)
    w = os.path.join(ROOT, "yolo26n-sem-ade20k.pt")
    if not os.path.exists(w):
        sys.exit(f"缺权重 {w}")

    paths = sys.argv[1:] or IMAGES
    model = YOLO(w)
    names = model.names
    n_cls = len(names)
    print(f"model loaded: {n_cls} classes, imgsz={model.overrides.get('imgsz', 640)}")

    # 目标类是否都在词表里
    present = {t: [i for i, nm in names.items() if nm == t] for t in TARGET}
    missing = [t for t, v in present.items() if not v]
    print("词表缺失：", missing if missing else "无（全部存在）")

    pal = palette(max(256, n_cls))
    for path in paths:
        if not os.path.exists(path):
            print(f"[SKIP] {path}")
            continue
        r = model.predict(path, imgsz=640, verbose=False)[0]
        cm = r.semantic_mask.data.cpu().numpy() if hasattr(r.semantic_mask.data, "cpu") else np.asarray(r.semantic_mask.data)
        total = cm.size
        ids, counts = np.unique(cm, return_counts=True)
        order = np.argsort(-counts)

        print(f"\n— {os.path.basename(path)}  ({cm.shape[0]}x{cm.shape[1]})")
        shown = 0
        for k in order:
            cid, cnt = int(ids[k]), int(counts[k])
            ratio = cnt / total
            if ratio < 0.01:
                break
            print(f"    {names.get(cid, cid):<22}{ratio*100:5.1f}%")
            shown += 1
            if shown >= 8:
                break

        # 只报我们关心的类
        hits = {names.get(int(i), i): c / total for i, c in zip(ids, counts) if names.get(int(i), "") in TARGET}
        if hits:
            s = ", ".join(f"{k} {v*100:.1f}%" for k, v in sorted(hits.items(), key=lambda x: -x[1]))
            print(f"    目标类：{s}")

        # 着色叠加
        img = Image.open(path).convert("RGB")
        if cm.shape != (img.height, img.width):
            img = img.resize((cm.shape[1], cm.shape[0]), Image.BILINEAR)
        base = np.asarray(img).astype(np.float32)
        color = pal[np.clip(cm, 0, len(pal) - 1)].astype(np.float32)
        blend = (base * 0.45 + color * 0.55).astype(np.uint8)
        dst = os.path.join(OUT, os.path.splitext(os.path.basename(path))[0] + "_mask.png")
        Image.fromarray(blend).save(dst)
        print(f"    叠加图 -> {dst}")


if __name__ == "__main__":
    main()
