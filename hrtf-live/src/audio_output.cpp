#include "audio_output.h"

#include <CoreFoundation/CoreFoundation.h>

#include <algorithm>
#include <cmath>
#include <cstring>
#include <vector>

namespace {

std::string cfToString(CFStringRef s) {
    if (!s) return {};
    char buf[512] = {};
    if (CFStringGetCString(s, buf, sizeof(buf), kCFStringEncodingUTF8)) {
        return std::string(buf);
    }
    return {};
}

bool getCFStringProp(AudioDeviceID dev, AudioObjectPropertySelector sel,
                     AudioObjectPropertyScope scope, std::string& out) {
    AudioObjectPropertyAddress addr{sel, scope, kAudioObjectPropertyElementMain};
    CFStringRef cf = nullptr;
    UInt32 size = sizeof(cf);
    if (AudioObjectGetPropertyData(dev, &addr, 0, nullptr, &size, &cf) != noErr ||
        !cf) {
        return false;
    }
    out = cfToString(cf);
    CFRelease(cf);
    return !out.empty();
}

int outputChannelCount(AudioDeviceID dev) {
    AudioObjectPropertyAddress addr{kAudioDevicePropertyStreamConfiguration,
                                    kAudioDevicePropertyScopeOutput,
                                    kAudioObjectPropertyElementMain};
    UInt32 size = 0;
    if (AudioObjectGetPropertyDataSize(dev, &addr, 0, nullptr, &size) != noErr ||
        size == 0) {
        return 0;
    }
    std::vector<char> raw(size, 0);
    auto* list = reinterpret_cast<AudioBufferList*>(raw.data());
    if (AudioObjectGetPropertyData(dev, &addr, 0, nullptr, &size, list) != noErr) {
        return 0;
    }
    int ch = 0;
    for (UInt32 i = 0; i < list->mNumberBuffers; ++i) {
        ch += static_cast<int>(list->mBuffers[i].mNumberChannels);
    }
    return ch;
}

}  // namespace

std::vector<DeviceInfo> listOutputDevices(std::string& defaultName,
                                          std::string& defaultUid) {
    std::vector<DeviceInfo> result;
    defaultName.clear();
    defaultUid.clear();

    AudioObjectPropertyAddress addr{kAudioHardwarePropertyDevices,
                                    kAudioObjectPropertyScopeGlobal,
                                    kAudioObjectPropertyElementMain};
    UInt32 size = 0;
    if (AudioObjectGetPropertyDataSize(kAudioObjectSystemObject, &addr, 0,
                                       nullptr, &size) != noErr || size == 0) {
        return result;
    }
    std::vector<AudioDeviceID> ids(size / sizeof(AudioDeviceID));
    if (AudioObjectGetPropertyData(kAudioObjectSystemObject, &addr, 0, nullptr,
                                   &size, ids.data()) != noErr) {
        return result;
    }

    AudioDeviceID defaultId = kAudioObjectUnknown;
    AudioObjectPropertyAddress defAddr{
        kAudioHardwarePropertyDefaultOutputDevice,
        kAudioObjectPropertyScopeGlobal, kAudioObjectPropertyElementMain};
    UInt32 defSize = sizeof(defaultId);
    AudioObjectGetPropertyData(kAudioObjectSystemObject, &defAddr, 0, nullptr,
                               &defSize, &defaultId);

    for (AudioDeviceID id : ids) {
        const int channels = outputChannelCount(id);
        if (channels < 2) continue;  // 双耳渲染需要立体声输出
        DeviceInfo d;
        d.id = id;
        d.channels = channels;
        if (!getCFStringProp(id, kAudioObjectPropertyName,
                             kAudioObjectPropertyScopeOutput, d.name)) {
            d.name = "Unknown output device";
        }
        getCFStringProp(id, kAudioDevicePropertyDeviceUID,
                        kAudioObjectPropertyScopeGlobal, d.uid);
        d.isDefault = (id == defaultId);
        if (d.isDefault) {
            defaultName = d.name;
            defaultUid = d.uid;
        }
        result.push_back(std::move(d));
    }
    return result;
}

// ---------------------------------------------------------------------------

AudioOutput::AudioOutput(LiveState& state, int sampleRate, int framesPerBuffer)
    : state_(state),
      sampleRate_(sampleRate),
      frames_(framesPerBuffer),
      mono_(static_cast<size_t>(framesPerBuffer), 0.0f) {}

