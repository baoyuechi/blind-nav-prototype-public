#!/usr/bin/env bash
# 取回 MIT KEMAR HRTF 并导出引擎用的 .bin 表。
#
# 为什么单独一个脚本：这份 HRTF 文件自身写着 "No license provided, ask the author
# for permission"，与「仅需署名 Gardner & Martin 1994」的通行说法冲突，所以**不进仓库**。
# 它只用于本机技术验证；正式分发必须换成 SADIE II（Apache-2.0，见 fetch_sadie.sh）。
#
# 用法：hrtf-engine/tools/fetch_kemar.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
ASSETS="$ROOT/hrtfdemo/src/main/assets"
SOFA="$ASSETS/MIT_KEMAR_normal_pinna.sofa"
BIN="$ASSETS/hrtf_table.bin"
URL="https://raw.githubusercontent.com/hoene/libmysofa/main/share/MIT_KEMAR_normal_pinna.sofa"

mkdir -p "$ASSETS"

if [ ! -f "$SOFA" ]; then
  echo "下载 SOFA -> $SOFA"
  curl -fL --retry 3 -o "$SOFA" "$URL"
else
  echo "SOFA 已存在，跳过下载"
fi

echo "校验（应为 1173158 字节）"
wc -c < "$SOFA"

echo "导出引擎表 -> $BIN"
PY="$ROOT/.venv-sem/bin/python"
[ -x "$PY" ] || PY="python3"
"$PY" "$ROOT/hrtf-engine/tools/export_hrtf_table.py" \
  --input "$SOFA" --output "$BIN"   # 默认参数即「原样导出 Data.IR」，与现有表一致

echo "完成：$(wc -c < "$BIN") 字节"
