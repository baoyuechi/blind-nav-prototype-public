#pragma once

#include <AudioToolbox/AudioQueue.h>

#include <string>
#include <vector>

#include "live_state.h"

/** 枚举所有具备 >=2 输出通道的设备。defaultName 返回系统默认输出设备名。 */
std::vector<DeviceInfo> listOutputDevices(std::string& defaultName,
                                          std::string& defaultUid);

/**
 * CoreAudio AudioQueue 实时输出。
 * open() 只创建队列与缓冲；start() 才真正出声。
 * 回调只做：读 atomic 参数 -> 生成单声道 -> SDK process -> 写交织立体声 -> 统计。
 */
class AudioOutput {
public:
    AudioOutput(LiveState& state, int sampleRate, int framesPerBuffer);
    ~AudioOutput();

    bool open();                              // 不播放
    bool start();
    void stop();
    bool applyDeviceUid(const std::string& uid);  // 必须在 stop 之后调用
    bool running() const { return running_; }
    const std::string& lastError() const { return error_; }

    /**
     * 引擎被重建后必须调用：把「上一块参数」缓存全部作废，让下一块无条件重新下发。
     *
     * 不做这件事的后果是：切后端 / 换设备后新引擎停在默认 (0,0,1)，界面仍显示旧值，
     * 使用者听到的是正前方却以为是「这个后端把设置丢了」。
     */
    void invalidateParamsCache();

private:
    static void sCallback(void* userData, AudioQueueRef queue,
                          AudioQueueBufferRef buffer);
    void fill(AudioQueueBufferRef buffer);
    void renderMono(float* dst, int n);

    LiveState& state_;
    int sampleRate_ = 48000;
    int frames_ = 512;
    AudioQueueRef queue_ = nullptr;
    std::vector<AudioQueueBufferRef> buffers_;
    std::vector<float> mono_;
    bool running_ = false;
    bool opened_ = false;
    std::string error_;
    std::string pendingDeviceUid_;   // 重建队列时重新应用（stop 后 start 会 dispose+open）

    // 流式音源状态（预分配，回调内零分配）
    uint32_t rng_ = 0x2545F491u;
    float phase_ = 0.0f;
    float b0_ = 0, b1_ = 0, b2_ = 0, b3_ = 0, b4_ = 0, b5_ = 0, b6_ = 0;
    uint64_t sampleIndex_ = 0;

    // 上一块参数，避免每块无谓地 publish
    float lastAz_ = 1e9f, lastEl_ = 1e9f, lastDist_ = -1.0f, lastBlend_ = -1.0f;
    float lastBias_ = 1e9f, lastTilt_ = 1e9f;
    int   lastLock_ = -1;
};
