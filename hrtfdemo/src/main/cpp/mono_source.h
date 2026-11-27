#pragma once

#include <atomic>
#include <cstdint>

/** 实时单声道音源合成：零分配、零文件 IO、无随机数库依赖。 */
class MonoSource {
public:
    enum Type : int { kSine = 0, kPinkNoise = 1, kPulse = 2 };

    void init(int sampleRate) noexcept;
    void setType(int type) noexcept { type_.store(type, std::memory_order_relaxed); }
    void reset() noexcept;

    /** 写 n 个单声道样本到 dst。仅在音频回调内调用。 */
    void render(float* dst, int n) noexcept;

private:
    int sampleRate_ = 48000;
    std::atomic<int> type_{kSine};

    float phase_ = 0.0f;          // sine
    float b0_ = 0, b1_ = 0, b2_ = 0, b3_ = 0, b4_ = 0, b5_ = 0, b6_ = 0;  // pink
    uint32_t rng_ = 0x12345678u;  // xorshift
    int64_t pulseCount_ = 0;      // pulse
};
