# 构建与签名

## 1. 环境

| 组件 | 版本 |
|---|---|
| JDK | 17 |
| Android SDK | Platform 35 |
| CMake | 3.22.1（SDK Manager 安装） |
| Gradle | 8.14 |
| ABI | arm64-v8a |

`minSdk 26`。仓库未提交 `gradlew`，本机需自备 Gradle 8.14，或先执行一次
`gradle wrapper --gradle-version 8.14` 生成。

## 2. 首次准备

### 2.1 `local.properties`（项目根目录）

```properties
sdk.dir=<Android SDK 路径>
amap.key=<高德 Key>
```

`amap.key` 可缺省。缺 key 或缺高德 jar 时自动改用自绘网格地图（见 §6），不报错。Key 申请：
<https://lbs.amap.com/dev/key/app>，平台 Android，包名 `cn.pokebox.droidsdr`，
SHA1 取签名证书指纹（§4）。

### 2.2 高德 SDK

```bash
./tools/fetch_amap_sdk.sh
```

下载官方整包（115 MB），解出：

```
app/libs/amap3dmap-11.3.100.jar                              12 MB
app/src/main/jniLibs/arm64-v8a/libAMapSDK_MAP_v11_3_100.so   34 MB
app/src/main/jniLibs/arm64-v8a/libapssdk.so                  0.9 MB
```

高德 SDK 为专有软件，不入库。**不装也能构建**：会走自绘网格版地图（见 §6）。

### 2.3 签名文件（项目根目录，可选）

```
droidSDR-release.jks
keystore.properties
```

缺失时仍可构建，产出未签名包。见 §4。

HackRF 所需的 `libhackrf.so`、`libusb-1.0.so` 及头文件已入库，无需另行编译，见 §5。

## 3. 构建

日常：

```bash
./tools/build_release.sh debug         # 只出高德 debug（调试用）
gradle compileDebugKotlin              # 仅查编译错误
gradle testDebugUnitTest               # 单元测试
```

`-PwithNative` 不可省略，否则不含 `libsdrhost.so`，无法连接 HackRF
（`build_release.sh` 已带）。

### 3.1 一次出四个包（发版用）

```bash
./tools/build_release.sh            # {高德, 网格} × {release, debug}
./tools/build_release.sh debug      # 日常调试：只出高德 debug
```

产物按版本号 + 后端 + 类型命名，统一落在 `dist/`（已在 .gitignore 里）：

```
dist/droidSDR-1.1.6-amap-release-1031-2051.apk    27 MB
dist/droidSDR-1.1.6-grid-release-1031-2051.apk   3.9 MB
dist/droidSDR-1.1.6-amap-debug-1031-2051.apk      57 MB
dist/droidSDR-1.1.6-grid-debug-1031-2051.apk      43 MB
```

四个包必须分四次 Gradle 调用：地图后端是靠源码集切换的，属于构建配置的一部分，
一次调用产不出两种。脚本已经把四次的参数、命名、归档都封装好。

发版前改 `app/build.gradle.kts`：

```kotlin
versionCode = 110        // 每次发版 +1，否则无法覆盖安装
versionName = "1.1.6"
```

## 4. 签名

`keystore.properties` 四个键：

```properties
storeFile=droidSDR-release.jks
storePassword=<密钥库密码>
keyAlias=<别名>
keyPassword=<别名密码>
```

`storeFile` 相对项目根目录。签名算法：v1 关闭（`minSdk 26` 用不上），v2、v3 开启。
调试包同样使用此 key，否则 debug 与 release 签名不同，互相覆盖安装会失败。

`keystore.properties` 不存在时 `signingConfigs.release` 不创建，release 产出未签名包，
安装报 `INSTALL_PARSE_FAILED_NO_CERTIFICATES`。

生成密钥：

```bash
keytool -genkeypair -v -keystore droidSDR-release.jks \
  -alias droidSDR -keyalg RSA -keysize 2048 -validity 10000

keytool -list -v -keystore droidSDR-release.jks -alias droidSDR   # 取 SHA1
```

对外发过包后更换密钥等同于更换应用身份，老用户需卸载重装。密钥库须离线备份。

## 5. HackRF 的 native 依赖

| 文件 | 大小 | 来源 |
|---|---|---|
| `jniLibs/arm64-v8a/libhackrf.so` | 126 KB | `AlexandreRouma/hackrf` |
| `jniLibs/arm64-v8a/libusb-1.0.so` | 429 KB | libusb 1.0.27 |
| `cpp/third_party/include/hackrf.h` | 14 KB | 同上 |
| `cpp/third_party/include/libusb-1.0/libusb.h` | 83 KB | 同上 |

使用 fork 而非上游的原因：上游无 `hackrf_open_by_fd()`。Android 不允许 libusb 枚举
`/dev/bus/usb`，fd 必须由 Java 层传入。

`CMakeLists.txt` 按以下顺序查找，无需手工指定：

1. `<项目上级目录>/android_build/native/arm64-v8a/`（`tools/build_native.sh` 输出）
2. 仓库自带的 `jniLibs/` 与 `third_party/include/`

需重新编译第三方库时（升级版本、更换 ABI）：

```bash
./tools/build_native.sh          # 需 WSL + Android NDK
```

