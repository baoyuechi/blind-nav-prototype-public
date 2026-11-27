#!/usr/bin/env python3
"""
把 SOFA (SimpleFreeFieldHRIR) 导出成 HRTF Engine 的紧凑二进制 HRIR 表。

设计要点（与 Steam Audio 的关键差异）：
  * **原样保留** Data.IR 的波形 —— 不做峰值对齐、不做最小相位化，
    因此 ITD（左右到达时间差）与耳廓谱线索完整保留。
  * 不做方向插值 —— 时域插值会把不同延迟的 HRIR 平均掉，恰恰会抹平 ITD。
    C++ 侧用球面最近邻查表（数据集方位分辨率约 1.875°~5°）。
  * 只做一次采样率转换（默认 44100 -> 48000），用 resample_poly 保持带宽。

可选后处理：
  * --strip-delay  读取并剥离 Data.Delay（SOFA 规定 IR 不含延迟时该字段非零；
                   MIT KEMAR 全 0 无影响，SADIE II 等数据集必须处理，否则 ITD 会被重复计入）。
  * --df-eq        扩散场均衡：按立体角加权求出全向平均谱，取其逆作为**双耳公共**
                   滤波器作用到所有 HRIR。它不改变任何方向之间的差异（ITD/ILD/
                   陷波位置全部保留），只把整体音色拉平。
                   注意：这不是「高度修正」。DF 均衡会压低 2–4 kHz，而 2–4 kHz 正是
                   耳平面方向的谱特征，因此它对感知高度的实际影响必须靠听感 A/B 判定。
  * --rings N      只保留仰角 |el| <= N 度内的测量点，用于压缩体积（移动端）。

二进制格式（小端，全部 float32/uint32）：
  magic[8]      = "HRTFTBL1"
  uint32 version= 1
  uint32 numPos, numTaps, numChannels(2), sampleRate
  uint32 reserved = 0
  float32 dirs[numPos * 3]     单位方向向量 (x,y,z)，SDK 约定 +X right / +Y up / -Z ahead
  float32 ir[numPos * 2 * numTaps]   布局 [pos][channel(L,R)][tap]

用法：
  .venv-sem/bin/python hrtf-engine/tools/export_hrtf_table.py \
      --input hrtfdemo/src/main/assets/MIT_KEMAR_normal_pinna.sofa \
      --output hrtfdemo/src/main/assets/hrtf_table.bin

  # SADIE II（Apache-2.0，原生 48 kHz，全球面）
  .venv-sem/bin/python hrtf-engine/tools/export_hrtf_table.py \
      --input SADIE_II/D1_HRIR_SOFA.sofa --output .../hrtf_table_sadie_d1.bin \
      --strip-delay --df-eq --rings 45
"""

import argparse
import struct
from fractions import Fraction

import h5py
import numpy as np

MAGIC = b"HRTFTBL1"
VERSION = 1

try:
    from scipy.signal import resample_poly
except ImportError:
    resample_poly = None


def resample_ir(ir: np.ndarray, src_rate: float, dst_rate: int) -> np.ndarray:
    """ir: (M, 2, N) -> (M, 2, N')，沿最后一维重采样。"""
    if abs(src_rate - dst_rate) < 1e-6:
        return ir.astype(np.float32)
    if resample_poly is not None:
        fr = Fraction(dst_rate, int(round(src_rate))).limit_denominator(4096)
        return resample_poly(ir, fr.numerator, fr.denominator, axis=-1).astype(np.float32)
    # 无 scipy 时用线性插值兜底
    n = ir.shape[-1]
    dst_n = int(round(n * dst_rate / src_rate))
    src_x = np.arange(n, dtype=np.float64) * src_rate / dst_rate
    out = np.empty((*ir.shape[:-1], dst_n), dtype=np.float32)
    for i in range(dst_n):
        p = i * src_rate / dst_rate
        i0 = int(np.floor(p))
        i1 = min(i0 + 1, n - 1)
        w = p - i0
        out[..., i] = ir[..., i0] * (1 - w) + ir[..., i1] * w
    return out


