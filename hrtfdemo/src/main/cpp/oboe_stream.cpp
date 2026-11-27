#include "oboe_stream.h"

#include <algorithm>
#include <cstring>

#include <android/log.h>

namespace {
constexpr const char* kTag = "HrtfOboe";
constexpr int kScratchFrames = 8192;  // 足够覆盖常见 low-latency 回调帧数
}  // namespace

OboeStream::OboeStream(hrtf::BinauralEngine* engine, MonoSource* source,
                       std::atomic<int>* framesPerCallback, int sampleRate)
    : engine_(engine),
      source_(source),
      framesPerCallback_(framesPerCallback),
      sampleRate_(sampleRate) {
    scratchMono_.assign(kScratchFrames, 0.0f);
}

bool OboeStream::open() {
    if (stream_) return true;
    if (!engine_ || !source_) return false;

    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output);
    builder.setPerformanceMode(oboe::PerformanceMode::LowLatency);
    builder.setSharingMode(oboe::SharingMode::Exclusive);
    builder.setFormat(oboe::AudioFormat::Float);
    builder.setChannelCount(2);
    builder.setSampleRate(sampleRate_);
    builder.setDataCallback(shared_from_this());

    oboe::Result r = builder.openStream(stream_);
    if (r != oboe::Result::OK || !stream_) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
                            "Exclusive open failed (%d), falling back to Shared",
                            static_cast<int>(r));
        stream_.reset();
        builder.setSharingMode(oboe::SharingMode::Shared);
        r = builder.openStream(stream_);
    }
    if (r != oboe::Result::OK || !stream_) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "openStream failed: %d",
                            static_cast<int>(r));
        stream_.reset();
        return false;
    }
    __android_log_print(ANDROID_LOG_INFO, kTag,
                        "stream opened: sr=%d framesPerBurst=%d channels=%d backend=%s",
                        stream_->getSampleRate(), stream_->getFramesPerBurst(),
                        stream_->getChannelCount(),
                        stream_->getAudioApi() == oboe::AudioApi::AAudio ? "AAudio"
                                                                        : "OpenSLES");
    return true;
}

bool OboeStream::start() {
    if (!open()) return false;
    const oboe::Result r = stream_->requestStart();
    if (r != oboe::Result::OK) {
        __android_log_print(ANDROID_LOG_ERROR, kTag, "requestStart failed: %d",
                            static_cast<int>(r));
        return false;
    }
    running_.store(true, std::memory_order_relaxed);
    return true;
}

void OboeStream::stop() {
    running_.store(false, std::memory_order_relaxed);
    if (stream_) stream_->requestStop();
    close();
}

void OboeStream::close() {
    if (!stream_) return;
    stream_->close();
    stream_.reset();
}

oboe::DataCallbackResult OboeStream::onAudioReady(oboe::AudioStream* audioStream,
                                                  void* audioData,
                                                  int32_t numFrames) {
    // 实时回调：零分配、零锁、零文件 IO、零阻塞。
    auto* out = static_cast<float*>(audioData);
    const int32_t channels = audioStream->getChannelCount();
    if (channels != 2 || !out || numFrames <= 0) {
        return oboe::DataCallbackResult::Continue;
    }
    if (framesPerCallback_) {
        framesPerCallback_->store(numFrames, std::memory_order_relaxed);
    }
    if (!running_.load(std::memory_order_relaxed) || !engine_ || !source_) {
        std::memset(out, 0, static_cast<size_t>(numFrames) * 2u * sizeof(float));
        return oboe::DataCallbackResult::Continue;
    }

    int offset = 0;
    const int chunk = static_cast<int>(scratchMono_.size());
    while (offset < numFrames) {
        const int n = std::min(numFrames - offset, chunk);
        source_->render(scratchMono_.data(), n);
        engine_->process(scratchMono_.data(), n,
                         out + static_cast<size_t>(offset) * 2u);
        offset += n;
    }
    return oboe::DataCallbackResult::Continue;
}
