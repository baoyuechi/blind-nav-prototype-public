#include "hrtf/hrtf_engine.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <memory>
#include <type_traits>
#include <vector>

#include "hrtf/math.h"
#include "hrtf/renderer.h"
#include "renderer_factories.h"

namespace hrtf {
namespace {

/** 单写者/单读者的 POD 参数快照。 */
struct Params {
    PolarPosition pos;
    ListenerOrientation ori;
    float blend = 1.0f;

    // ---- 耳平面校准（见 math::effectiveElevationDeg）----
    float elevationBiasDeg      = 0.0f;   // 恒为增量，不因锁定而变成绝对值
    bool  followSourceElevation = true;   // false = 锁到耳平面

    // ---- 谱高度微调：7.5 kHz peaking 的归一化系数（控制线程算，音频线程只做乘加）----
    bool  eqActive = false;
    float eqB0 = 1.0f;
    float eqB1 = 0.0f;
    float eqB2 = 0.0f;
    float eqA1 = 0.0f;
    float eqA2 = 0.0f;
};

static_assert(std::is_trivially_copyable<Params>::value,
              "Params 必须是 trivially copyable —— seqlock 靠整块 memcpy 语义拷贝");

/**
 * 无锁环形缓冲。所有内存在 init() 时一次性分配；push/pop 内零分配、零锁。
 */
class FloatRing {
public:
    void init(size_t capacitySamples) {
        buf_.assign(capacitySamples, 0.0f);
        head_ = 0;
        count_ = 0;
    }
    void clear() noexcept {
        head_ = 0;
        count_ = 0;
    }
    size_t size() const noexcept { return count_; }

    void push(const float* src, size_t n) noexcept {
        if (!src || n == 0 || buf_.empty()) return;
        const size_t cap = buf_.size();
        n = std::min(n, cap - count_);  // 算法保证不会触发；防御性裁剪
        const size_t tail = (head_ + count_) % cap;
        for (size_t i = 0; i < n; ++i) buf_[(tail + i) % cap] = src[i];
        count_ += n;
    }

    /** 返回实际取出的样本数；zeroPad=true 时剩余部分填 0。 */
    size_t pop(float* dst, size_t n, bool zeroPad) noexcept {
        if (!dst || n == 0 || buf_.empty()) return 0;
        const size_t cap = buf_.size();
        const size_t got = std::min(n, count_);
        for (size_t i = 0; i < got; ++i) dst[i] = buf_[(head_ + i) % cap];
        head_ = (head_ + got) % cap;
        count_ -= got;
        if (zeroPad) {
            for (size_t i = got; i < n; ++i) dst[i] = 0.0f;
        }
        return got;
    }

private:
    std::vector<float> buf_;
    size_t head_  = 0;
    size_t count_ = 0;
};

}  // namespace

struct BinauralEngine::Impl {
    EngineConfig cfg{};
    std::unique_ptr<Renderer> renderer;

    // ---- 控制面：seqlock 单写者/单读者（无 mutex、无分配） ----
    std::atomic<uint32_t> seq{0};   // 偶数=稳定，奇数=正在写
    Params shared{};
    Params cached{};                // 仅读者线程访问，读取失败时回退
    Params writerParams{};          // 仅控制面线程访问的累积状态

    void publish(const Params& p) noexcept {
        writerParams = p;
        const uint32_t s = seq.load(std::memory_order_relaxed);
        seq.store(s + 1, std::memory_order_relaxed);  // 奇数：写入中
        std::atomic_thread_fence(std::memory_order_release);
        shared = p;
        std::atomic_thread_fence(std::memory_order_release);
        seq.store(s + 2, std::memory_order_release);  // 偶数：新值可用
    }

    Params snapshot() noexcept {
        for (int attempt = 0; attempt < 8; ++attempt) {
            const uint32_t a = seq.load(std::memory_order_acquire);
            if (a & 1u) continue;
            const Params p = shared;
            std::atomic_thread_fence(std::memory_order_acquire);
            const uint32_t b = seq.load(std::memory_order_acquire);
            if (a == b && !(b & 1u)) {
                cached = p;
                return p;
            }
        }
        return cached;  // 最坏情况沿用上一份一致快照，绝不阻塞音频线程
    }

    // ---- 数据面：全部预分配 ----
    int frameSize = 512;
    FloatRing inRing;     // 单声道样本
    FloatRing outRing;    // 交织立体声样本（2*frames）
    std::vector<float> inputScratch;      // frameSize
    std::vector<float> monoBlock;         // frameSize
    std::vector<float> blockInterleaved;  // frameSize*2

