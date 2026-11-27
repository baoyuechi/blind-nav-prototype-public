#!/usr/bin/env bash
# 一键在 macOS 上验证 HRTF Engine（中间产物，非最终交付物）。
# 只做离线渲染与数值分析：不播放声音、不连接手机、不安装任何东西。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

PROBE="$ROOT/hrtf-probe/build/hrtf_probe"
OUT="$ROOT/hrtf-probe/out"
OUT_PINK="$ROOT/hrtf-probe/out-pink"
OUT_DIRECT="$ROOT/hrtf-probe/out-direct"

echo "[0/6] 编译 hrtf_probe ..."
cmake -S hrtf-probe -B hrtf-probe/build -DCMAKE_BUILD_TYPE=Release >/dev/null
cmake --build hrtf-probe/build -j >/dev/null
mkdir -p "$OUT" "$OUT_PINK" "$OUT_DIRECT"

echo "[1/6] 坐标数学 + ITD 测量自检"
"$PROBE" --selftest | tee "$OUT/selftest.txt"

echo "[2/6] Steam Audio peakDelays 诊断（ITD 去向）"
"$PROBE" --diag | tee "$OUT/diag.txt"

echo "[3/6] 三后端对比 + 方向扫描 + 绕头旋转演示"
"$PROBE" --compare --sweep 30 --orbit --seconds 1.5 \
  --outdir "$OUT" --report "$OUT/report.md" | tee "$OUT/demo.log"

echo "[4/6] 原始 HRIR 卷积后端：方向扫描 + 旋转演示"
"$PROBE" --backend direct --sweep 30 --orbit --seconds 1.5 \
  --outdir "$OUT_DIRECT" --report "$OUT_DIRECT/report.md" | tee "$OUT/direct_scan.log"

echo "[5/6] 连续宽带噪声复测 ITD（默认后端）"
"$PROBE" --backend sofa --source pink --seconds 1.5 --az 90 \
  --outdir "$OUT_PINK" --report "$OUT_PINK/report.md" | tee "$OUT/pink_itd.txt"

echo "[6/6] 把诊断与自检结果并入报告"
{
  echo ""
  echo "## 附录 A · 坐标数学与测量自检"
  echo ""
  echo '```'
  cat "$OUT/selftest.txt"
  echo '```'
  echo ""
  echo "## 附录 B · peakDelays 诊断"
  echo ""
  echo '```'
  cat "$OUT/diag.txt"
  echo '```'
  echo ""
  echo "## 附录 C · 原始 HRIR 卷积后端方向扫描"
  echo ""
  echo '```'
  cat "$OUT/direct_scan.log"
  echo '```'
  echo ""
  echo "## 附录 D · 连续噪声 ITD 复测"
  echo ""
  echo '```'
  cat "$OUT/pink_itd.txt"
  echo '```'
} >> "$OUT/report.md"

echo ""
echo "完成。报告: $OUT/report.md"
echo "试听示例: afplay $OUT/orbit.wav   （声源绕头一圈）"
echo "          afplay $OUT/az_+090.wav （正左方）"
echo "不自动播放，请自行试听。"
