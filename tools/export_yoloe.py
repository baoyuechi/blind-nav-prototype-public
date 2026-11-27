"""导出 YOLOE-26n 为 LiteRT（detect-only），供 Android 端使用。

关键决策（见方案）：
1. 走 detect-only：`YOLOE("yoloe-26n.yaml").load(seg权重)` 去掉 mask 分支，
   输出仍是 [1, 4+nc, N]，现有 Kotlin 解码器一行不用改。
2. 不加 nms= 参数（LiteRT 行不支持，加了会变 end2end [1,300,6]，解码器不兼容）。
3. quantize="w8a32" = int8 权重 + FP32 激活 → 输入输出仍是 float32。
4. 三档 imgsz：384 保底 / 480 默认 / 640 只验证精度上限。

跑完会生成：
  models/yoloe26n-det-<imgsz>[-w8a32].tflite
  models/yoloe26n-det-<imgsz>[-w8a32].names.txt   ← Kotlin 词表的唯一真相，照抄不要手打
"""
import os
import sys

ROOT = "/Users/Offline/WorkBuddy/2026-10-25-14-36-17"
MODELS = os.path.join(ROOT, "models")

VOCAB = [
    "person", "bicycle", "car", "motorcycle", "bus", "truck",
    "billboard", "building", "stairs", "escalator", "elevator", "door", "locker",
    "traffic sign", "crosswalk", "guardrail", "vending machine",
    "bench", "chair", "trash bin",
]

IMGSZ = (384, 480, 640)
QUANTS = (None, "w8a32")   # None=fp32；要省时间可只跑 "w8a32"


def main():
    from ultralytics import YOLOE

    os.makedirs(MODELS, exist_ok=True)
    os.chdir(ROOT)

    seg_pt = "yoloe-26n-seg.pt"
    if not os.path.exists(seg_pt):
        sys.exit(f"缺权重 {seg_pt}")

    # 1) 用 seg 权重把词表编码成 prompt embeddings，冻结下来便于复现
    seg = YOLOE(seg_pt)
    seg.set_classes(VOCAB, seg.get_text_pe(VOCAB))
    emb = os.path.join(MODELS, "yoloe26n-vocab.npz")
    seg.save_prompt_embeddings(emb)
    print(f"[1/3] prompt embeddings -> {emb}")

    # 2) 换成 detect-only 结构，加载同一份 embedding
    det = YOLOE("yoloe-26n.yaml").load(seg_pt)
    det.load_prompt_embeddings(emb)
    print("[2/3] detect-only model ready")

    # 3) 逐档导出
    for imgsz in IMGSZ:
        for q in QUANTS:
            tag = f"yoloe26n-det-{imgsz}" + ("" if q is None else f"-{q}")
            kwargs = dict(format="litert", imgsz=imgsz, name=tag, verbose=False)
            if q is not None:
                kwargs["quantize"] = q
            try:
                out = det.export(**kwargs)
                print(f"[3/3] {tag} -> {out}")
                with open(os.path.join(MODELS, f"{tag}.names.txt"), "w") as f:
                    f.write("\n".join(VOCAB) + "\n")
            except Exception as e:
                print(f"[3/3] {tag} FAILED: {type(e).__name__}: {e}")


if __name__ == "__main__":
    main()
