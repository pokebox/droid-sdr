# SDR++ Android 原生客户端 · 架构设计

> 目标：用 Android 原生控件完全重写前端，保留 SDR++ 的 C++ 信号处理内核与 `.so` 插件生态。
> 本文只回答"能不能做、怎么做、代价在哪"，不含具体界面规范（见 `DESIGN_SPEC.md`）。

---

## 1. 可行性结论

**可行，但必须在 SDR++ 侧做一处关键改造。** 三个已经验证的事实决定了整个架构：

| 事实 | 源码证据 | 对架构的影响 |
|------|----------|--------------|
| 模块是纯 C 符号导出，运行期 `dlopen` 加载 | `core/src/module.cpp:34-45`，导出 `_INFO_` / `_INIT_` / `_CREATE_INSTANCE_` / `_DELETE_INSTANCE_` / `_END_` | 模块加载机制可原样保留，不必重写插件系统 |
| 模块实例是 C++ 虚类 `ModuleManager::Instance`，且模块**反向链接** `sdrpp_core` 的符号 | `module.h:43-50`；`sdrpp_module.cmake` 中 `target_link_libraries(... sdrpp_core)` | 内核与模块必须在同一个 native 进程、同一份 ABI 下，不能拆成独立服务 |
| 模块把 UI **硬编码在自身内部**，直接调 `ImGui::` | 54 个模块中 **61 个文件** `#include <gui/...>`，**29 个 .cpp** 直接出现 `ImGui::`，而 `smgui::` 使用数为 **0** | 这是唯一真正的障碍：不改造模块，原生 UI 无法显示插件参数 |

第三点是全部工作量的来源。好消息是 SDR++ 自己已经预留了出口。

### 1.1 已有的出口：SmGui

`core/src/gui/smgui.h` 定义了一层**控件原语单一出口**，共 25 个原语：

```
格式类：FillWidth / SameLine / BeginDisabled / EndDisabled / SetNextItemWidth
控件类：Combo / Button / RadioButton / Checkbox / SliderInt / SliderFloat /
        SliderFloatWithSteps / InputInt / InputText / Text / TextColored /
        BeginTable / EndTable / TableNextRow / TableSetColumnIndex /
        OpenPopup / BeginPopup / EndPopup / Columns / NextColumn /
        BeginGroup / EndGroup / LeftLabel
```

配套的 `SmGui::DrawList` 具备完整的能力：

- `pushStep/pushBool/pushInt/pushFloat/pushString` —— 把控件调用记录成线性元素表
- `store(void*, int)` / `load(void*, int)` —— **二进制序列化，已实现**
- `draw(diffId, diffValue, syncRequired)` —— 重放并把用户改动回传为 diff

这套机制原本是给 `sdrpp_server` 的远程 UI 用的（服务端记录 DrawList，客户端渲染并回传 diff）。**它正是"原生 UI 驱动 C++ 模块"所需要的东西，只是客户端渲染器一直没写，模块也一个都没迁过来。**

### 1.2 因此架构定为：SmGui 收敛 + 双后端

```
                    改造后的模块 .so
                 （UI 代码调 SmGui::xxx）
                            │
                    ┌───────┴────────┐
                    │  SmGui 门面层   │  ← 唯一出口，语法不变
                    └───────┬────────┘
              ┌─────────────┴─────────────┐
              ▼                           ▼
   SmGuiBackendImGui              SmGuiBackendRemote
   （桌面 SDR++，原样渲染）      （Android，记录 DrawList）
                                          │ store() → byte[]
                                          ▼
                                   JNI → Kotlin
                                          │
                                          ▼
                              Compose 原生控件树（动态表单）
```

这条路径的好处：**桌面版与 Android 版共用同一份模块源码**，不需要维护两套 UI 代码；模块作者写一次，两端都能显示。

---

## 2. 分层结构

