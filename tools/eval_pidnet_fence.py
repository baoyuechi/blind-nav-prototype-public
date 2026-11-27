"""PIDNet-S (Cityscapes 19 类) 栏杆识别验证。

目的：回答「栏杆到底能不能识别」——这是 COCO / ADE20K / YOLOE 三次失败的那个问题。
PIDNet-S 是唯一含独立 `fence` 类、且 MIT 许可、且已有 GPU 全委托 LiteRT 版本的候选。

只读评估，不改工程。输出：逐图类别占比 + 着色叠加图（存 verification/pidnet/）。

判据（写进 README 的口径）：
  护栏图  下方 1/3 区域 fence 占比 ≥ 5%   → 栏杆可识别
  对照组  下方 1/3 区域 fence 占比 < 2%   → 不是万能筐
  对比度  ≥ 2.5×
"""
import os
import sys

import numpy as np
from PIL import Image

ROOT = "/Users/Offline/WorkBuddy/2026-10-25-14-36-17"
OUT = os.path.join(ROOT, "verification", "pidnet")
MODEL = os.path.join(ROOT, "pidnet_s.tflite")

# Cityscapes 19 类，索引即模型输出通道序（来自模型卡）
CLASSES = ["road", "sidewalk", "building", "wall", "fence", "pole",
           "traffic light", "traffic sign", "vegetation", "terrain", "sky",
           "person", "rider", "car", "truck", "bus", "train",
           "motorcycle", "bicycle"]
FENCE, WALL, POLE = 4, 3, 5

MEAN = np.array([0.485, 0.456, 0.406], dtype=np.float32)
STD = np.array([0.229, 0.224, 0.225], dtype=np.float32)
SIZE = 1024

# 调色板（Cityscapes 官方 19 类配色）
PALETTE = np.array([
    (128, 64, 128), (244, 35, 232), (70, 70, 70), (102, 102, 156),
    (190, 153, 153), (153, 153, 153), (250, 170, 30), (220, 220, 0),
    (107, 142, 35), (152, 251, 152), (70, 130, 180), (220, 20, 60),
    (255, 0, 0), (0, 0, 142), (0, 0, 70), (0, 60, 100),
    (0, 80, 100), (0, 0, 230), (119, 11, 32),
], dtype=np.uint8)


def preprocess(path):
    """保持宽高比缩放 + 中心裁剪到 SIZE×SIZE（不 stretch、不 pad 灰边）。

    两次失败的预处理都记录在此，避免再走回头路：
    - stretch（1920×864 → 1024×1024）：横向压扁 2.2 倍，画面里的细长杆件变形，
      实测产生大面积假阳性（fence 高达 69%）。
    - letterbox（缩到 1024×461 再上下补灰）：灰边占 55% 面积，
      CNN 全局上下文被毁，整图塌成单类（bus 100%）。

    中心裁剪对「盲人辅助」是合理的：关心的是正前方路面，
    左右各裁掉 27.5% 不影响前方障碍判断。
    """
    im0 = Image.open(path).convert("RGB")
    w, h = im0.size
    scale = SIZE / min(w, h)
    nw, nh = max(SIZE, round(w * scale)), max(SIZE, round(h * scale))
    im = im0.resize((nw, nh), Image.BILINEAR)

    ox, oy = (nw - SIZE) // 2, (nh - SIZE) // 2
    canvas = im.crop((ox, oy, ox + SIZE, oy + SIZE))

    x = np.asarray(canvas, dtype=np.float32) / 255.0
    x = (x - MEAN) / STD
    x = np.ascontiguousarray(x.transpose(2, 0, 1)[None])  # [1,3,H,W] NCHW

    valid = np.ones((SIZE // 8, SIZE // 8), dtype=bool)
    return x, valid, canvas


def ratio_of(labels, cid):
    return float((labels == cid).mean())


def main():
    from ai_edge_litert.interpreter import Interpreter

    paths = sys.argv[1:]
    if not paths:
        sys.exit("用法: eval_pidnet_fence.py <img1> [img2 ...]")
    if not os.path.exists(MODEL):
        sys.exit(f"缺模型 {MODEL}")

    os.makedirs(OUT, exist_ok=True)
    it = Interpreter(model_path=MODEL)
    it.allocate_tensors()
    ind = it.get_input_details()[0]
    outd = it.get_output_details()[0]
    print(f"输入 {ind['shape'].tolist()} {ind['dtype'].__name__}")
    print(f"输出 {outd['shape'].tolist()} {outd['dtype'].__name__}")
    print("类序:", ", ".join(f"{i}:{c}" for i, c in enumerate(CLASSES)))
    print()

    rows = []
    for p in paths:
        if not os.path.exists(p):
            print(f"[SKIP] {p}")
            continue
        x, valid, canvas = preprocess(p)
        it.set_tensor(ind["index"], x)
        it.invoke()
        logits = it.get_tensor(outd["index"])[0]          # [19,128,128]
        labels = logits.argmax(axis=0)                    # [128,128]
        h, w = labels.shape
        # 只在有效区域内统计（排除 letterbox 灰边）
        lows = int(h * 2 / 3)
        low_mask = valid[lows:, :]
        low = labels[lows:, :][low_mask]
        allv = labels[valid]

        full_f = float((allv == FENCE).mean())
        low_f = float((low == FENCE).mean())
        low_w = float((low == WALL).mean())
        low_p = float((low == POLE).mean())

        # 全图 top5（仅有效区）
        ids, cnt = np.unique(allv, return_counts=True)
        order = np.argsort(-cnt)[:5]
        top = ", ".join(f"{CLASSES[int(ids[k])]} {cnt[k]/allv.size*100:.1f}%" for k in order)

        print(f"— {os.path.basename(p)}")
        print(f"    全图 top5 : {top}")
        print(f"    下方1/3   : fence {low_f*100:5.2f}% | wall {low_w*100:5.2f}% | pole {low_p*100:5.2f}%")
        print(f"    全图fence : {full_f*100:5.2f}%")

        # 着色叠加（输出 letterbox 画布，保留灰边，避免二次变形）
        color = PALETTE[labels]
        color_im = Image.fromarray(color).resize((SIZE, SIZE), Image.NEAREST)
        blend = Image.blend(canvas, color_im, 0.55)
        # pad 区域还原成灰，不让颜色误导判读
        blend.paste(canvas, mask=Image.fromarray(((~valid) * 255).astype(np.uint8))
                    .resize((SIZE, SIZE), Image.NEAREST))
        dst = os.path.join(OUT, os.path.splitext(os.path.basename(p))[0] + "_pidnet.png")
        blend.save(dst)
        print(f"    叠加图 -> {dst}")
        print()

        rows.append((os.path.basename(p), low_f, low_w, low_p))

    # 汇总
    if rows:
        print("=" * 72)
        print(f"{'图':<44}{'下1/3 fence':>12}{'wall':>8}{'pole':>8}")
        for name, f, w_, p_ in rows:
            print(f"{name[:42]:<44}{f*100:>11.2f}%{w_*100:>7.2f}%{p_*100:>7.2f}%")


if __name__ == "__main__":
    main()
