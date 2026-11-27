# Steam Audio 后端：唯一引用 phonon.h 的地方。
# phonon 由 Android 侧根 CMakeLists.txt 以 IMPORTED SHARED GLOBAL 提供。
add_library(steam_audio_backend STATIC
    steam_audio_renderer.cpp
)

target_include_directories(steam_audio_backend PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../include
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../third_party/steamaudio/include
)
target_include_directories(steam_audio_backend PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/../../../src/core
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_link_libraries(steam_audio_backend PUBLIC phonon)