def strip_delay(ir: np.ndarray, delay: np.ndarray, sample_rate: float) -> np.ndarray:
    """
    剥离 SOFA 的 Data.Delay。

    SOFA 规定：Data.IR 里**不含**传播延迟时，延迟量记在 Data.Delay（秒）。
    多数工具（含本 SDK）直接用 IR 的脉冲峰位算 ITD，所以必须先把延迟加回到
    IR 里，再统一按"峰值对齐到同一个最小位置"裁剪，否则 ITD 会被少算。

    MIT KEMAR 的 Data.Delay 恰好全 0，此函数是空操作；SADIE II 不保证。
    delay 形状通常是 (1,2)，个别数据集是 (M,2)。
    """
    d = np.asarray(delay, dtype=np.float64)
    if d.size == 0 or np.allclose(d, 0.0):
        return ir
    if d.ndim == 2 and d.shape[0] == 1:
        d = np.repeat(d, ir.shape[0], axis=0)
    if d.shape != ir.shape[:2]:
        print(f"[warn] Data.Delay 形状 {d.shape} 与 IR {ir.shape[:2]} 不匹配，已跳过")
        return ir

    shift = np.rint(d * sample_rate).astype(np.int64)
    if not np.any(shift):
        return ir
    out = np.zeros_like(ir)
    for m in range(ir.shape[0]):
        for c in range(ir.shape[1]):
            s = int(shift[m, c])
            if s >= 0:
                if s < ir.shape[-1]:
                    out[m, c, s:] = ir[m, c, : ir.shape[-1] - s]
            else:
                out[m, c, : ir.shape[-1] + s] = ir[m, c, -s:]
    print(f"[info] 已剥离 Data.Delay：min={d.min()*1000:.3f} ms "
          f"max={d.max()*1000:.3f} ms")
    return out


def _minimum_phase_from_logmag(logmag: np.ndarray, nfft: int) -> np.ndarray:
    """
    由对数幅度谱构造最小相位冲激响应（同态/倒谱法，不依赖 scipy 版本）。

    logmag 长度必须是 nfft//2 + 1（rfft 网格）。返回长度 nfft 的因果 FIR。

    为什么必须最小相位：零相位滤波器是对称的，只能用循环卷积施加，预振铃会
    折回到 IR 尾部并污染 ITD。最小相位是因果的，直接线性卷积再截断即可，而且
    对**所有方向**用同一个滤波器，相对 ITD 完整保留。
    """
    full = np.concatenate([logmag, logmag[-2:0:-1]])
    cep = np.fft.irfft(full, n=nfft)
    fold = np.zeros(nfft)
    half = nfft // 2
    fold[0] = cep[0]
    fold[1:half] = 2.0 * cep[1:half]
    fold[half] = cep[half]
    return np.fft.irfft(np.exp(np.fft.rfft(fold)), n=nfft)


