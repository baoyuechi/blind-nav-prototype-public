cmake_minimum_required(VERSION 3.16)

project(hrtf_live LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(HRTF_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../hrtf-engine")
set(SA_LIB_DIR "${HRTF_ROOT}/third_party/steamaudio/lib/osx")
set(PHONON_DYLIB "${SA_LIB_DIR}/libphonon.dylib")

if(EXISTS "${PHONON_DYLIB}")
    set(HAS_PHONON TRUE)
    add_library(phonon SHARED IMPORTED GLOBAL)
    set_target_properties(phonon PROPERTIES
        IMPORTED_LOCATION "${PHONON_DYLIB}"
        INTERFACE_INCLUDE_DIRECTORIES "${HRTF_ROOT}/third_party/steamaudio/include")
    set(HRTF_ENABLE_STEAMAUDIO ON CACHE BOOL "" FORCE)
    message(STATUS "hrtf_live: Steam Audio macOS dylib found -> real HRTF")
else()
    set(HAS_PHONON FALSE)
    set(HRTF_ENABLE_STEAMAUDIO OFF CACHE BOOL "" FORCE)
    message(WARNING "hrtf_live: libphonon.dylib missing -> NullRenderer, not real HRTF")
endif()

set(HRTF_BUILD_TESTS OFF CACHE BOOL "" FORCE)
add_subdirectory("${HRTF_ROOT}" "${CMAKE_CURRENT_BINARY_DIR}/sdk")

find_package(Threads REQUIRED)

add_executable(hrtf_live
    src/main.cpp
    src/audio_output.cpp
    src/http_server.cpp
)

target_include_directories(hrtf_live PRIVATE
    "${HRTF_ROOT}/include"
    "${CMAKE_CURRENT_SOURCE_DIR}/src"
)

target_link_libraries(hrtf_live PRIVATE
    hrtf_engine
    Threads::Threads
    "-framework AudioToolbox"
    "-framework CoreAudio"
    "-framework CoreFoundation"
)

target_compile_definitions(hrtf_live PRIVATE
    HRTF_LIVE_WEB_DIR="${CMAKE_CURRENT_SOURCE_DIR}/web"
    HRTF_LIVE_DEFAULT_SOFA="${CMAKE_CURRENT_SOURCE_DIR}/../hrtfdemo/src/main/assets/MIT_KEMAR_normal_pinna.sofa"
    HRTF_LIVE_DEFAULT_TABLE="${CMAKE_CURRENT_SOURCE_DIR}/../hrtfdemo/src/main/assets/hrtf_table.bin"
)

if(HAS_PHONON)
    target_include_directories(hrtf_live PRIVATE
        "${HRTF_ROOT}/third_party/steamaudio/include")
    set_target_properties(hrtf_live PROPERTIES
        BUILD_RPATH "${SA_LIB_DIR}"
        INSTALL_RPATH "${SA_LIB_DIR}")
endif()