AudioOutput::~AudioOutput() {
    if (running_) stop();
    if (queue_) {
        AudioQueueDispose(queue_, true);
        queue_ = nullptr;
    }
}

bool AudioOutput::open() {
    if (opened_) return true;

    AudioStreamBasicDescription fmt{};
    fmt.mSampleRate = static_cast<Float64>(sampleRate_);
    fmt.mFormatID = kAudioFormatLinearPCM;
    fmt.mFormatFlags = kAudioFormatFlagIsFloat | kAudioFormatFlagIsPacked;
    fmt.mChannelsPerFrame = 2;
    fmt.mBitsPerChannel = 32;
    fmt.mFramesPerPacket = 1;
    fmt.mBytesPerFrame = 8;    // 2ch * float32
    fmt.mBytesPerPacket = 8;
    fmt.mReserved = 0;

    const OSStatus s = AudioQueueNewOutput(&fmt, &AudioOutput::sCallback, this,
                                           nullptr, nullptr, 0, &queue_);
    if (s != noErr || !queue_) {
        error_ = "AudioQueueNewOutput failed, OSStatus=" + std::to_string(s);
        return false;
    }

    const UInt32 bytes = static_cast<UInt32>(frames_) * 8u;
    for (int i = 0; i < 3; ++i) {
        AudioQueueBufferRef buf = nullptr;
        const OSStatus a = AudioQueueAllocateBuffer(queue_, bytes, &buf);
        if (a != noErr || !buf) {
            error_ = "AudioQueueAllocateBuffer failed, OSStatus=" +
                     std::to_string(a);
            AudioQueueDispose(queue_, true);
            queue_ = nullptr;
            return false;
        }
        buffers_.push_back(buf);
    }
    if (!pendingDeviceUid_.empty()) applyDeviceUid(pendingDeviceUid_);
    opened_ = true;
    error_.clear();
    return true;
}

bool AudioOutput::applyDeviceUid(const std::string& uid) {
    pendingDeviceUid_ = uid;
    if (!queue_ || uid.empty()) return false;
    CFStringRef cf = CFStringCreateWithCString(kCFAllocatorDefault, uid.c_str(),
                                               kCFStringEncodingUTF8);
    if (!cf) return false;
    const OSStatus s = AudioQueueSetProperty(
        queue_, kAudioQueueProperty_CurrentDevice, &cf, sizeof(cf));
    CFRelease(cf);
    if (s != noErr) {
        error_ = "AudioQueueSetProperty(CurrentDevice) failed, OSStatus=" +
                 std::to_string(s);
        return false;
    }
    return true;
}

bool AudioOutput::start() {
    if (running_) return true;
    // 每次从 stop 恢复都重建队列，避免 AudioQueue buffer 状态不确定
    if (opened_) {
        AudioQueueDispose(queue_, true);
        queue_ = nullptr;
        buffers_.clear();
        opened_ = false;
    }
    if (!open()) return false;

    for (AudioQueueBufferRef b : buffers_) {
        fill(b);
        AudioQueueEnqueueBuffer(queue_, b, 0, nullptr);
    }
    const OSStatus s = AudioQueueStart(queue_, nullptr);
    if (s != noErr) {
        error_ = "AudioQueueStart failed, OSStatus=" + std::to_string(s);
        return false;
    }
    running_ = true;
    return true;
}

void AudioOutput::stop() {
    if (!queue_ || !running_) return;
    AudioQueueStop(queue_, true);  // 同步：保证返回后回调不再运行
    running_ = false;
}

void AudioOutput::sCallback(void* userData, AudioQueueRef queue,
                            AudioQueueBufferRef buffer) {
    auto* self = static_cast<AudioOutput*>(userData);
    self->fill(buffer);
    AudioQueueEnqueueBuffer(queue, buffer, 0, nullptr);
}

