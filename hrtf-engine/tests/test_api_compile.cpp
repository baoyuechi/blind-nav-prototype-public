#include <vector>

#include "hrtf/hrtf_engine.h"
#include "hrtf/math.h"
#include "hrtf/renderer.h"
#include "hrtf/types.h"

// 头文件自洽与链接冒烟（只编译、不运行）。验证公共 API 可在无 Android 环境下使用。

int main() {
    using namespace hrtf;

    EngineConfig cfg;                 // host 默认 NullRenderer，无需 phonon
    cfg.audio.sampleRate = 48000;
    cfg.audio.frameSize  = 512;

    Status st = Status::Ok;
    auto engine = BinauralEngine::create(cfg, &st);
    if (!engine || st != Status::Ok) return 1;

    engine->setSourcePosition(PolarPosition{30.0f, 0.0f, 2.0f});
    engine->setListenerOrientation(ListenerOrientation{});   // 阶段一恒等
    engine->setSpatialBlend(1.0f);

    std::vector<float> mono(128, 0.1f);
    std::vector<float> stereo(256, 0.0f);
    engine->process(mono.data(), 128, stereo.data());
    engine->reset();

    const AudioConfig& ac = engine->audioConfig();
    return (ac.outChannels == 2 && engine->backendId() == 0) ? 0 : 2;
}
