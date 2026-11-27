#pragma once

#include <atomic>
#include <cstdint>
#include <type_traits>
#include <vector>

/**
 * 空间提示音发生器（"tick"）。
 *
 * 为什么不用纯正弦：
 *  1. 非个体化 HRTF 的前后/仰角线索几乎全靠**宽带瞬态**；窄带音只剩稳态 ILD。
 *  2. 6–8 Hz 的纯音会被听觉系统解析成音高/粗糙度，"频率变快"被听成"音变高"，
 *     紧迫度语义丢失。
 *  3. 窄带音容易被空调/电机等稳态噪声掩蔽（展厅 70–85 dBA）。
 *  4. 纯正弦没有起始沿，ITD 线索被淡入吃掉——而 ITD 恰是 kSofaDirect 相对
 *     Steam Audio 唯一保住的优势。
 *
 * 线程模型：
 *  - publish() 由**分析线程**调用（6 Hz），单写。
 *  - snapshot() / render() 由**音频回调**调用，单读。
 *  - 二者之间是 seqlock（单写单读、零锁零分配），与 hrtf-engine 同款模式。
 *  - drainTicks() 由任意非 RT 线程调用（1 Hz 排空记录环），SPSC。
 */
struct CueParams {
    bool active = false;
    float azimuthDeg = 0.0f;    // 左正右负（引擎约定）
    float elevationDeg = 0.0f;  // 上正
    float distanceM = 1.0f;     // 仅日志/将来做远近感，不参与增益
    float rateHz = 1.0f;        // 1.0 – 8.0
    float gain = 0.30f;         // 线性
    uint32_t epoch = 0;         // 每次 publish +1；回调据此决定是否向引擎下发方位
};

static_assert(std::is_trivially_copyable<CueParams>::value,
              "seqlock 要求参数结构 trivially copyable");

/** 一次 tick 的现场记录。存的是**回调实际下发**的值，不是 Kotlin 以为的值。 */
struct TickRecord {
    float tMs = 0.0f;    // 自开流起的毫秒（由采样计数换算，不调时钟）
    float dtMs = 0.0f;   // 与上一次 tick 的间隔
    float azimuthDeg = 0.0f;
    float elevationDeg = 0.0f;
};

class TickSource {
public:
    static constexpr int kRingCapacity = 64;

    /** 预生成波形表。非 RT，必须在开流前调用一次。 */
    void prepare(int sampleRate);

    // ---- 分析线程 ----
    void publish(const CueParams& p);

    // ---- 音频回调 ----
    CueParams snapshot() const;
    /** 渲染 numFrames 个单声道样本（正好写满 out）。 */
    void render(float* out, int numFrames);

    // ---- 任意非 RT 线程 ----
    /** 排空记录环，返回写入 outTicks 的条数（每条 4 个 float）。 */
    int drainTicks(float* outTicks, int maxTicks);
    uint32_t tickCount() const { return tickCount_.load(std::memory_order_relaxed); }

private:
    void pushRecord(float tMs, float dtMs, float az, float el);

    // seqlock：单写单读
    std::atomic<uint32_t> seq_{0};
    CueParams slot_{};
    uint32_t epochCounter_ = 0;   // 只在写线程递增
    int sampleRate_ = 48000;

    // 波形表（prepare 阶段填充，之后只读）
    std::vector<float> wave_;
    int waveLen_ = 0;

    // 以下全部只在音频回调里访问，无需原子
    int64_t sampleCursor_ = 0;
    int64_t nextTickAt_ = 0;
    int64_t lastTickSample_ = -1;
    int phase_ = 0;
    bool wasActive_ = false;

    std::atomic<uint32_t> tickCount_{0};

    // SPSC 记录环
    TickRecord ring_[kRingCapacity];
    std::atomic<uint32_t> ringWrite_{0};
    std::atomic<uint32_t> ringRead_{0};
};
