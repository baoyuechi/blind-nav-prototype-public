#pragma once

#include <CoreAudio/CoreAudio.h>

#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

#include "hrtf/hrtf_engine.h"

struct DeviceInfo {
    AudioDeviceID id = 0;
    std::string uid;
    std::string name;
    int channels = 0;
    bool isDefault = false;
};

/**
 * 控制面（HTTP 线程）与数据面（CoreAudio 回调线程）之间的共享状态。
 * 所有回调会读的量都是 std::atomic —— 音频线程内零锁、零分配、零阻塞。
 */
struct LiveState {
    // ---- 控制面 -> 音频回调 ----
    std::atomic<float> az{0.0f};
    std::atomic<float> el{0.0f};
    std::atomic<float> dist{1.0f};
    std::atomic<float> gain{0.8f};
    std::atomic<float> blend{1.0f};
    std::atomic<int>   sourceType{0};      // 0=pulse 1=pink 2=white 3=sine
    std::atomic<int>   backendReq{0};      // 0=SOFA 1=内置 HRTF
    std::atomic<int>   deviceReq{-1};      // devices 下标；-1 = 系统默认设备
    std::atomic<bool>  playing{false};

    // ---- 耳平面校准（控制在界面，值由用户听感决定）----
    std::atomic<float> elevBias{0.0f};     // 恒为增量；正=抬高
    std::atomic<bool>  elevLock{true};     // true = 忽略 el，只渲染 bias
    std::atomic<float> tiltDb{0.0f};       // 7.5 kHz peaking，±6 dB

    // ---- 音频回调 -> 状态显示 ----
    std::atomic<hrtf::BinauralEngine*> engineRaw{nullptr};
    std::atomic<int>     backendId{-1};
    std::atomic<int>     framesPerCallback{0};
    std::atomic<float>   lastIld{0.0f};
    std::atomic<uint64_t> callbackCount{0};
    std::atomic<float>   elRangeMin{-90.0f};  // 当前后端真正覆盖的仰角范围
    std::atomic<float>   elRangeMax{90.0f};

    // ---- 仅 HTTP 控制线程访问（音频回调不取这把锁）----
    std::mutex controlMutex;
    std::string sofaPath;
    std::string activeDeviceName;
    std::string activeDeviceUid;
    std::vector<DeviceInfo> devices;
    std::string lastError;
    int appliedBackend = 0;
    int appliedDevice = -1;
    int sampleRate = 48000;
    int frameSize = 512;
};
