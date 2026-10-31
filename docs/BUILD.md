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

`amap.key` 可缺省，缺失时地图底图空白，构建与其他功能不受影响。Key 申请：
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

高德 SDK 为专有软件，不入库，每个工作副本需执行一次。

### 2.3 签名文件（项目根目录，可选）

```
droidSDR-release.jks
keystore.properties
```

缺失时仍可构建，产出未签名包。见 §4。

HackRF 所需的 `libhackrf.so`、`libusb-1.0.so` 及头文件已入库，无需另行编译，见 §5。

## 3. 构建

```bash
gradle assembleRelease -PwithNative    # 正式包
gradle assembleDebug  -PwithNative     # 调试包（同一把 key 签名）
gradle compileDebugKotlin              # 仅查编译错误
gradle testDebugUnitTest               # 单元测试
```

`-PwithNative` 不可省略，否则不含 `libsdrhost.so`，无法连接 HackRF。

产物：

```
app/build/outputs/apk/release/app-release.apk
app/build/outputs/apk/debug/app-debug.apk
app/build/reports/tests/testDebugUnitTest/index.html
```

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

## 6. 报错对照

| 报错 | 原因 | 处理 |
|---|---|---|
| `SDK location not found` | 无 `local.properties` 或 `sdk.dir` | §2.1 |
| `IdentityTransform: ...amap3dmap-11.3.100.jar` | 未拉取高德 SDK | `./tools/fetch_amap_sdk.sh` |
| `UnsatisfiedLinkError`（打开地图时） | 缺高德 `.so` | 同上 |
| 底图空白，无报错 | `amap.key` 为空或包名/SHA1 不符 | §2.1、§4 |
| `INSTALL_PARSE_FAILED_NO_CERTIFICATES` | 未签名包 | §4 |
| `INSTALL_FAILED_UPDATE_INCOMPATIBLE` | 签名与已装版本不同 | 卸载旧版，或换回原 key |
| 能启动但连不上 HackRF | 未带 `-PwithNative` | §3 |
| `CMake Error: 缺少 libhackrf.so` | `jniLibs` 中的库被删除 | `git checkout app/src/main/jniLibs` |
| `./gradlew: No such file` | 仓库未提交 wrapper | §1 |
| `Filename too long`（Windows） | 路径超 260 字符 | 换更短的路径，或 `git config core.longpaths true` |

## 7. 不入库的文件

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
