#include "source_gen.h"

#include <algorithm>
#include <cmath>

const char* sourceTypeName(SourceType t) {
    switch (t) {
        case SourceType::kSine:  return "sine440";
        case SourceType::kPink:  return "pink";
        case SourceType::kPulse: return "pulse";
        case SourceType::kWhite: return "white";
        case SourceType::kWav:   return "wav";
    }
    return "unknown";
}

std::vector<float> generateMono(SourceType type, int sampleRate, float seconds,
                                const std::vector<float>& wavMono) {
    const size_t n = static_cast<size_t>(sampleRate * std::max(0.01f, seconds));
    std::vector<float> out;
    if (type == SourceType::kWav) {
        out = wavMono;
        if (out.empty()) out.assign(n, 0.0f);
        return out;  // 采样率不一致由调用方判断是否提醒
    }
    out.assign(n, 0.0f);

    if (type == SourceType::kSine) {
        constexpr float kPi = 3.14159265358979323846f;
        float phase = 0.0f;
        const float inc = 2.0f * kPi * 440.0f / static_cast<float>(sampleRate);
        for (size_t i = 0; i < n; ++i) {
            out[i] = 0.25f * std::sin(phase);
            phase += inc;
            if (phase >= 2.0f * kPi) phase -= 2.0f * kPi;
        }
        return out;
    }

    uint32_t rng = 0x9E3779B9u;
    auto white = [&rng]() -> float {
        rng ^= rng << 13;
        rng ^= rng >> 17;
        rng ^= rng << 5;
        return (static_cast<float>(rng & 0x00FFFFFFu) / 8388608.0f) - 1.0f;
    };

    if (type == SourceType::kWhite) {
        for (size_t i = 0; i < n; ++i) out[i] = 0.25f * white();
        return out;
    }

    if (type == SourceType::kPink) {
        float b0 = 0, b1 = 0, b2 = 0, b3 = 0, b4 = 0, b5 = 0, b6 = 0;
        for (size_t i = 0; i < n; ++i) {
            const float w = white();
            b0 = 0.99886f * b0 + w * 0.0555179f;
            b1 = 0.99332f * b1 + w * 0.0750759f;
            b2 = 0.96900f * b2 + w * 0.1538520f;
            b3 = 0.86650f * b3 + w * 0.3104856f;
            b4 = 0.55000f * b4 + w * 0.5329522f;
            b5 = -0.7616f * b5 - w * 0.0168980f;
            const float pink = (b0 + b1 + b2 + b3 + b4 + b5 + b6 +
                                w * 0.5362f) * 0.11f;
            b6 = w * 0.115926f;
            out[i] = pink * 0.9f;
        }
        return out;
    }

    // kPulse：每 40 ms 一个单样本脉冲（比 0.5 s 更适合互相关测 ITD），
    // 宽带、有明显瞬态，最容易从 L/R 差异里读出方向。
    const size_t period = static_cast<size_t>(sampleRate * 0.04f);
    for (size_t i = 0; i < n; ++i) {
        out[i] = (i % period == 0) ? 0.85f : 0.0f;
    }
    return out;
}
