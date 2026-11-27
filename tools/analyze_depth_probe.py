#!/usr/bin/env python3
"""
ARCore 深度探针采集数据的离线判据脚本。

用法：
    .venv-sem/bin/python tools/analyze_depth_probe.py /tmp/arcore/arcore/20261122-1530-stairs

它只回答 Gate 关心的四件事，不做花哨可视化：
  G0.5  运动量与深度收敛：zP50 是否随运动落到真实量级；静止段是否静默失效
  G1    地面平面：从下半幅 RANSAC 拟合地面，给出相机离地高 h 与平面内点率
  G1    高程剖面：取中央竖带，输出"每个像素相对地面平面的高度"，台阶应表现为
        沿行进方向的阶跃（这正是 GroundProjection 无法给出的量）
  G2    竖向不连续：同一剖面里高度跃变的横向连续性（栏杆/悬空横杆的特征）

为什么不用 validRatio 做门槛：实测该值恒为 1.00 时数值可以从 44m 漂到 14m，
它只表示"不是 0 哨兵值"。所有判据因此都建立在几何自洽性上。
"""
import glob
import json
import os
import sys

import numpy as np


# ---------------------------------------------------------------- 读取

def load(cap_dir):
    cam = json.load(open(os.path.join(cap_dir, "camera.json")))
    meta = [json.loads(l) for l in open(os.path.join(cap_dir, "meta.jsonl")) if l.strip()]
    return cam, meta


def load_depth(path):
    """按 rowStride/pixelStride 解码。深度是 uint16 LE，单位毫米，0=无数据。"""
    m = json.load(open(path.replace(".bin", ".json")))
    raw = np.fromfile(path, dtype="<u2")
    stride_px = m["rowStride"] // m["pixelStride"]
    z = raw.reshape(m["h"], stride_px)[:, : m["w"]].astype(np.float32) / 1000.0
    z[z <= 0] = np.nan
    return z


# ---------------------------------------------------------------- 几何

def unproject(z, cam):
    """像素 + 主轴深度 z -> 相机坐标系 XYZ（米）。ARCore 的 z 是主轴投影，不是射线长度。"""
    h, w = z.shape
    fx, fy, cx, cy = cam["fx"], cam["fy"], cam["cx"], cam["cy"]
    # 深度图是彩色图的裁剪/缩放，先用比例把主点换算到深度图坐标
    sx = w / cam["imageWidth"]
    sy = h / cam["imageHeight"]
    cx, cy, fx, fy = cx * sx, cy * sy, fx * sx, fy * sy
    u = (np.arange(w) - cx)[None, :]
    v = (np.arange(h) - cy)[:, None]
    X = u * z / fx
    Y = v * z / fy
    return np.dstack([X, Y, z])


def fit_ground(P, roi_frac=0.45, iters=120, tol=0.03, seed=0):
    """
    从画面**下侧**拟合地面平面（RANSAC）。取 3 点定平面、按点到面距离内点计数。
    不做最小值搜索——台阶场景下地面本身可能不连续，这里只要主平面。
    返回 (法向 n, 偏移 d, 内点率)，平面方程 n·x + d = 0。
    """
    h = P.shape[0]
    y0 = int(h * (1 - roi_frac))
    sub = P[y0:, :, :].reshape(-1, 3)
    sub = sub[np.isfinite(sub).all(axis=1)]
    if len(sub) < 200:
        return None
    rng = np.random.default_rng(seed)
    best = (None, 0.0)
    for _ in range(iters):
        idx = rng.choice(len(sub), 3, replace=False)
        p = sub[idx]
        n = np.cross(p[1] - p[0], p[2] - p[0])
        nn = np.linalg.norm(n)
        if nn < 1e-6:
            continue
        n = n / nn
        d = -n.dot(p[0])
        inl = np.abs(sub @ n + d) < tol
        frac = inl.mean()
        if frac > best[1]:
            best = (n, d, frac)
    if best[0] is None:
        return None
    n, d, frac = best[0], best[1], best[2]
    # 法向朝上（相机系 Y 向下为正，所以地面法向的 Y 分量应为负）
    if n[1] > 0:
        n, d = -n, -d
    return n, d, frac


def height_above_plane(P, n, d):
    """逐像素到平面距离（米）。Y 向下为正，所以正数表示在平面**上方**。"""
    dist = -(P @ n + d) / np.linalg.norm(n)
    return -dist if n[1] < 0 else dist



# ---------------------------------------------------------------- 重力约束的地面

def quat_to_rot(q):
    """ARCore 的 rotationQuaternion 把相机系向量旋到世界系（q = [x,y,z,w]）。"""
    x, y, z, w = q
    return np.array([
        [1 - 2 * (y * y + z * z), 2 * (x * y - z * w), 2 * (x * z + y * w)],
        [2 * (x * y + z * w), 1 - 2 * (x * x + z * z), 2 * (y * z - x * w)],
        [2 * (x * z - y * w), 2 * (y * z + x * w), 1 - 2 * (x * x + y * y)],
    ])