```
┌──────────────────────────────────────────────────────────┐
│  Kotlin / Jetpack Compose（UI 主线程）                     │
│  ├─ AdaptiveLayout      竖屏上下分屏 / 平板左右侧栏        │
│  ├─ SpectrumWaterfall   频谱曲线 + 瀑布（Canvas/Surface）  │
│  ├─ ControlPanel        增益/采样率/模式/带宽/音量          │
│  ├─ SideDrawer          连接参数 + 程序设置（可收起）       │
│  └─ DynamicForm         插件 UI 描述树 → 原生控件           │
└───────────────────────────┬──────────────────────────────┘
                            │ JNI（三条通道，见 §3）
┌───────────────────────────┴──────────────────────────────┐
│  SdrNativeHost（C++，独立 native 线程）                    │
│  ├─ CoreRuntime   DSP / signal_path / FFT（复用 core）     │
│  ├─ ModuleHost    dlopen / 生命周期 / 实例管理（复用）      │
│  └─ UiBridge      SmGui DrawList ↔ JNI 序列化              │
└───────────────────────────┬──────────────────────────────┘
                            │ dlsym
┌───────────────────────────┴──────────────────────────────┐
│  插件 .so：28 个信号源 + 14 个功能/解码模块                │
└──────────────────────────────────────────────────────────┘
```

**为什么不做成独立进程（service）**：模块是 C++ 虚类跨 .so 传递函数指针，跨进程需要完整 RPC 化所有 vtable 调用，成本远高于收益，且 USB fd 传递、DSP 实时性都会劣化。

---

## 3. 三条 JNI 通道（性能的关键设计）

把"每帧都要传"和"偶尔才传"分开，是保证 60fps 的前提。

| 通道 | 方向 | 内容 | 传输方式 | 频率 |
|------|------|------|----------|------|
| **A. 频谱流** | native → UI | FFT 幅度（`float[]`）、瀑布行（`uint8[]`） | `ByteBuffer.allocateDirect` 双缓冲，无拷贝 | 30–60 Hz |
| **B. 控制命令** | UI → native | 调谐、增益、采样率、模式、启停 | 同步 JNI 调用（< 1ms） | 用户操作时 |
| **C. UI 描述树** | native → UI | 插件参数控件树（DrawList 字节流） | `byte[]`，仅在变化时推送 | 事件驱动 |
| **C'. UI diff** | UI → native | 用户改动的控件 id + 新值 | 同步 JNI 调用 | 用户操作时 |

### 3.1 调谐走原子变量，不走 JNI 往返

拖动瀑布时手指可能产生 120 Hz 的输入事件。如果每次都 `JNI CallVoidMethod` 让 native 改频率，会累积延迟并抖动。做法：

```cpp
// native 侧持有一个原子目标频率，DSP 线程每帧读取
static std::atomic<int64_t> g_targetFreqHz{0};
static std::atomic<int32_t> g_targetSpanHz{0};
```

Kotlin 侧仅写入一个 `@Volatile` 映射的 direct buffer 或调用一个**无锁**的 setter（写原子变量后立即返回）。真正的生效由 DSP 线程在下一个 block 边界完成。

### 3.2 瀑布数据用 direct ByteBuffer 双缓冲

```
native:  [ bufA ][ bufB ]   ← 交替写入，写满一行后置 ready 标志
Kotlin:  读取 ready 的那块，Bitmap.setPixels / Canvas.drawBitmap
```

- 瀑布列格式：`uint8` 强度，宽度 = FFT bins（通常 1024–4096），每次滚动一行
- 绝不用 `FloatArray` 传瀑布：1080p 宽度 × 60fps 的 float 拷贝会成为瓶颈
- 频谱曲线用 `FloatArray`（长度小，可接受），或同样走 direct buffer

### 3.3 UI 描述树用稳定 id

`DrawList` 原本的 diff 依赖"元素在数组里的位置"，布局一变 id 就错位，导致滑杆值串台。改造时**给每个控件生成稳定 id**：

```
id = FNV-1a(moduleName + "/" + 控件路径标签 + "/" + 序号内计数)
```

Kotlin 侧用这个 id 作为 `key`，保证重组时状态不丢、diff 不错位。

---

## 4. 窗口与布局的分层

UI 层不感知屏幕尺寸，只消费一个布局决策：

```kotlin
data class LayoutMode(
    val split: Split,        // Vertical 上下 / Horizontal 左右
    val showSideRails: Boolean,
    val spectrumWeight: Float // 竖屏 0.45，平板 1.0
)
```

