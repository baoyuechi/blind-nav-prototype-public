cmake_minimum_required(VERSION 3.22.1)
project(hrtf_audio LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# AGP 的 debug 默认 -O0。576 taps 的时域卷积在 -O0 下基本必然 xrun，
# 所以这里强制 debug 也走 -O2（保留符号，方便 native 崩溃栈）。
set(CMAKE_CXX_FLAGS_DEBUG "-O2 -g")

# audio/src/main/cpp → 上四级是仓库根，与 hrtfdemo/src/main/cpp 同深度
set(REPO_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/../../../..)
set(HRTF_ROOT ${REPO_ROOT}/hrtf-engine)

# 关键：关掉 Steam Audio 后端。kSofaDirect 在此之前就分流，因此不需要 phonon，
# 也就不需要 add_library(phonon SHARED IMPORTED) 那一整套预编译库耦合。
set(HRTF_ENABLE_STEAMAUDIO OFF CACHE BOOL "" FORCE)
set(HRTF_BUILD_TESTS OFF CACHE BOOL "" FORCE)
add_subdirectory(${HRTF_ROOT} ${CMAKE_CURRENT_BINARY_DIR}/hrtf_engine)

add_library(hrtf_audio SHARED
    jni_bridge.cpp
    session.cpp
    tick_source.cpp
    audio_output.cpp
)

target_include_directories(hrtf_audio PRIVATE
    ${HRTF_ROOT}/include
    ${CMAKE_CURRENT_SOURCE_DIR}
)

find_package(oboe REQUIRED CONFIG)

target_link_libraries(hrtf_audio
    hrtf_engine
    oboe::oboe
    log
    android
)
