# 真实设备接入（P2）

本文记录把 Android 端从演示数据切到真实 SDR 硬件的方案、当前完成度、以及剩余工作。
**未完成项在 §4 逐条列出，不要当成已可用。**

---

## 1. 为什么不能复用旧版 Android 后端

`src/core/backends/android/` 是 **NativeActivity + OpenGL ES + ImGui** 的渲染后端：
它创建一个 Surface，把整个界面画在里面，再进 `renderLoop()` 死循环。

Compose 界面需要自己拥有窗口与输入，两者冲突。所以本工程走**无头路径**：
不初始化 GL，不创建 ImGui 上下文，core 只作为 DSP 与模块管理器存在。

关键依据：`core.cpp:365` 有 `if (serverMode) { return server::main(); }`，
这行在 `backend::init()` **之前**执行，说明 core 本来就有"不碰 GUI 也能跑"的分支
（远程服务端用的）。我们复刻的就是这条路径。

---

## 2. 无头初始化序列

照搬 `server::main()`（`server.cpp:49-165`），去掉网络部分：

```cpp
// 1. 最小配置（不跑 sdrpp_main 的 defConfig 流程）
core::configManager.acquire();
conf["root"]              = <app filesDir>;
conf["resourcesDirectory"] = <app filesDir>/res;
conf["modulesDirectory"]  = <app filesDir>/modules;
conf["modules"]           = json::array();
conf["moduleInstances"]   = json::object();
core::configManager.release(true);

// 2. 关键：server 模式，UI 原语切到"记录但不渲染"
SmGui::init(true);

// 3. 加载 .so 模块（Android 不能 dlopen APK 内文件，必须先解压到私有目录）
core::moduleManager.loadModule(path);

// 4. 创建实例
core::moduleManager.createInstance(name, mod);
core::moduleManager.doPostInitAll();

// 5. FFT 前端（复用，不自写 FFT）
sigpath::iqFrontEnd.init(&dummyStream, sampleRate, true, 1, false,
                         fftSize, 20.0, IQFrontEnd::FFTWindow::NUTTALL,
                         acquireFFT, releaseFFT, nullptr);
sigpath::iqFrontEnd.start();

// 6. 启动信号源
sigpath::sourceManager.selectSource(name);
```

### 唯一的内核改动

`core.cpp` 的 `setInputSampleRate()` 里原本无条件调用 `gui::waterfall` 与
`gui::mainWindow`。无头构建下这两个全局对象未初始化，访问即崩。
已用 `#ifndef SDRPP_HEADLESS` 包住（`src/core/src/core.cpp:47`）。

这是整个接入**唯一**需要改 core 的地方。

### FFT 数据怎么出来

`IQFrontEnd` 自己完成窗函数、抽取、dB 转换，通过
`acquireFFTBuffer` / `releaseFFTBuffer` 回调交出结果——原本交给 `gui::waterfall`，
现在交给 JNI。所以不需要自己写 FFT，也不需要引入 kissfft。

Kotlin 侧通过 `readFft(floatArray)` 拉取，返回 0 表示本帧无新数据
（**不是静音**，不能当成噪底处理）。

---

## 3. 构建

```bash
export ANDROID_HOME=/path/to/Android/Sdk      # 需含 ndk/r28c
./tools/build_native.sh                       # 交叉编译依赖 + core + 模块
./gradlew assembleDebug -PwithNative          # 带上 JNI 宿主
```

`tools/build_native.sh` 会依次编译 zstd → fftw3f → volk → libusb → libhackrf →
sdrpp_core → hackrf_source，产物在 `android_build/native/arm64-v8a/`。

> `-PwithNative` 是**可选开关**。不传时 Gradle 完全不碰 CMake，
> 所以没编译过 native 的机器也能正常出 APK（此时 App 自动退回演示数据）。
> 这是刻意设计：CI 和纯 UI 迭代不应该被 C++ 依赖拖住。

