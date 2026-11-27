#include "hrtf/math.h"

#include <algorithm>
#include <cmath>

namespace hrtf {
namespace math {
namespace {

constexpr float kPi = 3.14159265358979323846f;

float deg2rad(float deg) noexcept { return deg * kPi / 180.0f; }

float clampf(float v, float lo, float hi) noexcept {
    return v < lo ? lo : (v > hi ? hi : v);
}

Vec3 sub(Vec3 a, Vec3 b) noexcept { return {a.x - b.x, a.y - b.y, a.z - b.z}; }

/** Rodrigues 旋转：v 绕单位轴 axis 旋转 rad 弧度。 */
Vec3 rotateAxis(Vec3 v, Vec3 axis, float rad) noexcept {
    const float c = std::cos(rad);
    const float s = std::sin(rad);
    const Vec3 cr = cross(axis, v);
    const float d = dot(axis, v) * (1.0f - c);
    return {v.x * c + cr.x * s + axis.x * d,
            v.y * c + cr.y * s + axis.y * d,
            v.z * c + cr.z * s + axis.z * d};
}

/** 由前向/上向构造正交基底（右手系）。 */
Basis basisFromAheadUp(Vec3 ahead, Vec3 up) noexcept {
    const Vec3 f = normalize(ahead);
    const Vec3 r = normalize(cross(f, up));
    const Vec3 u = normalize(cross(r, f));
    return {r, u, f};
}

}  // namespace

float dot(Vec3 a, Vec3 b) noexcept { return a.x * b.x + a.y * b.y + a.z * b.z; }

Vec3 cross(Vec3 a, Vec3 b) noexcept {
    return {a.y * b.z - a.z * b.y,
            a.z * b.x - a.x * b.z,
            a.x * b.y - a.y * b.x};
}

Vec3 normalize(Vec3 v) noexcept {
    const float n2 = dot(v, v);
    if (n2 < 1e-12f) return {0.0f, 0.0f, -1.0f};  // 退化 -> 正前
    const float inv = 1.0f / std::sqrt(n2);
    return {v.x * inv, v.y * inv, v.z * inv};
}

Vec3 polarToWorld(const PolarPosition& p) noexcept {
    const float a = deg2rad(p.azimuthDeg);
    const float e = deg2rad(clampf(p.elevationDeg, -90.0f, 90.0f));
    const float ce = std::cos(e);
    // 右手系 +X right / +Y up / -Z ahead；正方位角向左(-X)
    const Vec3 dhat{-ce * std::sin(a), std::sin(e), -ce * std::cos(a)};
    const float r = p.distanceM > 0.0f ? p.distanceM : 1.0f;
    return {dhat.x * r, dhat.y * r, dhat.z * r};
}

Basis orientationToBasis(const ListenerOrientation& o) noexcept {
    Vec3 ahead{0.0f, 0.0f, -1.0f};
    Vec3 up{0.0f, 1.0f, 0.0f};
    Vec3 right{1.0f, 0.0f, 0.0f};

    const float yaw   = deg2rad(o.yawDeg);
    const float pitch = deg2rad(o.pitchDeg);
    const float roll  = deg2rad(o.rollDeg);
    const Vec3 worldUp{0.0f, 1.0f, 0.0f};

    // yaw：绕世界 +Y，theta>0 -> 前向偏 -X（左），与方位角同号
    ahead = rotateAxis(ahead, worldUp, yaw);
    up    = rotateAxis(up,    worldUp, yaw);
    right = rotateAxis(right, worldUp, yaw);

    // pitch：绕当前 right 轴，抬头为正
    ahead = rotateAxis(ahead, right, pitch);
    up    = rotateAxis(up,    right, pitch);

    // roll：绕当前 ahead 轴
    up    = rotateAxis(up,    ahead, roll);
    right = rotateAxis(right, ahead, roll);

    return basisFromAheadUp(ahead, up);
}

Vec3 worldToHeadDirection(Vec3 sourceWorld, Vec3 listenerPos,
                          const Basis& basis) noexcept {
    const Basis b = basisFromAheadUp(basis.ahead, basis.up);
    const Vec3 d = normalize(sub(sourceWorld, listenerPos));
    const Vec3 minusF{-b.ahead.x, -b.ahead.y, -b.ahead.z};
    return {dot(d, b.right), dot(d, b.up), dot(d, minusF)};
}

Vec3 headDirToWorld(Vec3 headDir, const Basis& basis) noexcept {
    const Basis b = basisFromAheadUp(basis.ahead, basis.up);
    // 头部局部 +Z = -ahead（后方）
    const Vec3 zWorld{-b.ahead.x, -b.ahead.y, -b.ahead.z};
    return normalize(Vec3{headDir.x * b.right.x + headDir.y * b.up.x + headDir.z * zWorld.x,
                          headDir.x * b.right.y + headDir.y * b.up.y + headDir.z * zWorld.y,
                          headDir.x * b.right.z + headDir.y * b.up.z + headDir.z * zWorld.z});
}

float distanceGain(float distanceM, const EngineConfig& cfg) noexcept {
    const float maxD = cfg.maxDistanceM > 0.0f ? cfg.maxDistanceM : 100.0f;
    const float ref  = cfg.refDistanceM > 0.0f ? cfg.refDistanceM : 1.0f;
    const float d = clampf(distanceM, 0.0f, maxD);

    float g = 1.0f;
    if (d > ref) {
        const float denom = ref + cfg.rolloffFactor * (d - ref);
        g = denom > 1e-6f ? ref / denom : 0.0f;
    }
    // 远端 10% 线性淡出，防止距离截断造成爆音
    const float fade = clampf((maxD - d) / (0.1f * maxD), 0.0f, 1.0f);
    return clampf(g * fade, 0.0f, 1.0f);
}

float effectiveElevationDeg(float sourceElDeg, float biasDeg,
                            bool followSource) noexcept {
    // 默认路径（bias=0, follow=true）返回的就是 clampf(src)，与 polarToWorld 内的
    // clamp 幂等 —— 保证逐字节等价。
    const float base = followSource ? clampf(sourceElDeg, -90.0f, 90.0f) : 0.0f;
    return clampf(base + clampf(biasDeg, -90.0f, 90.0f), -90.0f, 90.0f);
}

}  // namespace math
}  // namespace hrtf
