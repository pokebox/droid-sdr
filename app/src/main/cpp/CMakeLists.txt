# sdrhost —— SDR 直连宿主
#
# 硬件侧依赖四个预编译库：
#   libusb / libhackrf   HackRF（fork 版带 hackrf_open_by_fd）
#   libmirisdr           MSi2500 + MSi001（RSP1 及国内复刻版）
#   librtlsdr            RTL2832U（RTL-SDR）
# 信号处理来自 sdrpp/dsp（上游 dsp 原样拷贝），VOLK 用 sdrpp/volk/volk.h 的
# 标量桩替代，不需要 volk/fftw 的交叉编译链。
cmake_minimum_required(VERSION 3.22)
# 必须同时启用 C：RNNoise 是纯 C 源码，只写 CXX 的话 .c 会被静默忽略
project(sdrhost C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if (NOT SDRPP_NATIVE_PREFIX)
    set(SDRPP_NATIVE_PREFIX "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../android_build/native/arm64-v8a")
endif ()

message(STATUS "sdrhost: native prefix = ${SDRPP_NATIVE_PREFIX}")

# 两个来源，按优先级找：
#   ① android_build/native/... —— tools/build_native.sh 交叉编译出来的，可能带符号、最新
#   ② app/src/main/jniLibs/arm64-v8a —— 仓库自带的那几份，保证新 clone 免装交叉编译链
set(HAKRF_LIB "${SDRPP_NATIVE_PREFIX}/lib/libhackrf.so")
set(USB_LIB   "${SDRPP_NATIVE_PREFIX}/lib/libusb-1.0.so")
set(MIRI_LIB  "${SDRPP_NATIVE_PREFIX}/lib/libmirisdr.so")
set(RTL_LIB   "${SDRPP_NATIVE_PREFIX}/lib/librtlsdr.so")

set(JNI_LIB_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}")
foreach (pair "HAKRF_LIB;libhackrf.so" "USB_LIB;libusb-1.0.so"
               "MIRI_LIB;libmirisdr.so" "RTL_LIB;librtlsdr.so")
    list(GET pair 0 var)
    list(GET pair 1 file)
    if (NOT EXISTS "${${var}}" AND EXISTS "${JNI_LIB_DIR}/${file}")
        set(${var} "${JNI_LIB_DIR}/${file}")
    endif ()
endforeach ()

message(STATUS "sdrhost: libhackrf = ${HAKRF_LIB}")
message(STATUS "sdrhost: libusb    = ${USB_LIB}")
message(STATUS "sdrhost: libmirisdr= ${MIRI_LIB}")
message(STATUS "sdrhost: librtlsdr = ${RTL_LIB}")

foreach (lib "${HAKRF_LIB}" "${USB_LIB}" "${MIRI_LIB}" "${RTL_LIB}")
    if (NOT EXISTS "${lib}")
        message(FATAL_ERROR "缺少 ${lib}：仓库自带的 app/src/main/jniLibs/${ANDROID_ABI}/ 里也应该有；若被删掉，运行 tools/build_native.sh 重新生成")
    endif ()
endforeach ()

add_library(hackrf SHARED IMPORTED)
set_target_properties(hackrf PROPERTIES IMPORTED_LOCATION "${HAKRF_LIB}")

add_library(usb-1.0 SHARED IMPORTED)
set_target_properties(usb-1.0 PROPERTIES IMPORTED_LOCATION "${USB_LIB}")

add_library(mirisdr SHARED IMPORTED)
set_target_properties(mirisdr PROPERTIES IMPORTED_LOCATION "${MIRI_LIB}")

add_library(rtlsdr SHARED IMPORTED)
set_target_properties(rtlsdr PROPERTIES IMPORTED_LOCATION "${RTL_LIB}")

add_library(sdrhost SHARED
        sdr_host.cpp
        sdr_source_hackrf.cpp
        sdr_source_rsp1.cpp
        sdr_source_rtlsdr.cpp
        radio_engine.cpp
        adsb_demod.cpp
        rds/rds.cpp
        # RNNoise（xiph, BSD-3）：语音降噪，480 样本一帧、48 kHz 单声道
        rnnoise/src/denoise.c
        rnnoise/src/rnn.c
        rnnoise/src/pitch.c
        rnnoise/src/kiss_fft.c
        rnnoise/src/celt_lpc.c
        rnnoise/src/rnn_data.c)

# 头文件同样两种来源：优先用交叉编译出来的那一份（和 .so 版本严格对应），
# 没有就用仓库自带的快照（app/src/main/cpp/third_party/include）。
#
# 判据要**四个头都在**才认：android_build/native 可能是别的 worktree 留下的旧产物
# （这里只编过 libusb + libhackrf），缺 mirisdr.h / rtl-sdr.h 时不能直接用它。
set(NATIVE_INCLUDE_DIR "${SDRPP_NATIVE_PREFIX}/include")
if (NOT EXISTS "${NATIVE_INCLUDE_DIR}/hackrf.h"
        OR NOT EXISTS "${NATIVE_INCLUDE_DIR}/mirisdr.h"
        OR NOT EXISTS "${NATIVE_INCLUDE_DIR}/rtl-sdr.h")
    set(NATIVE_INCLUDE_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party/include")
endif ()
message(STATUS "sdrhost: include   = ${NATIVE_INCLUDE_DIR}")

# sdrpp/ 是 include 根（<dsp/...> 与 <volk/volk.h> 都从这里解析）
# rds/ 是 SDR++ decoder_modules/radio/src 里 RDS 解码器的原样拷贝（含 utils/flog.h 桩）
# third_party/include 永远兜底：某个头只在快照里有，也能编过。
target_include_directories(sdrhost PRIVATE
        "${NATIVE_INCLUDE_DIR}"
        "${NATIVE_INCLUDE_DIR}/libusb-1.0"
        "${CMAKE_CURRENT_SOURCE_DIR}/third_party/include"
        "${CMAKE_CURRENT_SOURCE_DIR}/third_party/include/libusb-1.0"
        "${CMAKE_CURRENT_SOURCE_DIR}/sdrpp"
        "${CMAKE_CURRENT_SOURCE_DIR}/rds"
        "${CMAKE_CURRENT_SOURCE_DIR}/rnnoise/include"
        "${CMAKE_CURRENT_SOURCE_DIR}/rnnoise/src")

# 必须显式给 -O3：Gradle 的 debug 变体不传 CMAKE_BUILD_TYPE，clang 于是按 -O0 编译，
# 解调链处理速度跟不上 2 MS/s（队列越堆越满、音频持续 underrun、界面发黏）。
# 这里直接写在目标上，任何构建类型都生效。
target_compile_options(sdrhost PRIVATE -O3 -fno-math-errno)

target_link_libraries(sdrhost
        hackrf
        mirisdr
        rtlsdr
        usb-1.0
        android
        log)
