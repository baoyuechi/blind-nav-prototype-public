#pragma once

#include <cstdint>
#include <string>

// HRTF Engine 公共类型。
// 本文件（以及 include/hrtf/ 下所有头文件）不得出现 android/oboe/jni/phonon/IPL 等
// 任何平台符号 —— 这是「最终交付物是 C++ 中间件」的硬性判据。

namespace hrtf {

/**
 * 声源位置：极坐标系，以听者（用户）为原点。
 *  - azimuthDeg   : 方位角（度）。0 = 正前；逆时针（向左）为正。建议 [-180, 180]。
 *  - elevationDeg : 仰角（度）。向上为正。建议 [-90, 90]。
 *  - distanceM    : 距离（米），必须 > 0。距离只影响增益，不影响方向。
 */
struct PolarPosition {
    float azimuthDeg   = 0.0f;
    float elevationDeg = 0.0f;
    float distanceM    = 1.0f;
};

/**
 * 听者朝向，用于「世界坐标 -> 用户（头部）坐标」的旋转。
 * 第一阶段恒等朝向 yaw=pitch=roll=0，且不接入任何传感器；
 * 本接口为后续接入 IMU/罗盘预留。
 *  - yawDeg   : 绕世界 +Y(up) 左转为正（与方位角同号）。
 *  - pitchDeg : 抬头为正。
 *  - rollDeg  : 头向右倾为正。
 */
struct ListenerOrientation {
    float yawDeg   = 0.0f;
    float pitchDeg = 0.0f;
    float rollDeg  = 0.0f;
};

/** 世界笛卡尔向量。右手系：+X = right，+Y = up，-Z = ahead（正前）。 */
struct Vec3 {
    float x = 0.0f;
    float y = 0.0f;
    float z = 0.0f;
};

/** 音频配置。sampleRate 同时用于渲染内核与音频 I/O，避免二次重采样。 */
struct AudioConfig {
    int sampleRate  = 48000;
    int frameSize   = 512;   // 渲染块大小；建议 2 的幂
    int outChannels = 2;     // 固定立体声
};

/**
 * 渲染后端选择。
 *  - kAuto       : 编译了 Steam Audio 则用它，否则 NullRenderer（保持旧行为）
 *  - kSteamAudio : Steam Audio（会剥离 ITD，见 SELECTION.md）
 *  - kSofaDirect : 原始 HRIR 直接卷积，完整保留 ITD 与耳廓谱线索
 *  - kNull       : host 直通等功率声像（仅用于编译/数学验证）
 */
enum class Backend : int {
    kAuto       = 0,
    kSteamAudio = 1,
    kSofaDirect = 2,
    kNull       = 3,
};

/** 引擎创建参数。sofaData / sofaFileName 二选一非空（除非 useDefaultHrtf=true）。 */
struct EngineConfig {
    AudioConfig audio;

    const uint8_t* sofaData  = nullptr;  // 内存中的 SOFA 文件字节（如 Android assets）
    int           sofaDataSize = 0;
    std::string   sofaFileName;          // 或磁盘路径

    float hrtfVolume      = 1.0f;
    bool  hrtfRmsNormalize = false;      // true -> RMS 归一化
    bool  useDefaultHrtf  = false;       // 兜底：强制使用内核内置 HRTF

    // ---- kSofaDirect 后端专用：由 tools/export_hrtf_table.py 生成的二进制 HRIR 表 ----
    Backend       backend = Backend::kAuto;
    const uint8_t* hrtfTableData = nullptr;
    int            hrtfTableSize = 0;
    std::string    hrtfTableFileName;

    // 距离增益模型（OpenAL 风格 inverse distance + 远端淡出）
    float refDistanceM      = 1.0f;
    float rolloffFactor     = 1.0f;
    float maxDistanceM      = 100.0f;
    bool  distanceGainEnabled = true;
};

enum class Status : int {
    Ok                  = 0,
    ErrInvalidArgument  = 1,
    ErrUnsupported      = 2,
    ErrSofaLoadFailed   = 3,
    ErrBackendInitFailed= 4,
    ErrNotInitialized   = 5,
    ErrInvalidState     = 6,
};

const char* statusToString(Status s) noexcept;

}  // namespace hrtf