版本固定在脚本顶部 `LIBUSB_VER` / `HACKRF_REF`。脚本必须在 WSL 中执行：Git Bash 下
`configure` 会把 `--disable-udev` 误解析为 `--disable-0`。NDK 路径用 `WSL_NDK` 覆盖，
默认 `/root/android-ndk-r26d`。产物同时写入 `android_build/` 与 `jniLibs/`。

## 6. 地图后端

底图可替换，**界面、控件、交互、飞机图标完全相同**，只有底图本身不同。

| 源码集 | 底图 | 依赖 |
|---|---|---|
| `app/src/amap/java` | 高德 3D | jar + key |
| `app/src/grid/java` | 自绘黑底 + 经纬网格 | 无 |

默认自动选择：有 `app/libs/amap3dmap-*.jar` **且** `amap.key` 非空才编高德，否则回落网格。
也可强制：

```bash
gradle assembleDebug -PwithoutAmap    # 强制网格版
gradle assembleDebug -PwithAmap       # 强制高德版（缺 jar 会编译失败）
```

未启用高德时 jar 不引入、`src/amap/java` 不编译、`libAMapSDK_*.so` 与 `libapssdk.so`
从包中剔除。体积：release **26.1 MB → 3.8 MB**。

### 6.1 分层

```
ui/map/MapSurfaceCore.kt   页面叠加层：距离圈、飞机、航迹、气泡、我、信息卡（与底图无关）
ui/map/MapHandle.kt        MapHandle 接口 + MapContainer 类型（底图与叠加层的唯一接缝）
ui/map/LocalProjector.kt   经纬度 ↔ 屏幕的仿射矩阵（含 toGeo 逆变换）
ui/panel/AdsbMapView.kt    整页：标题栏、公制开关、底部飞机条、右下角三按钮（与底图无关）
```

每个源码集只提供一个 `MapSurface(...)`，内部把底图包成 `MapContainer` 传给
`MapSurfaceCore`：

```kotlin
// src/amap/.../MapSurface.kt
MapSurfaceCore(container = AmapMapContainer, ..., xform = { la, lo -> 转到 GCJ-02 })
// src/grid/.../MapSurface.kt
MapSurfaceCore(container = GridMapContainer, ...)   // 恒等坐标，无 xform
```

`MapHandle` 是底图给叠加层的全部能力：`projector(w,h)`、`bearing`、`zoom`、
`fromScreen`、`center`、`rotateTo`、`focusOn`。叠加层不 import 任何地图 SDK 符号
（`grep com.amap app/src/main` 应为空）。

### 6.2 坐标转换跟着底图走

ADS-B 报文是 WGS-84；高德底图是 GCJ-02，网格版是 WGS-84。转换由各后端的
`xform` 参数完成，叠加层与页面都不做坐标转换，也不感知差异。

### 6.3 接入新的地图服务

1. 新建 `app/src/<名字>/java/cn/pokebox/droidsdr/ui/map/MapSurface.kt`
2. 实现 `MapContainer`：托管该 SDK 的 MapView，处理手势，就绪后交出一个 `MapHandle`
3. `MapHandle.projector` 用 SDK 的投影采样后调用 `solveAffine` 建 `LocalProjector`
4. 在 `app/build.gradle.kts` 的选择逻辑里加一个分支

页面、叠加层、控件、图标一行都不用改。

---

## 7. 报错对照

| 报错 | 原因 | 处理 |
|---|---|---|
| `SDK location not found` | 无 `local.properties` 或 `sdk.dir` | §2.1 |
| `IdentityTransform: ...amap3dmap-11.3.100.jar` | 未拉取高德 SDK | `./tools/fetch_amap_sdk.sh` |
| `UnsatisfiedLinkError`（打开地图时） | 缺高德 `.so` | 同上 |
| 底图空白，无报错 | `amap.key` 为空或包名/SHA1 不符 | §2.1、§4 |
| 打开地图是黑底网格 | 正常回退：缺高德 jar 或 key | §6 |
| `INSTALL_PARSE_FAILED_NO_CERTIFICATES` | 未签名包 | §4 |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | 签名与已装版本不同 | 卸载旧版，或换回原 key |
| 能启动但连不上 HackRF | 未带 `-PwithNative` | §3 |
| `CMake Error: 缺少 libhackrf.so` | `jniLibs` 中的库被删除 | `git checkout app/src/main/jniLibs` |
| `./gradlew: No such file` | 仓库未提交 wrapper | §1 |
| `Filename too long`（Windows） | 路径超 260 字符 | 换更短的路径，或 `git config core.longpaths true` |

## 8. 不入库的文件

```
*.jks  *.keystore  keystore.properties   签名
local.properties                         本机 SDK 路径与高德 Key
app/libs/                                高德 jar（专有许可）
app/src/main/jniLibs/                    除 libhackrf.so 与 libusb-1.0.so 外
android_build/                           native 中间产物
build/  .gradle/  *.apk                  构建产物
```

例外：`jniLibs/arm64-v8a/libhackrf.so` 与 `libusb-1.0.so` 入库。二者仅 fork 版可用且
体积小，入库可免除交叉编译工具链依赖；同目录下的高德 `.so` 仍被忽略。
