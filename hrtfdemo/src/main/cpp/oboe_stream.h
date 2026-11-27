#pragma once

#include <oboe/Oboe.h>

#include <atomic>
#include <memory>
#include <vector>

#include "hrtf/hrtf_engine.h"
#include "mono_source.h"

/**
 * 音频 I/O 层：唯一引用 Oboe 的地方。
 * SDK 本身对 Oboe 一无所知；本类只负责开流、回调、把 PCM 喂给 BinauralEngine。
 */
class OboeStream final
    : public oboe::AudioStreamDataCallback,
      public std::enable_shared_from_this<OboeStream> {
public:
    OboeStream(hrtf::BinauralEngine* engine, MonoSource* source,
               std::atomic<int>* framesPerCallback, int sampleRate);

    /** 打开输出流（Exclusive 失败时优雅降级 Shared）。可重复调用。 */
    bool open();
    /** 打开（如未打开）并启动。 */
    bool start();
    /** 停止并关闭流；下次 start() 会重新打开。 */
    void stop();
    void close();

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream* audioStream,
                                          void* audioData,
                                          int32_t numFrames) override;

private:
    hrtf::BinauralEngine* engine_ = nullptr;
    MonoSource* source_ = nullptr;
    std::atomic<int>* framesPerCallback_ = nullptr;
    int sampleRate_ = 48000;

    std::shared_ptr<oboe::AudioStream> stream_;
    std::vector<float> scratchMono_;  // create 时预分配，回调内零分配
    std::atomic<bool> running_{false};
};
