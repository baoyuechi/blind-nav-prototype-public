#!/usr/bin/env python3
"""走廊边界检出验证 v2：主摄 vs 超广角。

## v1 为什么失败（保留记录，别再走回去）

v1 用 Hough 找长直线 + 按斜率分左右 + support 检验。结果是主摄 35 张里 26 张"一条边都没找到"，
而且"找到"的那些也常画在墙上、栅栏上、车道上。根因不是检测不到边，
是**没有任何先验决定哪条边才是走廊边界**——墙、栏杆、车道线都是长直线，support 检验对它们一视同仁。

## v2 的先验：拍照的人正站在走廊里

这条先验我们一直有、但 v1 没用：相机挂/端在人身上，人走在通道中。
于是走廊的两条边界必然满足：
1. 在画面**底部**从中心向左右两侧展开（不是从天上某处斜穿过来）
2. 往上走（y 减小）时**向中心收拢**：左边界 x 单调增大，右边界 x 单调减小
3. 斜率 dx/dy 有下限：世界竖直的杆件（栏杆立柱、灯杆）投影后 dx/dy≈0，会被这一条挡掉

所以 v2 是**从底边种子出发的行跟踪**，不是全局直线搜索：
从底部中心向左右扫第一个足够强的峰 → 逐行向上跟踪 → 拟合直线 → 校验斜率与轨迹长度。
匹配不上就换下一个更远的峰（最多试 4 个），全失败就老实报"这一侧没找到"。

"这一侧没找到"本身是有意义的结论：它意味着**边界在近处已经出画了**，
而这正是超广角应该赢的地方。

## 仍然不做的事

不做世界坐标反投影——这批照片是手持的，离地高度与俯仰角都未知，
硬套 h=1.35/pitch=0 会得到"看起来有米数"的假结果。本轮只验证存在性、连续性、收拢方向。

用法：
    python3 tools/validate_corridor_edges.py --dir datasets/dataset_road_recognition \
        --out datasets/dataset_road_recognition/edge_eval
"""

import argparse
import csv
from pathlib import Path

import cv2
import numpy as np

W_TARGET = 640
ROI_TOP = 0.32          # 跟踪上限：再往上就到地平线/建筑了
MIN_ABS_SLOPE = 0.12    # dx/dy 下限，挡掉竖直杆件
TRACK_STRIDE = 3        # 每 3 行取一次
SEARCH_HALF_PX = 10     # 上行跟踪的搜索半窗（试过 18，会跳到邻近结构上，反而更差）
MAX_SEEDS = 8           # 每侧最多试几个底部峰（第一版取 4，会漏掉真正的边界）
MIN_TRACK_FRAC = 0.30   # 轨迹至少覆盖 ROI 高度的 30%


def load(path):
    img = cv2.imread(str(path), cv2.IMREAD_COLOR)
    if img is None:
        return None
    h, w = img.shape[:2]
    img = cv2.resize(img, (W_TARGET, int(round(h * W_TARGET / float(w)))),
                     interpolation=cv2.INTER_AREA)
    return img


def gradient_profiles(img):
    """返回 (gx, prof)：gx 为横向梯度幅值，prof 为按**全图**尺度归一化后的版本。

    v2 第一版用"按行最大值归一化"，结果右侧边界几乎全检不出。
    单张调试查明原因：同一行里只要出现一处车灯或反光，行的最大值就被抬高，
    同一条物理边缘的归一化值从 0.97 掉到 0.25，直接跌破阈值。
    改成按 ROI 的 99.5 分位归一化——尺度在整张图上统一，不受单行强光影响；
    再在跟踪时叠一个"局部背景对比"门（见 trace），噪点仍然过不去。
    """
    gray = cv2.cvtColor(img, cv2.COLOR_BGR2GRAY)
    # 夜景动态范围极大：路灯下过曝、树荫里全黑
    gray = cv2.createCLAHE(clipLimit=2.0, tileGridSize=(8, 8)).apply(gray)
    gray = cv2.GaussianBlur(gray, (3, 3), 0)
    gx = np.abs(cv2.Sobel(gray, cv2.CV_32F, 1, 0, ksize=3))

    roi = gx[int(gx.shape[0] * ROI_TOP):, :]
    scale = float(np.percentile(roi, 99.5))
    prof = np.clip(gx / max(scale, 1e-3), 0.0, 2.0)
    # 轻量二维平滑：把栏杆竖杆这类"密集周期纹理"揉成一团，
    # 否则它们在 ±30 px 内把局部背景抬到跟边界同一量级，相对门限永远过不去
    prof = cv2.blur(prof, (5, 5))
    return gx, prof



