#pragma once

#include <memory>

#include "hrtf/renderer.h"

namespace hrtf {
/** 原始 HRIR 直接卷积后端（不依赖 phonon，host 与 Android 均可编译）。 */
std::unique_ptr<Renderer> createSofaDirectRenderer(const EngineConfig& cfg,
                                                   Status* out);
}
