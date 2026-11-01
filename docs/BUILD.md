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

## 5. 三种设备的 native 依赖

| 文件 | 大小 | 来源 |
|---|---|---|
| `jniLibs/arm64-v8a/libusb-1.0.so` | 429 KB | libusb 1.0.27 |
| `jniLibs/arm64-v8a/libhackrf.so` | 126 KB | `AlexandreRouma/hackrf` |
| `jniLibs/arm64-v8a/libmirisdr.so` | 38 KB | `f4exb/libmirisdr-4` + 本仓库补丁 |
| `jniLibs/arm64-v8a/librtlsdr.so` | 78 KB | `osmocom/rtl-sdr` v2.0.2 + 本仓库补丁 |
| `cpp/third_party/include/{hackrf,mirisdr,rtl-sdr,libusb-1.0}.h` | — | 同上 |

**为什么都要改**：Android 不允许 libusb 枚举 `/dev/bus/usb`，fd 必须由 Java 层
（`UsbManager.openDevice`）传下来。三个上游库都没有这个入口：

| 库 | 上游补丁 |
|---|---|
| libhackrf | fork 里自带 `hackrf_open_by_fd()` |
| libmirisdr | `tools/patches/libmirisdr-open-fd.patch` → `mirisdr_open_fd()` |
| librtlsdr | `tools/patches/librtlsdr-open-fd.patch` → `rtlsdr_open_fd()` |

两个补丁都只是"绕过枚举"：拿到 handle 之后的 claim、寄存器初始化、tuner 探测
与桌面路径**完全同一套代码**（原函数体被抽成公共初始化函数，两边共用）。

`CMakeLists.txt` 按以下顺序查找，无需手工指定：

1. `<项目上级目录>/android_build/native/arm64-v8a/`（交叉编译产物，**四个头都在**才采用）
2. 仓库自带的 `jniLibs/` 与 `third_party/include/`

第 1 条要判四个头，是因为 `android_build/` 可能来自别的 worktree，只编过
libusb + libhackrf；直接用它会缺 `mirisdr.h` / `rtl-sdr.h`。

重新编译：

```bash
./tools/build_radio_libs.sh     # libmirisdr + librtlsdr，Git Bash + NDK 即可，不需要 WSL
./tools/build_native.sh         # libusb + libhackrf，需要 WSL
```

`build_radio_libs.sh` 会下载固定提交的上游源码、打补丁、交叉编译，并把 `.so` 与头文件
写回仓库。版本固定在脚本顶部 `MIRISDR_REF` / `RTLSDR_REF`。

### 5.1 设备支持范围

| 源 | VID:PID | 采样率 | 带宽旋钮 | 发射 |
|---|---|---|---|---|
| HackRF | `1d50:*` | 2–20 MS/s | MAX2837 17 档 + Auto | 有（半双工） |
| RSP1 / 复刻版 | `1df7:2500` 等 | 1.3–10 MS/s | MSi001 8 档 | 无 |
| RTL-SDR | `0bda:2832/2838` | 0.9–3.2 MS/s | 无 | 无 |

RSP1 走 libmirisdr 而不是 SDRplay 官方 API：官方 API 带设备白名单，国内复刻版
会被直接拒绝，而两者在 USB 层是同一颗 MSi2500。样本格式取 `504_S8`（8 bit 交错 IQ），
与 HackRF 同构，引擎不需要第二条数据通路。

USB 传输方式按 **BULK 优先**：MSi2500 的 alt setting 3 就是 bulk，实测复刻版可用。
单个 URB 必须给到 **64 KB** —— 芯片一次突发就会填满 64 KB，16 KB 的缓冲会让 libusb
报 `LIBUSB_TRANSFER_OVERFLOW`（status 6）。上游把 OVERFLOW 当致命错误直接中断整条流，
补丁里改成"丢掉这一包并重投"，所以从上一个会话切过来时不会再把流打断。

**等时传输在 Android 上拿不到数据**。起流 600 ms 无样本时先同模式重试一次，
仍失败才切 isoc 再试；两种都不通则强制关闭设备并返回失败，界面显示
「设备没有数据（起流失败）」，而不是"已连接 + 死频谱"。

**起流失败后不得再对设备做控制传输**：read_async 走到 FAILED 之后，再写寄存器会在
`libusb_submit_transfer` 里 SIGSEGV（实测堆栈：`mirisdr_streaming_stop` →
`libusb_control_transfer` → `libusb_submit_transfer`）。因此补丁额外提供
`mirisdr_close_forced()`：不碰 URB、不看 async_status，直接 release + close，
用来在失败路径上把设备干净地还给系统（上游 `mirisdr_close` 在 FAILED 时会刻意不关句柄）。

libmirisdr 的 `fprintf(stderr, …)` 在补丁里改道 logcat（tag `libmirisdr`）：
应用进程的 stderr 是 /dev/null，不这么做只能看到"没数据"这一个现象。
诊断日志会打前 8 次 URB 的 `status/type/actual`、alt setting 结果与采样率丢失计数。

RTL-SDR 与 RSP1 都是纯接收设备，界面上的发射入口（按住说话、IQ 重放、SSTV 发射）
按 `SourceKind.canTransmit` 隐藏，native 侧同样会拒绝调用。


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
app/src/main/jniLibs/                    除下列四个 .so 外
android_build/                           native 中间产物
build/  .gradle/  *.apk                  构建产物
```

例外：`jniLibs/arm64-v8a/` 下的 `libusb-1.0.so`、`libhackrf.so`、`libmirisdr.so`、
`librtlsdr.so` 入库。四者都带"从 fd 打开"的私有能力（或依赖它），体积合计不到 700 KB，
入库可免除交叉编译工具链依赖；同目录下的高德 `.so` 仍被忽略。
