#include "mono_source.h"

#include <cmath>

namespace {
constexpr float kPi = 3.14159265358979323846f;

inline float nextWhite(uint32_t& state) noexcept {
    state ^= state << 13;
    state ^= state >> 17;
    state ^= state << 5;
    // [0,1) -> [-1,1)
    return (static_cast<float>(state & 0x00FFFFFFu) / 8388608.0f) - 1.0f;
}
}  // namespace

void MonoSource::init(int sampleRate) noexcept {
    sampleRate_ = sampleRate > 0 ? sampleRate : 48000;
    reset();
}

void MonoSource::reset() noexcept {
    phase_ = 0.0f;
    b0_ = b1_ = b2_ = b3_ = b4_ = b5_ = b6_ = 0.0f;
    rng_ = 0x12345678u;
    pulseCount_ = 0;
}

void MonoSource::render(float* dst, int n) noexcept {
    if (!dst || n <= 0) return;
    const int type = type_.load(std::memory_order_relaxed);

    if (type == kSine) {
        const float inc = 2.0f * kPi * 440.0f / static_cast<float>(sampleRate_);
        for (int i = 0; i < n; ++i) {
            dst[i] = 0.2f * std::sin(phase_);
            phase_ += inc;
            if (phase_ >= 2.0f * kPi) phase_ -= 2.0f * kPi;
        }
        return;
    }

    if (type == kPinkNoise) {
        // Paul Kellet 的一阶 IIR 1/f 近似
        for (int i = 0; i < n; ++i) {
            const float w = nextWhite(rng_);
            b0_ = 0.99886f * b0_ + w * 0.0555179f;
            b1_ = 0.99332f * b1_ + w * 0.0750759f;
            b2_ = 0.96900f * b2_ + w * 0.1538520f;
            b3_ = 0.86650f * b3_ + w * 0.3104856f;
            b4_ = 0.55000f * b4_ + w * 0.5329522f;
            b5_ = -0.7616f * b5_ - w * 0.0168980f;
            const float pink = (b0_ + b1_ + b2_ + b3_ + b4_ + b5_ + b6_ +
                                w * 0.5362f) * 0.11f;
            b6_ = w * 0.115926f;
            dst[i] = pink * 0.8f;
        }
        return;
    }

    // kPulse：每 0.5 秒一个单样本脉冲，最容易听出方向差异
    const int64_t period = static_cast<int64_t>(sampleRate_) / 2;
    for (int i = 0; i < n; ++i) {
        dst[i] = (pulseCount_ % period == 0) ? 0.8f : 0.0f;
        ++pulseCount_;
    }
}
