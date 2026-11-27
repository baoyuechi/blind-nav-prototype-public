#pragma once

#include "hrtf/types.h"

// 纯坐标数学。无平台依赖，可在 host 上独立编译与验证。

namespace hrtf {
namespace math {

/**
 * 极坐标 -> 世界笛卡尔位置 P = r * d_hat。
 * 约定（右手系 +X right / +Y up / -Z ahead）：
 *   d_hat.x = -cos(el) * sin(az)   // az>0 -> -X（左）
 *   d_hat.y =  sin(el)
 *   d_hat.z = -cos(el) * cos(az)   // az=0,el=0 -> (0,0,-1) 正前
 */
Vec3 polarToWorld(const PolarPosition& p) noexcept;

/** 头部基底（世界坐标下的三个单位向量）。ahead 指向正前（恒等时为 -Z）。 */
struct Basis {
    Vec3 right;
    Vec3 up;
    Vec3 ahead;
};

/** 由 yaw/pitch/roll 构造头部基底；恒等朝向 -> right=(1,0,0), up=(0,1,0), ahead=(0,0,-1)。 */
Basis orientationToBasis(const ListenerOrientation& o) noexcept;

/**
 * 世界坐标 -> 用户（头部）坐标的方向单位向量。
 * 与 Steam Audio 的 iplCalculateRelativeDirection 数学等价：
 *   dir.x = dot(d, right); dir.y = dot(d, up); dir.z = dot(d, -ahead)
 */
Vec3 worldToHeadDirection(Vec3 sourceWorld, Vec3 listenerPos, const Basis& basis) noexcept;

/** 逆变换：头部坐标方向单位向量 -> 世界坐标单位向量。用于把平滑后的方向送回渲染内核。 */
Vec3 headDirToWorld(Vec3 headDir, const Basis& basis) noexcept;

/** 距离增益（0..1）。见 docs/coordinate_convention.md。 */
float distanceGain(float distanceM, const EngineConfig& cfg) noexcept;

/**
 * 仰角策略：把「源仰角」和「听者校准偏置」合成实际要渲染的仰角。
 *
 *   effEl = clamp( (followSource ? clamp(src,-90,90) : 0) + clamp(bias,-90,90), -90, 90 )
 *
 * 语义要点（别改坏）：
 *   - bias 恒为「增量」，不因 followSource=false 而变成绝对值；
 *     followSource=false 只是把源仰角项置 0，使 bias 成为唯一的仰角来源。
 *   - bias=0 且 followSource=true 时逐位返回 clamp(src)，与 polarToWorld 内部的
 *     clamp 幂等，因此「默认参数零行为变化」这条门禁成立。
 *   - 无三角函数，可在实时音频线程调用。
 *
 * 注意：偏置定义在「源极坐标的仰角」上，保证的是相对世界水平面；
 * 非恒等听者朝向（未来接 IMU）下不等于相对头部的耳平面。
 */
float effectiveElevationDeg(float sourceElDeg, float biasDeg,
                            bool followSource) noexcept;

// --- 基础向量运算（内联，便于 host 侧验证） ---
Vec3 normalize(Vec3 v) noexcept;
Vec3 cross(Vec3 a, Vec3 b) noexcept;
float dot(Vec3 a, Vec3 b) noexcept;

}  // namespace math
}  // namespace hrtf
