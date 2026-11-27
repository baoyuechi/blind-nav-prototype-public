#pragma once

#include <string>

/**
 * 直接调用 Steam Audio C API 读取 IPLBinauralEffectParams.peakDelays，
 * 用于诊断「HRIR 含 ITD 但渲染输出 ITD=0」这一现象。
 * 仅在链接了 macOS libphonon.dylib 的构建里可用。
 */
int runPhononDiag(const std::string& sofaPath, int sampleRate, int frameSize);
