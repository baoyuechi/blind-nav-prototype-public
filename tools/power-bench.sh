#!/usr/bin/env bash
# 对比不同「相机采集帧率 / 分析帧率」下的资源占用。
#
# 为什么不用电量百分比：1% 的精度在几分钟内看不出差异，噪声比信号大。
# 这里用两个更灵敏的代理指标：
#   1) 进程 CPU 时间增量（/proc/<pid>/stat 的 utime+stime）→ 单核百分比
#   2) HAL 的 preview fps（logcat 里 CamX 打的 "preview fps is X"）→ 确认采集真的降了
#
# 用法：
#   ./tools/power-bench.sh            # 默认测 6 和 3 两档分析帧率
#   ./tools/power-bench.sh 12 6 3     # 自定义档位
#
# 前提：设备已连、App 已装。脚本会自动唤醒屏幕——屏幕一睡 CameraX 就停投帧，
# 采到的数据全是假的（这个坑已经踩过两次）。
set -uo pipefail

export ANDROID_HOME="$HOME/android-toolchain/sdk"
ADB="$ANDROID_HOME/platform-tools/adb"
PKG="com.example.yolo26n"
PY="$HOME/.workbuddy/binaries/python/envs/default/bin/python"
SECS="${SECS:-6}"

"$ADB" get-state >/dev/null 2>&1 || { echo "没有设备"; exit 1; }

wake() {
    "$ADB" shell wm dismiss-keyguard >/dev/null 2>&1 || true
    "$ADB" shell cmd power wakeup >/dev/null 2>&1 || true
}

wake
echo "档位(分析fps)  实测FPS  infer     占空比   进程CPU   采集fps"
echo "----------------------------------------------------------------"

for F in "${@:-6 3}"; do
    "$ADB" logcat -c
    "$ADB" shell am start -S -n "$PKG/.MainActivity" --ei fps "$F" >/dev/null 2>&1
    sleep 12
    wake   # 长时间等待可能又睡了

    W=$("$ADB" shell dumpsys power 2>/dev/null | grep -m1 -oE "mWakefulness=[A-Za-z]+" | cut -d= -f2)
    [ "$W" != "Awake" ] && { echo "$F  屏幕未唤醒($W)，数据不可信，跳过"; continue; }

    P=$("$ADB" shell pidof "$PKG" | tr -d '\r' | head -1)
    [ -z "$P" ] && { echo "$F  进程不在，跳过"; continue; }

    S0=$("$ADB" shell cat "/proc/$P/stat")
    T0=$(date +%s)
    sleep "$SECS"
    S1=$("$ADB" shell cat "/proc/$P/stat")
    T1=$(date +%s)

    LOG=$("$ADB" logcat -d -s Yolo26 2>/dev/null | grep "fps=" | tail -6)
    CAP=$("$ADB" logcat -d 2>/dev/null | grep -oE "preview fps is [0-9.]+" | tail -1)

    "$PY" - "$F" "$S0" "$S1" "$T0" "$T1" "$LOG" "$CAP" <<'PY' 2>/dev/null
import sys, re, statistics
f, s0, s1, t0, t1, log, cap = sys.argv[1:8]
dt = int(t1) - int(t0)
a, b = s0.split(), s1.split()
# utime/stime 是第 14/15 字段，USER_HZ 固定 100
cpu = ((int(b[13]) - int(a[13])) + (int(b[14]) - int(a[14]))) / 100 / dt * 100
rows = [tuple(map(float, m)) for m in
        re.findall(r"fps=([\d.]+).*?infer=([\d.]+)ms", log)]
if not rows:
    print(f"{f:>10}  无 fps 日志")
else:
    fv = statistics.median(r[0] for r in rows)
    iv = statistics.median(r[1] for r in rows)
    print(f"{f:>10}{fv:>9.1f}{iv:>9.1f}ms{fv*iv/10:>9.1f}%{cpu:>9.1f}%   {cap or '?'}")
PY
done

echo
echo "参考基线（26 采集 / 10 分析）：CPU 43.7%"
