#include "tick_source.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace {

constexpr float kPi = 3.14159265358979f;

/** 三路非谐波分音：低频给 ITD 与"body"，高频给 ILD 与耳廓谱陷波。 */
struct Partial {
    float freqHz;
    float tauSec;   // 指数衰减时间常数
    float amp;
};
constexpr Partial kPartials[] = {
    {620.0f, 0.0140f, 0.45f},
    {1750.0f, 0.0070f, 0.30f},
    {3900.0f, 0.0035f, 0.25f},
};
constexpr float kTickSeconds = 0.048f;      // 48 ms
constexpr float kAttackSeconds = 0.0012f;   // 1.2 ms raised-cosine

}  // namespace

void TickSource::prepare(int sampleRate) {
    sampleRate_ = sampleRate;
    waveLen_ = static_cast<int>(kTickSeconds * static_cast<float>(sampleRate));
    wave_.assign(static_cast<size_t>(waveLen_), 0.0f);

    float peak = 0.0f;
    for (int i = 0; i < waveLen_; ++i) {
        const float t = static_cast<float>(i) / static_cast<float>(sampleRate);
        float v = 0.0f;
        for (const auto& p : kPartials) {
            v += p.amp * std::exp(-t / p.tauSec) *
                 std::sin(2.0f * kPi * p.freqHz * t);
        }
        // raised-cosine 起振：保住起始沿的 ITD，又不产生 click
        const float attack = std::min(1.0f, t / kAttackSeconds);
        v *= 0.5f - 0.5f * std::cos(kPi * attack);
        wave_[static_cast<size_t>(i)] = v;
        peak = std::max(peak, std::fabs(v));
    }
    if (peak > 1e-6f) {
        const float k = 0.9f / peak;
        for (auto& v : wave_) v *= k;
    }
    // 最后一个样本强制归零：否则被下一个 tick 截断会产生 click
    if (waveLen_ > 0) wave_[static_cast<size_t>(waveLen_ - 1)] = 0.0f;

    sampleCursor_ = 0;
    nextTickAt_ = 0;
    lastTickSample_ = -1;
    phase_ = waveLen_;
    wasActive_ = false;
}

void TickSource::publish(const CueParams& pIn) {
    CueParams p = pIn;
    p.epoch = ++epochCounter_;   // 由写线程负责递增，调用方不要自己填
    // seqlock 写：奇数表示"正在写"
    const uint32_t s = seq_.load(std::memory_order_relaxed);
    seq_.store(s + 1, std::memory_order_relaxed);
    std::atomic_thread_fence(std::memory_order_release);
    slot_ = p;
    seq_.store(s + 2, std::memory_order_release);
}

CueParams TickSource::snapshot() const {
    for (int i = 0; i < 8; ++i) {
        const uint32_t s1 = seq_.load(std::memory_order_acquire);
        if (s1 & 1u) continue;                 // 正在写，重试
        CueParams p = slot_;
        std::atomic_thread_fence(std::memory_order_acquire);
        if (seq_.load(std::memory_order_relaxed) == s1) return p;
    }
    return slot_;                              // 极端情况下的兜底
}

void TickSource::render(float* out, int numFrames) {
    if (!out || numFrames <= 0) return;
    const CueParams p = snapshot();

    if (!p.active) {
        std::memset(out, 0, static_cast<size_t>(numFrames) * sizeof(float));
        // 熄火：重置相位，下次激活立刻出声（用户需要"确认收到"）
        phase_ = waveLen_;
        wasActive_ = false;
        sampleCursor_ += numFrames;
        return;
    }

    if (!wasActive_) {
        // 从"不响"到"响"：立刻触发一次，不等周期
        nextTickAt_ = sampleCursor_;
        wasActive_ = true;
    }

    const float rate = std::max(1.0f, std::min(8.0f, p.rateHz));
    const int64_t periodSamples =
        static_cast<int64_t>(static_cast<float>(sampleRate_) / rate);

    for (int i = 0; i < numFrames; ++i) {
        if (sampleCursor_ >= nextTickAt_) {
            const float tMs = static_cast<float>(sampleCursor_) * 1000.0f /
                               static_cast<float>(sampleRate_);
            float dtMs = 0.0f;
            if (lastTickSample_ >= 0) {
                dtMs = static_cast<float>(sampleCursor_ - lastTickSample_) * 1000.0f /
                       static_cast<float>(sampleRate_);
            }
            pushRecord(tMs, dtMs, p.azimuthDeg, p.elevationDeg);
            lastTickSample_ = sampleCursor_;
            nextTickAt_ = sampleCursor_ + periodSamples;
            phase_ = 0;
        }
        float v = 0.0f;
        if (phase_ < waveLen_) {
            v = wave_[static_cast<size_t>(phase_)] * p.gain;
            ++phase_;
        }
        out[i] = v;
        ++sampleCursor_;
    }
}

void TickSource::pushRecord(float tMs, float dtMs, float az, float el) {
    tickCount_.fetch_add(1, std::memory_order_relaxed);
    const uint32_t w = ringWrite_.load(std::memory_order_relaxed);
    const uint32_t r = ringRead_.load(std::memory_order_acquire);
    if (w - r >= static_cast<uint32_t>(kRingCapacity)) {
        return;   // 满则丢最新一条；宁可丢记录，也不能在 RT 线程里阻塞
    }
    TickRecord& rec = ring_[w % kRingCapacity];
    rec.tMs = tMs;
    rec.dtMs = dtMs;
    rec.azimuthDeg = az;
    rec.elevationDeg = el;
    ringWrite_.store(w + 1, std::memory_order_release);
}

int TickSource::drainTicks(float* outTicks, int maxTicks) {
    if (!outTicks || maxTicks <= 0) return 0;
    uint32_t r = ringRead_.load(std::memory_order_relaxed);
    const uint32_t w = ringWrite_.load(std::memory_order_acquire);
    int n = 0;
    while (r != w && n < maxTicks) {
        const TickRecord& rec = ring_[r % kRingCapacity];
        float* o = outTicks + static_cast<size_t>(n) * 4u;
        o[0] = rec.tMs;
        o[1] = rec.dtMs;
        o[2] = rec.azimuthDeg;
        o[3] = rec.elevationDeg;
        ++r;
        ++n;
    }
    ringRead_.store(r, std::memory_order_release);
    return n;
}
