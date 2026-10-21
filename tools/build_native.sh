#!/usr/bin/env bash
# 交叉编译 SDR++ core 及其 Android 依赖，产出 sdrhost 需要的 .so。
#
# 用法：
#   export ANDROID_HOME=/path/to/Android/Sdk      # 内含 ndk/r28c
#   ./tools/build_native.sh [arm64-v8a]
#
# 产物统一落到 android_build/native/<abi>/，与源码树分离，便于清理。
#
# 前置：NDK r28c、cmake ≥ 3.22、ninja、git。libusb / hackrf 源码需先克隆到
# android_build/third_party/（脚本会在缺失时自动克隆）。
set -euo pipefail

ABI="${1:-arm64-v8a}"
API=26

: "${ANDROID_HOME:?请先 export ANDROID_HOME 指向 Android SDK}"
NDK="${ANDROID_HOME}/ndk/r28c"
[ -d "$NDK" ] || { echo "找不到 NDK r28c: $NDK"; exit 1; }

CMAKE="${CMAKE:-cmake}"
command -v "$CMAKE" >/dev/null || { echo "找不到 cmake"; exit 1; }

REPO="$(cd "$(dirname "$0")/.." && pwd)"
SRC="$REPO/src"
TP="$REPO/android_build/third_party"
OUT="$REPO/android_build/native/$ABI"
BUILD="$REPO/android_build/build/$ABI"
TOOLCHAIN="$NDK/build/cmake/android.toolchain.cmake"

mkdir -p "$TP" "$OUT" "$BUILD"

COMMON=(
  -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN"
  -DANDROID_ABI="$ABI"
  -DANDROID_PLATFORM="android-$API"
  -DCMAKE_BUILD_TYPE=Release
  -DCMAKE_INSTALL_PREFIX="$OUT"
  -DCMAKE_POSITION_INDEPENDENT_CODE=ON
)

step() { echo; echo "===== $* ====="; }

# ---------------------------------------------------------------- 依赖

# zstd：core 的压缩模块要用，单目录 cmake，最快
if [ ! -f "$OUT/lib/libzstd.so" ]; then
  step "zstd"
  if [ ! -d "$TP/zstd" ]; then
    git clone --depth 1 --branch v1.5.6 https://github.com/facebook/zstd.git "$TP/zstd"
  fi
  "$CMAKE" -S "$TP/zstd/build/cmake" -B "$BUILD/zstd" -G Ninja "${COMMON[@]}" \
    -DZSTD_BUILD_PROGRAMS=OFF -DZSTD_BUILD_TESTS=OFF -DZSTD_BUILD_SHARED=ON
  "$CMAKE" --build "$BUILD/zstd" --target install
fi

# fftw3f：iqFrontEnd 做 FFT 必需。用 autotools，需要先生成 configure
if [ ! -f "$OUT/lib/libfftw3f.so" ]; then
  step "fftw3f"
  if [ ! -d "$TP/fftw" ]; then
    curl -L -o /tmp/fftw.tar.gz https://fftw.org/fftw-3.3.10.tar.gz
    tar xzf /tmp/fftw.tar.gz -C "$TP" && mv "$TP/fftw-3.3.10" "$TP/fftw"
  fi
  ( cd "$TP/fftw" && \
    CC="$NDK/toolchains/llvm/prebuilt/$(uname -s | tr '[:upper:]' '[:lower:]')-x86_64/bin/${ABI}-linux-android$API-clang" \
    ./configure --host="${ABI}-linux-android" --prefix="$OUT" \
      --enable-float --disable-fortran --enable-shared --disable-static && \
    make -j"$(nproc)" && make install )
fi

# volk：core 的 SIMD 内核。必须带 cpu_features 子模块，否则 configure 失败
if [ ! -f "$OUT/lib/libvolk.so" ]; then
  step "volk"
  if [ ! -d "$TP/volk" ]; then
    git clone --depth 1 --branch v3.1.0 https://github.com/gnuradio/volk.git "$TP/volk"
    ( cd "$TP/volk" && git submodule update --init --recursive )
  fi
  "$CMAKE" -S "$TP/volk" -B "$BUILD/volk" -G Ninja "${COMMON[@]}" \
    -DENABLE_STATIC_LIBS=OFF -DENABLE_TESTING=OFF -DCMAKE_CXX_FLAGS="-Wno-dev"
  "$CMAKE" --build "$BUILD/volk" --target install
