"""词表同义词探针。

开放词表的价值在于"用词描述外观"，但哪个词能落地必须实测。
这里一次塞进多组同义词，看每组里哪些词真的出框——比反复改词表重跑快得多。

用法：python tools/probe_vocab.py
只读，不改任何工程文件。
"""
import os

ROOT = "/Users/Offline/WorkBuddy/2026-10-25-14-36-17"
CLIP = "/Users/Offline/.workbuddy/clipboard-images"

# 同义词分组：组内任一命中即认为该类"可描述"
GROUPS = {
    "楼宇": ["building", "skyscraper", "house", "apartment building", "office building", "wall"],
    "护栏": ["guardrail", "fence", "railing", "metal barrier", "handrail", "bollard"],
    "广告牌": ["billboard", "signboard", "poster", "advertising sign", "display screen"],
    "信号灯": ["traffic light", "traffic signal", "traffic sign"],
    "楼梯": ["stairs", "staircase", "stairway", "steps"],
    "扶梯": ["escalator", "moving staircase"],
    "斑马线": ["crosswalk", "zebra crossing", "pedestrian crossing"],
    "储物柜": ["locker", "cabinet", "wardrobe", "storage cabinet"],
    "其它": ["person", "car", "bus", "door", "trash bin", "vending machine", "bench"],
}

VOCAB = [w for g in GROUPS.values() for w in g]
GROUP_OF = {w: g for g, ws in GROUPS.items() for w in ws}

CASES = [
    (f"{CLIP}/clipboard-2026-10-27T14-20-39-710Z-33538fa2.jpg", "车站大屏广告牌+售货机"),
    (f"{CLIP}/clipboard-2026-10-27T14-20-39-711Z-2bb76f16.jpg", "走廊广告灯箱×3"),
    (f"{CLIP}/clipboard-2026-10-27T14-20-39-712Z-3bfb2998.jpg", "远处亮窗楼宇"),
    (f"{CLIP}/clipboard-2026-10-27T14-20-39-712Z-86914bce.jpg", "夜间金属护栏"),
    (f"{CLIP}/clipboard-2026-10-27T14-20-39-717Z-f32b5a32.jpg", "护栏（原 bed 误报）"),
    (f"{ROOT}/verification/fp_locker_refrigerator.jpg", "橙色两门储物柜"),
    (f"{CLIP}/clipboard-2026-10-27T14-20-39-711Z-a9cc0797.jpg", "夜间信号灯"),
]

CONF = 0.30


def main():
    from ultralytics import YOLOE

    model = YOLOE(os.path.join(ROOT, "yoloe-26n-seg.pt"))
    model.set_classes(VOCAB, model.get_text_pe(VOCAB))
    print(f"probe vocab: {len(VOCAB)} words\n")

    score = {}
    for path, desc in CASES:
        if not os.path.exists(path):
            print(f"[SKIP] {desc}")
            continue
        r = model.predict(path, conf=CONF, verbose=False)[0]
        hits = []
        if r.boxes is not None and len(r.boxes):
            for b in r.boxes:
                n = r.names[int(b.cls.item())]
                hits.append((n, float(b.conf.item())))
                score.setdefault(n, 0)
                score[n] += 1
        hits.sort(key=lambda x: -x[1])
        print(f"— {desc}")
        print("    " + (", ".join(f"{n}{c:.2f}" for n, c in hits) or "无"))

    print("\n===== 每组里能落地的词 =====")
    for g, words in GROUPS.items():
        live = [(w, score.get(w, 0)) for w in words if score.get(w, 0)]
        dead = [w for w in words if not score.get(w, 0)]
        s = "  ".join(f"{w}×{c}" for w, c in live) or "（全部未命中）"
        print(f"{g:6s} 命中: {s}")
        if dead:
            print(f"{'':6s} 未命中: {', '.join(dead)}")


if __name__ == "__main__":
    main()
