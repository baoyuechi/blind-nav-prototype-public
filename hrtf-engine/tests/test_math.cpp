#include <cmath>

#include "hrtf/math.h"

// 只编译、不运行（第一阶段按用户要求不执行任何测试二进制）。
// 这些断言在后续开启 host 自测时可直接启用。

static bool near(float a, float b, float eps = 1e-4f) {
    return std::fabs(a - b) < eps;
}

int main() {
    using namespace hrtf;
    using namespace hrtf::math;

    // 恒等朝向基底
    const Basis basis = orientationToBasis(ListenerOrientation{});
    if (!near(basis.ahead.x, 0) || !near(basis.ahead.y, 0) ||
        !near(basis.ahead.z, -1)) return 1;
    if (!near(basis.up.y, 1)) return 2;
    if (!near(basis.right.x, 1)) return 3;

    // 正前 -> 世界 (0,0,-r)
    const Vec3 front = polarToWorld(PolarPosition{0, 0, 2});
    if (!near(front.x, 0) || !near(front.y, 0) || !near(front.z, -2)) return 4;

    // 正方位角（左） -> -X
    const Vec3 left = polarToWorld(PolarPosition{90, 0, 1});
    if (!near(left.x, -1) || !near(left.z, 0)) return 5;

    // 正仰角 -> +Y
    const Vec3 up = polarToWorld(PolarPosition{0, 90, 1});
    if (!near(up.y, 1)) return 6;

    // 世界 -> 用户坐标：正前 (0,0,-1)，正右 (1,0,0)
    const Vec3 dFront = worldToHeadDirection(Vec3{0, 0, -3}, Vec3{0, 0, 0}, basis);
    if (!near(dFront.z, -1)) return 7;
    const Vec3 dRight = worldToHeadDirection(Vec3{3, 0, 0}, Vec3{0, 0, 0}, basis);
    if (!near(dRight.x, 1)) return 8;

    // 逆变换往返一致
    const Vec3 back = headDirToWorld(dRight, basis);
    if (!near(back.x, 1)) return 9;

    // 距离：1m 内不衰减；远距离单调下降；maxDistance 处淡出为 0
    EngineConfig cfg;
    if (!near(distanceGain(0.5f, cfg), 1.0f)) return 10;
    if (!(distanceGain(10.0f, cfg) < distanceGain(2.0f, cfg))) return 11;
    if (!near(distanceGain(cfg.maxDistanceM, cfg), 0.0f)) return 12;

    return 0;
}
