#!/usr/bin/env bash
# 一次性产出发布用的五个包：{高德, 开源地图, 网格} × release + {高德, 网格} × debug
#
#   ./tools/build_release.sh            五个包全出
#   ./tools/build_release.sh debug      只出高德 debug（日常调试用）
#
# 产物统一放到 dist/，文件名带版本号、地图后端和构建类型，方便分发时区分。
#
# 为什么要跑五次 Gradle：地图后端是靠源码集/构建开关切换的（src/amap 或 src/grid，
# grid 再由 -PosmMap 决定是否加载 OpenStreetMap 瓦片），属于构建配置的一部分，
# 没法在一次 Gradle 调用里产出多种。五次调用之间 Gradle 会重建配置，
# 但编译缓存仍然有效，实际耗时主要在打包。
set -euo pipefail

REPO="$(cd "$(dirname "$0")/.." && pwd)"
cd "$REPO"

GRADLE_BIN="${GRADLE:-gradle}"
OUT="$REPO/dist"

VERSION_NAME=$(sed -n 's/.*versionName *= *"\([^"]*\)".*/\1/p' app/build.gradle.kts | head -1)
VERSION_CODE=$(sed -n 's/.*versionCode *= *\([0-9]*\).*/\1/p' app/build.gradle.kts | head -1)
STAMP=$(date +%m%d-%H%M)
echo "版本 $VERSION_NAME ($VERSION_CODE)，输出目录 dist/"

mkdir -p "$OUT"

# build <地图后端参数> <任务> <输出后缀>
build() {
    local map_flag="$1" task="$2" suffix="$3"
    local apk
    if [ "$task" = "assembleRelease" ]; then
        apk="app/build/outputs/apk/release/app-release.apk"
    else
        apk="app/build/outputs/apk/debug/app-debug.apk"
    fi

    echo
    echo "== $suffix =="
    # shellcheck disable=SC2086
    "$GRADLE_BIN" -q ":app:$task" $map_flag -PwithNative --console=plain

    local dst="$OUT/droidSDR-$VERSION_NAME-$suffix-$STAMP.apk"
    cp "$apk" "$dst"
    # 不用 bc：Git Bash 默认没装，用 awk 算 MB
    local mb
    mb=$(awk -v b="$(stat -c%s "$dst")" 'BEGIN { printf "%.2f", b/1048576 }')
    printf '   %-52s %6s MB\n' "dist/$(basename "$dst")" "$mb"
}

if [ "${1:-}" = "debug" ]; then
    # 日常调试只编高德版 debug：有真实底图，比起网格版更接近发布形态
    build "-PwithAmap" assembleDebug "amap-debug"
else
    build "-PwithAmap"    assembleRelease "amap-release"
    build "-PwithoutAmap" assembleRelease "grid-release"
    # 开源地图版：grid 源码集 + 免费 OpenStreetMap 在线瓦片（无需 Key）
    build "-PwithoutAmap -PosmMap" assembleRelease "osm-release"
    build "-PwithAmap"    assembleDebug   "amap-debug"
    build "-PwithoutAmap" assembleDebug   "grid-debug"
fi

echo
echo "完成。dist/ 下现有："
ls -1sh "$OUT"/*.apk 2>/dev/null | sed 's/^/  /' || true