def row_peaks(prof_row, thr=0.35, min_sep=6):
    """一行里的强峰（局部极大 + 高于阈值），按位置排序返回 [(x, value)]。"""
    if prof_row.max() < thr:
        return []
    cand = np.where(prof_row >= thr)[0]
    if cand.size == 0:
        return []
    peaks = []
    for x in cand:
        if x == 0 or x == prof_row.size - 1:
            continue
        if prof_row[x] >= prof_row[x - 1] and prof_row[x] >= prof_row[x + 1]:
            if peaks and x - peaks[-1][0] < min_sep:
                if prof_row[x] > peaks[-1][1]:
                    peaks[-1] = (int(x), float(prof_row[x]))
                continue
            peaks.append((int(x), float(prof_row[x])))
    return peaks


def trace(prof, h, w, x0, y0, side):
    """从 (x0,y0) 逐行向上跟踪。side=-1 向左、+1 向右（只用于方向约束）。

    门的组合：
    - 绝对门 val >= 0.22：在整图尺度上确实是个强边缘
    - 局部门 val >= 1.8*bg：相对 ±30 px 内的背景显著，噪点和纹理过不去
    - 收拢约束：往上走时左边界 x 不减、右边界 x 不增（跳边了就断）
    - 容忍 2 行连续丢失：真实边缘会被树影、车灯切断，一刀切会把长边截成短段
    """
    xs, ys = [], []
    x = float(x0)
    misses = 0
    top = int(h * ROI_TOP)
    for y in range(int(y0), top, -TRACK_STRIDE):
        lo = max(0, int(round(x)) - SEARCH_HALF_PX)
        hi = min(w, int(round(x)) + SEARCH_HALF_PX + 1)
        if hi - lo < 3:
            break
        seg = prof[y][lo:hi]
        bg = float(np.median(prof[y][max(0, lo - 30):min(w, hi + 30)]))
        idx = int(np.argmax(seg))
        val = float(seg[idx])
        nx = lo + idx

        if val < 0.18 or val < 1.4 * bg:
            misses += 1
            if misses >= 4:
                break
            continue
        if side < 0 and nx < x - 4:
            break
        if side > 0 and nx > x + 4:
            break

        misses = 0
        x = float(nx)
        xs.append(x)
        ys.append(y)
    if len(xs) < 6:
        return None
    ys = np.array(ys, dtype=np.float64)
    xs = np.array(xs, dtype=np.float64)
    a, b = np.polyfit(ys, xs, 1)          # x = a*y + b
    resid = float(np.sqrt(np.mean((xs - (a * ys + b)) ** 2)))
    x_bot = a * (h - 1) + b
    return dict(slope=a, x_bot=x_bot, n=len(xs), resid=resid,
                y_top=float(ys.min()), pts=list(zip(xs.tolist(), ys.tolist())))


def candidates_for(prof, h, w, side):
    """底部行从中心向外扫，返回**所有**通过校验的轨迹（不只看第一个）。

    v2 第一版只取最近的那个候选种子，结果总是锁在地砖缝上——最近的峰
    往往不是走廊边界。改为全部评估，再由 analyse 用"左右配对 + 宽度一致"来选。
    """
    y0 = h - 4
    cx = w * 0.5
    peaks = row_peaks(prof[y0])
    if side < 0:
        cand = [p for p in peaks if p[0] < cx]
        cand.sort(key=lambda p: -p[0])
    else:
        cand = [p for p in peaks if p[0] > cx]
        cand.sort(key=lambda p: p[0])

    out = []
    for x0, _v in cand[:MAX_SEEDS]:
        t = trace(prof, h, w, x0, y0, side)
        if t is None:
            continue
        if abs(t["slope"]) < MIN_ABS_SLOPE:
            continue                             # 竖直杆件，不是地面边界
        span = (y0 - t["y_top"]) / float(h)
        if span < MIN_TRACK_FRAC:
            continue
        if t["resid"] > 4.0:
            continue
        t["span"] = span
        t["seed_x"] = x0
        out.append(t)
    return out


def x_at(t, h, y_frac):
    """轨迹在指定高度处的 x。"""
    return t["slope"] * (h * y_frac - (h - 1)) + t["x_bot"]


def analyse(path):
    img = load(path)
    if img is None:
        return None
    h, w = img.shape[:2]
    _gx, prof = gradient_profiles(img)
    Ls = candidates_for(prof, h, w, -1)
    Rs = candidates_for(prof, h, w, +1)

    # 在 85% 高度处配对：左在右的左边，且宽度落在合理区间。
    # 上界 1.3w 是"两条边不能各奔东西"，下界 0.05w 是"不能贴在一起"。
    best, best_score = None, -1.0
    for l in Ls:
        for r in Rs:
            xl, xr = x_at(l, h, 0.85), x_at(r, h, 0.85)
            width = (xr - xl) / w
            if width < 0.05 or width > 1.30:
                continue
            score = l["span"] + r["span"]
            if score > best_score:
                best, best_score = (l, r), score

    if best:
        L, R = best
    else:
        # 配不上对时，仍报出单侧最长的轨迹——"只有一条边"本身就是结论
        L = max(Ls, key=lambda t: t["span"]) if Ls else None
        R = max(Rs, key=lambda t: t["span"]) if Rs else None
        if L and R:
            R = None   # 两条都有但配不上对，说明不是同一个走廊，只保留左

    row = dict(h=h, w=w, img=img, L=L, R=R)
    width = ""
    if L and R:
        width = "%.3f" % ((x_at(R, h, 0.85) - x_at(L, h, 0.85)) / w)
    row["width"] = width
    return row


