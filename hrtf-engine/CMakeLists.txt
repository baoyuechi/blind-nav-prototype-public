cmake_minimum_required(VERSION 3.16)

project(hrtf_engine LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# 默认只编纯 C++ 内核（NullRenderer），可在 macOS/Linux host 上独立编译，
# 不需要 Android NDK、不需要 phonon。Android 侧由 Gradle/CMake 打开此开关。
option(HRTF_ENABLE_STEAMAUDIO "Build the Steam Audio backend (requires phonon)" OFF)

# 第一阶段：测试二进制只编译、不执行（用户要求不擅自测试）。
option(HRTF_BUILD_TESTS "Build host test binaries (compile only, never run in phase 1)" OFF)

add_library(hrtf_engine STATIC
    src/core/types.cpp
    src/core/math.cpp
    src/core/binaural_engine.cpp
    src/core/null_renderer.cpp
    src/backend/sofadirect/sofa_direct_renderer.cpp
)

target_include_directories(hrtf_engine PUBLIC
    $<BUILD_INTERFACE:${CMAKE_CURRENT_SOURCE_DIR}/include>
)
target_include_directories(hrtf_engine PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/src/core
)

if(HRTF_ENABLE_STEAMAUDIO)
    add_subdirectory(src/backend/steamaudio)
    target_link_libraries(hrtf_engine PUBLIC steam_audio_backend)
    target_compile_definitions(hrtf_engine PUBLIC HRTF_HAVE_STEAMAUDIO=1)
endif()

if(HRTF_BUILD_TESTS)
    add_subdirectory(tests)
endif()