    // ---- 平滑状态（仅读者线程访问） ----
    Vec3  smoothDir{0.0f, 0.0f, -1.0f};
    float smoothGain  = 1.0f;
    float smoothBlend = 1.0f;
    float alpha = 0.5f;
    bool  tailRemaining = false;

    // ---- 谱高度滤波器（目标在 Params，这里是平滑后的工作系数与状态）----
    float eqB0_ = 1.0f, eqB1_ = 0.0f, eqB2_ = 0.0f, eqA1_ = 0.0f, eqA2_ = 0.0f;
    float eqZ1_[2] = {0.0f, 0.0f};   // 左右耳各自独立（共享会把立体声压成单声道）
    float eqZ2_[2] = {0.0f, 0.0f};
    bool  eqEngaged_ = false;

    Status init(const EngineConfig& c) {
        cfg = c;
        if (cfg.audio.sampleRate <= 0 || cfg.audio.frameSize <= 0 ||
            cfg.audio.frameSize > 8192 || cfg.audio.outChannels != 2) {
            return Status::ErrInvalidArgument;
        }
        frameSize = cfg.audio.frameSize;

        Status st = Status::Ok;
        renderer = createRenderer(cfg, &st);
        if (!renderer) return st == Status::Ok ? Status::ErrBackendInitFailed : st;

        const size_t ringFrames = static_cast<size_t>(frameSize) * 8u;
        inRing.init(ringFrames);
        outRing.init(ringFrames * 2u);
        inputScratch.assign(frameSize, 0.0f);
        monoBlock.assign(frameSize, 0.0f);
        blockInterleaved.assign(frameSize * 2, 0.0f);

        // one-pole 平滑系数：tau = 15ms，按「块数/秒」换算
        const float blocksPerSecond =
            static_cast<float>(cfg.audio.sampleRate) / static_cast<float>(frameSize);
        const float tauBlocks = std::max(0.001f, 0.015f * blocksPerSecond);
        alpha = 1.0f - std::exp(-1.0f / tauBlocks);

        const Params p = snapshot();
        resetSmoothingTo(p);
        return Status::Ok;
    }

    void resetSmoothingTo(const Params& p) noexcept {
        const math::Basis basis = math::orientationToBasis(p.ori);
        smoothDir = math::worldToHeadDirection(
            math::polarToWorld(effectivePos(p)), Vec3{0, 0, 0}, basis);
        smoothGain = cfg.distanceGainEnabled
                         ? math::distanceGain(p.pos.distanceM, cfg)
                         : 1.0f;
        smoothBlend = p.blend;

        // 滤波器直接吸附到目标，清空状态：reset() 后第一块必须就是稳态
        eqB0_ = p.eqB0;
        eqB1_ = p.eqB1;
        eqB2_ = p.eqB2;
        eqA1_ = p.eqA1;
        eqA2_ = p.eqA2;
        eqEngaged_ = p.eqActive;
        eqZ1_[0] = eqZ1_[1] = eqZ2_[0] = eqZ2_[1] = 0.0f;
    }

    /** 应用仰角偏置/锁定后的极坐标。距离与方位原样保留。 */
    static PolarPosition effectivePos(const Params& p) noexcept {
        PolarPosition eff = p.pos;
        eff.elevationDeg = math::effectiveElevationDeg(
            p.pos.elevationDeg, p.elevationBiasDeg, p.followSourceElevation);
        return eff;
    }

    /**
     * 谱高度 peaking：双耳共用系数、各自独立状态。
     * 默认 eqActive=false 且从未启用时立即返回 —— 保证逐字节等价、零成本。
     */
    void applySpectralTilt(const Params& p, float* io, int frames) noexcept {
        if (!p.eqActive && !eqEngaged_) return;

        // 系数逐块一阶平滑；fc/Q 固定，只有 A 变化，两端点都是稳定二阶节，
        // 实系数稳定域是凸集，因此线性插值不会破坏稳定性。
        eqB0_ += alpha * (p.eqB0 - eqB0_);
        eqB1_ += alpha * (p.eqB1 - eqB1_);
        eqB2_ += alpha * (p.eqB2 - eqB2_);
        eqA1_ += alpha * (p.eqA1 - eqA1_);
        eqA2_ += alpha * (p.eqA2 - eqA2_);

        if (!p.eqActive &&
            std::fabs(eqB0_ - 1.0f) + std::fabs(eqB1_) + std::fabs(eqB2_) +
                    std::fabs(eqA1_) + std::fabs(eqA2_) < 1e-6f) {
            eqB0_ = 1.0f;
            eqB1_ = eqB2_ = eqA1_ = eqA2_ = 0.0f;
            eqZ1_[0] = eqZ1_[1] = eqZ2_[0] = eqZ2_[1] = 0.0f;
            eqEngaged_ = false;
            return;
        }
        if (!std::isfinite(eqB0_) || !std::isfinite(eqA2_)) {
            // 兜底：一旦出现非有限系数直接吸附到目标，绝不把 NaN 灌进音频
            eqB0_ = p.eqB0;
            eqB1_ = p.eqB1;
            eqB2_ = p.eqB2;
            eqA1_ = p.eqA1;
            eqA2_ = p.eqA2;
        }
        eqEngaged_ = true;

        for (int i = 0; i < frames; ++i) {
            for (int ch = 0; ch < 2; ++ch) {  // Direct Form II transposed
                const float x = io[2 * i + ch];
                const float y = eqB0_ * x + eqZ1_[ch];
                eqZ1_[ch] = eqB1_ * x - eqA1_ * y + eqZ2_[ch];
                eqZ2_[ch] = eqB2_ * x - eqA2_ * y;
                io[2 * i + ch] = y;
            }
        }
    }