判定依据 Android 官方 `WindowSizeClass`（宽度 ≥ 840dp 视为 expanded）。三个断点：

| 断点 | 宽度 | 布局 |
|------|------|------|
| Compact | < 600dp | 竖屏上下分屏；抽屉为覆盖式 + 边缘滑动 |
| Medium | 600–840dp | 上下分屏但控制区改为双列；抽屉仍覆盖 |
| Expanded | ≥ 840dp | 左右侧栏固定 + 中央频谱；抽屉退化为左侧栏内的可折叠分区 |

详见 `DESIGN_SPEC.md` 的布局与手势章节。

---

## 5. 模块加载的 Android 特殊约束

这部分是踩过坑的地方，直接写结论：

1. **Android 不能 dlopen APK 内的 .so**。必须把模块打进 `assets/`，首次启动解压到 `filesDir/modules/`，再用**绝对路径** dlopen。
2. **模块清单是硬编码的**。`core.cpp` 的 `#ifdef __ANDROID__` 分支逐个 `conf["modules"][modCount++] = "xxx.so"`，新增模块必须同步加进去（桌面版靠扫描目录，Android 没有这个能力）。
3. **`DISABLE_USB_DEVICE_DISCOVERY` 宏名必须写对**。`libhackrf` 的条件编译宏和 CMake 选项都叫这个名字；写成 `DISABLE_USB_ENUMERATION` 不会报错，但 `libusb_init()` 在非 root Android 上枚举 `/dev/bus/usb` 失败 → `g_libusb_context` 为 NULL → `hackrf_open_by_fd` 把它交给 `libusb_wrap_sys_device` → 空指针解引用崩溃（fault addr `0x1a8`）。
4. **USB 权限流程在 Kotlin 侧**：`UsbManager.requestPermission` → `openDevice` → `getFileDescriptor`，把 fd 通过 JNI 传给 native，由 `hackrf_open_by_fd` 之类的入口接管。
5. **新 UI 不再用 NativeActivity**。原来的 `MainActivity : NativeActivity` 必须改为 `ComponentActivity`，C++ 侧不能再依赖 `ANativeActivity` 的 GL 渲染循环。

---

## 6. 分阶段落地路径

| 阶段 | 内容 | 可验证的产出 | 状态 |
|------|------|--------------|------|
| **P0** | 工具链升级：AGP 4.1 → 8.x，Kotlin 1.4.31 → 2.x，compileSdk 28 → 35 | 空壳 App 能装机能启动 | 本轮完成 |
| **P1** | App 壳 + 自适应布局 + 频谱/瀑布 + 抽屉 + 双语（mock 数据） | 纯 Kotlin 可跑，手感与布局定型 | 本轮完成 |
| **P2** | 接 native core，单信号源（HackRF）出真图 | USB → fd → 真实 FFT | 下一轮 |
| **P3** | SmGui 收敛：模块 UI 从 `ImGui::` 迁到 `SmGui::`，双后端 | 插件参数在原生控件里可调 | 工作量最大 |
| **P4** | 功能模块接入（录音 / 频点管理 / 扫描） | 完整可用 | — |
| **P5** | 平板打磨、无障碍、i18n 补全 | 发布质量 | — |

**P3 是唯一的高风险项**，61 个文件需要机械改造。缓解办法：先只迁 3 个模块（hackrf_source、file_source、recorder）验证协议闭环，再批量推进。

---

## 7. 与现有工程的关系

| 目录 | 作用 | 是否改动 |
|------|------|----------|
| `src/` | SDR++ 上游源码 + 本项目 `hackrf-tx` 改动 | P2 起需要加 JNI 导出与 SmGui 后端 |
| `src/android/` | 现有 ImGui 版构建（AGP 4.1） | **保持不动**，作为回退与对照 |
| `android-native/` | 本次新建的原生 UI 工程 | 全新 |

新工程完全独立，不引入对旧构建链的依赖，旧 APK 随时可以继续构建。

---

## 8. 风险清单

