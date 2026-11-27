#include "audio_output.h"

#include <algorithm>
#include <cstring>

#include <android/log.h>

namespace {
constexpr const char* kTag = "SpatialOboe";
constexpr int kScratchFrames = 4096;
}  // namespace

AudioOutput::AudioOutput(hrtf::BinauralEngine* engine, TickSource* tick, int sampleRate)
    : engine_(engine), tick_(tick), sampleRate_(sampleRate) {
    mono_.assign(kScratchFrames, 0.0f);
}

AudioOutput::~AudioOutput() { stop(); }

bool AudioOutput::open() {
    if (stream_) return true;
    if (!engine_ || !tick_) return false;

    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output);
    builder.setPerformanceMode(oboe::PerformanceMode::LowLatency);
    builder.setSharingMode(oboe::SharingMode::Exclusive);
    builder.setFormat(oboe::AudioFormat::Float);
    builder.setChannelCount(2);
    builder.setSampleRate(sampleRate_);
    builder.setDataCallback(shared_from_this());
    // 与 Speaker 对齐：导航类语音通道，走用户能用药量键调的那条流
    builder.setUsage(oboe::Usage::AssistanceNavigationGuidance);
    builder.setContentType(oboe::ContentType::Speech);

    oboe::Result r = builder.openStream(stream_);
    if (r != oboe::Result::OK || !stream_) {
        __android_log_print(ANDROID_LOG_WARN, kTag,
                            "Exclusive open failed (%d), fallback to Shared",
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

    __android_log_print(
        ANDROID_LOG_INFO, kTag,
        "stream opened: api=%s sr=%d ch=%d framesPerBurst=%d bufferFrames=%d capacity=%d",
        stream_->getAudioApi() == oboe::AudioApi::AAudio ? "AAudio" : "OpenSLES",
        stream_->getSampleRate(), stream_->getChannelCount(), stream_->getFramesPerBurst(),
        stream_->getBufferSizeInFrames(), stream_->getBufferCapacityInFrames());
    return true;
}

bool AudioOutput::start() {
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

void AudioOutput::stop() {
    running_.store(false, std::memory_order_relaxed);
    auto s = stream_;
    if (s) {
        s->requestStop();
        // close() 会等回调返回，这是"先停流再析构引擎"的同步点
        s->close();
    }
    stream_.reset();
}

void AudioOutput::close() { stop(); }

oboe::DataCallbackResult AudioOutput::onAudioReady(oboe::AudioStream* audioStream,
                                                   void* audioData, int32_t numFrames) {
    // RT 回调：零分配、零锁、零文件 IO、零日志
    auto* out = static_cast<float*>(audioData);
    if (!out || numFrames <= 0 || audioStream->getChannelCount() != 2) {
        return oboe::DataCallbackResult::Continue;
    }
    framesPerCallback_.store(numFrames, std::memory_order_relaxed);

    if (!running_.load(std::memory_order_relaxed) || !engine_ || !tick_) {
        std::memset(out, 0, static_cast<size_t>(numFrames) * 2u * sizeof(float));
        return oboe::DataCallbackResult::Continue;
    }

    int offset = 0;
    while (offset < numFrames) {
        const int n = std::min(numFrames - offset, kScratchFrames);
        if (n != numFrames) {
            // 只有异常大的回调才会走到这里：切分会破坏"一次回调一份参数快照"，
            // 记一条事件便于事后判断是不是设备 burst 异常。
            xruns_.fetch_add(1, std::memory_order_relaxed);
        }

        // 1) 取参数快照（seqlock，无锁）
        const CueParams p = tick_->snapshot();

        // 2) 方向变了才下发。唯一写者就是本线程——引擎的 seqlock 不支持并发写。
        if (p.epoch != lastEpoch_.load(std::memory_order_relaxed)) {
            engine_->setSourcePosition(
                hrtf::PolarPosition{p.azimuthDeg, p.elevationDeg,
                                    std::max(0.05f, p.distanceM)});
            lastEpoch_.store(p.epoch, std::memory_order_relaxed);
        }

        // 3) 生成 tick 到单声道缓冲
        tick_->render(mono_.data(), n);

        // 4) 逐帧卷积渲染（在 setSourcePosition 之后调用是硬要求）
        float* dst = out + static_cast<size_t>(offset) * 2u;
        const hrtf::Status st = engine_->process(mono_.data(), n, dst);

        // 左右能量（泄漏积分，α=0.01 @ ~4ms/回调 → 时间常数约 0.4 s，覆盖 1–2 个 tick）
        {
            float sqL = 0.0f, sqR = 0.0f;
            for (int i = 0; i < n; ++i) {
                const float l = dst[static_cast<size_t>(i) * 2u];
                const float r = dst[static_cast<size_t>(i) * 2u + 1u];
                sqL += l * l;
                sqR += r * r;
            }
            const float inv = 1.0f / static_cast<float>(n);
            constexpr float kAlpha = 0.01f;
            emaPowL_ += kAlpha * (sqL * inv - emaPowL_);
            emaPowR_ += kAlpha * (sqR * inv - emaPowR_);
            constexpr float kScale = 1e9f;
            constexpr float kCap = 2.0e9f;
            energyL_.store(static_cast<int32_t>(std::min(kCap, emaPowL_ * kScale)),
                           std::memory_order_relaxed);
            energyR_.store(static_cast<int32_t>(std::min(kCap, emaPowR_ * kScale)),
                           std::memory_order_relaxed);
        }

        if (st != hrtf::Status::Ok) {
            std::memset(dst, 0, static_cast<size_t>(n) * 2u * sizeof(float));
            xruns_.fetch_add(1, std::memory_order_relaxed);
        }
        offset += n;
    }
    return oboe::DataCallbackResult::Continue;
}
