#!/usr/bin/env bash
# 交叉编译 libusb + libhackrf，产物写入 android_build/native/ 与 jniLibs/。
# 必须在 WSL 中运行：Git Bash 下 configure 会把 --disable-udev 解析成 --disable-0。
# 依赖 AlexandreRouma/hackrf fork：上游无 hackrf_open_by_fd()，Android 需由 Java 传 fd。
set -euo pipefail

DISTRO="${WSL_DISTRO:-Ubuntu-24.04}"
NDK_DIR="${WSL_NDK:-/root/android-ndk-r26d}"
ABI=arm64-v8a
API=26

# 版本固定，避免上游变更导致构建失败
LIBUSB_VER="1.0.27"
HACKRF_REF="b1275e9c240b64cd7a8fd9bac70d77a8dd957616"

REPO="$(cd "$(dirname "$0")/.." && pwd)"
TP_WIN="$REPO/android_build/third_party"

WSL=(wsl.exe -d "$DISTRO" -u root -e bash -c)

"${WSL[@]}" "[ -d $NDK_DIR ]" || {
  echo "WSL 内缺少 NDK：$NDK_DIR"
  echo "下载 https://dl.google.com/android/repository/android-ndk-r26d-linux.zip 解压到该路径"
  exit 1
}

TP_WSL=$("${WSL[@]}" "wslpath -u '$TP_WIN'" | tr -d '\r')
DST_WSL=$("${WSL[@]}" "wslpath -u '$REPO/android_build/native/$ABI'" | tr -d '\r')

# ---------------------------------------------------------------- libusb
echo "== libusb $LIBUSB_VER =="
"${WSL[@]}" "
set -e
TC=$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin
mkdir -p /root/build && cd /root/build
if [ -f out/lib/libusb-1.0.so ]; then echo '  已存在，跳过'; exit 0; fi
if [ ! -d libusb ]; then
  if [ -f '$TP_WSL/libusb.tgz' ]; then
    cp '$TP_WSL/libusb.tgz' . && tar xzf libusb.tgz && mv libusb-$LIBUSB_VER libusb
  else
    curl -sSL --max-time 300 -o libusb.tar.bz2 \\
      https://github.com/libusb/libusb/releases/download/v$LIBUSB_VER/libusb-$LIBUSB_VER.tar.bz2
    tar xjf libusb.tar.bz2 && mv libusb-$LIBUSB_VER libusb
  fi
fi
cd libusb
[ -f configure ] || ./bootstrap.sh > /dev/null 2>&1
CC=\$TC/aarch64-linux-android$API-clang ./configure --host=aarch64-linux-android \\
  --prefix=/root/build/out --disable-udev > /dev/null 2>&1
make -j8 > /dev/null 2>&1
make install > /dev/null 2>&1
echo '  done'
"

# ---------------------------------------------------------------- libhackrf
echo "== libhackrf @ ${HACKRF_REF:0:12} =="
"${WSL[@]}" "
set -e
cd /root/build
if [ ! -d hackrf ]; then
  curl -sSL --max-time 300 -o hackrf.tgz \\
    https://codeload.github.com/AlexandreRouma/hackrf/tar.gz/$HACKRF_REF
  tar xzf hackrf.tgz && mv hackrf-* hackrf && rm hackrf.tgz
fi
# 只编 libhackrf，hackrf-tools 会引入 fftw 依赖
grep -q '^# add_subdirectory(hackrf-tools)' hackrf/host/CMakeLists.txt \\
  || sed -i 's|^add_subdirectory(hackrf-tools)|# add_subdirectory(hackrf-tools)|' hackrf/host/CMakeLists.txt
rm -rf hackrf-build
cmake -S hackrf/host -B hackrf-build -G Ninja \\
  -DCMAKE_TOOLCHAIN_FILE=$NDK_DIR/build/cmake/android.toolchain.cmake \\
  -DANDROID_ABI=$ABI -DANDROID_PLATFORM=android-$API \\
  -DCMAKE_BUILD_TYPE=Release \\
  -DTHREADS_PTHREAD_ARG=-pthread \\
  -DDISABLE_USB_DEVICE_DISCOVERY=ON \\
  -DLIBUSB_INCLUDE_DIR=/root/build/out/include/libusb-1.0 \\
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
DEST="$REPO/app/src/main/jniLibs/$ABI"
mkdir -p "$DEST"
cp "$REPO/android_build/native/$ABI/lib/"*.so "$DEST/"
ls -lh "$DEST"
