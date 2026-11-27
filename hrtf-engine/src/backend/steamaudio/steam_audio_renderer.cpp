#include "steam_audio_renderer.h"

#include <phonon.h>
#include <phonon_version.h>

#include <memory>

#include "hrtf/math.h"
#include "renderer_factories.h"

namespace hrtf {
namespace {

/**
 * Steam Audio 4.8.1 后端。
 *
 * 严格遵循官方 Getting Started 的初始化序列：
 *   iplContextCreate -> iplHRTFCreate -> iplBinauralEffectCreate
 *   -> 每块 iplBinauralEffectApply(1ch 平面 -> 2ch 平面)
 *   -> iplAudioBufferInterleave(平面 -> 交织立体声)
 *
 * 所有对象与缓冲区都在 create() 里一次性创建/分配；process() 内零分配、零锁。
 */
class SteamAudioRendererImpl final : public Renderer {
public:
    ~SteamAudioRendererImpl() override { release(); }

    bool init(const EngineConfig& cfg, Status* out) {
        frameSize_ = cfg.audio.frameSize;

        IPLContextSettings ctxSettings{};
        ctxSettings.version = STEAMAUDIO_VERSION;
        if (iplContextCreate(&ctxSettings, &ctx_) != IPL_STATUS_SUCCESS || !ctx_) {
            if (out) *out = Status::ErrBackendInitFailed;
            return false;
        }

        IPLAudioSettings audioSettings{};
        audioSettings.samplingRate = cfg.audio.sampleRate;
        audioSettings.frameSize    = cfg.audio.frameSize;

        // ---- HRTF：优先 SOFA，失败（或未配置）时降级到内置 HRTF，绝不谎报 ----
        bool sofaOk = false;
        const bool hasSofa = !cfg.useDefaultHrtf &&
                             ((cfg.sofaData && cfg.sofaDataSize > 0) ||
                              !cfg.sofaFileName.empty());
        if (hasSofa) {
            IPLHRTFSettings hs{};
            hs.type = IPL_HRTFTYPE_SOFA;
            hs.sofaFileName = cfg.sofaFileName.empty() ? nullptr : cfg.sofaFileName.c_str();
            hs.sofaData     = cfg.sofaData;
            hs.sofaDataSize = cfg.sofaDataSize;
            hs.volume       = cfg.hrtfVolume;
            hs.normType     = cfg.hrtfRmsNormalize ? IPL_HRTFNORMTYPE_RMS
                                                   : IPL_HRTFNORMTYPE_NONE;
            if (iplHRTFCreate(ctx_, &audioSettings, &hs, &hrtf_) == IPL_STATUS_SUCCESS &&
                hrtf_) {
                sofaOk = true;
            } else {
                hrtf_ = nullptr;  // 准备重建
            }
        }

        if (!sofaOk) {
            IPLHRTFSettings hs{};
            hs.type     = IPL_HRTFTYPE_DEFAULT;
            hs.volume   = cfg.hrtfVolume;
            hs.normType = cfg.hrtfRmsNormalize ? IPL_HRTFNORMTYPE_RMS
                                               : IPL_HRTFNORMTYPE_NONE;
            if (iplHRTFCreate(ctx_, &audioSettings, &hs, &hrtf_) != IPL_STATUS_SUCCESS ||
                !hrtf_) {
                if (out) *out = Status::ErrBackendInitFailed;
                return false;
            }
        }
        // 1 = SOFA 生效，2 = 内置 HRTF（降级或未配置 SOFA）
        backendId_ = sofaOk ? 1 : 2;
        if (hasSofa && !sofaOk && out) {
            // 不把降级当失败：调用方仍可渲染，但必须能通过 backendId() 看出真相。
            *out = Status::Ok;
        }

        IPLBinauralEffectSettings es{};
        es.hrtf = hrtf_;
        if (iplBinauralEffectCreate(ctx_, &audioSettings, &es, &effect_) !=
                IPL_STATUS_SUCCESS || !effect_) {
            if (out) *out = Status::ErrBackendInitFailed;
            return false;
        }

        if (iplAudioBufferAllocate(ctx_, 2, frameSize_, &planarOut_) !=
            IPL_STATUS_SUCCESS) {
            if (out) *out = Status::ErrBackendInitFailed;
            return false;
        }

        if (out) *out = Status::Ok;
        return true;
    }

