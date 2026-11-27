#include "sofa_direct_renderer.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <fstream>
#include <iterator>
#include <vector>

#include "hrtf/math.h"
#include "renderer_factories.h"

namespace hrtf {
namespace {

constexpr char kMagic[8] = {'H', 'R', 'T', 'F', 'T', 'B', 'L', '1'};

/**
 * 用 tools/export_hrtf_table.py 导出的原始 HRIR 表做双耳卷积。
 *
 * 与 Steam Audio 的关键差别：不复原、不对齐、不最小相位化 —— 每个输出块用的都是
 * 某个真实测量点的完整 HRIR，因此 ITD 与耳廓谱线索（前后/上下）都保留下来。
 *
 * 方向查找用球面最近邻（数据集方位分辨率约 1.875°~5°）。刻意不对 HRIR 做时域插值：
 * 不同方向的 HRIR 有不同到达延迟，直接插值会把它们平均掉，恰恰会抹平 ITD。
 * 改用「输出交叉淡入」在切换测量点时平滑过渡，两个卷积结果各自仍保留自己的 ITD。
 */
class SofaDirectRendererImpl final : public Renderer {
public:
    bool init(const EngineConfig& cfg, Status* out) {
        frameSize_ = cfg.audio.frameSize;
        std::vector<uint8_t> bytes;
        if (cfg.hrtfTableData && cfg.hrtfTableSize > 32) {
            bytes.assign(cfg.hrtfTableData,
                         cfg.hrtfTableData + cfg.hrtfTableSize);
        } else if (!cfg.hrtfTableFileName.empty()) {
            std::ifstream f(cfg.hrtfTableFileName, std::ios::binary);
            if (f) {
                bytes.assign(std::istreambuf_iterator<char>(f),
                             std::istreambuf_iterator<char>());
            }
        }
        if (bytes.size() < 32 || std::memcmp(bytes.data(), kMagic, 8) != 0) {
            if (out) *out = Status::ErrBackendInitFailed;
            error_ = "HRTF table missing or bad magic (run export_hrtf_table.py)";
            return false;
        }
        auto u32 = [&](size_t off) -> uint32_t {
            uint32_t v = 0;
            std::memcpy(&v, bytes.data() + off, 4);
            return v;
        };
        const uint32_t version = u32(8);
        numPos_ = static_cast<int>(u32(12));
        numTaps_ = static_cast<int>(u32(16));
        const uint32_t channels = u32(20);
        sampleRate_ = static_cast<int>(u32(24));
        if (version != 1 || numPos_ <= 0 || numTaps_ <= 0 || channels != 2 ||
            sampleRate_ <= 0) {
            if (out) *out = Status::ErrBackendInitFailed;
            error_ = "HRTF table header invalid";
            return false;
        }
        const size_t dirBytes = static_cast<size_t>(numPos_) * 3u * 4u;
        const size_t irBytes =
            static_cast<size_t>(numPos_) * 2u * numTaps_ * 4u;
        if (bytes.size() < 32 + dirBytes + irBytes) {
            if (out) *out = Status::ErrBackendInitFailed;
            error_ = "HRTF table truncated";
            return false;
        }
        dirs_.resize(static_cast<size_t>(numPos_) * 3u);
        std::memcpy(dirs_.data(), bytes.data() + 32, dirBytes);
        ir_.resize(static_cast<size_t>(numPos_) * 2u * numTaps_);
        std::memcpy(ir_.data(), bytes.data() + 32 + dirBytes, irBytes);

        if (sampleRate_ != cfg.audio.sampleRate) {
            resampleTable(cfg.audio.sampleRate);
        }

        hist_.assign(static_cast<size_t>(numTaps_), 0.0f);
        const size_t f = static_cast<size_t>(frameSize_);
        tmpL_.assign(f, 0.0f);
        tmpR_.assign(f, 0.0f);
        prevL_.assign(f, 0.0f);
        prevR_.assign(f, 0.0f);

        currIdx_ = -1;
        prevIdx_ = -1;
        fade_ = 1.0f;

        // 统计表实际覆盖的仰角范围：下半球常缺失（当前表只到 −40°），
        // 最近邻会把超出的请求静默钳到边界，必须让调用方能查出来。
        elMin_ = 90.0f;
        elMax_ = -90.0f;
        for (int i = 0; i < numPos_; ++i) {
            const float y = std::max(-1.0f, std::min(1.0f, dirs_[3 * i + 1]));
            const float elDeg = std::asin(y) * 57.29577951308232f;
            elMin_ = std::min(elMin_, elDeg);
            elMax_ = std::max(elMax_, elDeg);
        }

        loaded_ = true;
        if (out) *out = Status::Ok;
        return true;
    }

