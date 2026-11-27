#include "hrtf/math.h"
#include "hrtf/renderer.h"

#include <algorithm>
#include <cmath>

#include "renderer_factories.h"

namespace hrtf {
namespace {

/**
 * Host 侧直通渲染器：不依赖任何音频库，仅做等功率声像，用于
 *  1) 让 SDK 能脱离 Android/phonon 在 macOS 上编译；
 *  2) 验证坐标数学与闭环调用链。
 * 它不是产品渲染器，不宣称具备真实 HRTF 定位能力。
 */
class NullRenderer final : public Renderer {
public:
    Status process(const RenderBlock& b) noexcept override {
        if (!b.inMono || !b.outInterleaved || b.frameCount <= 0) {
            return Status::ErrInvalidArgument;
        }
        const math::Basis basis{Vec3{1, 0, 0}, b.listenerUp, b.listenerAhead};
        const Vec3 dir =
            math::worldToHeadDirection(b.sourceWorld, b.listenerPos, basis);
        const float pan = std::max(-1.0f, std::min(1.0f, dir.x));  // +X = right
        const float wet = std::max(0.0f, std::min(1.0f, b.spatialBlend));
        const float l = std::sqrt(0.5f * (1.0f - pan)) * wet + (1.0f - wet);
        const float r = std::sqrt(0.5f * (1.0f + pan)) * wet + (1.0f - wet);

        for (int i = 0; i < b.frameCount; ++i) {
            const float s = b.inMono[i];
            b.outInterleaved[2 * i + 0] = s * l;
            b.outInterleaved[2 * i + 1] = s * r;
        }
        if (b.tailRemaining) *b.tailRemaining = false;
        return Status::Ok;
    }

    void reset() noexcept override {}
    int backendId() const noexcept override { return 0; }  // 0 = NullRenderer
};

}  // namespace

std::unique_ptr<Renderer> createNullRenderer() {
    return std::unique_ptr<Renderer>(new NullRenderer());
}

}  // namespace hrtf