void AudioOutput::renderMono(float* dst, int n) {
    const int type = state_.sourceType.load(std::memory_order_relaxed);
    constexpr float kPi = 3.14159265358979323846f;
    const uint64_t pulsePeriod =
        std::max<uint64_t>(1, static_cast<uint64_t>(sampleRate_ * 0.04));

    for (int i = 0; i < n; ++i) {
        float v = 0.0f;
        if (type == 0) {  // pulse：40 ms 一个宽带脉冲，最容易听方向
            v = (sampleIndex_ % pulsePeriod == 0) ? 0.85f : 0.0f;
        } else if (type == 3) {  // sine 440 Hz
            v = 0.25f * std::sin(phase_);
            phase_ += 2.0f * kPi * 440.0f / static_cast<float>(sampleRate_);
            if (phase_ >= 2.0f * kPi) phase_ -= 2.0f * kPi;
        } else {
            rng_ ^= rng_ << 13;
            rng_ ^= rng_ >> 17;
            rng_ ^= rng_ << 5;
            const float w =
                (static_cast<float>(rng_ & 0x00FFFFFFu) / 8388608.0f) - 1.0f;
            if (type == 2) {  // white
                v = 0.25f * w;
            } else {          // pink：Paul Kellet 一阶 IIR
                b0_ = 0.99886f * b0_ + w * 0.0555179f;
                b1_ = 0.99332f * b1_ + w * 0.0750759f;
                b2_ = 0.96900f * b2_ + w * 0.1538520f;
                b3_ = 0.86650f * b3_ + w * 0.3104856f;
                b4_ = 0.55000f * b4_ + w * 0.5329522f;
                b5_ = -0.7616f * b5_ - w * 0.0168980f;
                v = (b0_ + b1_ + b2_ + b3_ + b4_ + b5_ + b6_ +
                     w * 0.5362f) * 0.11f * 0.9f;
                b6_ = w * 0.115926f;
            }
        }
        dst[i] = v;
        ++sampleIndex_;
    }
}

void AudioOutput::fill(AudioQueueBufferRef buffer) {
    const int n = frames_;
    auto* out = static_cast<float*>(buffer->mAudioData);

    renderMono(mono_.data(), n);

    const float az = state_.az.load(std::memory_order_relaxed);
    const float el = state_.el.load(std::memory_order_relaxed);
    const float dist = state_.dist.load(std::memory_order_relaxed);
    const float blend = state_.blend.load(std::memory_order_relaxed);
    const float bias = state_.elevBias.load(std::memory_order_relaxed);
    const float tilt = state_.tiltDb.load(std::memory_order_relaxed);
    const int lock = state_.elevLock.load(std::memory_order_relaxed) ? 1 : 0;

    auto* engine = state_.engineRaw.load(std::memory_order_acquire);
    if (engine) {
        // 参数变化时才 publish（seqlock 单写者），避免每块无谓写入
        if (az != lastAz_ || el != lastEl_ || dist != lastDist_) {
            engine->setSourcePosition(hrtf::PolarPosition{az, el, dist});
            lastAz_ = az;
            lastEl_ = el;
            lastDist_ = dist;
        }
        if (blend != lastBlend_) {
            engine->setSpatialBlend(blend);
            lastBlend_ = blend;
        }
        if (lock != lastLock_) {
            engine->setHorizontalPlaneLock(lock != 0);
            lastLock_ = lock;
        }
        if (bias != lastBias_) {
            engine->setElevationBiasDeg(bias);
            lastBias_ = bias;
        }
        if (tilt != lastTilt_) {
            engine->setSpectralHeightGainDb(tilt);
            lastTilt_ = tilt;
        }
        engine->process(mono_.data(), n, out);
    } else {
        std::memset(out, 0, static_cast<size_t>(n) * 2u * sizeof(float));
    }

    const float g = state_.gain.load(std::memory_order_relaxed);
    double sl = 0.0, sr = 0.0;
    for (int i = 0; i < n; ++i) {
        const float l = out[2 * i + 0] * g;
        const float r = out[2 * i + 1] * g;
        out[2 * i + 0] = l;
        out[2 * i + 1] = r;
        sl += static_cast<double>(l) * l;
        sr += static_cast<double>(r) * r;
    }
    buffer->mAudioDataByteSize = static_cast<UInt32>(n) * 8u;

    if (sl > 1e-12 && sr > 1e-12) {
        state_.lastIld.store(
            static_cast<float>(20.0 * std::log10(std::sqrt(sl / sr))),
            std::memory_order_relaxed);
    }
    state_.framesPerCallback.store(n, std::memory_order_relaxed);
    state_.callbackCount.fetch_add(1, std::memory_order_relaxed);
}

void AudioOutput::invalidateParamsCache() {
    lastAz_ = lastEl_ = lastDist_ = 1e9f;
    lastBlend_ = lastBias_ = lastTilt_ = 1e9f;
    lastLock_ = -1;
}