三个已知的编译坑，脚本里已处理：

| 坑 | 后果 |
|----|------|
| `libhackrf` 的宏是 `DISABLE_USB_DEVICE_DISCOVERY` | 写成 `DISABLE_USB_ENUMERATION` 不报错，但运行时空指针崩溃（fault addr 0x1a8） |
| `volk` 必须带 `cpu_features` 子模块 | 否则 configure 阶段失败 |
| `fftw3f` 用 autotools | 必须 `--enable-float --enable-shared`，否则只有单精度静态库 |

---

## 4. 未完成项（重要）

| 项 | 状态 | 卡在哪 |
|----|------|--------|
| 依赖库编译 | ⬜ 脚本已就绪，**本轮未执行** | 需要 40–60 分钟的交叉编译 |
| USB fd 传递 | ⬜ `setUsbDevice` 目前直接返回 false | 见 §4.1 |
| 增益 / 采样率 | ⚠️ 写 config 后重启数据流生效 | SDR++ 无通用 setter，见 §4.2 |
| 解调模式切换 | ⬜ 只能设带宽，模式切换无效 | 同 §4.2 |
| 音频输出 | ⬜ 未接 | VFO 的音频 sink 需要接 AAudio |
| 插件参数 UI | ⬜ 仍是演示树 | 需 P3 的 SmGui 收敛 |

### 4.1 USB 句柄

Android 禁止 native 直接枚举 `/dev/bus/usb`。正确顺序是：

```
Kotlin: UsbManager.requestPermission(device)
      → openDevice(device)
      → connection.fileDescriptor
      → SdrNative.setUsbDevice(fd, vid, pid)

native: 把 fd 存为全局，供 android_backend::getDeviceFD() 返回
      → libhackrf 用 libusb_wrap_sys_device(fd) 接管
```

`setUsbDevice` 的 C++ 侧还没写存储逻辑，因为 `android_backend::getDeviceFD`
原本是通过 `ANativeActivity` 的 `clazz` 反射调 Java 的，在 Compose（ComponentActivity）
下没有 `ANativeActivity`，必须改成"从全局变量读 fd"。这需要改
`src/core/backends/android/backend.cpp`，属于下一步。

### 4.2 为什么增益/解调没有通用接口

这是核对 `source.h` / `vfo_manager.h` 后的结论，不是实现偷懒：

- `SourceManager` 只有 `tune()` / `setTuningOffset()` / `setTuningMode()` / `start()` / `stop()`，
  **没有** `setSampleRate`、`setGain`、`getGains`
- `VFOManager` 只有 `setOffset/setBandwidth/setSampleRate/setReference`，
  **没有** `setDemodulator`

原因：采样率、增益、解调模式都是**模块自己持有的状态**，由模块的 ImGui 面板
直接读写成员变量。SDR++ 从未设计过"外部程序设置模块参数"的通用路径。

两条出路：

1. **写模块 config + 重启数据流**（当前采用）：采样率和增益走这条，语义上是
   "改完重连生效"，与真实硬件行为一致，可用但不即时。
2. **SmGui 收敛（P3）**：把模块 UI 收敛到 25 个原语后，参数变更变成一次 diff 下发，
   既可即时生效，也能自动生成原生表单。这是唯一能同时解决"解调切换"和
   "插件参数面板"的方案。

---

## 5. 当前可用的部分

`-PwithNative` 构建成功 + 设备授权后，以下应当可用：

- 频谱与瀑布真实出图（`readFft` → 原生控件渲染）
- 拖动瀑布调谐中心频率（`sourceManager.tune`）
- VFO 偏移与带宽（`vfoManager.setOffset/setBandwidth`）
- 采样率、增益（写 config 并重启数据流）
- 连接/断开状态与错误上报

**不可用**：解调模式切换、音频输出、录音、插件参数面板（仍是演示数据）。

没有 native 时（默认构建）全部退回演示数据，UI 行为完全一致。
