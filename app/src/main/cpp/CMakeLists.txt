# sdrhost —— HackRF 直连宿主
#
# 只依赖 libusb + libhackrf 两个预编译库，不链接 SDR++ core。
# core 的依赖链（fftw3f/volk/zstd/imgui/GLES）留到 P3 需要插件时再引入，
# 届时把 sdr_host.cpp 换成 core 版本、在这里加回 sdrpp_core 即可。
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

add_library(sdrhost SHARED sdr_host.cpp)

target_include_directories(sdrhost PRIVATE "${SDRPP_NATIVE_PREFIX}/include")

target_link_libraries(sdrhost
        hackrf
        usb-1.0
        android
        log)