    Status process(const RenderBlock& b) noexcept override {
        if (!ctx_ || !hrtf_ || !effect_ || !b.inMono || !b.outInterleaved ||
            b.frameCount <= 0 || b.frameCount > frameSize_) {
            return Status::ErrInvalidArgument;
        }

        // 输入：单声道平面缓冲（deinterleaved）
        float* inPtrs[1] = {const_cast<float*>(b.inMono)};
        IPLAudioBuffer in{};
        in.numChannels = 1;
        in.numSamples  = b.frameCount;
        in.data        = inPtrs;

        // 输出：create() 时预分配的 2 通道平面缓冲，与 in 不同址（no in-place）
        planarOut_.numSamples = b.frameCount;

        const IPLVector3 src{b.sourceWorld.x, b.sourceWorld.y, b.sourceWorld.z};
        const IPLVector3 lis{b.listenerPos.x, b.listenerPos.y, b.listenerPos.z};
        const IPLVector3 ahead{b.listenerAhead.x, b.listenerAhead.y, b.listenerAhead.z};
        const IPLVector3 up{b.listenerUp.x, b.listenerUp.y, b.listenerUp.z};

        // 官方 API：世界坐标 -> 听者（用户）坐标的方向单位向量
        const IPLVector3 dir =
            iplCalculateRelativeDirection(ctx_, src, lis, ahead, up);

        IPLBinauralEffectParams params{};
        params.direction     = dir;
        params.interpolation = IPL_HRTFINTERPOLATION_BILINEAR;
        params.spatialBlend  = b.spatialBlend;
        params.hrtf          = hrtf_;
        params.peakDelays    = nullptr;

        const IPLAudioEffectState state =
            iplBinauralEffectApply(effect_, &params, &in, &planarOut_);

        // 平面 -> 交织 L,R,L,R...（正好是 Oboe 回调需要的布局）
        iplAudioBufferInterleave(ctx_, &planarOut_, b.outInterleaved);

        if (b.tailRemaining) {
            *b.tailRemaining = (state == IPL_AUDIOEFFECTSTATE_TAILREMAINING);
        }
        return Status::Ok;
    }

    void reset() noexcept override {
        if (effect_) iplBinauralEffectReset(effect_);
    }

    int backendId() const noexcept override { return backendId_; }

private:
    void release() noexcept {
        if (ctx_) {
            if (planarOut_.data) iplAudioBufferFree(ctx_, &planarOut_);
            if (effect_) iplBinauralEffectRelease(&effect_);
            if (hrtf_)   iplHRTFRelease(&hrtf_);
            iplContextRelease(&ctx_);
        }
        planarOut_ = IPLAudioBuffer{};
        effect_ = nullptr;
        hrtf_   = nullptr;
        ctx_    = nullptr;
    }

    IPLContext         ctx_     = nullptr;
    IPLHRTF            hrtf_    = nullptr;
    IPLBinauralEffect  effect_  = nullptr;
    IPLAudioBuffer     planarOut_{};
    int frameSize_  = 512;
    int backendId_  = 2;
};

}  // namespace

std::unique_ptr<Renderer> createSteamAudioRenderer(const EngineConfig& cfg,
                                                  Status* out) {
    auto impl = std::unique_ptr<SteamAudioRendererImpl>(new SteamAudioRendererImpl());
    if (!impl->init(cfg, out)) return nullptr;
    return impl;
}

}  // namespace hrtf
