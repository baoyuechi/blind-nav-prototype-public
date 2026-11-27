#pragma once

#include <memory>

#include "hrtf/renderer.h"

// 内部工厂声明（不放在 include/hrtf/ 下，避免公共 API 泄露后端名字）。
namespace hrtf {

std::unique_ptr<Renderer> createNullRenderer();
std::unique_ptr<Renderer> createSofaDirectRenderer(const EngineConfig& cfg,
                                                   Status* out);

#ifdef HRTF_HAVE_STEAMAUDIO
std::unique_ptr<Renderer> createSteamAudioRenderer(const EngineConfig& cfg, Status* out);
#endif

}  // namespace hrtf
