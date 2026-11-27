cmake_minimum_required(VERSION 3.22.1)

project(hrtfdemo LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Oboe 由 Gradle 的 prefab AAR 提供
find_package(oboe REQUIRED CONFIG)

# 从 hrtfdemo/src/main/cpp 回到仓库根需要 4 级
set(REPO_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/../../../..)
set(HRTF_ROOT ${REPO_ROOT}/hrtf-engine)
set(SA_ROOT   ${HRTF_ROOT}/third_party/steamaudio)

# Steam Audio 官方预编译 arm64 库（放在 jniLibs，由 AGP 自动打进 APK）。
# 这里只做链接期 IMPORTED，不参与编译。
add_library(phonon SHARED IMPORTED GLOBAL)
set_target_properties(phonon PROPERTIES
    IMPORTED_LOCATION
        ${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/arm64-v8a/libphonon.so
    INTERFACE_INCLUDE_DIRECTORIES
        ${SA_ROOT}/include)

# 直接复用 SDK 产品自身的 CMake（Android 侧打开 Steam Audio 后端）
set(HRTF_ENABLE_STEAMAUDIO ON CACHE BOOL "" FORCE)
set(HRTF_BUILD_TESTS OFF CACHE BOOL "" FORCE)
add_subdirectory(${HRTF_ROOT} ${CMAKE_CURRENT_BINARY_DIR}/hrtf_engine)

add_library(hrtf_jni SHARED
    hrtf_jni.cpp
    oboe_stream.cpp
    mono_source.cpp
)

target_include_directories(hrtf_jni PRIVATE
    ${HRTF_ROOT}/include
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_link_libraries(hrtf_jni
    hrtf_engine
    oboe::oboe
    android
    log
)
