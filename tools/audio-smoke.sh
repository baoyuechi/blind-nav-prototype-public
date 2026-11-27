#!/usr/bin/env bash
# 空间音频冒烟辅助（层 A / 层 B）
#
# 层 A：绕开判决，直接灌方位 —— 只验「引擎 + tick + Oboe」
# 层 B：真椅子九格 —— 验「检测 → 判决 → 方位」端到端
#
# 用法：
#   tools/audio-smoke.sh push          # 把 HRTF 表推到设备私有目录（免权限）
#   tools/audio-smoke.sh a 30 4        # 层 A：方位 +30°（= 左）4 Hz；-30 是右
#   tools/audio-smoke.sh off           # 熄火
#   tools/audio-smoke.sh run           # 带 spatial 打开主 App 并抓日志
set -euo pipefail

ADB="${ADB:-$HOME/android-toolchain/sdk/platform-tools/adb}"
PKG="com.example.yolo26n"
TABLE_SRC="$(cd "$(dirname "$0")/.." && pwd)/hrtfdemo/src/main/assets/hrtf_table.bin"
DEST="/sdcard/Android/data/$PKG/files/hrtf_table.bin"

case "${1:-}" in
  push)
    [ -f "$TABLE_SRC" ] || { echo "找不到表：$TABLE_SRC"; exit 1; }
    $ADB shell mkdir -p "/sdcard/Android/data/$PKG/files"
    $ADB push "$TABLE_SRC" "$DEST"
    $ADB shell ls -l "$DEST"
    ;;
  a)
    # 符号约定：引擎逆时针为正 → +30 是左、-30 是右（别写反，这是层 A 的全部意义）
    AZ="${2:-0}"; RATE="${3:-4}"
    $ADB shell am broadcast -n "$PKG/.CueDebugReceiver" --ef az "$AZ" --ef el 0 --ef dist 2 --ef rate "$RATE"
    ;;
  off)
    $ADB shell am broadcast -n "$PKG/.CueDebugReceiver" --ez off true
    ;;
  vol)
    # 这台机上 `cmd media_session volume --set` 与 `input keyevent` 都被拒，
    # 只能从应用内部改。默认 45/150。
    $ADB shell am broadcast -n "$PKG/.CueDebugReceiver" --ei vol "${2:-45}"
    $ADB shell cmd media_session volume --stream 3 --get 2>&1 | tail -1
    ;;
  run)
    $ADB logcat -c
    $ADB shell am start -n "$PKG/.MainActivity" --ez keepon true --ez spatial true --ef height 1.35
    sleep 2
    $ADB logcat -v time -s Yolo26 SpatialAudio SpatialJni SpatialOboe
    ;;
  *)
    sed -n '2,12p' "$0"
    ;;
esac
