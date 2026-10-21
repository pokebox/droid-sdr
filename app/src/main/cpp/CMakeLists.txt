# sdrhost —— JNI 宿主，链接预编译的 SDR++ core
#
# 这个 CMake 只负责两件事：编译 sdr_host.cpp，把它链到已经交叉编译好的
# libsdrpp_core.so 上。core 本身由 tools/build_native.sh 单独编译，
# 不在 Gradle 的构建图里（否则每次改 UI 都会重编一遍 C++ 依赖）。
cmake_minimum_required(VERSION 3.22)
project(sdrhost CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# 由 build_native.sh 通过 -D 传入，默认值对应 android_build/native/arm64-v8a
if (NOT SDRPP_NATIVE_PREFIX)
    set(SDRPP_NATIVE_PREFIX "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../android_build/native/arm64-v8a")
endif ()

if (NOT SDRPP_CORE_ROOT)
    set(SDRPP_CORE_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../src/core")
endif ()

message(STATUS "sdrhost: prefix = ${SDRPP_NATIVE_PREFIX}")
message(STATUS "sdrhost: core   = ${SDRPP_CORE_ROOT}")

# ---- 预编译的 core
add_library(sdrpp_core SHARED IMPORTED)
set_target_properties(sdrpp_core PROPERTIES
        IMPORTED_LOCATION "${SDRPP_NATIVE_PREFIX}/lib/libsdrpp_core.so")

# ---- 预编译的第三方依赖
foreach (dep zstd fftw3f volk usb-1.0 hackrf)
    if (EXISTS "${SDRPP_NATIVE_PREFIX}/lib/lib${dep}.so")
        add_library(${dep} SHARED IMPORTED)
        set_target_properties(${dep} PROPERTIES
                IMPORTED_LOCATION "${SDRPP_NATIVE_PREFIX}/lib/lib${dep}.so")
    endif ()
endforeach ()

add_library(sdrhost SHARED sdr_host.cpp)

target_include_directories(sdrhost PRIVATE
        "${SDRPP_CORE_ROOT}/src"
        "${SDRPP_CORE_ROOT}/src/dsp"
        "${SDRPP_NATIVE_PREFIX}/include")

target_compile_definitions(sdrhost PRIVATE SDRPP_HEADLESS=1)

target_link_libraries(sdrhost
        sdrpp_core
        android
        log)

# core 的符号由 libsdrpp_core.so 提供；JNI 导出本身不需要额外可见性设置，
# 但保留 --export-dynamic 以便 core 回调我们的 acquireFFTBuffer。
target_link_options(sdrhost PRIVATE "-Wl,--export-dynamic")
