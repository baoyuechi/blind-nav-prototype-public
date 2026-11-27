#pragma once

#include <memory>

#include "hrtf/types.h"

// SDK 与具体渲染内核之间的唯一「接缝」。
// 公共头不暴露任何渲染库类型；具体实现由 src/backend/ 提供。

namespace hrtf {

/** 一次渲染块。frameCount 恒等于 AudioConfig::frameSize。 */
struct RenderBlock {
    const float* inMono = nullptr;       // frameCount 个单声道样本（已含距离增益）
    int          frameCount = 0;

    Vec3 sourceWorld;                    // 平滑后的世界声源位置
    Vec3 listenerPos;                    // 听者位置，恒为 (0,0,0)
    Vec3 listenerAhead;                  // 世界坐标下头部前向单位向量
    Vec3 listenerUp;                     // 世界坐标下头部上向单位向量

    float spatialBlend = 1.0f;           // 0=干声(bypass) 1=完全空间化
    float* outInterleaved = nullptr;     // frameCount*2 个 float：L,R,L,R...
    bool*  tailRemaining = nullptr;      // [out] 渲染器是否还有尾音
};

class Renderer {
public:
    virtual ~Renderer() = default;
    virtual Status process(const RenderBlock& block) noexcept = 0;
    virtual void   reset() noexcept = 0;
    /** 实际使用的 HRTF 后端标识，用于状态栏显示，绝不谎报。 */
    virtual int    backendId() const noexcept = 0;

    /**
     * 该后端实际能渲染的仰角范围（度）。默认 {-90, +90}。
     *
     * 存在的意义：HRIR 表的下半球常常缺失（当前 MIT KEMAR 表只到 −40°），
     * 最近邻查表会把超出的请求**静默钳位**到边界值 —— 引擎仍返回 Ok，界面仍
     * 显示请求值，于是「校准」看起来生效了，实际根本没动。调用方必须能用这个
     * 范围去告警，而不是靠猜。
     */
    virtual void elevationRangeDeg(float* minDeg, float* maxDeg) const noexcept {
        if (minDeg) *minDeg = -90.0f;
        if (maxDeg) *maxDeg = 90.0f;
    }
};

/** 由编译期开关选择具体后端；失败时返回 nullptr 并写 out。 */
std::unique_ptr<Renderer> createRenderer(const EngineConfig& cfg, Status* out);

}  // namespace hrtf
