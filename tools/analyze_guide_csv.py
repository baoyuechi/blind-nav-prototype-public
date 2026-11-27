#!/usr/bin/env python3
"""航向引导 CSV 的事后分析。

用法：
    .venv-sem/bin/python tools/analyze_guide_csv.py <guide_xxx.csv> [--expect-side left|right]

为什么要有这个脚本：户外实测的结论不能靠"感觉它指对了"。
本脚本只输出**可以从文件里复算的数字**——漂移率、死区占比、报警次数、步态干扰比。
"""
import argparse
import csv
import math
import sys


def load(path):
    rows = []
    with open(path, newline="", encoding="utf-8", errors="replace") as f:
        for r in csv.DictReader(f):
            try:
                r["_t"] = int(r["t_ms"])
            except (TypeError, ValueError):
                continue
            rows.append(r)
    return rows


def num(r, k):
    v = r.get(k, "")
    if v in ("", None):
        return None
    try:
        return float(v)
    except ValueError:
        return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("csv")
    ap.add_argument("--expect-side", choices=["left", "right"], default=None,
                    help="原地右转/左转时用来核对符号")
    ap.add_argument("--drift-min", type=float, default=2.0,
                    help="漂移率阈值 °/min（P50）")
    a = ap.parse_args()

    rows = load(a.csv)
    if not rows:
        print("没有可解析的数据行")
        return 2

    ticks = [r for r in rows if r.get("ev") == "tick"]
    span_s = (rows[-1]["_t"] - rows[0]["_t"]) / 1000.0 if len(rows) > 1 else 0
    print(f"文件：{a.csv}")
    print(f"总行 {len(rows)}（tick {len(ticks)}），跨度 {span_s:.1f} s，"
          f"平均 {len(ticks)/max(span_s,1e-6):.1f} Hz")

    # --- 状态占比
    states = {}
    for r in ticks:
        states[r.get("state", "-")] = states.get(r.get("state", "-"), 0) + 1
    total = max(len(ticks), 1)
    print("\n[状态占比]")
    for k, v in sorted(states.items(), key=lambda kv: -kv[1]):
        print(f"  {k:12s} {v:5d}  {100*v/total:5.1f}%")

    # --- 事件
    for ev in ("arm", "lock", "lock_reject", "unlock", "disarm"):
        n = sum(1 for r in rows if r.get("ev") == ev)
        if n:
            print(f"\n[事件] {ev}: {n}")

    # --- 漂移：静止段（walk=0 且 yaw_ok=1）的航向斜率
    still = [r for r in ticks
             if r.get("walk") == "0" and num(r, "hdg_f") is not None and r.get("yaw_ok") == "1"]
    if len(still) > 50:
        t0, t1 = still[0]["_t"], still[-1]["_t"]
        h0, h1 = num(still[0], "hdg_f"), num(still[-1], "hdg_f")
        if t1 > t0:
            d = (h1 - h0 + 540) % 360 - 180   # 最短弧
            rate = d / ((t1 - t0) / 60000.0)
            verdict = "OK" if abs(rate) <= a.drift_min else "超标"
            print(f"\n[漂移] 静止段 {len(still)} 行，{(t1-t0)/60000:.2f} min，"
                  f"航向变化 {d:+.1f}° → {rate:+.2f} °/min  [{verdict}]")
    else:
        print("\n[漂移] 静止样本不足（需要 >50 行 walk=0），跳过")

    # --- 误差分布
    errs = [abs(num(r, "err")) for r in ticks if num(r, "err") is not None]
    if errs:
        errs.sort()
        p = lambda q: errs[min(len(errs) - 1, int(len(errs) * q))]
        rms = math.sqrt(sum(e * e for e in errs) / len(errs))
        print(f"\n[误差] n={len(errs)}  RMS {rms:.1f}°  "
              f"P50 {p(.5):.1f}°  P95 {p(.95):.1f}°  最大 {errs[-1]:.1f}°")

    # --- 报警
    alarms = sum(1 for r in rows if r.get("ev") == "alarm_on")
    if alarms:
        print(f"\n[报警] {alarms} 次，{alarms/max(span_s/60,1e-6):.2f} 次/min")

    # --- 让路（引导被障碍压住的比例）
    arb = [r.get("arb") for r in ticks]
    o = sum(1 for x in arb if x == "o")
    if o:
        print(f"\n[仲裁] 障碍占用 {o}/{len(arb)} = {100*o/max(len(arb),1):.1f}%")

    # --- 符号核对
    if a.expect_side:
        # 引擎约定：az > 0 = 左耳更响 = 提示往左
        cand = [num(r, "az") for r in ticks if num(r, "az") not in (None, 0.0)]
        if cand:
            mean_az = sum(cand) / len(cand)
            ok = (mean_az > 0) if a.expect_side == "left" else (mean_az < 0)
            print(f"\n[符号] 平均 az={mean_az:+.1f}°，期望提示往{a.expect_side} → "
                  f"{'一致' if ok else '❌ 相反（耳机戴反或符号写反）'}")
        else:
            print("\n[符号] 没有非零方位样本（可能全程在死区内）")

    return 0


if __name__ == "__main__":
    sys.exit(main())
