# sdrhost —— HackRF 直连宿主
#
# 只依赖 libusb + libhackrf 两个预编译库；信号处理来自 sdrpp/dsp（上游 dsp 原样拷贝），
# VOLK 用 sdrpp/volk/volk.h 的标量桩替代，不需要 volk/fftw 的交叉编译链。
cmake_minimum_required(VERSION 3.22)
project(sdrhost CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if (NOT SDRPP_NATIVE_PREFIX)
    set(SDRPP_NATIVE_PREFIX "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../android_build/native/arm64-v8a")
endif ()

message(STATUS "sdrhost: native prefix = ${SDRPP_NATIVE_PREFIX}")

set(HAKRF_LIB "${SDRPP_NATIVE_PREFIX}/lib/libhackrf.so")
set(USB_LIB   "${SDRPP_NATIVE_PREFIX}/lib/libusb-1.0.so")

if (NOT EXISTS "${HAKRF_LIB}")
    message(FATAL_ERROR "缺少 libhackrf.so，先运行 tools/build_native.sh")
endif ()
if (NOT EXISTS "${USB_LIB}")
    message(FATAL_ERROR "缺少 libusb-1.0.so，先运行 tools/build_native.sh")
endif ()

add_library(hackrf SHARED IMPORTED)
set_target_properties(hackrf PROPERTIES IMPORTED_LOCATION "${HAKRF_LIB}")

add_library(usb-1.0 SHARED IMPORTED)
set_target_properties(usb-1.0 PROPERTIES IMPORTED_LOCATION "${USB_LIB}")

add_library(sdrhost SHARED
        sdr_host.cpp
        radio_engine.cpp)

# sdrpp/ 是 include 根（<dsp/...> 与 <volk/volk.h> 都从这里解析）
target_include_directories(sdrhost PRIVATE
        "${SDRPP_NATIVE_PREFIX}/include"
        "${CMAKE_CURRENT_SOURCE_DIR}/sdrpp")

target_link_libraries(sdrhost
        hackrf
        usb-1.0
        android
        log)
