#!/usr/bin/env bash
# 下载 SADIE II HRIR SOFA 数据（Apache-2.0，University of York）。
#
# 为什么需要这一步：当前使用的 MIT KEMAR 数据文件自带
#   License = "No license provided, ask the author for permission"
# 正式分发前必须取得授权或替换掉它。SADIE II 是 Apache-2.0，原生 48 kHz，
# 且覆盖全球面（含下半球），可以一次性解决许可、重采样、下半球缺失三件事。
#
# 用法：
#   bash hrtf-engine/tools/fetch_sadie.sh [输出目录]
#   （默认输出到 hrtf-engine/data/sadie/，该目录已在 .gitignore 中忽略）
#
# 如果本机网络访问不了 zenodo（常见：企业代理返回 502），请手动下载：
#   https://zenodo.org/records/12092466/files/D1_HRIR_SOFA.zip?download=1
#   https://zenodo.org/records/12092466/files/H3_HRIR_SOFA.zip?download=1
# 然后把 zip 放进输出目录，再执行脚本（脚本会检测已存在的 zip 并跳过下载）。

set -euo pipefail

OUT_DIR="${1:-$(cd "$(dirname "$0")/.." && pwd)/data/sadie}"
mkdir -p "$OUT_DIR"

# D1 = Neumann KU100 假人头（8802 点，最密）
# H3 = 真人受试者（2818 点，用来对比「换一套通用 HRTF 是否更贴耳平面」）
FILES=(
  "D1_HRIR_SOFA.zip|https://zenodo.org/records/12092466/files/D1_HRIR_SOFA.zip?download=1|4850c1eb8e63e2d4f605edcdb4d5c883"
  "H3_HRIR_SOFA.zip|https://zenodo.org/records/12092466/files/H3_HRIR_SOFA.zip?download=1|"
)

echo "== SADIE II HRIR 下载 =="
echo "输出目录: $OUT_DIR"
echo

FAILED=0
for entry in "${FILES[@]}"; do
  IFS='|' read -r name url md5 <<< "$entry"
  dest="$OUT_DIR/$name"

  if [ -f "$dest" ]; then
    echo "[skip] $name 已存在"
  else
    echo "[get ] $name"
    if ! curl -fL --retry 2 --connect-timeout 20 -o "$dest.part" "$url"; then
      rm -f "$dest.part"
      echo "  ✗ 下载失败。这台机器可能被代理拦截了 zenodo.org。"
      echo "    请手动下载后放到: $dest"
      FAILED=1
      continue
    fi
    mv "$dest.part" "$dest"
  fi

  if [ -n "$md5" ]; then
    actual=$(md5 -q "$dest" 2>/dev/null || md5sum "$dest" | cut -d' ' -f1)
    if [ "$actual" = "$md5" ]; then
      echo "  ✓ md5 校验通过"
    else
      echo "  ⚠️ md5 不匹配（期望 $md5，实际 $actual）。可能是新版本，请核对后再用。"
    fi
  fi

  if command -v unzip >/dev/null 2>&1; then
    unzip -o -q "$dest" -d "$OUT_DIR" && echo "  ✓ 已解压"
  else
    echo "  （未找到 unzip，请手动解压 $dest）"
  fi
done

echo
if [ "$FAILED" -ne 0 ]; then
  echo "部分文件没能下载。手动下载地址："
  echo "  D1: https://zenodo.org/records/12092466/files/D1_HRIR_SOFA.zip?download=1"
  echo "  H3: https://zenodo.org/records/12092466/files/H3_HRIR_SOFA.zip?download=1"
  exit 1
fi

cat <<'EOF'
== 下一步：导出成 SDK 的二进制表 ==

  # KU100（假人头，密度最高）
  .venv-sem/bin/python hrtf-engine/tools/export_hrtf_table.py \
    --input hrtf-engine/data/sadie/D1_HRIR_SOFA.sofa \
    --output hrtfdemo/src/main/assets/hrtf_table_sadie_d1.bin \
    --strip-delay --rings 45

  # H3（真人受试者，用于对比「换一套通用 HRTF」）
  .venv-sem/bin/python hrtf-engine/tools/export_hrtf_table.py \
    --input hrtf-engine/data/sadie/H3_HRIR_SOFA.sofa \
    --output hrtfdemo/src/main/assets/hrtf_table_sadie_h3.bin \
    --strip-delay --rings 45

关于 --df-eq：**默认不要加**。实测在本仓库的 MIT KEMAR 表上，扩散场均衡会把
az=±90° 的 ILD 从 11.78 dB 压到 6.70 dB —— 因为它衰减了 2–4 kHz，而头部遮蔽
最强的正是这一段。左右定位是当前最可靠的线索，不值得为了音色平坦去换。
只在想对比音色时加 --df-eq，并且重新看一遍 ILD。

EOF