    Status process(const RenderBlock& b) noexcept override {
        if (!loaded_ || !b.inMono || !b.outInterleaved || b.frameCount <= 0) {
            return Status::ErrInvalidArgument;
        }
        const int n = std::min(b.frameCount, frameSize_);

        // 世界坐标 -> 头部坐标（支持 setListenerOrientation 旋转）
        const math::Basis basis{Vec3{1, 0, 0}, b.listenerUp, b.listenerAhead};
        const Vec3 d = math::worldToHeadDirection(
            b.sourceWorld, b.listenerPos, basis);
        const int idx = nearestDirection(d);
        if (idx != currIdx_) {
            prevIdx_ = currIdx_;
            currIdx_ = idx;
            fade_ = 0.0f;
        }

        convolve(ir_.data() + static_cast<size_t>(currIdx_) * 2u * numTaps_,
                 b.inMono, n, tmpL_.data(), tmpR_.data());

        if (prevIdx_ >= 0 && fade_ < 1.0f) {
            convolve(ir_.data() + static_cast<size_t>(prevIdx_) * 2u * numTaps_,
                     b.inMono, n, prevL_.data(), prevR_.data());
            // step 必须是「每采样」增量。原先写成 n/(0.008*sr) 是每块量，
            // 一个 512 帧的块会一次把权重推过 1 —— 所谓「8 ms 淡入」实际只有
            // 约 1 个采样（0.02 ms），换测量点等于硬切，听感是咔哒 + 方向瞬跳。
            // 现在 20 ms：足够掩盖 5°~10° 网格的换环，又不至于让移动声像变拖沓。
            constexpr float kFadeSeconds = 0.020f;
            const float step =
                1.0f / std::max(1.0f, kFadeSeconds * static_cast<float>(sampleRate_));
            for (int i = 0; i < n; ++i) {
                const float w = std::min(1.0f, fade_ + step * static_cast<float>(i));
                tmpL_[i] = prevL_[i] * (1.0f - w) + tmpL_[i] * w;
                tmpR_[i] = prevR_[i] * (1.0f - w) + tmpR_[i] * w;
            }
            fade_ = std::min(1.0f, fade_ + step * static_cast<float>(n));
            if (fade_ >= 1.0f) prevIdx_ = -1;
        }

        updateHistory(b.inMono, n);

        const float blend = std::max(0.0f, std::min(1.0f, b.spatialBlend));
        for (int i = 0; i < n; ++i) {
            const float dry = b.inMono[i] * (1.0f - blend);
            b.outInterleaved[2 * i + 0] = dry + tmpL_[i] * blend;
            b.outInterleaved[2 * i + 1] = dry + tmpR_[i] * blend;
        }
        if (b.tailRemaining) *b.tailRemaining = false;
        return Status::Ok;
    }

    void reset() noexcept override {
        std::fill(hist_.begin(), hist_.end(), 0.0f);
        currIdx_ = -1;
        prevIdx_ = -1;
        fade_ = 1.0f;
    }

    int backendId() const noexcept override { return 3; }  // 3 = 原始 HRIR 卷积

