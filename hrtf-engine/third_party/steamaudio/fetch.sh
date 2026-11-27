#!/usr/bin/env bash
# 取 Steam Audio 4.8.1 官方 SDK 中的 phonon.h 与 Android arm64 libphonon.so。
# 只在本脚本被显式调用时才运行；本阶段（第一阶段）不自动执行下载验证。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
SA_DIR="$ROOT/hrtf-engine/third_party/steamaudio"
JNI_DIR="$ROOT/hrtfdemo/src/main/jniLibs/arm64-v8a"

VERSION="4.8.1"
ZIP_NAME="steamaudio_${VERSION}.zip"
EXPECT_SHA256="4a0aa5ec1176f38f0b0993a37c2259d9e86f27e22d5e24f83ec4c3cb9a1d5449"
DIRECT="https://github.com/ValveSoftware/steam-audio/releases/download/v${VERSION}/${ZIP_NAME}"
MIRROR="https://ghproxy.net/${DIRECT}"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

echo "[1/5] 下载 ${ZIP_NAME} ..."
if ! curl -fL --retry 2 -o "$WORK/$ZIP_NAME" "$DIRECT"; then
  echo "  直连失败（常见于 release-assets.githubusercontent.com 502），改用镜像 ..."
  curl -fL --retry 2 -o "$WORK/$ZIP_NAME" "$MIRROR"
fi

echo "[2/5] 校验 sha256 ..."
ACTUAL="$(shasum -a 256 "$WORK/$ZIP_NAME" | awk '{print $1}')"
if [ "$ACTUAL" != "$EXPECT_SHA256" ]; then
  echo "sha256 不匹配：期望 $EXPECT_SHA256，实际 $ACTUAL" >&2
  exit 1
fi

echo "[3/5] 只解压需要的三个文件 ..."
unzip -o -j "$WORK/$ZIP_NAME" \
  "steamaudio/include/phonon.h" -d "$SA_DIR/include"
unzip -o -j "$WORK/$ZIP_NAME" \
  "steamaudio/lib/android-armv8/libphonon.so" -d "$JNI_DIR"
# macOS universal 库，供 hrtf-probe 的离线 HRTF 验证使用
unzip -o -j "$WORK/$ZIP_NAME" \
  "steamaudio/lib/osx/libphonon.dylib" -d "$SA_DIR/lib/osx"

echo "[4/5] 确认架构 ..."
file "$JNI_DIR/libphonon.so"
lipo -info "$SA_DIR/lib/osx/libphonon.dylib"

echo "[5/5] 清理临时 zip（约 173 MiB）..."
echo "完成：$SA_DIR/include/phonon.h"
echo "完成：$JNI_DIR/libphonon.so"
echo "完成：$SA_DIR/lib/osx/libphonon.dylib"