    /** 每个渲染块之后更新一次平滑量。方向用向量 lerp+重归一化，天然规避 ±180° 跨界。 */
    void advanceSmoothing(const Vec3& targetDir, float targetGain,
                          float targetBlend) noexcept {
        Vec3 v{smoothDir.x + alpha * (targetDir.x - smoothDir.x),
               smoothDir.y + alpha * (targetDir.y - smoothDir.y),
               smoothDir.z + alpha * (targetDir.z - smoothDir.z)};
        if (math::dot(v, v) < 1e-6f) {
            smoothDir = math::normalize(targetDir);  // 反向跳变时直接吸附，避免退化
        } else {
            smoothDir = math::normalize(v);
        }
        smoothGain  += alpha * (targetGain - smoothGain);
        smoothBlend += alpha * (targetBlend - smoothBlend);
    }

    /** 渲染一个固定 frameSize 块，结果推入 outRing。 */
    void renderOneBlock(const Params& p, const math::Basis& basis,
                        const Vec3& targetDir, float targetGain,
                        float targetBlend) noexcept {
        (void)inRing.pop(monoBlock.data(), static_cast<size_t>(frameSize), true);

        // 平滑后的头部方向 -> 世界方向 -> 世界声源位置
        const Vec3 worldDir = math::headDirToWorld(smoothDir, basis);
        const float r = p.pos.distanceM > 0.0f ? p.pos.distanceM : 1.0f;
        const Vec3 srcWorld{worldDir.x * r, worldDir.y * r, worldDir.z * r};

        bool tail = false;
        RenderBlock block;
        block.inMono          = monoBlock.data();
        block.frameCount      = frameSize;
        block.sourceWorld     = srcWorld;
        block.listenerPos     = Vec3{0, 0, 0};
        block.listenerAhead   = basis.ahead;
        block.listenerUp      = basis.up;
        block.spatialBlend    = smoothBlend;
        block.outInterleaved  = blockInterleaved.data();
        block.tailRemaining   = &tail;

        renderer->process(block);
        applySpectralTilt(p, blockInterleaved.data(), frameSize);
        tailRemaining = tail;
        outRing.push(blockInterleaved.data(), static_cast<size_t>(frameSize) * 2u);
        advanceSmoothing(targetDir, targetGain, targetBlend);
    }

