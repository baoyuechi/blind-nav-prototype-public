"""验证官方 w8a32 模型的 I/O 契约与 bbox 格式（xywh vs xyxy）——结论写进 README 之前必须实测。"""
import os
import urllib.request

import numpy as np
from ai_edge_litert.interpreter import Interpreter
from PIL import Image, ImageDraw

ROOT = "/Users/Offline/WorkBuddy/2026-10-25-14-36-17"
MODELS = os.path.join(ROOT, "models")
BASE = "https://github.com/ultralytics/yolo-flutter-app/releases/download/v0.7.0"

NAMES = ["person","bicycle","car","motorcycle","airplane","bus","train","truck","boat","traffic light","fire hydrant","stop sign","parking meter","bench","bird","cat","dog","horse","sheep","cow","elephant","bear","zebra","giraffe","backpack","umbrella","handbag","tie","suitcase","frisbee","skis","snowboard","sports ball","kite","baseball bat","baseball glove","skateboard","surfboard","tennis racket","bottle","wine glass","cup","fork","knife","spoon","bowl","banana","apple","sandwich","orange","broccoli","carrot","hot dog","pizza","donut","cake","chair","couch","potted plant","bed","dining table","toilet","tv","laptop","mouse","remote","keyboard","cell phone","microwave","oven","toaster","sink","refrigerator","book","clock","vase","scissors","teddy bear","hair drier","toothbrush"]


def fetch(name):
    path = os.path.join(MODELS, name)
    if not os.path.exists(path):
        os.makedirs(MODELS, exist_ok=True)
        urllib.request.urlretrieve(f"{BASE}/{name}", path)
    return path


def _iou(a, b):
    x1, y1 = max(a[0], b[0]), max(a[1], b[1])
    x2, y2 = min(a[2], b[2]), min(a[3], b[3])
    if x2 <= x1 or y2 <= y1:
        return 0.0
    inter = (x2 - x1) * (y2 - y1)
    ua = (a[2]-a[0])*(a[3]-a[1]) + (b[2]-b[0])*(b[3]-b[1]) - inter
    return inter / ua if ua > 0 else 0.0


def letterbox(im, s):
    w, h = im.size
    r = min(s / w, s / h)
    nw, nh = int(round(w * r)), int(round(h * r))
    dx, dy = (s - nw) // 2, (s - nh) // 2
    c = Image.new("RGB", (s, s), (114, 114, 114))
    c.paste(im.resize((nw, nh), Image.BILINEAR), (dx, dy))
    return c, r, dx, dy


for name in ["yolo26n_w8a32.tflite", "yolo26s_w8a32.tflite"]:
    p = fetch(name)
    it = Interpreter(model_path=p, num_threads=4)
    it.allocate_tensors()
    ind = it.get_input_details()[0]
    outd = it.get_output_details()[0]
    print(f"\n===== {name}  {os.path.getsize(p)/1e6:.1f} MB")
    print("  input ", ind["shape"].tolist(), ind["dtype"], ind["quantization"])
    print("  output", outd["shape"].tolist(), outd["dtype"], outd["quantization"])

    im = Image.open(os.path.join(ROOT, "verification", "detected_bus.jpg")).convert("RGB")
    shp = ind["shape"].tolist()
    print("  layout", "NCHW" if shp[1] == 3 else "NHWC")
    s = shp[2] if shp[1] == 3 else shp[1]
    lb, r, dx, dy = letterbox(im, s)
    x = (np.asarray(lb, dtype=np.float32) / 255.0)[None]
    if shp[1] == 3:
        x = np.transpose(x, (0, 3, 1, 2))  # NHWC -> NCHW
    if ind["dtype"] == np.float32:
        it.set_tensor(ind["index"], np.ascontiguousarray(x))
    else:
        sc, zp = ind["quantization"]
        it.set_tensor(ind["index"], np.clip(x / sc + zp, -128, 127).astype(np.int8))
    it.invoke()
    o = it.get_tensor(outd["index"])
    if outd["dtype"] != np.float32:
        sc, zp = outd["quantization"]
        o = (o.astype(np.float32) - zp) * sc
    o = o[0]
    print("  raw out", o.shape)

    if o.shape[0] == 6 or o.shape[1] == 6:
        print("  -> end2end [1,N,6] 布局")
        continue

    ncls = o.shape[0] - 4
    scores = o[4:].max(axis=0)
    cls = o[4:].argmax(axis=0)
    keep = scores > 0.35
    b = o[0:4, keep].T
    sc_ = scores[keep]
    print(f"  anchors={o.shape[1]} classes={ncls}  >0.35: {len(b)}")
    if len(b):
        # 判别：xyxy 时 x2>x1 恒成立；xywh 时把它们当 xyxy 看往往出现 x2<x1
        as_xyxy_ok = ((b[:, 2] > b[:, 0]) & (b[:, 3] > b[:, 1])).mean()
        # xywh 解释
        cx, cy, w_, h_ = b[:, 0], b[:, 1], b[:, 2], b[:, 3]
        x1, y1, x2, y2 = cx - w_ / 2, cy - h_ / 2, cx + w_ / 2, cy + h_ / 2
        inside = ((x1 >= -0.01) & (y1 >= -0.01) & (x2 <= 1.01) & (y2 <= 1.01)).mean()
        print(f"  当作 xyxy 解析: x2>x1 占比 {as_xyxy_ok*100:.1f}%")
        print(f"  当作 xywh 解析: 解出的框落在 [0,1] 内占比 {inside*100:.1f}%")
        print(f"  首框原值 {np.round(b[0], 3).tolist()}  score={sc_[0]:.3f} cls={NAMES[cls[keep][0]]}")

    # NMS + 用时（CPU，仅用于 n/s 相对比较）
    import time
    boxes = []
    for cx, cy, w_, h_, s_, c_ in zip(b[:, 0], b[:, 1], b[:, 2], b[:, 3], sc_, cls[keep]):
        boxes.append([cx - w_ / 2, cy - h_ / 2, cx + w_ / 2, cy + h_ / 2, s_, int(c_)])
    t = time.perf_counter()
    for _ in range(5):
        it.set_tensor(ind["index"], np.ascontiguousarray(x))
        it.invoke()
    dt = (time.perf_counter() - t) / 5 * 1000
    print(f"  CPU 推理 {dt:.1f} ms/帧（PC，仅看 n/s 比例）")
    boxes.sort(key=lambda d: -d[4])
    kept = []
    for d in boxes:
        if all(not (abs(d[5] - k[5]) < 1e-9 and _iou(d, k) > 0.45) for k in kept):
            kept.append(d)
    print(f"  NMS 后 {len(kept)} 个: " + ", ".join(f"{NAMES[int(d[5])]}{d[4]:.2f}" for d in kept[:8]))
    del it
