#pragma once

#include <memory>

#include "hrtf/types.h"

// ============================================================================
// HRTF Engine —— 通用双耳空间音频渲染引擎（C++ SDK / 音频中间件）
//
// 第一阶段的完整闭环：
//   单声道输入 + 极坐标（以用户为原点的任意世界坐标）
//     -> 世界坐标 -> 用户（头部）坐标旋转
//     -> 双耳 HRTF 渲染
//     -> 交织立体声输出
//
// 本类不依赖 Android / Oboe / JNI / 任何渲染库头文件。
// 音频 I/O 由调用方提供：在实时回调里调用 process()。
//
// 线程模型：
//   - 控制面 set*()：可由任意线程（UI/JNI）调用，内部 seqlock 双缓冲，无锁、无分配。
//   - 数据面 process()：仅在实时音频回调内调用，保证零分配 / 零锁 / 零文件 IO / 无阻塞。
//   - create()：重活（加载 SOFA、创建 HRTF 与滤波器），非线程安全，必须在打开音频流之前调用。
// ============================================================================

namespace hrtf {

class BinauralEngine {
public:
    BinauralEngine();
    ~BinauralEngine();

    BinauralEngine(const BinauralEngine&) = delete;
    BinauralEngine& operator=(const BinauralEngine&) = delete;
    BinauralEngine(BinauralEngine&&) noexcept;
    BinauralEngine& operator=(BinauralEngine&&) noexcept;

    /**
     * 创建引擎。完成 SOFA 加载 / HRTF 创建 / 双耳效果创建 / 缓冲区预分配。
     * 非线程安全、开销较大，必须在 openStream() 之前调用一次，禁止在音频线程调用。
     * 失败返回 nullptr 并通过 out 给出错误码。
     */
    static std::unique_ptr<BinauralEngine> create(const EngineConfig& cfg,
                                                  Status* out = nullptr);

    // ---------------- 控制面（任意线程，实时安全） ----------------

    /** 设置声源极坐标。azimuthDeg 0=正前、向左为正；elevationDeg 向上为正；distanceM 米。 */
    Status setSourcePosition(const PolarPosition& pos) noexcept;

    /** 设置听者朝向（世界->头部旋转）。第一阶段传恒等 {0,0,0}，不接传感器。 */
    Status setListenerOrientation(const ListenerOrientation& ori) noexcept;

    /** 空间化干湿比 0..1。bypass A/B 即 0 <-> 1，内部带平滑。 */
    Status setSpatialBlend(float blend) noexcept;

    // ---------------- 耳平面校准（控制面，实时安全） ----------------
    //
    // 用途：非个体化 HRTF 会让「水平面激励」被感知为偏高或偏低，且方向逐人不同
    // （有人偏高、有人偏低）。这两个接口用来把渲染仰角整体挪到听者感知上的耳平面。
    //
    // 合成规则（math::effectiveElevationDeg）：
    //   effEl = clamp( (followSource ? clamp(el) : 0) + clamp(bias), -90, 90 )

    /**
     * 仰角偏置（度，向上为正）。**恒为增量**，始终叠加在源仰角上；
     * 不会因为 setElevationFollowSource(false) 而变成绝对值。默认 0。
     * 取值范围 clamp 到 ±90。
     *
     * 注意：偏置定义在「源极坐标的仰角」上，保证的是相对世界水平面；
     * 非恒等听者朝向（未来接 IMU）下不等于相对头部的耳平面。
     */
    Status setElevationBiasDeg(float biasDeg) noexcept;

    /**
     * 是否让源仰角参与渲染。默认 true（与旧行为完全一致）。
     * false 时源 elevationDeg 项被置 0，只剩 bias —— 即「锁到耳平面」，
     * 此时 setSourcePosition 的 elevationDeg 仍被保存并可读回，只是不参与渲染。
     */
    Status setElevationFollowSource(bool followSource) noexcept;

    /** 产品口径别名：locked == !followSource。不引入第二套语义。 */
    Status setHorizontalPlaneLock(bool locked) noexcept;

    /**
     * 谱高度微调：7.5 kHz peaking（Q=3）作用在**双耳公共**通路上，clamp ±6 dB。
     * 物理依据是 Shaw (1972) 的 7.5 kHz / Q≈3 耳廓共振（该处 +10 dB ≈ 45° 仰角）。
     *
     * 定位是「粗调之后的细调」，不是修复手段：它只移动整体谱重心，不改变
     * 方向相关的耳廓陷波位置，因此不能用来抵消 10° 以上的 bias 误差。
     * 0 dB（默认）时滤波器完全旁路，逐字节等价。
     *
     * 注意：它挂在干湿混合之后，所以 spatialBlend=0 的干声也会被染色。
     * 呼叫方若要求 Bypass 为严格干声，应在 blend=0 时自行把它设为 0。
     */
    Status setSpectralHeightGainDb(float gainDb) noexcept;

    // ---------------- 状态查询 ----------------

    /**
     * 当前后端实际能渲染的仰角范围（度）。Null / Steam Audio 后端返回 {-90, 90}；
     * kSofaDirect 返回按 HRIR 表实际覆盖统计出的范围（当前 MIT KEMAR 表是 −40…+90）。
     *
     * 用法：调用方应把「校准后的目标仰角」与这个范围比对。超出范围时引擎**不会报错**，
     * 而是由最近邻静默钳到边界 —— 那会让校准看起来生效、实际没动。这是本 SDK 里
     * 最容易造成误判的静默失效，必须由调用方显式告警。
     */
    void elevationRangeDeg(float* minDeg, float* maxDeg) const noexcept;

    /** 清空 FIFO / 尾音 / 平滑状态。停止播放或切换音源时调用。 */
    void reset() noexcept;

    const AudioConfig& audioConfig() const noexcept;

    /**
     * 实际使用的后端，绝不谎报：
     *   0 = NullRenderer（host 等功率声像）
     *   1 = Steam Audio · SOFA
     *   2 = Steam Audio · 内置 HRTF（SOFA 未生效/主动降级）
     *   3 = 原始 HRIR 直接卷积（推荐，保留 ITD 与耳廓谱线索）
     *  -1 = 尚未初始化。
     */
    int backendId() const noexcept;

    // ---------------- 数据面（仅实时音频回调内调用） ----------------
    /**
     * @param inMono      numFrames 个单声道样本；nullptr 视为静音。
     * @param numFrames   帧数（Oboe 回调给出的帧数，不必是 frameSize 的整数倍）。
     * @param outStereo   numFrames*2 个 float 的交织立体声缓冲。
     *
     * 内部用固定 frameSize 分块喂给渲染器，FIFO 吸收帧数差异，
     * 引入 <= 1 个 frameSize 的确定性延迟；回调内零分配。
     */
    Status process(const float* inMono, int numFrames,
                   float* outStereoInterleaved) noexcept;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

}  // namespace hrtf
