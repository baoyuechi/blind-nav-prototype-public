"""批量读取 YOLO26 存图里的 EXIF 元数据，按模型 / 后端 / 芯片做统计。

App 存图时把「哪个模型、什么芯片、当时的实时指标」写进了 EXIF：
  ImageDescription 一行摘要，UserComment 是完整 JSON（见 SnapshotMeta.kt）

用法：
    # 先把图拉下来
    adb pull /sdcard/Pictures/Yolo26 ./snapshots
    # 再看
    .venv-sem/bin/python tools/read_exif.py ./snapshots
    .venv-sem/bin/python tools/read_exif.py ./snapshots --csv out.csv

只读，不改任何文件。
"""
import json
import os
import sys

from PIL import Image, ExifTags

USER_COMMENT = 37510  # UserComment，在 EXIF 子 IFD 里


def read_one(path):
    """返回一条记录；没有我们写的元数据就返回 None。"""
    try:
        with Image.open(path) as im:
            ex = im.getexif()
            sub = ex.get_ifd(0x8769)
            raw = sub.get(USER_COMMENT)
            rec = {
                "file": os.path.basename(path),
                "size": f"{im.width}x{im.height}",
                "desc": ex.get(ExifTags.Base.ImageDescription) or "",
                "make": ex.get(ExifTags.Base.Make) or "",
                "model": ex.get(ExifTags.Base.Model) or "",
                "time": sub.get(ExifTags.Base.DateTimeOriginal) or "",
            }
    except Exception as e:
        print(f"[SKIP] {path}: {e}")
        return None

    if not raw:
        return None
    # UserComment 可能带 8 字节字符集前缀（ASCII\0\0\0 / UNICODE\0），剥掉再解析
    text = raw if isinstance(raw, str) else raw.decode("utf-8", "ignore")
    if text[:8] in ("ASCII\x00\x00\x00", "UNICODE\x00", "JIS\x00\x00\x00\x00\x00"):
        text = text[8:]
    try:
        rec.update(json.loads(text))
    except json.JSONDecodeError:
        rec["parse_error"] = text[:80]
    return rec


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    csv_path = None
    if "--csv" in sys.argv:
        i = sys.argv.index("--csv")
        if i + 1 < len(sys.argv):
            csv_path = sys.argv[i + 1]
            args = [a for a in args if a != csv_path]

    paths = []
    for a in args or ["."]:
        if os.path.isdir(a):
            paths += [os.path.join(a, f) for f in sorted(os.listdir(a))
                      if f.lower().endswith((".jpg", ".jpeg"))]
        else:
            paths.append(a)
    if not paths:
        sys.exit("没找到 jpg，用法: read_exif.py <目录或文件...> [--csv out.csv]")

    rows = [r for r in (read_one(p) for p in paths) if r]
    if not rows:
        sys.exit("这些图里没有 YOLO26 元数据（可能是别处来的图，或 App 版本过旧）")

    print(f"共 {len(rows)} 张带元数据\n")
    hdr = f"{'文件':<26}{'模型':<10}{'后端':<6}{'SoC':<14}{'fps':>6}{'infer':>8}{'pre':>6}{'post':>6}{'dets':>5}{'conf':>6}"
    print(hdr)
    print("-" * len(hdr))
    for r in rows:
        soc = f"{r.get('soc_model', '?')}"
        print(f"{r['file'][:24]:<26}{str(r.get('model','?')):<10}{str(r.get('backend','?')):<6}"
              f"{soc:<14}{r.get('fps',0):>6.1f}{r.get('infer_ms',0):>8.1f}"
              f"{r.get('pre_ms',0):>6.1f}{r.get('post_ms',0):>6.1f}"
              f"{r.get('detections',0):>5}{r.get('conf',0):>6.2f}")

    # 按 (模型, 后端, SoC) 聚合 —— 跨设备比较时这才是想看的分组
    print("\n=== 分组统计 (模型/后端/SoC) ===")
    groups = {}
    for r in rows:
        k = (r.get("model"), r.get("backend"), r.get("soc_model"))
        groups.setdefault(k, []).append(r)
    print(f"{'模型':<10}{'后端':<6}{'SoC':<12}{'n':>4}{'fps均':>8}{'infer均':>9}{'infer最小':>10}{'dets均':>7}")
    for (m, be, soc), rs in sorted(groups.items(), key=lambda x: str(x[0])):
        n = len(rs)
        fps = sum(x.get("fps", 0) for x in rs) / n
        inf = [x.get("infer_ms", 0) for x in rs]
        det = sum(x.get("detections", 0) for x in rs) / n
        print(f"{str(m):<10}{str(be):<6}{str(soc):<12}{n:>4}{fps:>8.1f}"
              f"{sum(inf)/n:>9.1f}{min(inf):>10.1f}{det:>7.1f}")

    if csv_path:
        import csv
        keys = ["file", "model", "backend", "fps", "conf", "pre_ms", "infer_ms",
                "post_ms", "detections", "width", "height", "soc_manufacturer",
                "soc_model", "device", "android", "timestamp"]
        with open(csv_path, "w", newline="", encoding="utf-8") as f:
            w = csv.DictWriter(f, fieldnames=keys, extrasaction="ignore")
            w.writeheader()
            w.writerows(rows)
        print(f"\nCSV -> {csv_path}")


if __name__ == "__main__":
    main()
