#!/bin/sh
# 拉取高德 3D 地图 SDK 到 app/libs/ 与 app/src/main/jniLibs/。
# SDK 为专有软件、不入库；缺失时编译报 com.amap.api.maps 找不到符号。
# 官方只提供整包（115 MB），这里解出 jar 与 arm64 的 .so。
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