fi

# libusb：HackRF 的传输层
if [ ! -f "$OUT/lib/libusb-1.0.so" ]; then
  step "libusb"
  [ -d "$TP/libusb" ] || git clone --depth 1 --branch v1.0.27 https://github.com/libusb/libusb.git "$TP/libusb"
  "$CMAKE" -S "$TP/libusb" -B "$BUILD/libusb" -G Ninja "${COMMON[@]}"
  "$CMAKE" --build "$BUILD/libusb" --target install
fi

# libhackrf：注意宏名是 DISABLE_USB_DEVICE_DISCOVERY。
# 写成 DISABLE_USB_ENUMERATION 不会报错，但 libusb_init 在非 root Android 上
# 枚举 /dev/bus/usb 失败，g_libusb_context 保持 NULL，
# hackrf_open_by_fd 把它交给 libusb_wrap_sys_device 时空指针崩溃。
if [ ! -f "$OUT/lib/libhackrf.so" ]; then
  step "libhackrf"
  [ -d "$TP/hackrf" ] || git clone --depth 1 https://github.com/greatscottgadgets/hackrf.git "$TP/hackrf"
  "$CMAKE" -S "$TP/hackrf/host" -B "$BUILD/hackrf" -G Ninja "${COMMON[@]}" \
    -DDISABLE_USB_DEVICE_DISCOVERY=ON \
    -DCMAKE_PREFIX_PATH="$OUT"
  "$CMAKE" --build "$BUILD/hackrf" --target install
fi

# ---------------------------------------------------------------- core

step "sdrpp_core (headless)"
"$CMAKE" -S "$SRC" -B "$BUILD/core" -G Ninja "${COMMON[@]}" \
  -DOPT_BACKEND_GLFW=OFF \
  -DOPT_BACKEND_ANDROID=ON \
  -DCMAKE_CXX_FLAGS="-DSDRPP_HEADLESS=1" \
  -DCMAKE_PREFIX_PATH="$OUT" \
  -DVOLK_INCLUDES="$OUT/include" \
  -DOPT_BUILD_SOAPY_SOURCE=OFF \
  -DOPT_BUILD_PLUTOSDR_SOURCE=OFF \
  -DOPT_BUILD_AUDIO_SOURCE=OFF \
  -DOPT_BUILD_AUDIO_SINK=OFF \
  -DOPT_BUILD_ANDROID_AUDIO_SINK=ON \
  -DOPT_BUILD_DISCORD_PRESENCE=OFF \
  -DOPT_BUILD_M17_DECODER=OFF
"$CMAKE" --build "$BUILD/core" --target sdrpp_core -j"$(nproc)"

# core 由 CMake 放在 core/ 下，install 规则不覆盖，这里手工归位
find "$BUILD/core" -name "libsdrpp_core.so" -exec cp -v {} "$OUT/lib/" \;

# ---------------------------------------------------------------- 模块

step "hackrf_source 模块"
"$CMAKE" -S "$SRC" -B "$BUILD/core" -G Ninja "${COMMON[@]}" \
  -DOPT_BACKEND_GLFW=OFF -DOPT_BACKEND_ANDROID=ON \
  -DCMAKE_CXX_FLAGS="-DSDRPP_HEADLESS=1" -DCMAKE_PREFIX_PATH="$OUT"
"$CMAKE" --build "$BUILD/core" --target hackrf_source -j"$(nproc)"
find "$BUILD/core" -name "hackrf_source.so" -exec cp -v {} "$OUT/lib/" \;

echo
echo "===== 完成 ====="
ls -1 "$OUT/lib"/*.so
echo
echo "下一步："
echo "  ./gradlew assembleDebug -PwithNative"