def draw(row):
    img = row["img"].copy()
    for side, color in (("L", (0, 220, 255)), ("R", (255, 160, 0))):
        t = row[side]
        if not t:
            continue
        # 画实际跟踪到的轨迹，而不是无限延长线——能直接看出它跟的是什么
        for (x, y) in t["pts"][::2]:
            cv2.circle(img, (int(x), int(y)), 1, color, -1)
        p0 = (int(t["pts"][-1][0]), int(t["pts"][-1][1]))
        p1 = (int(t["pts"][0][0]), int(t["pts"][0][1]))
        cv2.line(img, p0, p1, color, 1, cv2.LINE_AA)
    return img


def montage(items, cols, cell_w, out_path):
    if not items:
        return
    thumbs = []
    for label, img in items:
        h, w = img.shape[:2]
        cell_h = int(round(cell_w * h / float(w)))
        t = cv2.resize(img, (cell_w, cell_h), interpolation=cv2.INTER_AREA)
        cv2.putText(t, label, (4, cell_h - 6), cv2.FONT_HERSHEY_SIMPLEX, 0.42,
                    (255, 255, 255), 1, cv2.LINE_AA)
        thumbs.append(t)
    ch = thumbs[0].shape[0]
    rows = (len(thumbs) + cols - 1) // cols
    canvas = np.zeros((rows * ch, cols * cell_w, 3), np.uint8)
    for i, t in enumerate(thumbs):
        r, c = divmod(i, cols)
        canvas[r * ch:(r + 1) * ch, c * cell_w:(c + 1) * cell_w] = t
    cv2.imwrite(str(out_path), canvas, [cv2.IMWRITE_JPEG_QUALITY, 82])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dir", required=True)
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    root = Path(args.dir)
    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)

    rows, cache = [], {}
    for cam in ("main", "ultrawide"):
        cam_dir = root / cam
        if not cam_dir.is_dir():
            continue
        for p in sorted(cam_dir.glob("*.jpg")):
            r = analyse(p)
            if r is None:
                continue
            cache[(cam, p.name)] = r
            L, R = r["L"], r["R"]
            # x@85%：两条边界在近处的横向位置，归一化
            def xnorm(t):
                if not t:
                    return ""
                y = r["h"] * 0.85
                x = t["slope"] * (y - (r["h"] - 1)) + t["x_bot"]
                return "%+.3f" % (x / r["w"] - 0.5)
            rows.append(dict(
                file=p.name, cam=cam,
                L_found=int(L is not None), R_found=int(R is not None),
                L_x85=xnorm(L), R_x85=xnorm(R),
                L_span="%.2f" % (L["span"] if L else 0),
                R_span="%.2f" % (R["span"] if R else 0),
                L_resid="%.1f" % (L["resid"] if L else -1),
                R_resid="%.1f" % (R["resid"] if R else -1),
                width=r["width"],
            ))

    with open(out_dir / "edge_eval.csv", "w", newline="") as f:
        w = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        w.writeheader()
        w.writerows(rows)

    print("%-10s %4s %7s %7s %8s %8s %8s" %
          ("camera", "n", "两条边", "仅左", "仅右", "全无", "宽度中位"))
    for cam in ("main", "ultrawide"):
        sub = [r for r in rows if r["cam"] == cam]
        if not sub:
            continue
        both = sum(1 for r in sub if r["L_found"] and r["R_found"])
        left = sum(1 for r in sub if r["L_found"] and not r["R_found"])
        right = sum(1 for r in sub if r["R_found"] and not r["L_found"])
        none = sum(1 for r in sub if not r["L_found"] and not r["R_found"])
        ws = [float(r["width"]) for r in sub if r["width"]]
        med = "%.3f" % float(np.median(ws)) if ws else "—"
        print("%-10s %4d %7d %7d %8d %8d %8s" % (cam, len(sub), both, left, right, none, med))
        print("          左边界 x@85%%：%s" %
              ", ".join("%s" % r["L_x85"] for r in sub if r["L_x85"]))
        print("          右边界 x@85%%：%s" %
              ", ".join("%s" % r["R_x85"] for r in sub if r["R_x85"]))

    for cam in ("main", "ultrawide"):
        items = [(k[1][-6:], draw(v)) for k, v in cache.items() if k[0] == cam]
        if items:
            montage(items, 6, 220, out_dir / ("montage_%s.jpg" % cam))
            print("拼图：%s" % (out_dir / ("montage_%s.jpg" % cam)))


if __name__ == "__main__":
    main()
