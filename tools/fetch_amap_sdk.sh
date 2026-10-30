#!/bin/sh
# 拉取高德地图 SDK 到 app/libs/ 与 app/src/main/jniLibs/。
#
# SDK 是专有软件，不随仓库分发，所以换个工作副本要跑一次这个脚本。
# 没有它时构建会失败在 "com.amap.api.maps" 找不到符号。
#
# 为什么用 3D（矢量）而不是 2D（栅格，只有 0.62 MB）：
# 2D 版把瓦片合成放在 UI 线程，实测拖动时 p50 帧耗时 73 ms、p90 129 ms、
# 44 次 Slow UI thread、24 次丢 vsync；3D 版同一操作 p50 8 ms、p90 12 ms、
# 零丢帧。代价是 arm64 原生库 35 MB。性能差距太大，不值得为体积选 2D。
#
# 官方只提供整包（地图+搜索+定位，115 MB），这里解出 3D 地图的 jar 与 arm64 的 .so。
set -eu

ALL_ZIP=AMap_Android_SDK_All.zip
URL=https://a.amap.com/lbs/static/zip/${ALL_ZIP}
INNER=AMap3DMap_AMapSearch_AMapLocation.zip
JAR_NAME=AMap3DMap_11.3.100_AMapSearch_9.8.1_AMapLocation_11.3.101_20260924.jar

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
LIBS="$ROOT/app/libs"
JNI="$ROOT/app/src/main/jniLibs/arm64-v8a"
TMP="$ROOT/build/amap_sdk_tmp"

JAR_DST="$LIBS/amap3dmap-11.3.100.jar"
SO_MAP="$JNI/libAMapSDK_MAP_v11_3_100.so"
SO_APS="$JNI/libapssdk.so"

if [ -f "$JAR_DST" ] && [ -f "$SO_MAP" ] && [ -f "$SO_APS" ]; then
    echo "already present: $JAR_DST"
    exit 0
fi

mkdir -p "$LIBS" "$JNI" "$TMP"
echo "downloading $URL (~115 MB)"
curl -fsSL --max-time 900 -A "Mozilla/5.0" -o "$TMP/$ALL_ZIP" "$URL"

echo "extracting"
(cd "$TMP" && unzip -o -q "$ALL_ZIP" "$INNER" && unzip -o -q "$INNER")

cp "$TMP/$JAR_NAME" "$JAR_DST"
cp "$TMP/arm64-v8a/libAMapSDK_MAP_v11_3_100.so" "$SO_MAP"
cp "$TMP/arm64-v8a/libapssdk.so" "$SO_APS"
rm -rf "$TMP"

echo "ok:"
echo "  $JAR_DST"
echo "  $SO_MAP"
echo "  $SO_APS"
