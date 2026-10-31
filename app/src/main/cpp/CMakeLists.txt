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

# 两个来源，按优先级找：
#   ① android_build/native/... —— tools/build_native.sh 交叉编译出来的，可能带符号、最新
#   ② app/src/main/jniLibs/arm64-v8a —— 仓库自带的那两份（555 KB），保证新 clone 免装 WSL
set(HAKRF_LIB "${SDRPP_NATIVE_PREFIX}/lib/libhackrf.so")
set(USB_LIB   "${SDRPP_NATIVE_PREFIX}/lib/libusb-1.0.so")

set(JNI_LIB_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}")
if (NOT EXISTS "${HAKRF_LIB}" AND EXISTS "${JNI_LIB_DIR}/libhackrf.so")
    set(HAKRF_LIB "${JNI_LIB_DIR}/libhackrf.so")
endif ()
if (NOT EXISTS "${USB_LIB}" AND EXISTS "${JNI_LIB_DIR}/libusb-1.0.so")
    set(USB_LIB "${JNI_LIB_DIR}/libusb-1.0.so")
endif ()

message(STATUS "sdrhost: libhackrf = ${HAKRF_LIB}")
message(STATUS "sdrhost: libusb    = ${USB_LIB}")

if (NOT EXISTS "${HAKRF_LIB}")
    message(FATAL_ERROR "缺少 libhackrf.so：仓库自带的 app/src/main/jniLibs/${ANDROID_ABI}/ 里也应该有；若被删掉，运行 tools/build_native.sh 重新生成")
endif ()
if (NOT EXISTS "${USB_LIB}")
    message(FATAL_ERROR "缺少 libusb-1.0.so：仓库自带的 app/src/main/jniLibs/${ANDROID_ABI}/ 里也应该有；若被删掉，运行 tools/build_native.sh 重新生成")
endif ()

add_library(hackrf SHARED IMPORTED)
set_target_properties(hackrf PROPERTIES IMPORTED_LOCATION "${HAKRF_LIB}")

add_library(usb-1.0 SHARED IMPORTED)
set_target_properties(usb-1.0 PROPERTIES IMPORTED_LOCATION "${USB_LIB}")

add_library(sdrhost SHARED
        sdr_host.cpp
        radio_engine.cpp
        adsb_demod.cpp
        rds/rds.cpp)

# 头文件同样两种来源：优先用交叉编译出来的那一份（和 .so 版本严格对应），
# 没有就用仓库自带的快照（app/src/main/cpp/third_party/include，100 KB，同样入库）。
set(NATIVE_INCLUDE_DIR "${SDRPP_NATIVE_PREFIX}/include")
if (NOT EXISTS "${NATIVE_INCLUDE_DIR}/hackrf.h")
    set(NATIVE_INCLUDE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/include")
endif ()
message(STATUS "sdrhost: include   = ${NATIVE_INCLUDE_DIR}")

# sdrpp/ 是 include 根（<dsp/...> 与 <volk/volk.h> 都从这里解析）
# rds/ 是 SDR++ decoder_modules/radio/src 里 RDS 解码器的原样拷贝（含 utils/flog.h 桩）
target_include_directories(sdrhost PRIVATE
        "${NATIVE_INCLUDE_DIR}"
        "${CMAKE_CURRENT_SOURCE_DIR}/sdrpp"
        "${CMAKE_CURRENT_SOURCE_DIR}/rds")

# 必须显式给 -O3：Gradle 的 debug 变体不传 CMAKE_BUILD_TYPE，clang 于是按 -O0 编译，
# 解调链处理速度跟不上 2 MS/s（队列越堆越满、音频持续 underrun、界面发黏）。
# 这里直接写在目标上，任何构建类型都生效。
target_compile_options(sdrhost PRIVATE -O3 -fno-math-errno)

target_link_libraries(sdrhost
        hackrf
        usb-1.0
        android
        log)
