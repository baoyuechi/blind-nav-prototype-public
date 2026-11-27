#pragma once

#include <memory>

#include "hrtf/renderer.h"

// Steam Audio 后端的唯一对外入口（内部使用，不属于 SDK 公共 API）。
namespace hrtf {
std::unique_ptr<Renderer> createSteamAudioRenderer(const EngineConfig& cfg, Status* out);
}