    void elevationRangeDeg(float* minDeg, float* maxDeg) const noexcept override {
        if (minDeg) *minDeg = elMin_;
        if (maxDeg) *maxDeg = elMax_;
    }

private:
    void resampleTable(int targetRate) {
        const int newTaps = std::max(
            1, static_cast<int>(std::lround(static_cast<double>(numTaps_) *
                                            targetRate / sampleRate_)));
        std::vector<float> resized(static_cast<size_t>(numPos_) * 2u * newTaps,
                                   0.0f);
        for (int p = 0; p < numPos_; ++p) {
            for (int c = 0; c < 2; ++c) {
                const float* src =
                    ir_.data() + (static_cast<size_t>(p) * 2u + c) * numTaps_;
                float* dst = resized.data() +
                             (static_cast<size_t>(p) * 2u + c) * newTaps;
                for (int t = 0; t < newTaps; ++t) {
                    const double pos =
                        static_cast<double>(t) * sampleRate_ / targetRate;
                    const int i0 = std::min(numTaps_ - 1,
                                            static_cast<int>(pos));
                    const int i1 = std::min(numTaps_ - 1, i0 + 1);
                    const float w = static_cast<float>(pos - i0);
                    dst[t] = src[i0] * (1.0f - w) + src[i1] * w;
                }
            }
        }
        ir_.swap(resized);
        numTaps_ = newTaps;
        sampleRate_ = targetRate;
    }

    int nearestDirection(const Vec3& d) const noexcept {
        int best = 0;
        float bestDot = -2.0f;
        for (int i = 0; i < numPos_; ++i) {
            const float v = d.x * dirs_[3 * i + 0] +
                            d.y * dirs_[3 * i + 1] +
                            d.z * dirs_[3 * i + 2];
            if (v > bestDot) {
                bestDot = v;
                best = i;
            }
        }
        return best;
    }

    /** 只读历史，不更新它 —— 交叉淡入时要对同一输入做两次卷积。 */
    void convolve(const float* h, const float* x, int n, float* outL,
                  float* outR) const noexcept {
        const float* hL = h;
        const float* hR = h + numTaps_;
        for (int i = 0; i < n; ++i) {
            double l = 0.0, r = 0.0;
            for (int k = 0; k < numTaps_; ++k) {
                const int back = i - k;
                const float s = (back >= 0)
                                    ? x[back]
                                    : hist_[numTaps_ + back];
                l += static_cast<double>(hL[k]) * s;
                r += static_cast<double>(hR[k]) * s;
            }
            outL[i] = static_cast<float>(l);
            outR[i] = static_cast<float>(r);
        }
    }

    void updateHistory(const float* x, int n) noexcept {
        if (n >= numTaps_) {
            std::memcpy(hist_.data(), x + n - numTaps_,
                        static_cast<size_t>(numTaps_) * sizeof(float));
        } else {
            std::memmove(hist_.data(), hist_.data() + n,
                         static_cast<size_t>(numTaps_ - n) * sizeof(float));
            std::memcpy(hist_.data() + numTaps_ - n, x,
                        static_cast<size_t>(n) * sizeof(float));
        }
    }

    std::vector<float> dirs_;
    std::vector<float> ir_;
    std::vector<float> hist_;
    std::vector<float> tmpL_, tmpR_, prevL_, prevR_;
    int numPos_ = 0;
    int numTaps_ = 0;
    int sampleRate_ = 48000;
    int frameSize_ = 512;
    int currIdx_ = -1;
    int prevIdx_ = -1;
    float fade_ = 1.0f;
    float elMin_ = -90.0f;
    float elMax_ = 90.0f;
    bool loaded_ = false;
    std::string error_;
};

}  // namespace

std::unique_ptr<Renderer> createSofaDirectRenderer(const EngineConfig& cfg,
                                                   Status* out) {
    auto impl = std::unique_ptr<SofaDirectRendererImpl>(
        new SofaDirectRendererImpl());
    if (!impl->init(cfg, out)) return nullptr;
    return impl;
}

}  // namespace hrtf