def horizontal_plane(P, quat, lower_frac=0.55):
    """
    用姿态里的重力方向代替 RANSAC 猜法向，估计"画面下半幅最占优的水平面"到相机的距离。

    注意坐标约定：ARCore 相机系是 y 向上、z 向后；本脚本的反投影是 y 向下、z 向前。
    重力向量必须跟着换基，否则 H 会算出负数（第一版就栽在这里）。

    这个面在办公室是桌面、在楼梯上就是踏面——所以不叫 floor，叫 horizontal plane。
    返回 (单位重力向量 g, H, 支撑比)；H 为相机到该面的距离（米）。
    """
    # ARCore: g_a = R^T · (0,-1,0) 指向下；换到 y-down/z-forward 系
    g_a = quat_to_rot(quat).T @ np.array([0.0, -1.0, 0.0])
    g = np.array([g_a[0], -g_a[1], -g_a[2]])
    g /= np.linalg.norm(g)

    h_rows = P.shape[0]
    sub = P[int(h_rows * (1 - lower_frac)):, :, :].reshape(-1, 3)
    sub = sub[np.isfinite(sub).all(axis=1)]
    if len(sub) < 200:
        return None

    d = sub @ g                      # 每点沿重力方向到相机的距离
    lo, hi = np.percentile(d, 1), np.percentile(d, 99)
    if hi - lo < 0.05:
        return None
    bins = np.arange(lo, hi + 0.02, 0.02)
    hist, edges = np.histogram(d, bins=bins)
    k = int(np.argmax(hist))
    center = (edges[k] + edges[k + 1]) / 2
    near = d[np.abs(d - center) < 0.06]   # 峰附近重估，去掉分箱量化误差
    if len(near) < 50:
        return None
    return g, float(np.median(near)), len(near) / len(d)


# ---------------------------------------------------------------- 报告

def main():
    if len(sys.argv) < 2:
        print(__doc__)
        sys.exit(1)
    cap = sys.argv[1]
    cam, meta = load(cap)
    bins = sorted(glob.glob(os.path.join(cap, "depth", "*.bin")))
    print(f"采集目录: {cap}")
    print(f"帧数: {len(meta)}   深度帧: {len(bins)}   内参: fx={cam['fx']:.2f} fy={cam['fy']:.2f}")

    # --- 运动量：无运动时深度不可信，先把它量出来
    poses = np.array([m["pose"] for m in meta], dtype=np.float64)
    quats = np.array([m["quat"] for m in meta], dtype=np.float64)
    disp = np.linalg.norm(poses - poses[0], axis=1)
    print(f"\n[运动] 最大位移 {disp.max():.2f} m   末帧位移 {disp[-1]:.2f} m   "
          f"帧间位移中位数 {np.median(np.linalg.norm(np.diff(poses, axis=0), axis=1)):.4f} m")

    # --- zP50 随时间的走势：这是"是否收敛到真实量级"的直接证据
    z50 = np.array([m["zP50"] for m in meta], dtype=np.float32) / 1000.0
    valid = np.array([m["validRatio"] for m in meta], dtype=np.float32)
    first = int(np.argmax(valid > 0)) if (valid > 0).any() else -1
    if first < 0:
        warm = "无有效深度"
    else:
        warm = f"{(meta[first]['ts'] - meta[0]['ts']) / 1e9:.1f} s 后才有深度"
    print(f"\n[深度] 首次有效帧: #{first}（{warm}）")
    print(f"       zP50 分位: p05={np.percentile(z50[z50 > 0], 5):.2f}  "
          f"p50={np.percentile(z50[z50 > 0], 50):.2f}  p95={np.percentile(z50[z50 > 0], 95):.2f} m")
    print(f"       validRatio 均值 {valid.mean():.3f}（注意：该值不是质量指标）")

    # --- 地面平面（最后一帧深度）
    if not bins:
        print("\n没有深度帧，结束")
        return
    z = load_depth(bins[-1])
    P = unproject(z, cam)
    fit = horizontal_plane(P, meta[-1]["quat"])
    if fit is None:
        print("\n[水平面] 估计失败：下半幅有效点不足")
        return
    g, H, support = fit
    # 相对该水平面的高度（米）：面上 ≈ 0，更低一级（下一级台阶/地面）为负
    h_img = H - (P @ g)
    on_plane = np.abs(h_img) < 0.10
    print(f"\n[水平面] 相机到该面 H≈{H:.2f} m   支撑比 {support:.2f}   "
          f"该面像素占比 {on_plane.mean():.2f}")
    if on_plane.sum() > 100:
        print(f"         该面自身起伏σ {np.nanstd(h_img[on_plane]):.3f} m")

    # --- 中央竖带高程剖面：台阶应在此表现为沿行方向的阶跃
    w = z.shape[1]
    band = h_img[:, w // 2 - 8: w // 2 + 8]
    prof = np.nanmedian(band, axis=1)
    print("\n[剖面] 中央 16 列，每 5 行一个（高度相对地面，米；≈0=地面，负=更低一级台阶）")
    for y in range(z.shape[0] - 1, -1, -5):
        print(f"   v={y:3d}  z={np.nanmedian(z[y]):6.2f} m   h={prof[y]:+6.2f} m")

    # --- 竖向不连续：相邻行高度差的极值（台阶/栏杆都会在这里出现）
    dprof = np.abs(np.diff(prof))
    if np.isfinite(dprof).any():
        ymax = int(np.nanargmax(dprof))
        print(f"\n[跃变] 最大相邻行高差 {np.nanmax(dprof):.2f} m @ v={ymax}"
              f"（台阶 0.15–0.20 m 应能稳定读出；<0.05 m 视为噪声）")

    print("\n判据（写在 verification/arcore-gate0-2026-11-22.md 第五节）：")
    print("  运动后收敛：稳定后 zP50 落在真实距离 ±20%")
    print("  帧间稳定：同一静止位姿连续 30 帧 zP50 标准差 < 0.15 m")
    print("  台阶：Δh ∈ [0.10, 0.25] m 且噪声 σ ≤ 0.05 m")


if __name__ == "__main__":
    main()
