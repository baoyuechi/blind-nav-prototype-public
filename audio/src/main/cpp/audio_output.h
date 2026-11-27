#pragma once

#include <oboe/Oboe.h>

#include <atomic>
#include <memory>
#include <vector>

#include "hrtf/hrtf_engine.h"
#include "tick_source.h"

/**
 * 音频 I/O：唯一引用 Oboe 的地方。SDK 对 Oboe 一无所知。
 *
 * 与 hrtfdemo 的 OboeStream 的关键差异：
 *  1. **不做 8192 分片循环**。引擎一次 process() 只取一份参数快照，分片会破坏这个语义；
 *     正常回调（96–480 帧）永远单次调用，只有异常大的回调才切分并计入 xruns。
 *  2. **先下发方位、再 process**。放在后面会让本回调的方向延迟一整拍。
 *  3. 显式设置 usage / content type，与 Speaker 的音量通道对齐。
 */
class AudioOutput final
    : public oboe::AudioStreamDataCallback,
      public std::enable_shared_from_this<AudioOutput> {
public:
    AudioOutput(hrtf::BinauralEngine* engine, TickSource* tick, int sampleRate);
    ~AudioOutput() override;

    bool open();
    bool start();
    void stop();
    void close();

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream* audioStream,
                                          void* audioData,
                                          int32_t numFrames) override;

    int framesPerCallback() const { return framesPerCallback_.load(std::memory_order_relaxed); }
    int bufferFrames() const {
        auto s = stream_;
        return s ? s->getBufferSizeInFrames() : 0;
    }
    int framesPerBurst() const {
        auto s = stream_;
        return s ? s->getFramesPerBurst() : 0;
    }
    int xruns() const { return xruns_.load(std::memory_order_relaxed); }

    /**
     * 左右声道能量的泄漏积分（定点，×1e9）。
     *
     * 为什么需要它：媒体音量为 0 时照样能 tick，但"听不听得见"和"左右对不对"
     * 是两件事。层 A 要验的是后者，而耳朵不可靠（单声道外放、耳机戴反都测不出来），
     * 所以直接量输出缓冲区：ILD = 10*log10(E_L / E_R)。
     *
     * 泄漏积分而不是逐回调瞬时值：tick 是每 250 ms 一次、每次 48 ms，
     * 大多数回调是静音，瞬时 RMS 会一直在 0 与非 0 之间跳。
     */
    int32_t energyL() const { return energyL_.load(std::memory_order_relaxed); }
    int32_t energyR() const { return energyR_.load(std::memory_order_relaxed); }

private:
    hrtf::BinauralEngine* engine_ = nullptr;
    TickSource* tick_ = nullptr;
    int sampleRate_ = 48000;

    std::shared_ptr<oboe::AudioStream> stream_;
    std::vector<float> mono_;          // 预分配，回调内零分配
    std::atomic<bool> running_{false};
    std::atomic<int> framesPerCallback_{0};
    std::atomic<int> xruns_{0};
    std::atomic<uint32_t> lastEpoch_{0};

    // 仅 RT 线程读写；对外只暴露定点化后的原子值
    float emaPowL_ = 0.0f;
    float emaPowR_ = 0.0f;
    std::atomic<int32_t> energyL_{0};
    std::atomic<int32_t> energyR_{0};
};