| 风险 | 影响 | 对策 |
|------|------|------|
| targetSdk 28 → 35 | `WRITE_EXTERNAL_STORAGE` 失效、需改用 MediaStore / SAF；后台音频需前台服务 | 录音改用 app 私有目录 + `FileProvider` 分享（旧版已验证可行） |
| NDK 25 → r28c | 现有依赖 kit（volk/libusb/hackrf/zstd/fftw3f）需重新交叉编译 | 复用 `android-sdr-kit` 脚本，改 NDK 路径 |
| SmGui 改造波及 61 个文件 | 回归风险 | 双后端共存，桌面版随时可对照 |
| 瀑布绘制性能 | 掉帧 | direct buffer + 单次 `drawBitmap`，禁用每帧 `setPixels` |
| Compose 在低端机上的重组开销 | 卡顿 | 频谱区用 `Canvas` 而非大量 composable；控制面板状态下沉到 `StateFlow` |

---

## 9. 本轮交付边界

- 完成 P0 + P1：可运行的原生 UI 骨架（不自绘、全 Material 3 控件），含竖屏/平板双布局、可收起抽屉、中英双语、瀑布与频谱视图、插件动态表单渲染器（接 mock 控件树）。
- 不包含：真实 SDR 硬件接入、SmGui 改造、模块编译。这些属于 P2/P3。

---

## 10. 实现现状（2026-10-22 更新，此节优先于前文的计划）

前文 §1–§9 是立项时的方案推演（SmGui 收敛 + 双后端）。实际落地时改走了一条更短的路径，
**结论记在这里，避免后来人按旧方案返工**：

### 10.1 没有链接 SDR++ core，但也没有重写 DSP

- `core` 的依赖链在交叉编译下不可控：fftw3f 只有 autotools、volk 需要 cpu_features 子模块、
  zstd/imgui/GLES 全要。所以主程序仍然直接调 `libhackrf`，依赖只有 libusb + libhackrf。
- 但**信号处理全部来自上游**：`app/src/main/cpp/sdrpp/dsp/` 是
  `src/core/src/dsp/` 的原样拷贝（去掉 `noise_reduction/` 与 `bench/`，它们依赖 fftw）。
  解调器（FM / BroadcastFM / AM / SSB / CW）、FIR、多相重采样、AGC、DC blocker、去加重
  都是 SDR++ 自己的代码。
- 唯一改动：`sdrpp/volk/volk.h` 用标量实现替换 VOLK 的 SIMD 内核（只实现被用到的那 20 个），
  以及 `sdrpp/dsp/stream.h` 的缓冲从 1 MSample 降到 32 kSample
  （移动端一条 VFO 链有 5–6 个 stream，1 M 会吃掉上百 MB）。

### 10.2 数据通路（`radio_engine.cpp`）

```
hackrf callback ─► 队列(2M 采样) ─► 分发线程 ─┬─► FFT 环形缓冲 → dB 频谱（20 fps 默认）
                                            ├─► VFO[0]: RxVFO → demod → resamp(48k) → hpf → deemp → sink
                                            ├─► VFO[n]  …  同上，音频在引擎里混音
                                            └─► 录制器（IQ WAV, cs16）
```

- `RxVFO(xlator → rational resampler → lowpass)`、`hpf(300Hz)`、`deemp(50µs)` 的
  参数与 `radio_module.h` 里的链路逐项对齐；各模式的 IF 采样率、默认/最小/最大带宽
  抄自 `decoder_modules/radio/src/demodulators/`。
- 调谐模型与桌面版一致：**硬件中心频率 + 每个 VFO 的绝对频率**，
  偏移由 native 侧算 `freq - center`，所以改中心不会让 VFO 漂移。
- 音频输出走 Kotlin 的 `AudioTrack`（48k 立体声流模式），native 只把混音结果放进环形缓冲。
  `readAudio` **不补零**：补零等于在数据之间插静音，听感是持续断续。

### 10.3 为什么必须两把锁

`feedVfos` 会在 `dsp::stream::swap()` 上阻塞等消费者，而消费者正是"换模式时要停掉"的那条链。
只用一把锁时：换模式线程等锁 → 没人消费 → 喂数据的线程永远出不来 → 死锁。
所以 `_feedMtx` 串行化"数据通路读写"，`_vfoMtx` 只保护 VFO 列表结构。