    /** 输入静音时把残留尾音抽干（输出丢弃），避免下次播放出现拖尾。 */
    void drainTail(const Params& p, const math::Basis& basis) noexcept {
        if (!tailRemaining) return;
        for (int i = 0; i < 16 && tailRemaining; ++i) {
            std::fill(monoBlock.begin(), monoBlock.end(), 0.0f);
            const Vec3 worldDir = math::headDirToWorld(smoothDir, basis);
            const float r = p.pos.distanceM > 0.0f ? p.pos.distanceM : 1.0f;
            bool tail = false;
            RenderBlock block;
            block.inMono         = monoBlock.data();
            block.frameCount     = frameSize;
            block.sourceWorld    = Vec3{worldDir.x * r, worldDir.y * r, worldDir.z * r};
            block.listenerPos    = Vec3{0, 0, 0};
            block.listenerAhead  = basis.ahead;
            block.listenerUp     = basis.up;
            block.spatialBlend   = smoothBlend;
            block.outInterleaved = blockInterleaved.data();  // 结果丢弃
            block.tailRemaining  = &tail;
            renderer->process(block);
            // 结果丢弃，但滤波器状态必须跟着走，否则恢复播放时会有一次小瞬态
            applySpectralTilt(p, blockInterleaved.data(), frameSize);
            tailRemaining = tail;
        }
    }
};

// ---------------------------------------------------------------------------

BinauralEngine::BinauralEngine() = default;
BinauralEngine::~BinauralEngine() = default;
BinauralEngine::BinauralEngine(BinauralEngine&&) noexcept = default;
BinauralEngine& BinauralEngine::operator=(BinauralEngine&&) noexcept = default;

std::unique_ptr<BinauralEngine> BinauralEngine::create(const EngineConfig& cfg,
                                                      Status* out) {
    if (out) *out = Status::Ok;
    auto engine = std::unique_ptr<BinauralEngine>(new BinauralEngine());
    engine->impl_ = std::unique_ptr<Impl>(new Impl());
    const Status st = engine->impl_->init(cfg);
    if (st != Status::Ok) {
        if (out) *out = st;
        return nullptr;
    }
    return engine;
}

std::unique_ptr<Renderer> createRenderer(const EngineConfig& cfg, Status* out) {
    const Backend b = cfg.backend;
#ifdef HRTF_HAVE_STEAMAUDIO
    const bool hasSteamAudio = true;
#else
    const bool hasSteamAudio = false;
#endif
    if (b == Backend::kNull) {
        if (out) *out = Status::Ok;
        return createNullRenderer();
    }
    if (b == Backend::kSofaDirect) {
        return createSofaDirectRenderer(cfg, out);
    }
    if (b == Backend::kSteamAudio && !hasSteamAudio) {
        if (out) *out = Status::ErrUnsupported;
        return nullptr;
    }
#ifdef HRTF_HAVE_STEAMAUDIO
    return createSteamAudioRenderer(cfg, out);
#else
    // kAuto 且未编译 Steam Audio：保持旧的 host 行为
    if (out) *out = Status::Ok;
    return createNullRenderer();
#endif
}

Status BinauralEngine::setSourcePosition(const PolarPosition& pos) noexcept {
    if (!impl_) return Status::ErrNotInitialized;
    if (pos.distanceM <= 0.0f || !std::isfinite(pos.azimuthDeg) ||
        !std::isfinite(pos.elevationDeg) || !std::isfinite(pos.distanceM)) {
        return Status::ErrInvalidArgument;
    }
    Params p = impl_->writerParams;
    p.pos = pos;
    impl_->publish(p);
    return Status::Ok;
}

Status BinauralEngine::setListenerOrientation(
    const ListenerOrientation& ori) noexcept {
    if (!impl_) return Status::ErrNotInitialized;
    if (!std::isfinite(ori.yawDeg) || !std::isfinite(ori.pitchDeg) ||
        !std::isfinite(ori.rollDeg)) {
        return Status::ErrInvalidArgument;
    }
    Params p = impl_->writerParams;
    p.ori = ori;
    impl_->publish(p);
    return Status::Ok;
}

Status BinauralEngine::setSpatialBlend(float blend) noexcept {
    if (!impl_) return Status::ErrNotInitialized;
    if (!std::isfinite(blend)) return Status::ErrInvalidArgument;
    Params p = impl_->writerParams;
    p.blend = std::max(0.0f, std::min(1.0f, blend));
    impl_->publish(p);
    return Status::Ok;
}

Status BinauralEngine::setElevationBiasDeg(float biasDeg) noexcept {
    if (!impl_) return Status::ErrNotInitialized;
    if (!std::isfinite(biasDeg)) return Status::ErrInvalidArgument;
    Params p = impl_->writerParams;
    p.elevationBiasDeg = std::max(-90.0f, std::min(90.0f, biasDeg));
    impl_->publish(p);
    return Status::Ok;
}

Status BinauralEngine::setElevationFollowSource(bool followSource) noexcept {
    if (!impl_) return Status::ErrNotInitialized;
    Params p = impl_->writerParams;
    p.followSourceElevation = followSource;
    impl_->publish(p);
    return Status::Ok;
}

Status BinauralEngine::setHorizontalPlaneLock(bool locked) noexcept {
    return setElevationFollowSource(!locked);
}

Status BinauralEngine::setSpectralHeightGainDb(float gainDb) noexcept {
    if (!impl_) return Status::ErrNotInitialized;
    if (!std::isfinite(gainDb)) return Status::ErrInvalidArgument;
    const float g = std::max(-6.0f, std::min(6.0f, gainDb));

    Params p = impl_->writerParams;
    if (g == 0.0f) {
        // 严格旁路：不留任何浮点残余，保证默认/关闭时逐字节等价
        p.eqActive = false;
        p.eqB0 = 1.0f;
        p.eqB1 = p.eqB2 = p.eqA1 = p.eqA2 = 0.0f;
        impl_->publish(p);
        return Status::Ok;
    }

    // 所有三角函数都在控制面算，音频线程只做乘加
    constexpr double kPi = 3.14159265358979323846;
    constexpr double kFc = 7500.0;  // Shaw (1972)：垂直线索的主共振
    constexpr double kQ = 3.0;
    const double sr = static_cast<double>(impl_->cfg.audio.sampleRate);
    const double A = std::pow(10.0, static_cast<double>(g) / 40.0);
    const double w0 = 2.0 * kPi * kFc / sr;
    const double cw = std::cos(w0);
    const double al = std::sin(w0) / (2.0 * kQ);
    const double a0 = 1.0 + al / A;

    p.eqB0 = static_cast<float>((1.0 + al * A) / a0);
    p.eqB1 = static_cast<float>((-2.0 * cw) / a0);
    p.eqB2 = static_cast<float>((1.0 - al * A) / a0);
    p.eqA1 = static_cast<float>((-2.0 * cw) / a0);
    p.eqA2 = static_cast<float>((1.0 - al / A) / a0);
    p.eqActive = true;
    impl_->publish(p);
    return Status::Ok;
}

void BinauralEngine::reset() noexcept {
    if (!impl_) return;
    // 约定：调用方应先停止音频流再 reset，避免与回调并发。
    impl_->inRing.clear();
    impl_->outRing.clear();
    impl_->tailRemaining = false;
    const Params p = impl_->snapshot();
    impl_->resetSmoothingTo(p);
    if (impl_->renderer) impl_->renderer->reset();
}

const AudioConfig& BinauralEngine::audioConfig() const noexcept {
    static const AudioConfig kDefault{};
    return impl_ ? impl_->cfg.audio : kDefault;
}

int BinauralEngine::backendId() const noexcept {
    return (impl_ && impl_->renderer) ? impl_->renderer->backendId() : -1;
}

void BinauralEngine::elevationRangeDeg(float* minDeg, float* maxDeg) const noexcept {
    if (impl_ && impl_->renderer) {
        impl_->renderer->elevationRangeDeg(minDeg, maxDeg);
        return;
    }
    if (minDeg) *minDeg = -90.0f;
    if (maxDeg) *maxDeg = 90.0f;
}

Status BinauralEngine::process(const float* inMono, int numFrames,
                               float* outStereoInterleaved) noexcept {
    if (numFrames <= 0) return Status::Ok;
    if (!impl_ || !impl_->renderer || !outStereoInterleaved) {
        return Status::ErrNotInitialized;
    }
    Impl& d = *impl_;

    // 一次回调只取一份一致参数快照
    const Params p = d.snapshot();
    const math::Basis basis = math::orientationToBasis(p.ori);
    // 仰角偏置/锁定在极坐标层施加，先于 polarToWorld 与方向平滑。
    // 默认参数下 effEl 与 p.pos.elevationDeg 逐位相同。
    const Vec3 targetDir = math::worldToHeadDirection(
        math::polarToWorld(Impl::effectivePos(p)), Vec3{0, 0, 0}, basis);
    const float targetGain = d.cfg.distanceGainEnabled
                                 ? math::distanceGain(p.pos.distanceM, d.cfg)
                                 : 1.0f;
    const float targetBlend = p.blend;

    int offset = 0;
    while (offset < numFrames) {
        const int n = std::min(numFrames - offset, d.frameSize);

        // 1) 推入 n 个单声道样本（乘当前平滑增益）
        for (int i = 0; i < n; ++i) {
            const float s = inMono ? inMono[offset + i] : 0.0f;
            d.inputScratch[i] = s * d.smoothGain;
        }
        d.inRing.push(d.inputScratch.data(), static_cast<size_t>(n));

        // 2) 保证输出 FIFO 有 >= n 帧；不足则按 frameSize 分块渲染（不足补零）
        while (d.outRing.size() / 2u < static_cast<size_t>(n)) {
            d.renderOneBlock(p, basis, targetDir, targetGain, targetBlend);
        }

        // 3) 弹出 n 帧交织立体声
        (void)d.outRing.pop(outStereoInterleaved + static_cast<size_t>(offset) * 2u,
                            static_cast<size_t>(n) * 2u, true);
        offset += n;
    }

    if (!inMono) d.drainTail(p, basis);
    return Status::Ok;
}

}  // namespace hrtf
