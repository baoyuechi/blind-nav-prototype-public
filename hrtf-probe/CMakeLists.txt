cmake_minimum_required(VERSION 3.16)

project(hrtf_probe LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(HRTF_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../hrtf-engine")
set(SA_LIB_DIR "${HRTF_ROOT}/third_party/steamaudio/lib/osx")
set(PHONON_DYLIB "${SA_LIB_DIR}/libphonon.dylib")

# 有 macOS 版 libphonon.dylib -> 真 HRTF；没有 -> 自动退化为 NullRenderer，
# 仍可验证坐标数学与渲染链路（但报告里会明确标注不是真 HRTF）。
if(EXISTS "${PHONON_DYLIB}")
    set(HAS_PHONON TRUE)
    add_library(phonon SHARED IMPORTED GLOBAL)
    set_target_properties(phonon PROPERTIES
        IMPORTED_LOCATION "${PHONON_DYLIB}"
        INTERFACE_INCLUDE_DIRECTORIES "${HRTF_ROOT}/third_party/steamaudio/include")
    set(HRTF_ENABLE_STEAMAUDIO ON CACHE BOOL "" FORCE)
    message(STATUS "hrtf_probe: Steam Audio macOS dylib found -> real HRTF")
else()
    set(HAS_PHONON FALSE)
    set(HRTF_ENABLE_STEAMAUDIO OFF CACHE BOOL "" FORCE)
    message(WARNING "hrtf_probe: libphonon.dylib not found -> NullRenderer only")
endif()

set(HRTF_BUILD_TESTS OFF CACHE BOOL "" FORCE)
add_subdirectory("${HRTF_ROOT}" "${CMAKE_CURRENT_BINARY_DIR}/sdk")

add_executable(hrtf_probe
    src/main.cpp
    src/wav_io.cpp
    src/source_gen.cpp
    src/analysis.cpp
    src/hrir_table.cpp
    src/phonon_diag.cpp
)

target_include_directories(hrtf_probe PRIVATE
    "${HRTF_ROOT}/include"
    "${CMAKE_CURRENT_SOURCE_DIR}/src"
)
target_link_libraries(hrtf_probe PRIVATE hrtf_engine)

target_compile_definitions(hrtf_probe PRIVATE
    HRTF_PROBE_DEFAULT_SOFA="${CMAKE_CURRENT_SOURCE_DIR}/../hrtfdemo/src/main/assets/MIT_KEMAR_normal_pinna.sofa"
    HRTF_PROBE_DEFAULT_TABLE="${CMAKE_CURRENT_SOURCE_DIR}/../hrtfdemo/src/main/assets/hrtf_table.bin"
)

if(HAS_PHONON)
    target_compile_definitions(hrtf_probe PRIVATE HRTF_PROBE_HAS_PHONON=1)
    target_include_directories(hrtf_probe PRIVATE
        "${HRTF_ROOT}/third_party/steamaudio/include")
    # 官方 dylib 的 install name 是 @rpath/libphonon.dylib
    set_target_properties(hrtf_probe PROPERTIES
        BUILD_WITH_INSTALL_RPATH FALSE
        BUILD_RPATH "${SA_LIB_DIR}"
        INSTALL_RPATH "${SA_LIB_DIR}")
endif()