### 10.4 验证方式：主机侧 DSP 自测

`tools/dsp_selftest.cpp` 不需要手机也不需要 HackRF：合成 FM/AM 基带喂给引擎，检查
解调音频的 RMS 与过零率、FFT 峰值是否落在预期 bin、双 VFO 混音、模式切换、WAV 录制。

```
cd android-native/app/src/main/cpp
g++ -std=c++17 -O2 -I . -I sdrpp ../../tools/dsp_selftest.cpp radio_engine.cpp -o /tmp/dsp_selftest -lpthread
/tmp/dsp_selftest
```

2026-10-22 实测全部通过（NFM 1kHz 单音、AM 1kHz 包络、FFT 峰值 bin 误差 ≤2、双通道混音、WAV 头正确）。

---

## 11. ADS-B（1090 MHz 飞机数据）解码

### 11.1 核心实现来自 dump1090（BSD-3-Clause）

**不是自己发明的算法。** 解调器（`app/src/main/cpp/adsb_demod.cpp`）是
[antirez/dump1090](https://github.com/antirez/dump1090)（2964 stars / 1453 forks）的
C++ 移植，报文解析（`core/AdsbDecoder.kt`）对应它的 `decodeCPR` 与字段表。
完整版权与许可见仓库根目录的 `NOTICE`。

选它而不是 flightaware 分支，是因为它是 star 最多的一支，且用 BSD-3 而不是 GPL-2
—— 移植进闭源/自有项目没有传染性约束，只需保留声明。

对应关系：

| 本工程 | dump1090.c |
|--------|-----------|
| `detectPreamble()` | `detectModeS()` 的前导码判据 |
| `demodBits()` | `detectModeS()` 的比特判决（含 `delta<256` 沿用逻辑） |
| `applyPhaseCorrection()` | `applyPhaseCorrection()`（Oliver Jowett 的相位增强） |
| `kCrcTable[]` / `syndromeOf()` | `modes_checksum_table[]` / `modesChecksum()` |
| `fixBitErrors()` | `fixBitErrors()`（5778 项 syndrome 表） |
| `cprNL()` | `cprNLFunction()`（1090-WP-9-14 表） |
| `decodeSurfaceCpr()` | `decodeCPRSurface()` |

自己的部分只有三处工程化改动：

1. 输入是 HackRF 的 float IQ（上游假设 RTL-SDR 已给 8 位 IQ）。
2. 输出是文本队列，由 JNI 每 100 ms 批量拉走（上游走 stdout/SBS/TCP）。
3. 只上报 DF11/17/18（DF4/5/20/21 的 parity 含 ICAO，上游靠 `bruteForceAP` 猜，
   我们不做，避免误码凭空造飞机）。

### 11.2 分工：解调在 C++，语义在 Kotlin

```
workerLoop ──► adsb_demod.cpp ──► "hex,rssi,corrected\n" 队列
                                        │ JNI（10 Hz 批量拉）
                                        ▼
                              AdsbDecoder.kt（DF/TC/CPR）
                                        │
                                        ▼
                              AdsbEngine.kt（按 ICAO 聚合）
                                        │ StateFlow（2.5 Hz）
                                        ▼
                                  AdsbPanel（列表 + 雷达）
```

支路取的是**未抽取的原始 IQ**，挂在 `writeRecord()` 之后、抽取之前：
1 Mbit/s 的 PPM 抽取到 1 MSPS 以下每比特不足一个样本。

### 11.3 为什么必须 2 MSPS

dump1090 的整条链按「1 个样本 = 0.5 µs」写死：前导码 4 个脉冲固定落在样本
0/2/7/9，每个比特固定 2 个样本，信噪比门限 `delta < 10*255` 也是按这个尺度定的。

实测把 4 MSPS 做 2:1 抽取（无论平均还是取峰值）都不行：0.5 µs 的脉冲在 4 MSPS 下
会占 3 个样本，抽取后前导码成对出现，`m[1] < m[2]` 直接不成立。

所以：

- **采样率不是 2 MSPS 时不会解出任何东西**，`stats.rateOk` 为 false，界面明确提示
  去改采样率 —— 这种情况和"信号弱"表现完全一样，不提示的话用户会一直调天线。
- 进入 ADS-B 模式会自动设 2 MSPS / 1090 MHz / LNA 40 / VGA 40 / AMP 开 / 抽取 1。

### 11.4 验证

主机侧合成信号自测（不需要手机和电台）：

```
cd app/src/main/cpp
g++ -std=c++17 -O3 -fno-math-errno -I . ../../../../tools/adsb_selftest.cpp adsb_demod.cpp -o /tmp/adsb_selftest
/tmp/adsb_selftest
```

覆盖：CRC-24 对 4 条真实报文、无噪声/加噪、PPM 反相、半样本相位偏移 + 10% 幅度抖动、
DF11 短报文、单比特纠错、吞吐。2026-10-28 全部通过，2 MSPS 下约 **60 倍实时**
（手机按慢 3~5 倍估算仍有 12~20 倍余量）。

报文语义在 `app/src/test/.../AdsbDecoderTest.kt`，用 mode-s.org 的公开真实报文核对：
呼号 `KLM1023`、位置 `52.2572 / 3.91937`、高度 `38000 ft`、地速 `159 kt / 182.88°`。

### 11.5 已知边界

- **Q=0 的气压高度不显示**：那是 Gillham 码（100 ft 步进），dump1090 自己也是 TODO，
  我们返回 null 而不是猜值。
- **地面位置需要参考点**：地面 CPR 是 90° 网格，必须知道接收机大概位置才能解
  （dump1090 用空中目标的位置当参考，我们用接收机坐标）。没有定位权限时地面目标
  只显示呼号/高度，不显示位置。
- **地面速度不换算**：TC 5-8 的 movement 是分段的非线性码表，收益低，暂不显示。
- **不缓存 ICAO 地址**：dump1090 用地址白名单去接受 syndrome 非 0 的 DF11，
  我们只接受余数 < 80 的，会漏掉少量 DF11（不影响 DF17/18 的位置与速度）。

### 11.6 地图视图

点击 ADS-B 页的**雷达图**打开全屏地图（`ui/panel/AdsbMapView.kt`）。地图本质上是雷达图
的放大版（同样的同心距离圆、同样的飞机图标），所以入口就放在雷达图上，不再在状态条
另设图标按钮。雷达图右上角的朝向切换按钮盖在点击区之上，Compose 会先让子节点消费事件，
点它不会连带打开地图。

**底图用高德 3D 地图 SDK**（11.3.100，jar 12 MB + arm64 原生库 35 MB）。
选型是实测出来的，不是猜的：

| 方案 | 体积 | 国内瓦片 | 拖动帧耗时 p50 / p90 |
|---|---|---|---|
| **高德 3D**（矢量） | arm64 so 35.35 MB | 0.25 s | **8 ms / 12 ms，零丢帧** |
| 高德 2D（栅格） | 0.62 MB | 0.25 s | **73 ms / 129 ms，33% jank** |
| MapLibre + OpenFreeMap | arm64 so 11.04 MB | 0.95 s | 未测 |
| osmdroid（默认 OSM 源） | 0.82 MB | **超时 10.2 s** | 未测 |

**2D 版只有 0.62 MB，但不可用**：它把栅格瓦片合成放在 UI 线程，实测
`Slow UI thread 44 次`、`丢 vsync 24 次`、GPU 只占 2 ms —— 卡在 CPU 不在渲染。
同一台设备换成 3D 后 p50 从 73 ms 降到 8 ms，零丢帧。为了 35 MB 换掉不可用的
交互，这笔账是划算的。

对照实验同时证明了叠加层不是瓶颈：把 Canvas 整个跳过（`return@Canvas`）后，
2D 的 p50 只从 77 ms 降到 73 ms —— 叠加层只贡献约 4 ms，剩下的都在 SDK 里。

osmdroid 已停止维护（最后版本 2024-08，仓库 archived），且默认瓦片源在国内打不通
—— "装个 osmdroid 就有地图"这个前提不成立。

SDK 的 jar 与 .so **都不进仓库**（专有许可 + 不能随源码分发）。首次构建前跑
`tools/fetch_amap_sdk.sh`：它下载官方 115 MB 合包，解出 jar 与 arm64 的两个 .so。
Key 放 `local.properties` 的 `amap.key`（已 gitignore），经 `BuildConfig.AMAP_KEY`
与 `manifestPlaceholders` 注入；没配 Key 时地图只出空白底图，不崩溃。

3D SDK 自 2021 年起**强制要求隐私合规声明**，不调用地图只出灰底。所以在
`SdrApplication.onCreate` 里调 `MapsInitializer.updatePrivacyShow/updatePrivacyAgree`。
（2D 老版本没有这两个接口 —— 这也侧面说明它有多旧。）

**分工**：底图、平移缩放、点击全部交给高德 `MapView`；飞机、航迹、距离圆用 Compose
Canvas 按 `AMap.getProjection()` 的投影结果自己画（`ui/panel/AmapAdsbMap.kt`）。
不把飞机做成 SDK 的 Marker/Polyline，是因为几十架 × 每条 40 个航迹点会变成上千个
覆盖物，SDK 每帧都要维护；Canvas 只按当前视口算一遍就丢。Canvas 不注册任何手势，
触摸直接落到下层 MapView，也就不存在"拖地图变成点飞机"的手势仲裁问题。

- **坐标系**：ADS-B 是 WGS-84，高德是 GCJ-02，所有坐标进出都要过
  `core/ChinaCoord.kt`，否则"我"和距离圆圆心会偏 50–500 m。反向用两次迭代逼近。
- **投影必须是仿射矩阵，不能是两个独立缩放。** 地图可以旋转（bearing），
  早先按"屏幕向右 = 地理向东"反推 px/度，一转向 `dLon` 就趋近 0、比例变无穷大，
  整个叠加层乱飞。现在每帧向 SDK 要三个采样（屏幕中心、右移 100 px、下移 100 px），
  解出 2×2 矩阵 `M · (Δlon, Δlat) = (Δx, Δy)` —— 采样描述的是**屏幕方向**，
  旋转自然被吸收。这段数学在 `LocalProjectorTest` 里有 5 个用例钉住（0°/90°/180°/退化）。
- **倾斜（tilt）必须禁用**：俯仰角下地图是透视投影，近大远小，仿射近似失效，
  飞机和圆会随位置漂移。所以 `uiSettings.isTiltGesturesEnabled = false`，
  初始 `tilt(0f)`。旋转保留。
- 相机同步：`setOnCameraChangeListener` 里给一个计数器 +1，Canvas 在绘制阶段读它，
  于是拖动时只重绘、不重组。
- 距离圆：以「我」为中心按方位角采样 48 点再投影（等距圆柱下"等距圆"在屏幕上不是正圆），
  间距取 1/2/5×10ⁿ km，每圈正上方标注距离。
- 航迹：每个目标最多 40 点（`AdsbEngine.TRAIL_MAX`），位移 < 0.0007°（80 m）不记。
- 底部列表：横向滚动，点某项把相机移到该目标（已在视野内则不动），
  同时在地图上圈出它、并在其上方弹两行数据气泡；贴近顶边时气泡翻到飞机下方。
- 图标：与雷达共用 `AircraftIcon.kt` 的同一份轮廓，按航迹旋转、按高度着色。
- **叠加层不能用主题色**：主题是深色底，地图底图是浅色的。深色主题的 `textHint`
  放上去基本看不见，所以叠加层固定一套自带白色描边的配色（`MapInk` / `MapHalo`）。

**实现注意**：地图是**主界面根节点上的覆盖层**，不是 Dialog —— 这版 Android 上
Dialog 的 window 拿不到整屏高度（`fillMaxSize` / 屏幕 dp / `decorFitsSystemWindows`
都试过），底部列表始终被裁掉一截。覆盖层在同一棵 Compose 树里，尺寸可控。
高度用 `BoxWithConstraints` 显式分配（`maxHeight - 标题 - 列表 - 状态栏`），
`weight(1f)` 在这层约束下会把列表挤成零高。
