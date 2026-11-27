#pragma once

#include <cstdint>
#include <string>
#include <vector>

enum class SourceType { kSine, kPink, kPulse, kWhite, kWav };

/** 生成单声道测试信号。pulse 是宽带脉冲串，最适合验证 ITD/ILD 方向性。 */
std::vector<float> generateMono(SourceType type, int sampleRate, float seconds,
                                const std::vector<float>& wavMono = {});

const char* sourceTypeName(SourceType t);
