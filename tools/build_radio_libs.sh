#!/usr/bin/env bash
# 交叉编译 RSP1 / RTL-SDR 的驱动库，产物写入 app/src/main/jniLibs/<abi>/。
#
#   libmirisdr   MSi2500 + MSi001（RSP1 及国内复刻版）
#   librtlsdr    RTL2832U（RTL-SDR）
#
# 与 build_native.sh 的分工：那个脚本编 libusb + libhackrf，依赖 configure，
# 必须在 WSL 里跑；这两个都是单文件 C 工程，直接在 Windows Git Bash + NDK 下编译，
# 不需要 WSL。
#
# 两个上游都没有"从 fd 打开"的入口（Android 不允许 libusb 枚举 /dev/bus/usb），
# 所以各自带一份补丁，见 tools/patches/。补丁在脚本里现打，源码本身不入库。
#
# 环境变量：
#   ANDROID_NDK_HOME  NDK 路径（默认 ~/Android/Sdk/ndk/r28c）
#   API               目标 API（默认 26，与 minSdk 一致）
set -euo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
ABI="${ABI:-arm64-v8a}"
API="${API:-26}"

NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK:-$HOME/Android/Sdk/ndk/r28c}}"
case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*) HOST_TAG=windows-x86_64 ;;
    Darwin)               HOST_TAG=darwin-x86_64 ;;
    *)                    HOST_TAG=linux-x86_64 ;;
esac
CC="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin/aarch64-linux-android$API-clang"

# 版本固定：上游改接口时不至于今天能编明天不能编
MIRISDR_REF="fd0452e31264f065bb315e74313384ca4a121ef1"
RTLSDR_REF="v2.0.2"

WORK="$REPO/android_build/radio"
OUT="$REPO/android_build/radio/out"
DEST="$REPO/app/src/main/jniLibs/$ABI"
INC="$REPO/app/src/main/cpp/third_party/include"
LIBUSB_INC="$INC/libusb-1.0"
LIBUSB_LIB="$DEST/libusb-1.0.so"

[ -x "$CC" ] || { echo "找不到交叉编译器：$CC"; echo "设置 ANDROID_NDK_HOME 指向 NDK（含 clang 的 $HOST_TAG 预编译目录）"; exit 1; }
[ -f "$LIBUSB_LIB" ] || { echo "缺少 $LIBUSB_LIB（由 build_native.sh 产出，仓库自带）"; exit 1; }

mkdir -p "$WORK" "$OUT" "$DEST"

fetch() {  # fetch <url> <dir>
    local url="$1" dir="$2"
    if [ -d "$dir" ]; then echo "  已存在，跳过下载：$(basename "$dir")"; return; fi
    local tgz="$WORK/$(basename "$dir").tgz"
    curl -sSL --max-time 300 -o "$tgz" "$url"
    mkdir -p "$dir"
    tar xzf "$tgz" -C "$dir" --strip-components=1
    rm -f "$tgz"
}

# ---------------------------------------------------------------- libmirisdr
echo "== libmirisdr @ ${MIRISDR_REF:0:8} =="
# 补丁只在这份源码是"刚解压出来的"时候打：patch -N 对已应用的补丁会返回 1，
# 在 set -e 下会直接中断脚本。要重新打补丁请先删掉 $WORK/libmirisdr。
if [ ! -d "$WORK/libmirisdr" ]; then
    fetch "https://codeload.github.com/f4exb/libmirisdr-4/tar.gz/$MIRISDR_REF" "$WORK/libmirisdr"
    ( cd "$WORK/libmirisdr" && patch -p1 -N -r - < "$REPO/tools/patches/libmirisdr-open-fd.patch" )
    # 起流前显式清端点 halt：端口复位后端点可能仍停在 STALL，所有 URB 立刻
    # 返回 status=1（一个样本都没有），以前只能拔插恢复。
    ( cd "$WORK/libmirisdr" && patch -p1 -N -r - < "$REPO/tools/patches/libmirisdr-clear-halt.patch" )
else
    echo "  已存在，跳过下载与打补丁：libmirisdr"
fi

# -Wl,--no-as-needed 必须带上：NDK 默认 --as-needed，光写 -llog 会被丢掉，
# 产出的 .so 里 __android_log_print 无人解析 —— 表现为 loadLibrary 直接失败
# （dlopen failed: cannot locate symbol "__android_log_print"），整个 native 层不可用。
"$CC" -shared -fPIC -O2 -Wall -Wno-unused \
    -I "$WORK/libmirisdr/include" -I "$LIBUSB_INC" \
    -o "$OUT/libmirisdr.so" \
    "$WORK/libmirisdr/src/libmirisdr.c" \
    -L "$DEST" -lusb-1.0 -Wl,--no-as-needed -llog -Wl,-soname,libmirisdr.so
echo "  -> $(du -h "$OUT/libmirisdr.so" | cut -f1)"

# ---------------------------------------------------------------- librtlsdr
echo "== librtlsdr @ $RTLSDR_REF =="
if [ ! -d "$WORK/rtl-sdr" ]; then
    fetch "https://codeload.github.com/osmocom/rtl-sdr/tar.gz/refs/tags/$RTLSDR_REF" "$WORK/rtl-sdr"
    ( cd "$WORK/rtl-sdr" && patch -p1 -N -r - < "$REPO/tools/patches/librtlsdr-open-fd.patch" )
else
    echo "  已存在，跳过下载与打补丁：rtl-sdr"
fi

"$CC" -shared -fPIC -O2 -Wall -Wno-unused -Wno-misleading-indentation \
    -I "$WORK/rtl-sdr/include" -I "$LIBUSB_INC" \
    -o "$OUT/librtlsdr.so" \
    "$WORK/rtl-sdr/src/librtlsdr.c" \
    "$WORK/rtl-sdr/src/tuner_e4k.c" \
    "$WORK/rtl-sdr/src/tuner_fc0012.c" \
    "$WORK/rtl-sdr/src/tuner_fc0013.c" \
    "$WORK/rtl-sdr/src/tuner_fc2580.c" \
    "$WORK/rtl-sdr/src/tuner_r82xx.c" \
    -L "$DEST" -lusb-1.0 -Wl,-soname,librtlsdr.so
echo "  -> $(du -h "$OUT/librtlsdr.so" | cut -f1)"

# ---------------------------------------------------------------- 落地
cp "$OUT/libmirisdr.so" "$OUT/librtlsdr.so" "$DEST/"
cp "$WORK/libmirisdr/include/mirisdr.h" "$WORK/libmirisdr/include/mirisdr_export.h" "$INC/"
cp "$WORK/rtl-sdr/include/rtl-sdr.h" "$WORK/rtl-sdr/include/rtl-sdr_export.h" "$INC/"

echo
echo "已更新 $DEST:"
ls -lh "$DEST"/*.so
echo
echo "对应源码：$WORK/libmirisdr  $WORK/rtl-sdr（含补丁后的版本）"
