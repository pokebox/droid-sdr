#!/usr/bin/env bash
# 交叉编译 HackRF 直连所需的 native 库（libusb + libhackrf），并放进 APK 打包目录。
#
#   ./tools/build_native.sh
#   ./gradlew assembleDebug -PwithNative
#
# 两个关键决策的原因（都是踩过坑才定的）：
#
# 1. 用 WSL 而不是 Windows 侧 Git Bash。
#    libusb 只提供 autotools 构建，configure 在 Git Bash 下会把 `--disable-udev`
#    解析成 `--disable-0`，并把 --prefix 读成 0，直接失败。纯 Linux 环境没有这个问题。
#
# 2. 用 AlexandreRouma/hackrf 而不是上游 greatscottgadgets/hackrf。
#    只有这个 fork 提供 hackrf_open_by_fd() 与 DISABLE_USB_DEVICE_DISCOVERY。
#    Android 不允许 libusb 枚举 /dev/bus/usb，必须由 Java 层把 fd 传进来；
#    上游版本没有这个入口，编出来的库在手机上根本打不开设备。
set -euo pipefail

DISTRO="${WSL_DISTRO:-Ubuntu-24.04}"
NDK_DIR="${WSL_NDK:-/root/android-ndk-r26d}"
ABI=arm64-v8a
API=26

REPO="$(cd "$(dirname "$0")/.." && pwd)"
TP_WIN="$REPO/android_build/third_party"

WSL=(wsl.exe -d "$DISTRO" -u root -e bash -c)

echo "== 前置检查 =="
"${WSL[@]}" "[ -d $NDK_DIR ]" || {
  echo "WSL 内缺少 NDK：$NDK_DIR"
  echo "下载 https://dl.google.com/android/repository/android-ndk-r26d-linux.zip"
  echo "解压到 $NDK_DIR 后重试"
  exit 1
}

# Windows 路径 -> WSL 路径（交给 wslpath，避免手写 sed 转义）
TP_WSL=$("${WSL[@]}" "wslpath -u '$TP_WIN'" | tr -d '\r')
DST_WSL=$("${WSL[@]}" "wslpath -u '$REPO/android_build/native/$ABI'" | tr -d '\r')
echo "  third_party = $TP_WSL"
echo "  output      = $DST_WSL"

# ---------------------------------------------------------------- libusb
echo "== libusb =="
"${WSL[@]}" "
set -e
NDK=$NDK_DIR
TC=\$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin
mkdir -p /root/build && cd /root/build
if [ -f out/lib/libusb-1.0.so ]; then echo '  已存在，跳过'; exit 0; fi
[ -d libusb ] || { cp '$TP_WSL/libusb.tgz' . && tar xzf libusb.tgz && mv libusb-1.0.27 libusb; }
cd libusb
[ -f configure ] || ./bootstrap.sh > /dev/null 2>&1
CC=\$TC/aarch64-linux-android$API-clang ./configure --host=aarch64-linux-android \
  --prefix=/root/build/out --disable-udev > /dev/null 2>&1
make -j8 > /dev/null 2>&1
make install > /dev/null 2>&1
echo '  done'
"

# ---------------------------------------------------------------- libhackrf
echo "== libhackrf (fork) =="
"${WSL[@]}" "
set -e
NDK=$NDK_DIR
cd /root/build
if [ ! -d hackrf ]; then
  curl -sL --max-time 300 -o hackrf.tgz \
    https://codeload.github.com/AlexandreRouma/hackrf/tar.gz/refs/heads/master
  tar xzf hackrf.tgz && mv hackrf-master hackrf && rm hackrf.tgz
fi
# 只要 libhackrf；tools 会引入 fftw 依赖
grep -q '^# add_subdirectory(hackrf-tools)' hackrf/host/CMakeLists.txt \
  || sed -i 's|^add_subdirectory(hackrf-tools)|# add_subdirectory(hackrf-tools)|' hackrf/host/CMakeLists.txt
rm -rf hackrf-build
cmake -S hackrf/host -B hackrf-build -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE=\$NDK/build/cmake/android.toolchain.cmake \
  -DANDROID_ABI=$ABI -DANDROID_PLATFORM=android-$API \
  -DCMAKE_BUILD_TYPE=Release \
  -DTHREADS_PTHREAD_ARG=-pthread \
  -DDISABLE_USB_DEVICE_DISCOVERY=ON \
  -DLIBUSB_INCLUDE_DIR=/root/build/out/include/libusb-1.0 \
  -DLIBUSB_LIBRARIES=/root/build/out/lib/libusb-1.0.so > /dev/null 2>&1
cmake --build hackrf-build --target hackrf -j8 > /dev/null 2>&1

echo -n '  hackrf_open_by_fd: '
nm -D hackrf-build/libhackrf/src/libhackrf.so | grep -c hackrf_open_by_fd
echo -n '  libusb_set_option: '
nm -D hackrf-build/libhackrf/src/libhackrf.so | grep -c libusb_set_option

mkdir -p '$DST_WSL/lib' '$DST_WSL/include'
cp /root/build/out/lib/libusb-1.0.so '$DST_WSL/lib/'
cp hackrf-build/libhackrf/src/libhackrf.so '$DST_WSL/lib/libhackrf.so'
cp -r /root/build/out/include/* '$DST_WSL/include/' 2>/dev/null || true
cp hackrf/host/libhackrf/src/hackrf.h '$DST_WSL/include/'
"

# ---------------------------------------------------------------- jniLibs
echo "== 拷贝到 jniLibs =="
DEST="$REPO/app/src/main/jniLibs/$ABI"
mkdir -p "$DEST"
cp "$REPO/android_build/native/$ABI/lib/"*.so "$DEST/"
ls -lh "$DEST"

echo
echo "完成。下一步：./gradlew assembleDebug -PwithNative"