def diffuse_field_eq(ir: np.ndarray, el_deg: np.ndarray, taps: int = 128) -> np.ndarray:
    """
    扩散场均衡：求出立体角加权的全向平均功率谱，取其逆作为**双耳公共**滤波器。

    为什么是公共滤波器：DF 均衡的目的是消掉"与方向无关"的整体频响（麦克风、
    耳道、测量链），保留"随方向变化"的部分（ILD/ITD/耳廓陷波）。如果对左右耳
    分别求谱再分别均衡，就会把 ILD 也一起抹平 —— 那是灾难。

    注意：这不是"高度修正"。它会压低 2–4 kHz（耳平面方向的谱特征），
    对感知高度的实际影响必须靠听感 A/B 判定，不能假定它会让声音变低。
    """
    n = ir.shape[-1]
    if n < 64:
        return ir
    nfft = 1
    while nfft < 4 * n:
        nfft *= 2
    freqs = np.fft.rfftfreq(nfft, d=1.0 / 48000.0)

    win = np.hanning(n)
    # 立体角权重：按 cos(el) 加权，避免极点附近点被过度计入
    w = np.abs(np.cos(np.deg2rad(el_deg))) + 1e-3
    w = w / w.sum()

    acc = np.zeros(freqs.shape[0], dtype=np.float64)
    for m in range(ir.shape[0]):
        seg = 0.5 * (ir[m, 0] + ir[m, 1]) * win
        acc += w[m] * np.abs(np.fft.rfft(seg, n=nfft)) ** 2
    acc = np.maximum(acc, 1e-20)

    # 1/3 倍频程平滑
    smooth = np.empty_like(acc)
    for i, f in enumerate(freqs):
        lo, hi = max(f / 2 ** (1 / 6), 1.0), f * 2 ** (1 / 6)
        mask = (freqs >= lo) & (freqs <= hi)
        smooth[i] = acc[mask].mean() if mask.any() else acc[i]

    # 以 1 kHz 为基准求逆，限幅 ±12 dB，100 Hz–16 kHz 之外完全不处理
    ref_idx = int(np.argmin(np.abs(freqs - 1000.0)))
    ratio = np.maximum(smooth[ref_idx] / np.maximum(smooth, 1e-20), 1e-20)
    inv_db = np.clip(10 * np.log10(ratio), -12.0, 12.0)
    band = (freqs >= 100.0) & (freqs <= 16000.0)
    logmag = np.where(band, inv_db * (np.log(10) / 20.0), 0.0)

    # 最小相位、因果 —— 可以做线性卷积，不会把预振铃折回 IR 尾部
    h = _minimum_phase_from_logmag(logmag, nfft)[:taps]
    h = h * np.hanning(2 * taps)[:taps]
    h = h.astype(np.float64)

    out = np.zeros_like(ir)
    for m in range(ir.shape[0]):
        for c in range(2):
            out[m, c] = np.convolve(ir[m, c], h)[:n]
    peak = np.max(np.abs(out))
    if peak > 0:
        out *= 0.9 / peak
    print(f"[info] 扩散场均衡：{taps} tap 最小相位公共滤波器，{nfft} 点分析，"
          f"1 kHz 基准，限幅 ±12 dB，峰值归一到 0.9")
    return out.astype(np.float32)


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--input", required=True, help="SOFA 文件路径")
    ap.add_argument("--output", required=True, help="输出 .bin 路径")
    ap.add_argument("--rate", type=int, default=48000, help="目标采样率，默认 48000")
    ap.add_argument("--taps", type=int, default=576, help="重采样后统一到该长度（截断或补零）")
    ap.add_argument("--strip-delay", action="store_true",
                    help="读取并剥离 Data.Delay（非零时必需，否则 ITD 会被少算）")
    ap.add_argument("--df-eq", action="store_true",
                    help="扩散场均衡（双耳公共滤波器，不改方向间差异）")
    ap.add_argument("--rings", type=float, default=None, metavar="DEG",
                    help="只保留 |el| <= DEG 的测量点，用于压体积")
    args = ap.parse_args()

    with h5py.File(args.input, "r") as f:
        convention = f.attrs.get("SOFAConventions", b"").decode() if "SOFAConventions" in f.attrs else ""
        if convention and convention != "SimpleFreeFieldHRIR":
            print(f"[warn] SOFAConventions={convention}，本脚本按 SimpleFreeFieldHRIR 处理")

        subject = ""
        for key in ("ListenerShortName", "DatabaseName"):
            if key in f.attrs:
                v = f.attrs[key]
                subject = (v.decode() if isinstance(v, bytes) else str(v)) + subject
        sp = f["SourcePosition"][()]           # (M,3): azimuth, elevation, radius (degree, degree, metre)
        ir = f["Data.IR"][()]                  # (M,2,N): channel 0 = 左耳, 1 = 右耳
        src_rate = float(np.asarray(f["Data.SamplingRate"]).reshape(-1)[0])
        delay = f["Data.Delay"][()] if "Data.Delay" in f else np.zeros((1, 2))

    num_pos = sp.shape[0]
    if ir.shape[0] != num_pos or ir.shape[1] != 2:
        raise SystemExit(f"Data.IR 形状异常: {ir.shape}")

    if args.strip_delay:
        ir = strip_delay(ir.astype(np.float64), delay, src_rate)

    # 只保留近水平面的环（移动端体积控制）
    if args.rings is not None:
        keep = np.abs(sp[:, 1]) <= args.rings + 1e-6
        if keep.sum() < 8:
            raise SystemExit(f"--rings {args.rings} 后只剩 {int(keep.sum())} 个点，太少")
        print(f"[info] --rings {args.rings}°: {num_pos} -> {int(keep.sum())} 个测量点")
        sp = sp[keep]
        ir = ir[keep]
        num_pos = sp.shape[0]

    ir = resample_ir(ir, src_rate, args.rate)

    if args.df_eq:
        ir = diffuse_field_eq(ir, sp[:, 1])

    n_res = ir.shape[-1]
    if n_res < args.taps:
        ir = np.pad(ir, ((0, 0), (0, 0), (0, args.taps - n_res)))
    else:
        ir = ir[..., : args.taps]
    ir = np.ascontiguousarray(ir, dtype=np.float32)

    # SOFA spherical -> SDK 笛卡尔单位向量
    # SOFA: x=前, y=左, z=上；az 正=左，el 正=上
    # SDK : +X=right, +Y=up, -Z=ahead
    #   sdk.x = -cos(el)*sin(az)   (左 -> -X)
    #   sdk.y =  sin(el)
    #   sdk.z = -cos(el)*cos(az)
    az = np.deg2rad(sp[:, 0].astype(np.float64))
    el = np.deg2rad(sp[:, 1].astype(np.float64))
    ce = np.cos(el)
    dirs = np.stack([-ce * np.sin(az), np.sin(el), -ce * np.cos(az)], axis=1).astype(np.float32)
    norms = np.linalg.norm(dirs, axis=1, keepdims=True)
    dirs = dirs / np.maximum(norms, 1e-9)

    header = struct.pack(
        "<8s6I",
        MAGIC,
        VERSION,
        num_pos,
        args.taps,
        2,
        args.rate,
        0,
    )
    with open(args.output, "wb") as o:
        o.write(header)
        o.write(np.ascontiguousarray(dirs, dtype="<f4").tobytes())
        o.write(ir.astype("<f4").tobytes())

    # 自检：打印左右线索，确认没有把左右写反
    def nearest(a, e):
        d = ((sp[:, 0] - a + 180) % 360 - 180) ** 2 + (sp[:, 1] - e) ** 2 * 10
        return int(np.argmin(d))

    print(f"写出 {args.output}")
    print(f"  numPos={num_pos} numTaps={args.taps} channels=2 rate={args.rate} "
          f"(源 {src_rate:.0f} Hz, 重采样后 {n_res} taps)")
    if subject:
        print(f"  被试/数据库: {subject}")
    print(f"  文件 {8 + 24 + num_pos * 12 + num_pos * 2 * args.taps * 4} bytes")
    for a in (0, 90, 180, 270):
        i = nearest(a, 0)
        l, r = ir[i, 0], ir[i, 1]
        ild = 20 * np.log10(np.sqrt(np.mean(l * l)) / (np.sqrt(np.mean(r * r)) + 1e-12))
        pl, pr = int(np.argmax(np.abs(l))), int(np.argmax(np.abs(r)))
        itd_ms = (pr - pl) * 1000.0 / args.rate   # 正值 = 左耳先到
        print(f"  az={a:3d} -> ILD(L/R)={ild:+6.2f} dB  ITD={itd_ms:+.3f} ms  dir={dirs[i]}")

    # 自检：仰角覆盖范围。下半球缺失时最近邻会静默钳位，这里必须报出来。
    els = sp[:, 1]
    print(f"  仰角覆盖: [{els.min():.1f}°, {els.max():.1f}°]  "
          f"共 {len(np.unique(np.round(els, 3)))} 个仰角环")
    if els.min() > -60.0:
        print(f"  ⚠️ 下半球不足（最低只到 {els.min():.1f}°）：比它更低的请求会被静默钳位。")


if __name__ == "__main__":
    main()
