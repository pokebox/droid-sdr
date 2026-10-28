# droidSDR ↔ SDR++ 功能对照清单

> 对照基线：SDR++ `nightly-359-g02f17dcb`（本地 `sdrpp/src`）。
> droidSDR：`android-native/main`（本仓库）。
> 写法约定：**事实**标源码位置；**判断**（该不该改）单独标出，不混在事实里。
> 发射（PTT / IQ 回放）是 droidSDR 独有，除接口冲突外不参与对照。

---

## 0. 结论摘要

按"影响多大"排序，当前差异分三级：

| 级别 | 含义 | 条目 |
|---|---|---|
| **A 阻断** | 该功能 SDR++ 有、droidSDR 完全无入口，且属于常用路径 | 硬件模拟带宽、FFT 窗/保持/平滑、接收 AGC、噪声抑制、带宽拖拽、调谐模式、扫描器、频率管理器导入导出/瀑布叠加 |
| **B 明显** | 两边都有，但参数或行为不一致，听感/观感不同 | 解调参数写死（NFM 低通、CW 音调、AGC 时间常数）、谱线时间跨度、缩放曲线、静噪刻度、采样率档位、去加重默认值 |
| **C 细节** | 数值/措辞/顺序差异，不影响能不能用 | snap 步进（CW 100 vs 10）、VFO 配色算法、书签命名规则、状态文案 |

数量上：SDR++ 侧（不含发射与桌面专有）可对照的**用户可见功能点 168 项**，其中
初始盘点：已实现 **96 项**、部分实现 **27 项**、缺失 **45 项**。
§13–17 又落地了 10 个大项（模拟带宽、调谐模式、显示层五项、书签三件套、扫描器），
各表里的状态已在原地更新；**剩余缺口见 §18**。

---

## 1. 信号源（HackRF）

### 1.1 SDR++ `hackrf_source` 事实

| 项 | SDR++ | droidSDR | 判定 |
|---|---|---|---|
| 设备选择 | 序列号下拉（取后 16 字符），运行中禁用 | 无（Android 单设备，USB 授权由系统弹窗） | 平台差异，保留 |
| 采样率 | **7 档**：20 / 16 / 10 / 8 / 5 / 4 / 2 MHz，默认 2 MHz | **6 档**：缺 5 MHz | **B-1 补齐** |
| 模拟带宽 | `Bandwidth` 下拉，**16 档 + Auto**：1.75 / 2.5 / 3.5 / 5 / 5.5 / 6 / 7 / 8 / 9 / 10 / 12 / 14 / 15 / 20 / 24 / 28 MHz；Auto = `hackrf_compute_baseband_filter_bw(sr)` | **完全没有**，用 libhackrf 默认（0.75×sr） | **已实现**（§13） |
| LNA | 0–40 dB 步进 8（6 档），默认 0 | 0–40 步进 8，默认 24 | 档位一致；默认值不同（见 C-1） |
| VGA | 0–62 dB 步进 2（32 档），默认 0 | 0–62 步进 2，默认 20 | 档位一致 |
| AMP | 勾选框，运行中可热改 | 开关，热改 | 一致 |
| Bias-T | 勾选框（`hackrf_set_antenna_enable`） | 开关 | 一致 |
| Refresh | 重新枚举设备 | 无 | 平台差异，不做 |
| 运行中禁用范围 | 设备/采样率/Refresh 禁用；带宽/增益/AMP/Bias-T 可热改 | 采样率需重连才生效（`set_sample_rate` 会重启 rx） | 见 B-2 |
| IQ 校正 / Invert IQ | 主菜单勾选框，作用在 FFT 前的预处理链 | 无 | **DC 抑制已实现**（§15）；Invert IQ 仍未做（低优先） |
| 抽取（Decimation） | 1/2/4/8/16/32/64，运行中禁用 | 无 | **已实现**（§15） |
| 调谐偏移（Offset） | `None`/`Manual`/自定义具名（SpyVerter、Ku LNB 等 6 个内置），作用于 `sourceManager.setTuningOffset` | 无 | **A-4 缺失**（卫星/变频器用户必需） |

### 1.2 判断

- **A-1 必须补**：SDR++ 的 `Auto` 会算 1.75 MHz（@2 MS/s），droidSDR 现在用默认的 0.75×sr = 1.5 MHz。两者都"能听"，但邻道抑制与底噪不同——这正是"同样的频率，声音不如桌面版干净"的来源之一。而且手动调带宽是排查干扰的常用手段。
- A-2 的 Invert IQ 在 HackRF 上用不到（没有正交镜像问题），但 IQ Correction 有用（LO 泄漏）；droidSDR 目前靠"避 DC 调谐"绕开，属于另一种解法，可保留但应给出开关。
- A-3/A-4 优先级低于 A-1，但 Decimation 是弱信号场景的关键（降低 FFT/VFO 负载、提高 SNR）。

---

## 2. 调谐与视图（tuner + waterfall 交互）

这是"使用体验差异"最大的一块，也是 droidSDR 改动最多、最容易出 bug 的地方。

### 2.1 调谐模式

| 项 | SDR++ | droidSDR | 判定 |
|---|---|---|---|
| 两种模式 | `Normal`（默认）：VFO 在硬件带宽内移动，必要时平移视图/搬中心；`Center`：VFO 固定居中，搬中心频率 | **只有一种**，行为接近 Normal 但实现不同 | **A-5** |
| 切换入口 | 顶栏按钮（`CENTER_TUNING` / `NORMAL_TUNING` 图标），状态存 `centerTuning` | 无 | A-5 |
| 单击即调谐 | `VFOMoveSingleClick = (mode == CENTER)`：Center 模式单点即跳，Normal 模式要按住拖 | 单击即调谐 | 见 B-3 |

**SDR++ `normalTuning` 的完整分支**（`core/src/gui/tuner.cpp:20-101`），droidSDR 必须照抄而不是重写：

```
delta = 目标 - (中心 + vfo.generalOffset)
newVFO = vfo.centerOffset + delta
vfoBottom/Top = newVFO ∓ bw/2 ；viewBottom/Top = viewOffset ∓ viewBW/2
① VFO 完全在视图内            → 只改 VFO 偏移，结束
② vfoBottom < -BW/2           → 视图推到最左，VFO 放在 (BW-bw)/2 - viewBW/10，
                                 中心 = 目标 - newVFOOffset，重新 tune
③ vfoTop > +BW/2              → 视图推到最右，VFO 放在 bw/2-BW/2+viewBW/10，同上
④ 在硬件带宽内但出了视图（左）→ 视图左移使 vfoTop 可见，留 viewBW/10 余量
⑤ 同④（右）                   → 视图右移使 vfoBottom 可见，留 viewBW/10 余量
```

`centerTuning`（`tuner.cpp:8-19`）：VFO 偏移归 0 → 视图推到右边界 → 设中心频率 → 视图归 0 → `freqSelect` 同步 → `sourceManager.tune`。

droidSDR 现状（`SdrController.setVfoFreq`，行 302-344）：用"留 10% 带宽余量 + 避 DC 偏 25% 带宽"的简化规则，**没有 ①②③ 的视图推动，也没有 ④⑤ 的 viewBW/10 余量**。表现为：把 VFO 拖到带边时，视图位置和桌面版不同；连续拖到边缘时行为不可预期。

- **判断**：A-5 必须做。这两段是纯逻辑，直接照抄，风险低、收益立竿见影。droidSDR 的"避 DC"可以保留为额外的一个勾选项（默认关，因为它改变了"目标频率＝VFO 频率"的直觉）。

### 2.2 频谱/瀑布手势与鼠标语义

| 操作 | SDR++ | droidSDR | 判定 |
|---|---|---|---|
| 拖动 VFO 标记 | 按住拖动，`snapInterval` 吸附（Ctrl 无） | 拖动，按 `stepHz` 吸附，40 ms 触觉 | 一致（触觉是加分项） |
| **拖动 VFO 带宽边** | 左右各 2px 热区（频谱区 + 瀑布区都有），按 `reference` 语义改带宽；`bandwidthLocked` 时禁止 | **完全没有**（矩形只画不响应） | **已实现**（第二批：通带边缘拖拽） |
| 拖动频率刻度 | 平移视图；越界时搬中心 | 拖动顶部 37dp 区域平移视图 | 一致 |
| 滚轮/双指 | 滚轮：以 VFO snap 步进调谐，Shift ×10、Alt ×0.1；刻度上滚轮平移视图 | 双指缩放（锚点不动）、双指平移 | **B-4 语义不同** |
| 缩放曲线 | 右侧 Zoom 竖滑块，**`bw²` 映射**：`finalBw = 1000 + bw² × (wholeBW - 1000)`，且缩放时 VFO 居中 | 双指缩放，跨度线性、钳 `[max(2k, sr/512), sr]` | **B-5 手感不同** |
| 点击空白 | 选中 VFO 频率 = 点击处（`VFOMoveSingleClick` 时按下即跳） | 选中 VFO 跳到点击处 | 一致 |
| 点击 VFO | 选中该 VFO，不调谐 | 选中 | 一致 |
| 双击 | 无 | 复位缩放 | droidSDR 独有，保留 |
| 长按 | 无 | 无 | — |
| VFO 悬停提示 | 名称；**按住 Ctrl** 追加频率/带宽/带宽锁定/Strength/SNR | 无 | **C-2**（安卓无悬停，可用长按替代） |
| PageUp/PageDown | 按频率顺序切换 VFO | 无（有 VFO chip 条） | 平台差异，chip 条更好 |
| 左右方向键 | 以 snap 步进调谐（焦点在频谱时） | 无 | 平台差异 |
| 拖动 FFT/瀑布分隔条 | 有（`mouseInFFTResize`，钳 150..高度-50） | 固定 34% | **B-6**（安卓上建议保留固定比例，屏幕小） |
| 瀑布区画 VFO 矩形与竖线 | 有，选中红/未选黄 | 有，配色不同 | 一致 |

### 2.3 右侧竖滑块（SDR++ 固定布局）

| 滑块 | 范围 | droidSDR | 判定 |
|---|---|---|---|
| Zoom | 0..1 → 1 kHz..wholeBW（平方映射） | 无（手势缩放） | B-5 |
| Max | 0..-160 dB | 侧栏"量程"滑块（自动量程开关时隐藏） | **B-7**：SDR++ 的 Max/Min 是两个独立滑块，且**始终可见**；droidSDR 只有一个跨度 |
| Min | 0..-160 dB，且 `min ≤ max-10` | 同上 | B-7 |

### 2.4 频率读数控件

| 项 | SDR++ | droidSDR | 判定 |
|---|---|---|---|
| 显示 | 等宽数字，逐位可点 | 大字号频率 + 步进选择 | 平台差异 |
| 逐位改 | 悬停某位后滚轮/上下键改该位（`digitHovered`） | 无（有 ± 按钮 + step 选择器） | C-3，可接受 |
| 手动输入 | 有（Enter 确认、Delete 清空、右键清空） | 有（支持 GHz/MHz/kHz/Hz 后缀） | 一致，droidSDR 更宽容 |
| 复制/粘贴 | Ctrl+C / Ctrl+V | 无 | C-4 |

---

## 3. 解调链（radio 模块）

### 3.1 模式与参数（源码：`decoder_modules/radio/src/demodulators/*`）

| 模式 | 名称 | IF SR | 默认带宽 | 最小 | 最大 | 带宽锁定 | snap | 参考点 | 去加重 | 后处理 | 默认去加重 | FMIF | NB | HPF | 静噪 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| NFM | `FM` | 50 k | 12.5 k | 1 k | 50 k | 否 | 2.5 k | 中心 | 允许 | 是 | **None** | 允许 | 否 | 允许 | 允许 |
| WFM | `WFM` | 250 k | 150 k | 50 k | 250 k | 否 | 100 k | 中心 | 允许 | 是 | **50 µs** | 允许 | 否 | 允许 | 允许 |
| AM | `AM` | 15 k | 10 k | 1 k | 15 k | 否 | 1 k | 中心 | 否 | 是 | — | 否 | 否 | 允许 | 允许 |
| DSB | `DSB` | 24 k | 4.6 k | 1 k | 12 k | 否 | 100 | 中心 | 否 | 是 | — | 否 | 允许 | 允许 | 允许 |
| USB | `USB` | 24 k | 2.8 k | 500 | 12 k | 否 | 100 | **下边沿** | 否 | 是 | — | 否 | 允许 | 允许 | 允许 |
| CW | `CW` | 3 k | 200 | 50 | 500 | 否 | **10** | 中心 | 否 | 是 | — | 否 | 否 | 否 | **否** |
| LSB | `LSB` | 24 k | 2.8 k | 500 | 12 k | 否 | 100 | **上边沿** | 否 | 是 | — | 否 | 允许 | 允许 | 允许 |
| RAW | `RAW` | 音频 SR | 音频 SR | = | = | **是** | **2.5 k** | 中心 | 否 | 否 | — | 否 | 允许 | 否 | 否 |

**droidSDR 的偏差**（`SdrModels.kt:25-32`）：

| 项 | SDR++ | droidSDR | 判定 |
|---|---|---|---|
| CW snap | 10 Hz | **100 Hz** | **C-5 改为 10** |
| RAW snap | 2500 Hz | **1000 Hz** | **C-6 改为 2500** |
| 其余数值 | — | 全部一致 | ✔ |
| 参数联动 | 每种模式独立保存带宽/snap/静噪/CTCSS/去加重… | 只存一份 `bandwidth`，切模式回默认 | **B-8**：SDR++ 切回原模式会恢复你上次的带宽，droidSDR 会重置 |

### 3.2 每种模式自己的菜单（SDR++ 有、droidSDR 无入口）

| 模式 | 控件 | 范围/默认 | droidSDR | 判定 |
|---|---|---|---|---|
| NFM | `Low Pass` 勾选 | 默认 true | **写死 true**（`radio_engine.cpp:1103`） | **B-9 补开关** |
| WFM | `Low Pass` | 默认 true | 有 | ✔ |
| WFM | `Stereo` | 默认 **false** | 有，默认 **true** | **B-10 默认值不同** |
| WFM | `Decode RDS` | 默认 **false** | 有，默认 **true** | **B-11 默认值不同** |
| WFM | `RDS Incremental Update` | 默认 true | 无 | **C-7** |
| WFM | `Advanced RDS Info` + 星座图 | 默认 false | 无（有 PS/RT/PI/PTY 文本） | C-8 |
| WFM | RDS 区域（eu/na，影响 PI→呼号与 PTY 文案） | 默认 eu | 无 | **C-9** |
| WFM | RDS 叠加到频谱左上角 | 有（"RDS: PS - RT"） | 无（只在面板里显示） | C-10 |
| AM | `Carrier AGC` | 默认 **false** | 写死 AUDIO | **A-7 补** |
| AM | `AGC Attack` | 1–200 ms，默认 50 | 写死 50 | A-7 |
| AM | `AGC Decay` | 1–20 ms，默认 5 | 写死 5 | A-7 |
| USB/LSB/DSB | `AGC Attack` / `AGC Decay` | 1–200 / 1–20，默认 50 / 5 | 写死 | A-7 |
| CW | `AGC Attack` / `AGC Decay` | 1–200 / 1–20，默认 **100** / 5 | 写死 50 / 5 | A-7 |
| CW | `Tone Frequency` | 250–1250，默认 **800** | 写死 800 | A-7 |

### 3.3 IF / AF 处理链

| 环节 | SDR++ | droidSDR | 判定 |
|---|---|---|---|
| 噪声抑制（IF NR） | `FMIF`，4 档 bins：NOAA APT 9 / Voice 15 / Narrow Band 31 / Broadcast 32；仅 NFM 可选预设 | **无** | **A-8**（依赖 fftw3，见 §8 障碍） |
| 噪声消除（Noise Blanker） | 勾选 + 电平 1–10 dB；`rate = 500/ifSR` | **无** | **A-9 可做**（`noise_blanker.h` 只依赖 processor.h） |
| 300 Hz 高通 | 可开关，默认关，仅 NFM/WFM/AM/DSB/USB/LSB 显示 | 有，但只在 WFM 区块显示 | **B-12 显示范围不对** |
| 去加重 | None/22/50/75 µs，`setTau` | 有 | ✔ |
| 重采样到 48 k | `RationalResampler(ifSR → audioSR)` | 有 | ✔ |
| 音量/静音 | 在 sink 层（`Stream.volumeAjust`），与 VFO 解耦 | 在引擎混音里按 VFO 音量 | 语义等价，保留 |
| 静噪（Power） | **解调前**，时域平均幅度，`10log10` 刻度，-100..0 dB，硬切 | 解调前 + 解调后两套；RF 用频谱 bin 幅度、音频用 RMS；渐变门 | **B-13**：刻度与实现都不同 |
| CTCSS 静噪 | Mute / Decode Only 两种模式，39 个 EIA 音 + Any，实时显示收到的音 | 无（仅发射侧有） | **A-10**（依赖 fftw3） |
| DCS 静噪 | 枚举存在但未实现 | 无 | 两边都没有 |
| SNR 表 | 顶栏仪表，`selectedVFOSNR`，可选平滑与速度 | 无（只有电平条） | **B-14** |
| 多 VFO | 任意数量，每个 VFO 一条链；VFO 名 = 模块实例名 | 上限 **6** | 上限差异可接受，但见 B-15 |

### 3.4 B-15：VFO 上限与命名

SDR++ 里"VFO 数量"= "radio 模块实例数"，由模块管理器增删，默认 1 个（`Radio`）。droidSDR 固定 6 条通道、名字是"通道 1..6"。功能上等价，但 SDR++ 的每个实例可以独立选择**不同的 sink（音频设备）**，droidSDR 是统一混音后单设备输出。这是架构差异，保留并在文档里写明。

---

## 4. 显示（Display 菜单）

| 控件 | SDR++ | 默认 | droidSDR | 判定 |
|---|---|---|---|---|
| Show Waterfall | 勾选（Home 键切换） | true | 恒显示 | **B-16**：可加"隐藏瀑布"给省电/大屏模式 |
| Full Waterfall Update | 勾选（改变缩放时是否整屏重算） | **false** | 无（每帧只写一行） | C-11，性能项，不做 |
| Lock Menu Order | 勾选 | false（Android 强制 true） | 无 | 平台差异 |
| **FFT Hold** | 勾选 + 速度（默认 60） | false | **无** | **已实现**（§14，独立一条曲线） |
| **FFT Smoothing** | 勾选 + 速度（默认 100） | false | **无**（引擎内部固定 0.45/0.55 平滑） | **已实现**（§14，默认关） |
| SNR Smoothing | 勾选 + 速度（默认 20） | false | 无 | 随 B-14 |
| High-DPI Scaling | 100/200/300/400%，需重启 | 1.0（Android 3.0） | 无（跟随系统） | 平台差异 |
| **FFT Framerate** | 输入 1..∞，默认 20 | 20 | 10/20/30/60 chip | 基本一致（B-17：档位制 vs 连续） |
| **FFT Size** | 1024 / 2048 / 4096 / 8192 / 16384 / 32768 / 65536 / 131072 / 262144 / 524288，默认 **65536** | 65536 | 1024..16384，默认 **4096** | **B-18**：droidSDR 上限低两级、默认低四级 |
| **FFT Window** | Rectangular / Blackman / **Nuttall**（默认 Nuttall，id=2） | Nuttall | **固定 Hann** | **已实现**（§14，三档含 Nuttall） |
| Color Map | 读 `res/colormaps/*.json`（Turbo 默认 + 用户可加），显示作者 | Turbo | 4 个内置（Turbo/Viridis/GrayScale/Deep Cold） | B-19：可接受，缺"用户自定义" |
| 量程 | 顶栏右侧 Max/Min 竖滑块（见 §2.3） | min -120 / max 0 | 自动量程 + 跨度 | B-7 |
| 自动量程 | 无（SDR++ 靠手动 Max/Min） | — | 有（15% 分位 - 6 dB） | droidSDR 独有，保留 |
| 频段表 | Band Plan 菜单：JSON 多国方案 + 类型配色 + 顶部/底部位置 + 启用 | General | 内置 17 段 + CSV 导入，画在刻度条下方 | 等价，见 C-12 |
| 主题 | Theme 菜单，`res/themes/*.json` | Dark | 只有暗色（`darkTheme` 字段无人修改） | **C-13**：字段存在但无入口 |

### 4.1 B-18 的实质影响

FFT 点数决定"能放大到多细"和"瀑布时间跨度"。droidSDR 4096 点 @2 MS/s = 488 Hz/bin，
SDR++ 默认 65536 点 = 30.5 Hz/bin。这就是"同一个信号，桌面版能看出是窄带载波，手机版是一坨"的原因。
引擎已经支持到 16384（`radio_engine.cpp:710-722` 钳 256..16384），把上限放到 65536 需要
按 `sampleRate / fftRate` 做零填充（SDR++ 就是这么做的，见 §4.2），否则 65536 点要凑 32 ms 的数据，
瀑布会变成 30 行/秒的重影。

### 4.2 SDR++ 的 FFT 取样规则（`iq_frontend.h:59-63`）

```
fftInterval = round(sampleRate / fftRate)     // 每帧间隔的样本数
nzSampCount = min(fftInterval, fftSize)        // 实际取用的样本（不足则零填充）
skip        = fftInterval - nzSampCount        // 每次跳过的样本
```

droidSDR 是 `hop = max(fftSize, sr/fftRate)`，即"每次取满 fftSize 个样本"。
在 `fftSize > sr/fftRate` 时，droidSDR 的时间窗是 fftSize 个样本（更长 → 时间分辨率变差、
快速变化被抹平），SDR++ 是零填充（时间窗不变、频率分辨率提高）。**B-20：需按上游改。**

---

## 5. 频率管理器（书签）

SDR++ `frequency_manager` 与 droidSDR `BookmarkPanel` 的功能差：

| 功能 | SDR++ | droidSDR | 判定 |
|---|---|---|---|
| 两级结构 | **列表（list）→ 书签**，可多列表、可重命名/删除列表 | **文件夹 → 书签**，单层、可增删改 | 等价（命名不同） |
| 每列表独立 | `showOnWaterfall` 开关 | 无 | **B-21** |
| 书签字段 | 名称 / 频率 / 带宽 / 模式 | 名称 / 频率 / 模式 / 备注 / 文件夹 | 少了**带宽**（B-22） |
| 应用书签 | 设模式 + 设带宽 + `tuner::tune(NORMAL, ...)` | 跳频率 + 模式（不设带宽、不吸附） | **B-23** |
| 瀑布叠加 | 竖线 + 顶部/底部黄色标签，`Off/Top/Bottom` 三档 | **无** | **已实现**（§16） |
| 点标签调谐 | 单击标签即应用，且阻止瀑布拖动 | 无 | A-14 |
| 悬停提示 | 名称/列表/频率/带宽/模式 | 无 | C-14 |
| 双击行调谐 | 有 | 单击行即跳 | 一致（更简单） |
| 多选 | Shift/Ctrl 多选，可批量删除 | 单条操作 | C-15 |
| 导入 | JSON 多选，逐条合并（重名跳过） | **无** | **已实现**（§16） |
| 导出 | 导出选中书签为 JSON | **无** | A-15 |
| 排序 | 按键名字典序（无排序控件） | 按 id（=添加顺序） | 一致（都是隐式） |
| 搜索 | 无 | 无 | — |

---

## 6. 录制

### 6.1 SDR++ `recorder`（模块，可多实例）

| 项 | SDR++ | droidSDR | 判定 |
|---|---|---|---|
| 模式 | Baseband（IQ）/ Audio（某条 sink 流） | IQ 录制 + 通道音频录制（并存） | 等价且更强 |
| 目录 | 可选，默认 `<root>/recordings` | SAF 目录或私有目录 | 平台差异 |
| 文件名模板 | `$t_$f_$h-$m-$s_$d-$M-$y`，支持 `$r`（模式名） | 固定 `iq_<kHz>k_<kHz>k_<日期>_<时间>` 等 | **B-24** |
| 时区 | Local / UTC | 本地 | C-16 |
| 容器 | WAV（RF64 被注释） | WAV / OGG(Opus) | droidSDR 更强 |
| 采样类型 | Uint8 / Int16 / Int32 / Float32 | 固定 Int16 (cs16) | **B-25**（IQ 录制用 Int32/Float32 有意义） |
| 声道 | Audio 可选 Stereo/Mono；Baseband 恒 2 | 固定立体声 | C-17 |
| 忽略静音 | 勾选（音频路径，阈值 1e-5） | **无** | **B-26** |
| 录制中禁用 | 模式/路径/模板/时区/容器/采样类型/流/立体声禁用；音量与"忽略静音"可改 | 部分 | 已足够 |
| 状态显示 | `Recording HH:MM:SS` / `Paused`（忽略静音时）/ `Idle --:--:--` | `hh:mm:ss` + 体积估算 | 基本一致 |
| 电平表 | 双声道 VolumeMeter（-60..10 dB） | 有通道电平条 | 一致 |

### 6.2 SDR++ `iq_exporter`（网络发送 IQ）

完整参数：Mode（Baseband/VFO）、Samplerate（3k…100M 表）、Protocol（TCP Server/Client/UDP）、
Sample type（4 种）、Packet size（8…32768，13 档）、Host、Port（1..65535）、Start/Stop、状态。

droidSDR：**无**。判定：**C-18 不做**（安卓上用不到，且需要网络权限与前台服务；如需远程 IQ 另立需求）。

---

## 7. 其它模块

| 模块 | 作用 | droidSDR | 判定 |
|---|---|---|---|
| `scanner` | 在 [Start, Stop] 按 Interval 步进，用 FFT 峰值 vs Level 找信号，Linger 驻留 | **无** | **已实现**（§17） |
| `scheduler` | 任务 = 触发条件 + 动作；**源码是未完成框架**（无定时器、无持久化、动作 `trigger()` 无调用点） | 无 | **不做**（上游自己没做完） |
| `rigctl_server` | Hamlib RigCTL TCP 服务（默认 localhost:4532），`F/M/m/V/v` 等命令 | 无 | C-19 不做（可用 Scanner/书签替代） |
| `network_sink` | 把音频以 int16 裸流推 TCP/UDP（默认 7355），可选立体声 | 无 | C-20 不做 |
| `discord_integration` | Discord Rich Presence | 无 | 不做 |
| `demo_module` | 示例模块 | 无 | 不做 |

### 7.1 Scanner 参数（若实现，必须照抄）

| 参数 | 默认 | 范围 |
|---|---|---|
| Start / Stop | 88 MHz / 108 MHz | 无钳制 |
| Interval | 100 kHz | 无钳制 |
| Passband Ratio | 10 % | 1–100（只影响**搜索判定窗口**，接收时用完整 VFO 带宽） |
| Tuning Time | 250 ms | 100–10000 |
| Linger Time | 1000 ms | 100–10000（失锁后继续停留的宽限，不是"发现后停留"） |
| Level | -50 dB | -150..0 |
| 方向 | `<<` / `>>` 单次反向/正向 | — |
| 循环 | 100 ms 一轮；收到信号后 `receiving=true`，超 Linger 才继续 | — |
| 状态 | Idle / Scanning / Tuning / Receiving | — |

---

## 8. 障碍与取舍

| 项 | 障碍 | 处理 |
|---|---|---|
| FMIF（IF 降噪） | 上游用 `fftw3f`，Android 侧没有 fftw | 用引擎已有 radix-2 FFT 重写等价算法；**暂缓**，先做 Noise Blanker |
| CTCSS 静噪 | 同上（依赖 fftw3） | 可用 Goertzel 滤波器实现 39 个音的检测，成本低；**暂缓** |
| 10 万点 FFT | droidSDR 是自写 radix-2，32 万点需要额外内存与时间 | 先放到 65536 并按 §4.2 零填充；524288 视实测性能再定 |
| Scheduler | 上游未完成 | 不实现 |
| rigctl / network sink / iq_exporter | 桌面生态 | 不实现 |

---

## 9. 配置持久化对照

| SDR++ 键 | droidSDR 键 | 备注 |
|---|---|---|
| `frequency`（中心） | `lastFreqHz` | 语义不同：SDR++ 存硬件中心，droidSDR 存最后 VFO |
| `vfoOffsets.<name>` | （并入 `vfos` 列 1） | 等价 |
| `fftSize`（65536） | `fftSize`（4096） | B-18 |
| `fftRate` | `fftRate` | ✔ |
| `fftWindow`（2=Nuttall） | **无** | A-13 |
| `fftHold` / `fftHoldSpeed` / `fftSmoothing` / `fftSmoothingSpeed` | **无** | A-11 / A-12 |
| `min` / `max` | `rangeDb` + 自动量程 | B-7 |
| `colorMap` | `colormap` | ✔ |
| `showWaterfall` | **无** | B-16 |
| `centerTuning` | **无** | A-5 |
| `decimation` / `iqCorrection` / `invertIQ` | **无** | A-2 / A-3 |
| `selectedOffset` / `manualOffset` / `offsets.*` | **无** | A-4 |
| `source` | 固定 HackRF | 平台差异 |
| `streams.<name>.volume/muted/sink` | `vfos` 的 volume/muted | 等价 |
| `vfoColors.<name>` | slot → `VFO_COLORS` 取色 | C-20：SDR++ 可自定义每个 VFO 颜色 |
| 每模式 `bandwidth/snapInterval/squelchMode/squelchLevel/deempMode/highPass/noiseBlanker*/fmifnrPreset` | 只存一份 | B-8 |
| `hackrf`：`sampleRate/biasT/amp/lnaGain/vgaGain/bandwidth` | `sampleRate/lnaGain/vgaGain/ampEnabled/biasTee`（**无 bandwidth**） | A-1 |

---

## 10. 键位对照（桌面专有，仅记录）

| 按键 | 功能 |
|---|---|
| `Menu` | 显示/隐藏侧栏 |
| `End` | 播放/停止（对应 droidSDR 的连接/断开） |
| `Home` | 显示/隐藏瀑布 |
| `←` `→` | VFO 按 snap 步进（焦点在频谱）；在刻度上则平移视图 |
| `PageUp` / `PageDown` | 上一个/下一个 VFO（按频率顺序） |
| `Esc` | 关闭 Credits |
| `Ctrl` + 悬停 | VFO 详情（频率/带宽/锁定/Strength/SNR） |
| `Shift` + 滚轮 | 调谐步进 ×10 |
| `Alt` + 滚轮 | 调谐步进 ×0.1 |

---

## 11. droidSDR 独有（不参与对齐）

| 功能 | 说明 |
|---|---|
| PTT 对讲 | NFM/WFM/AM/DSB 调制器、AGC、预加重、CTCSS 编码、1 kHz 测试音、频率微调 |
| IQ 回放发射 | 从录制文件发射，含外部文件复制与进度 |
| 通道音频分轨录制 | 每 VFO 一路，WAV/OGG，可并行 |
| 录音文件管理 | 分享/移动/重命名/详情/回收站撤销 |
| 书签备注与文件夹 | SDR++ 只有名称 |
| 频段自动选模式 | 按内置频段表切解调模式 |
| 输出延迟 | 10 ms–20 s（SDR++ 无） |
| 音量/静音按 VFO | SDR++ 按 sink 流 |
| 双指缩放/双击复位 | SDR++ 用竖滑块 |

---

## 12. 落地顺序（按"改动小、收益大"排）

| 批次 | 内容 | 涉及 |
|---|---|---|
| **1** | 硬件模拟带宽（17 档含 Auto）、采样率补 5 MHz、NFM 低通开关、AM/SSB/CW 的 AGC 与音调参数 | native + JNI + Kotlin |
| **2** | 调谐逻辑照抄 `normalTuning`/`centerTuning` + 调谐模式开关 | Kotlin |
| **3** | 显示项：FFT 窗、FFT 取样规则（零填充）、FFT 点数上限、Hold、Smoothing、手动 Min/Max | native + Kotlin |
| **4** | VFO 带宽拖拽（含 reference 语义）、悬停信息替代（长按） | Kotlin |
| **5** | 频率管理器：带宽字段、应用时设带宽、瀑布叠加与点标签调谐、导入导出 | Kotlin |
| **6** | 扫描器（纯 Kotlin，用现有 FFT 帧） | Kotlin |
| **7** | Noise Blanker、CTCSS 解码（需自写检测） | native |
| **8** | 录制：采样类型、忽略静音、文件名模板 | Kotlin + native |

---

## 13. 本轮已落地的改动（对照 §12 批次 1–2、4 的一部分）

| 条目 | 改了什么 | 文件 |
|---|---|---|
| A-1 | 新增 `模拟带宽` 控件（16 档 + Auto），native 侧 `hackrf_set_baseband_filter_bandwidth`；改采样率后 Auto 会按新采样率重算 | `sdr_host.cpp`、`radio_engine.*`、`SdrModels.kt`、`Settings.kt`、`NativeHost.kt`、`SdrController.kt`、`SidePanel.kt` |
| B-1 | 采样率补 5 MHz（与上游 7 档一致） | `SdrModels.kt` |
| A-6 | VFO 通带边缘可拖拽改带宽，按 `reference` 限制可拖的一侧（USB 只能拖上沿、LSB 只能拖下沿），中心参考按两次距离换算 | `SpectrumWaterfall.kt` |
| A-5 | `Normal` / `Center` 两种调谐模式，`normalTuning` 的 5 个分支与 `viewBW/10` 余量逐条照抄上游 | `SdrController.kt`、`SdrModels.kt`、`Settings.kt`、`SidePanel.kt` |
| B-9 | NFM `Low Pass` 开关（热改，不重建链） | `radio_engine.*`、`SdrModels.kt`、`ControlPanel.kt` |
| A-7 | AM/SSB/CW 的 AGC Attack/Decay、AM 载波 AGC、CW 侧音频率 | 同上 |
| C-5/C-6 | CW snap 100→10 Hz、RAW snap 1000→2500 Hz | `SdrModels.kt` |
| **§2.2 隐藏 bug** | **SSB 的调谐点原被当成通带中心**：`RxVFO` 偏移应为 `载波 ± bw/2`（上游 `VFOManager::setOffset` 就是这么算的）。修好后 USB/LSB 的接收频段才与显示的参考线一致 | `radio_engine.cpp` |
| **§2.2 显示 bug** | 参考线（载波）与通带矩形分开画；原来 SSB 的线画在通带正中 | `SpectrumWaterfall.kt`、`SdrModels.kt` |
| 顺带 | 命中测试改为按整个通带 + 热区，SSB 不再点不中；`Settings` 的 vfo 快照编码收敛成一函数，避免两处各写一遍 | 同上 |

**副作用需知**：`normalTuning` 不再做"避 DC"（原来会把 VFO 偏到带宽 25% 处）。这是为了与 SDR++ 一致——
拨到硬件中心时 VFO 就落在 0 Hz，HackRF 的 LO 泄漏会表现为一根尖峰。上游用户靠 IQ Correction 或错开几 kHz 规避，
droidSDR 的 IQ Correction 还没做（A-2），下一批补。

---

## 14. 第二批已落地（显示层）

| 条目 | 改了什么 | 文件 |
|---|---|---|
| A-13 | FFT 窗三档（矩形 / Blackman / Nuttall），系数与上游 `dsp/window/*.h` 逐个一致（分母用 N 不是 N-1）；默认 Nuttall，与上游 `fftWindow=2` 一致 | `radio_engine.cpp`、`SdrModels.kt`、`SidePanel.kt` |
| B-20 | 取样规则改为上游 `genReshapeParams` 口径：`interval=round(sr/rate)`、`nz=min(interval,size)`、其余**补零**。以前是"等满 fftSize 个样本"，时间窗被拉长、帧率被拖到 sr/fftSize | `radio_engine.cpp` |
| B-18 | 点数上限 16384 → 65536，档位表补 32768 / 65536 | `radio_engine.cpp`、`SdrModels.kt` |
| A-11 | FFT Hold：逐 bin 保持 + 缓慢回落（`speed/(rate*10)` dB/帧），作为**独立一条曲线**画在主曲线上（上游也是分开画的） | `SdrController.kt`、`SpectrumWaterfall.kt`、`Color.kt` |
| A-12 | FFT 平滑：开关 + 速度，默认关（上游默认关）。α = speed/(rate*10) | 同上 |
| B-7 | 手动量程改成 SDR++ 的两个滑块 Max / Min（默认 0 / -120，互相至少差 10 dB），自动量程作为可选项保留；关闭自动时用当前画面初始化，不会跳变 | `SdrModels.kt`、`SdrController.kt`、`SidePanel.kt` |

**顺带修掉的两个隐患**（都是"点数放大到 65536"后才暴露的）：

1. 瀑布缓冲原来按 bin 数分配：`65536 × 512 = 33 MB`。改成按列宽 2048 分配、入行时按组取**最大值**降采样（取最大而不是平均，否则窄带载波会被摊薄成淡影）。
2. 渲染循环原来跑在主线程，65536 点每帧要拷 256 KB、平滑/Hold 各遍历 65k、每 400 ms 排序 65k 找噪声底。改为 `Dispatchers.Default`。
3. `setFftSize/setFftWindow` 由 JNI 在 UI 线程调用，原先会直接 `configure()` 重配 FFT 的 `_win/_re/_im`，与 worker 线程里的 `compute()` 争同一组缓冲。改为只写目标值，重配在 `publishFft`（worker）里发现变化后执行。

**与上游的两处有意偏差**（都不复刻 bug）：

- 上游平滑是 `buf = beta*buf + new`（new 没有乘 α），稳态会多出 `1/α` 增益；这里用标准一阶 `buf += α(new-buf)`。否则整条曲线会随平滑档位整体抬高，量程读数就骗人了。
- 上游 `latestFFTHold[i]` 的循环从 `i=1` 起，第 0 个 bin 永远不更新；这里从 0 起。

**新增测试**：`tools/fft_parity_test.cpp`（主机侧，不需要手机）——校验 4096/16384(零填充)/65536 三档的峰位偏差 ≤2 bin、三种窗都能出谱且峰位一致。实测全部 0 bin 偏差。

---

## 15. 第三批已落地（IQ 校正 / 抽选 / FFT 线程化）

| 条目 | 改了什么 | 文件 |
|---|---|---|
| A-2 | IQ 校正（去直流）。用上游 `DCBlocker`，拐点 `50/有效采样率`（= `genDCBlockRate`）；关掉时 rate=0 即数学直通，不摘链路 | `radio_engine.*`、`sdr_host.cpp`、`SdrModels.kt`、`SidePanel.kt` |
| A-3 | 抽选 1/2/4/8/16/32/64。用上游 `PowerDecimator`（含预置 FIR 表），由 worker 直接调 `process()` 驱动，不起额外线程；`_effSr = 采样率/抽取比` 贯穿 FFT、VFO 偏移、静噪归一化 | 同上 |
| — | **录制仍吃原始全带宽 IQ**（不抽选、不去直流），WAV 头写硬件采样率——录下来的文件能原样发回去，也不会因为改了抽选比而让新旧文件采样率对不上 | `radio_engine.cpp` |
| 性能 | **FFT 计算移出 IQ 消费线程**（新增 `fftLoop`，与上游的 fftSink 线程同分工）。worker 只把这一帧样本摆好并唤醒，算不完就跳帧 | `radio_engine.*` |
| 性能 | 去掉两处大块分配：`estimateFloor` 改为按步长抽样 4096 点再排序（原来 65k 点每次 copy 256 KB 再整体排序）；峰值数组改为两块交替复用（原来每 500 ms 新建 256 KB） | `SpectrumData.kt`、`SdrController.kt` |

**为什么必须线程化**：65536 点一帧的 FFT 要十几毫秒，原来它在 worker 里同步跑，这段时间没人抽 IQ 队列；
16 MS/s 下队列只有 0.125 s，实测每秒丢 1.8 MS/s 的样本，音频跟着断续（`aframes` 掉到 41k/s）。
移出后同一场景 `drop=0`、`aframes=48.2k/s`。

### 真机验证记录（2026-10-27，OnePlus 12 + HackRF Pro）

| 项 | 结果 |
|---|---|
| 65536 点 @16 MS/s、30 fps | `fft=65536`、帧连续、`drop=0`（线程化后连续 18 s 无增长） |
| FFT 窗切换 | 矩形 ⇄ Nuttall 热切换，日志 `fft reconfigured: size=65536 window=0`，无崩溃 |
| FFT Hold | 开关生效，插入「回落速度」滑块，拖动可从 904 调到 122 |
| FFT 平滑 | 开关生效，插入「平滑速度」滑块 |
| 手动 Max/Min | 关掉自动量程后出现两个滑块，初始值取自当前画面（10 / -69 dB）；把 Max 拖到 -59 时曲线正确顶到上限；Max 被钳在 `Min+10`，与上游一致 |
| 抽选 2× | 日志 `sr=8000000`（有效值），UI 显示「抽取 2× → 有效采样率 8 MS/s」，跨度上限同步收窄 |
| IQ 校正 | 开关生效，日志 `iq correction on/off`；主机测试实测直流尖峰 -9.0 dB → -67.5 dB |

**已知限制（未完全消除）**：65536 点 + 16 MS/s + **Hold 与平滑同时开** 时仍有约 4% 丢样本
（约 0.66 MS/s，`aframes` 45.3k/s）。降到 32768、或把抽选开到 2×、或关掉 Hold/平滑，均可归零。
两个大块分配已按上面「性能」一行优化，但优化后的实测因设备掉线未能复测。

> 后续复测（同日 13:39，含上述两个分配优化）：65536 + Hold + 平滑同时开，
> 稳态 14 秒内 `drop` 完全不动、`aframes` 48.2k/s。**限制已消除**；
> 只剩连接瞬间一次队列溢出（8.39M ≈ 队列的一半，约 0.1 s 的空档）。

---

## 16. 第四批已落地（频率管理器 / 书签）

| 条目 | 改了什么 | 文件 |
|---|---|---|
| B-22 | 书签存带宽（第 7 列）。旧数据缺这一列时读成 0（未记录），不丢条目 | `SdrModels.kt`、`BookmarkCodec.kt`、`BookmarkCodecTest.kt` |
| B-23 | 应用书签按上游顺序：设模式 → 设带宽 → 调谐；撤销也把带宽一起还原 | `SdrController.kt` |
| A-14 | 频谱叠加：竖线 + 顶部/底部标签（Off/Top/Bottom），**点竖线跳转**（频率+模式+带宽一起）；放不下就不画字 | `SpectrumWaterfall.kt`、`Color.kt`、`SdrModels.kt`、`SidePanel.kt` |
| A-15 | 导入/导出 JSON，格式与上游 `frequency_manager` 完全一致：`{"bookmarks":{name:{frequency,bandwidth,mode}}}`；SAF 选文件，按名字去重，坏条目跳过并如实报告条数 | `BookmarkIo.kt`、`SdrController.kt`、`BookmarkPanel.kt` |

**与上游的差异（保留）**：上游的 `showOnWaterfall` 是"按列表"开关，我们的文件夹是扁平的，
所以做成一个全局的显示位置开关；上游的多选/Shift 区间选择没有实现（移动端用不上）。

### 真机验证（2026-10-27 13:47–13:51）

| 项 | 结果 |
|---|---|
| 保存书签 | 「保存当前频率」→ 未分类出现「497.300 MHz AM」，提示「已保存到「未分类」」 |
| 带宽入档 | 导出文件里该条 `bandwidth: 10000`（AM 当时带宽），`mode: 2` ✔ |
| 叠加显示 | 把 VFO 移到 502.4 MHz 后，497.3 处出现浅黄竖线 + 标签「497.300 MHz」 |
| 点竖线跳转 | 点该线，引擎日志 `vfo0=497300000`，VFO 从 502.4 回到 497.3 ✔ |
| 导出 | 系统保存框默认文件名 `bookmarks.json`；落地 `/sdcard/bookmarks.json`，内容与上游格式一致 |
| 导入 | 用一份含「重名 / 新条目 / 坏数据(frequency="abc")」的文件：提示 **「已导入 2 条，跳过 2 条」**，未分类计数 1→3 ✔ |

---

## 17. 第五批已落地（扫描器）

上游实现在 `misc_modules/scanner/src/main.cpp`（不在 core 里），参数与状态机逐条核对后照搬。

| 上游 | droidSDR | 说明 |
|---|---|---|
| Start / Stop | 「起始」「结束」两个滑块 | 范围**必须在可见跨度内**：上游是从 waterfall 的 FFT 取数据，可见带外没有数据 |
| Interval | 「步进」chip（5k/6.25k/12.5k/25k/50k/100k） | 相邻测点间隔 |
| Passband Ratio (%) | 「通带比」滑块 1–100 | 测电平时取多宽 = `通道带宽 × 该百分比` |
| Tuning Time (ms) | 「调谐等待」100–3000 ms | 改频后等新数据再判，否则会拿旧帧判新频点 |
| Linger Time (ms) | 「停留」100–10000 ms | 电平跌破门限后再等这么久才继续扫 |
| Level | 「门限」-150–0 dBFS | **绝对电平**，不是信噪比 |
| `<<` / `>>` | 未做按钮 | 用「方向」隐含在扫描方向 + 反向兜底里；移动端按键更少更省事 |
| Idle/Scanning/Receiving/Tuning | 状态行 | 停留时显示当前频率与累计命中次数 |

**状态机（与上游一致）**：每 100 ms 一轮 → 把 VFO 摆到 `current` → 若在等调谐就跳过 →
Receiving 时测电平，够就续命、跌破门限超过 Linger 才回 Seeking → Seeking 时沿方向按步进找，
命中转 Receiving；没命中则反向再找一遍（对应 `reverseLock`），仍未命中就步进一格、到头回绕。

**bin 映射抽成纯函数** `ScanMath`（`maxLevel` / `seek`）并加了 9 条 JVM 单测：
正中间、偏移、通带宽度覆盖、视口外截断、正向/反向、区间边界、视口边缘放弃。
`testDebugUnitTest` 共 32 项全过（Bookmark 8 + FreqFormat 6 + Recording 9 + Scan 9）。

> 这类映射错误在 65536 点下 1 个 bin 只有 244 Hz，肉眼看不出来，
> 表现是"扫到的东西对不上"——和之前 SSB 偏移属于同一类，所以必须用合成频谱钉死。

### 真机验证（2026-10-27 15:55，100.8 MHz WFM，视图 94.8–110.8 MHz）

| 步骤 | 结果 |
|---|---|
| 门限 -30 dBFS（默认） | 扫不到东西，按 25 kHz/轮 匀速前进（3 秒走了约 950 kHz）——符合"没有高于门限的信号" |
| 门限降到 -59 dBFS | **立刻锁定 100.825 MHz 并停住**，连续 6 秒不再移动 |
| 状态行 | 显示「停留 · 100.8250 MHz（已命中 5 次）」 |
| 门限抬到 -28 dBFS（高于该台电平） | 停留超过 Linger(2 s) 后自动恢复扫描（99.875 → 99.375 → 98.9 → 98.425 MHz） |
| 停止扫描 | 按钮回到「开始扫描」，VFO 停在当前频点 |

**过程中修掉的一个真 bug**：默认区间取成整段视图时，首个候选点的通带就压在视口边界上，
`seek` 立刻放弃 → 扫描器一格一格爬却永不判定（第一次上机就是这样，看着"在动"其实什么也没扫到）。
修法是把默认区间（以及用户设的范围）内缩半个通带 + 一个步进，并补了 3 条单测
（`range_insetsByHalfPassbandWhenDefaulted` / `range_clampsUserRangeIntoInsetSpan` /
`range_narrowViewFallsBackToFullView`）。上游没这个问题，因为它的 Start/Stop 是用户手填的绝对频率。

---

## 18. 剩余缺口与下一步候选（§13–17 之后）

### 18.1 明确不做（记录理由，避免反复讨论）

| 项 | 理由 |
|---|---|
| IQ 录制回放对齐 | droidSDR 这套是**后做的、比上游新**（上游那版是早期实现且后续没再更新）。用户实测"问题不大"，不做对齐。 |
| `iq_exporter` / `network_sink` / `rigctl_server` / `discord` / `demo_module` | 桌面场景或上游自己未完成（`scheduler` 是无定时器、无持久化的空框架） |
| 键位对照 | 桌面专有 |

### 18.2 还剩的候选（按"手机上值不值"排序）

| 候选 | 内容 | 成本 | 价值 |
|---|---|---|---|
| **A-4 调谐偏移** | None / Manual / 6 个内置变频器（SpyVerter、Ku LNB 等），作用在 `sourceManager.setTuningOffset` | 小（一个字段 + 三处换算） | 卫星/LNB 用户必需；普通收听用不到 |
| **Noise Blanker** | 上游 `dsp/noise_reduction/noise_blanker.h` 已在树内，压脉冲噪声（点火、开关电源） | 中（native 插进预处理链 + UI） | HF/AM/车载场景明显 |
| **CW 解码/CTCSS** | 上游 `ctcss.h` 只是通用检测器，FMIF 依赖 fftw3，Android 侧没有 | 大（要自写检测或换实现） | 窄，先不做 |
| 录制三件套 | 文件名模板（B-24）、采样类型 Int32/Float32（B-25）、忽略静音（B-26） | 小-中 | 用户说录制"问题不大"，低优先 |
| 小项合集 | VFO 颜色自定义、频率刻度单位切换、瀑布时间刻度、长按替代悬停 | 小 | 打磨，适合和别的批混做 |

> 结论：**A-4 调谐偏移**是最便宜的一档（纯 Kotlin，三处换算），
> **Noise Blanker** 是手机上最有体感的一档（但动 native）。

---

## 19. 第六批已落地（调谐偏移 / 噪声抑制 / 通道配色 / 刻度单位）

| 条目 | 上游 | droidSDR 实现 |
|---|---|---|
| A-4 调谐偏移 | `sourceManager.setTuningOffset`：`hardware = freq + tuneOffset`，None / Manual / 自定义具名 | 0 / ±120 MHz（SpyVerter 类）/ ±9.75 GHz（Ku LNB），在 `sdr_host` 的 `applyRxFreq` 里加，**引擎 `_center` 保持逻辑频率** |
| 噪声抑制 | `dsp/noise_reduction/noise_blanker.h` 存在但**本版本没有任何解调器引用**（死代码） | 真正接进 IF 链：静噪 → blanker → 解调；每通道开关 + 强度 1.5–8 |
| 通道配色 | `vfo_color` 菜单，按 VFO 名字存 hex | 每通道 6 色调色板，`colorIndex = -1` 时按槽位分配；频谱标记/标签/面板标题/通道条同步 |
| 刻度单位 | 自动（大跨度 MHz、小跨度 kHz） | 自动 / Hz / kHz / MHz 四档 |

**偏移为什么只在最后一层加**：如果把 offset 混进 `_center`，FFT 的 bin 映射、VFO 偏移、
静噪定位会整体偏掉一个 offset——这正是上游把 `freq + tuneOffset` 只传给 tuneHandler 的原因。

**上机发现并修掉的 bug**：blanker 建好、接好线但**忘了 `start()`**，
结果它不消费输入，下游解调永远拿不到数据——开噪声抑制就"没声音"，`aframes` 直接冻结。
补上 `if (v->blanker) v->blanker->start();` 后恢复。

### 真机验证（2026-10-27 16:26–16:31，99.5 MHz WFM）

| 项 | 结果 |
|---|---|
| 刻度单位 → kHz | 标尺变成 `94000k 96000k … 108000k` ✔ |
| 调谐偏移 +120M | 提示「硬件实际调到 221.5000 MHz，界面仍按真实频率显示」；频谱**整段变成平坦噪声**（硬件确实搬到 221.5 MHz），而刻度仍是 94–108 MHz ✔；改回「关」恢复 |
| 噪声抑制 | 开关生效、强度 2.8 可调；修复后 `aframes` 持续增长（3.37M → 3.57M / 5 s），关掉再打开也不再冻结 ✔ |
| 通道颜色 | 选绿色后频谱竖线、标签、底部通道条边框同步变绿，圆点高亮 ✔ |

---

## 20. 录制功能的对比与取舍（先比对，再决定改什么）

用户明确：**IQ 录制回放不做对齐**——droidSDR 这套是后做的、比上游新，上游那版是早期实现。
所以在动录制之前，先把两边逐项摆出来，只改真正有收益的。

### 20.1 逐项对比

| 项 | SDR++ `recorder` | droidSDR 现状 | 结论 |
|---|---|---|---|
| 录制对象 | Baseband(IQ) / Audio(某条 sink)，**单实例单流** | IQ + **每通道**音频（多路并发，各自独立线程） | droidSDR 更强 |
| 容器 | WAV（RF64 代码被注释掉） | 音频 WAV / OGG(Opus)，IQ WAV | droidSDR 更强 |
| 采样类型 | Uint8 / Int16 / Int32 / Float32 | IQ 固定 cs16；音频 WAV 16bit | **不改**（见 20.2） |
| 文件名 | 模板 `$t_$f_$h-$m-$s_$d-$M-$y` + `$r`，可编辑，时区 Local/UTC | `iq_<中心>k_<采样率>k_<yyyyMMdd_HHmmss>.wav`；`ch<通道>_<格式>_<速率>k_<时间>`；另有改名功能 | **不改**（见 20.2） |
| 忽略静音 | 勾选，阈值 10e-6，静默块不写入 | 无 | **改**（20.3） |
| 声道 | 音频可 Mono/Stereo；Baseband 恒 2 | 固定立体声 | **改**（20.3） |
| 录制中锁参数 | 是 | 是（格式/采样率/新选项都锁） | 一致 |
| 状态 | Recording / Paused HH:MM:SS | 计时 + 体积估算 + 通道条录音点 | 一致 |
| 落盘位置 | 选目录 | SAF 目录或私有目录，**录完后台搬运 + 索引** | droidSDR 更强 |
| 附带能力 | — | 边车 JSON（频率/采样率）、录完可直接当发射源、文件列表/分享/改名 | droidSDR 明显更多 |

### 20.2 决定不改的两项，以及理由

- **采样类型**：HackRF 是 8 bit ADC，cs16 是从 8bit 上采下来的，量化台阶已经固定。
  再录成 Int32/Float32 只是把同一个台阶用 4 字节存一遍，**不增加任何信息**，
  体积却翻倍（16 MS/s 立体声：cs16 64 MB/s → Float32 128 MB/s）。
  等以后接了 12/14 bit 的源再谈。
- **文件名模板**：手机上编模板要弹键盘，而现有命名已经含中心频率、采样率、时间，
  还有改名入口；上游模板里 `$t`（audio/baseband）与 `$r`（模式）在 droidSDR 里
  分别由"两个域"和"文件列表"承担了。收益是仪式感，不是功能。

### 20.3 决定改的两项

| 项 | 实现 | 为什么值得 |
|---|---|---|
| 忽略静音 | `ChannelRecorder` 每个拉取块判"是否全零"，全零就不写；界面标注"录音时长会短于实际时长" | 守候中继台 8 小时，静默时会白写 5 GB 以上。上游同语义（阈值 10e-6 在 int16 下只等于数字静音） |
| 单声道 | `WavSink` 只写左声道，WAV 头 `channels=1`、`byteRate`/`blockAlign` 一起改；OGG 走 Opus 通道数固定，该项禁用 | 语音/对讲体积直接减半 |

顺手修掉一个既有 bug：录制面板的体积估算写的是"PCM16 **单声道**（采样率×2 字节）"，
而 `WavSink` 实际写的是立体声（×4）——一直低估了一倍。

### 20.4 验证

这两处都"错了也听不出来"（WAV 头不一致时播放器照样能放，只是时长错一倍；
静音判定放宽会吃掉语音开头），所以抽成纯函数 `ChannelAudio` 加单测，而不是靠上机听：

```
ChannelAudioTest: 7 tests, 0 fail     （立体声/单声道头字段、data 长度、静音判定边界）
全量单测：42 项，0 失败
```

### 20.5 真机验证（2026-10-27 18:05，99.5 MHz WFM，48 kHz）

| 项 | 结果 |
|---|---|
| 单声道 WAV 头 | `ch=1 byteRate=96000 blockAlign=2 bits=16`，`data` 长度与文件大小一致（1435214 + 44） |
| 对照：改动前的旧文件 | `ch=2 byteRate=192000 blockAlign=4` —— 单声道确实生效 |
| 忽略静音（开，墙钟 11.4 s） | 只写入 **0.073 s**（7050 字节），日志 `stop vfo=1 frames=3503` |
| 忽略静音（关，墙钟约 15 s） | 写入 14.95 s（1.4 MB） |

**为什么跳过这么多**：把那份"忽略静音关"的录音逐样本统计了一遍——
**98.9% 的 20 ms 块是精确的 0**（峰值 20615，说明有真实音频，但绝大多数时间门是关的）。
这正是 `sinkHandler` 里静噪门的行为（`norm = data × gate`，gate 收敛到 0.0），
也正是"忽略静音"要处理的那类空白。换句话说：功能生效，且触发条件是真实的数字静音，
不是判定过宽。

> 需要用户确认的一点：这条通道当前**静噪是开着的**（所以录音里 99% 是零）。
> 如果那是有意为之（守候某个只在呼叫时出现的频点），忽略静音正是为此设计；
> 如果希望录下全程底噪，把这个开关关掉即可。

---

## 21. 瀑布时间刻度（droidSDR 独有）

**上游没有**：`waterfall.h/.cpp` 里没有任何时间字段或时间轴，只有 FFT Framerate 决定每秒几行。
这一项不是"对齐"，是我们自己加的。

两版才定下来：

1. 第一版做成"多久之前"（`-10s / -20s`）——不是要的；
2. 第二版改绝对时间，但**方向搞反了**：标签按"越旧越靠上"算，而图像是**最新一行在最上方**
   （bitmap 行号随年龄递增，`headState` 每推一行自减），于是标签和瀑布反向滚动，
   根本看不出顶部那一刻对应什么。

| 设计点 | 做法 |
|---|---|
| 时间来源 | 每行 push 时记墙钟时间戳（`WaterfallBuffer.times`）。不用"行号 ÷ 当前速率"倒推：速率一抖标签就会相对图像漂移 |
| 方向 | **顶部 = 此刻，整幅图往下滚**。行越新 y 越小（`y = wfTop + (年龄 + 0.5) × 行高`），标签随行一起向下移动 |
| 位图高度 | **不得超过缓冲容量**（`rows = min(瀑布高, maxRows)`），图像按 `wfH/rows` 等比拉伸填满。位图比缓冲高时，底部那段显示的是缓冲里早已不存在的"幽灵行"，标签也会在离底还有一截的地方断掉 |
| 刻度对齐 | 只画**整秒边界**（:40/:45/:50）；边界落在两行之间时按时间比例插值定位。缓冲区最旧那行时间不在边界上，不画 |
| 间隔 | 固定阶梯 `1/2/5/10/15/30s / 1/2/5/10min`，按可见跨度选，**最多 4 条** |
| 显示 | `HH:mm:ss`；标签垫半透明底，刻度线只 6dp |
| 开关 | 显示分区「瀑布时间刻度」，默认开，持久化 |

### 第二轮：标签在离底一截处消失

现象：标签滚到离瀑布底部还有 180 px 就不见了。

加了 1 秒一条的诊断日志（`wf-axis`）后一次定位：

```
wfTop=485 h=1178 rows=692 n=512
```

位图高 692 px，缓冲只有 512 行 → 底部 180 px 是缓冲里不存在的行，标签最多算到 age=511
（y≈996）就断。修法：`rows = min(瀑布高, maxRows)`，图像按 `wfH/rows` 拉伸，
标签与图像共用同一个 `pxPerRow`。修后实测 `19:08:50` 依次落在 1108 → 1135 → 1163，
下一帧 1190 越界（底部 1178）才消失——正好走到边上。

> 教训：这类"差一截"的问题光看截图判断不了（视觉模型也数不准），
> 一行诊断日志把 `wfTop/h/rows/n/span/step/实际标签 y` 打出来最快。

### 真机验证（19:01，99.5 MHz NFM，瀑布高约 255 px、跨度约 25 s）

| 项 | 结果 |
|---|---|
| 上下顺序 | 上 `19:01:10`（y≈395）、下 `19:01:00`（y≈463）——新的在上，与图像一致 |
| 跟随滚动 | 7 秒后同一标签 `19:01:10` 移到 y≈450（**向下**，与瀑布同向），上方新出现 `19:01:20` |
| 间隔 | 10 s 一条，同时只有 2 条，不拥挤 |
| 开关 | 关掉全部消失，再打开恢复 |

顺带修掉一个可用性问题：`ToggleLine` 之前**只有右侧那个 Switch 能点**，标题/副标题区域按下去没反应
（和面板里其它开关行不一致，我自己都被绊了三次）。改成整行可点。

---

## 22. 通道锁定（droidSDR 独有）

上游没有这个机制（桌面鼠标不会"蹭"到频谱）。需求来自真机体验：**缩放瀑布时手指蹭到频谱，
就把通道频率带走了**，而且这种误操作很难立刻察觉。

用两个独立状态区分"看"和"改"：

| 状态 | 含义 |
|---|---|
| `selectedVfoId` | 面板显示哪个通道 |
| `editingVfoId` | **哪个通道可以被改**（-1 = 全部锁定） |

启动默认 `-1`（全锁）。点通道条上的通道 → 解锁它、其余自动锁；**再点同一个 → 取消解锁（全锁）**，
面板仍显示它以便对照参数。点频谱上的通道标记、新建通道、恢复快照都走"选中即解锁"。

### 锁定态被拦住的

- 频谱单击调谐、单指拖动调谐、通带边缘拖拽改带宽
- 面板里所有通道参数（22 个 `setVfo*` 全部加了守卫）
- 删除通道（X 只在解锁时可见）
- 应用书签、启动扫描（弹提示说明原因；扫描中途上锁会立刻停）

**不拦**：缩放/平移频谱（这是"看"）、抽屉里的全局设置（采样率、FFT、显示项）。

### 真机验证（19:51–19:53，99.5 MHz NFM）

| 场景 | 结果 |
|---|---|
| 启动默认状态 | 面板顶部出现「通道 1 已锁定，参数不可修改 [解锁]」，通道条显示锁图标 |
| 锁定态拖频谱 | `vfo0` 99500000 → 99500000（不变） |
| 点通道解锁 | 提示条消失 |
| 解锁态拖频谱 | 99500000 → 104500000（生效） |
| 再点同一通道 | 提示条回来，回到全锁 |
| 锁定态再拖 | 104500000 → 104500000（不变） |
| 锁定态点 AM 模式按钮 | `mode=0`（NFM）不变 |
| 解锁后点同一个按钮 | `mode=0 → 2`（AM），`bw 12500 → 10000` |

> 顺带一个边界：删掉正在编辑的通道会把 `editingVfoId` 复位成 -1，
> 否则会留下一个指向不存在通道的 id —— 表现为"所有通道都锁着，但界面显示没锁"。

### 第二轮：滑块还能拖（数值不变，位置却变了）

用户实测：锁定时滑块**拇指照样能拖动**，只是数字不变；解锁后拇指位置和数值对不上。

根因在 `ValueSlider` 自己的本地状态：

```kotlin
var local by remember(value) { mutableFloatStateOf(value) }   // 只在 value 变化时重置
onValueChange = { local = v; onChange(v) }                    // 拖动改的是 local
```

控制器把写入丢掉了 → `value` 没变 → `remember(value)` 不重置 → `local` 停在拖到的位置。
**"只靠控制器丢弃写入"这种做法本身就是错的**，UI 必须自己知道"现在不可改"。

修法两层：

1. `LocalChannelEditable`（CompositionLocal）由 `SdrScreen` 按
   `editingVfoId == selectedVfo?.id` 下发，`ValueSlider` 读它把 `Slider(enabled=)` 真正关掉，
   提示文字换成"通道已锁定"。抽屉里的全局滑块在 provider 之外，不受影响（已确认）。
2. `Slider(onValueChangeFinished = { local = value })`：任何"写入被拒/被父层夹取"的情况
   松手即回弹到权威值，位置与数值永远一致——这是防复发的兜底。

真机验证：锁定态拖滑块 → 读数恒为 2.8、轨道整条变灰、拇指不动；
解锁后拖到右端 → 6.9，拇指约 83%，与 `(6.9-1.5)/6.5` 吻合。

### 第三轮：去掉提示条——它会改布局

用户反馈：面板顶部那条「通道 N 已锁定」一出现，整列控件被往下推，
"点了通道解锁，下面控件位置全变了"，操作时手指落点跟着跑。

**锁定状态不该占用布局空间**，只能靠"不改变尺寸的表现"来表达：

| 位置 | 原做法（会跳） | 现做法（不跳） |
|---|---|---|
| 面板顶部 | 插入/移除提示条（约 40dp） | **整条删掉** |
| 滑块提示 | 锁定时代换成「通道已锁定」（长句↔短句，行数变） | 文案不变，只置灰 |
| 通道条边框 | 2dp ↔ 1dp | 恒为 1.5dp，只改颜色 |
| 通道条锁图标 | 有 ↔ 无（chip 宽度变） | **常驻**，只改透明度/颜色 |

于是锁定的视觉差异只剩颜色与透明度，任何一次解锁/上锁都不会移动任何控件。

真机验证（20:26，103.4 MHz NFM，用 uiautomator 量 bounds，锁定 ↔ 解锁 ↔ 再锁定）：

| 控件 | 锁定 | 解锁 | 再锁定 |
|---|---|---|---|
| 强度 | (42,2076)-(1146,2129) | 相同 | 相同 |
| 通道颜色 | (42,2420)-(182,2487) | 相同 | 相同 |
| 去加重 | (42,2724)-(147,2801) | 相同 | 相同 |
| 通道条读数 103.400 MHz | (194,1710)-(405,1787) | 相同 | 相同 |

三次 dump 逐字段相等，通道条 chip 也没有变宽。同轮复查：锁定态拖频谱 `vfo0` 103400000 → 103400000。

---

## 23. 后台不被杀 + 息屏不断流（droidSDR 独有）

两个现象同一批解决：切后台被 ROM 回收、息屏后声音一段一段。它们都不是"代码不高效"，
而是**进程优先级与 CPU 调度**的问题——普通 cached 进程在息屏后既可能被回收，也可能被限频。

| 手段 | 作用 | 实测证据 |
|---|---|---|
| 前台服务 `foregroundServiceType="mediaPlayback"` | 进程提到用户可见级别 | `dumpsys activity services`：`isForeground=true foregroundId=1001 types=0x00000002`（0x2 = MEDIA_PLAYBACK） |
| `PARTIAL_WAKE_LOCK`（不设超时，断开时释放） | 息屏后 CPU 不降频，AudioTrack 写线程不断流 | `dumpsys power`：`PARTIAL_WAKE_LOCK 'droidSDR:rx'` 持有 |
| `FLAG_KEEP_SCREEN_ON` | 应用可见时不息屏，切后台自动失效 | `dumpsys power`：`SCREEN_BRIGHT_WAKE_LOCK 'WindowManager/displayId:0' ... ws=WorkSource{10564 cn.pokebox.droidsdr}` |
| `stopWithTask="true"` + `onCleared()` 撤服务 | 从最近任务划掉 = 彻底停，不留假通知 | — |

生命周期绑在"连接"上：连上启动、断开停止；`START_NOT_STICKY`——进程真被收掉时 native 引擎与
USB 句柄都没了，重启一个空服务只会让通知栏说谎。

**真机验证（11:45–11:49，96.1 MHz NFM，一加 12）**

| 场景 | 结果 |
|---|---|
| 后台 2 分钟（微信在前台） | 服务仍 `isForeground=true`；`aframes` 持续增长；`AudioPlayer` 断流告警 0 条 |
| 熄屏 90 秒（`mWakefulness=Dozing`） | 4.68 秒内 `aframes` 涨 192,737（≈41.2 kHz）**连续无停顿**；断流告警 0 条 |

## 24. 电平刷新 5fps → 25fps

现象：声音已经出来，电平条要等一拍才动，明显滞后。

根因是轮询周期：

```kotlin
while (isActive) {
    delay(200)     // ← 电平、RDS、TX 状态全挤在这一拍，只有 5fps
    ...
}
```

直接改成 20fps 会把 `uiState` 每 50ms copy 一次 —— 侧栏、几十个滑块、模式表全跟着重组，
20fps 下纯属浪费，还会拖慢触摸。

拆成快慢两档，电平走独立数据流：

| | 周期 | 内容 | 谁重组 |
|---|---|---|---|
| 快档 | 40ms（≈25fps） | 只推 `levels: StateFlow<Map<Int, Float>>` | 只有通道条 chip 的圆点与「输出电平」那一条 |
| 慢档 | 160ms | RDS / 发射进度 / 录制时长等 `uiState` 字段 | 面板照旧 |

- `collect` 放在 `LiveVfoStrip` / `LiveLevelBar` 这两层，不放在 `SdrApp`，否则整棵树跟着重组。
- 取 40ms 而不是 50ms：`delay(50)` 加循环体耗时实际约 51–52ms，折算只有 19.x fps，**卡在 20fps 门槛下面**。
- 断开时清空电平表，免得电平条停在最后一帧、看着像还有信号。

**实测**（临时计数日志，每 2 秒结算）：`24.40 / 24.32 / 24.31 / 24.13 / 24.25 次/秒` —— 稳定在 24 以上。

---

## 25. IQ 录到自定义目录后"查不到录制频率"

现象：IQ 文件存到自定义（SAF）目录后，发射面板提示查不到录制频率、说缺 `.json`；
用户重命名也救不回来。

**两个 bug 叠在一起**，任何单独修都不够：

| # | 位置 | 问题 |
|---|---|---|
| 1 | `stopRecording()` 的 publish 分支 | `RecordStorage.publish()` 只搬**主体文件**，同名 `.json` 留在私有 `files/recordings`。所以文件一进自定义目录就永远没有参数文件 |
| 2 | `txSelectExternal()` / 外部文件复制完成处 | 频率**只**从 sidecar 读（`RecordingFiles.sidecarFreq`）。外部文件读不到就走不下去，而 `iq_<频率>k_` 明明写在文件名里——所以"重命名"当然没用 |

修法：

- 新增 `RecordingFiles.freqFromName()`：`iq_103400k_16000k_2026….wav` → 103400000，
  作为 sidecar 之外的第二道来源；`refreshTxFiles` 里原来内联的正则也改成调它。
- 选中/复制外部文件时改成 `sidecarFreq() ?: freqFromName()`。
- IQ 录制收尾时 `publishSidecar()` 把 `.json` 一起复制到 SAF 目录，成功后删掉私有那份。
- 报错文案改成可执行的："旁边没有同名 .json，文件名里也没有 `iq_<频率>k_` 前缀"。

单测（`RecordingNameTest`）：真实命名、大写扩展名、通道录音（应为 null）、
用户改成任意名字（应为 null）、sidecar 命名规则，5 条全过。

> 真机验证待补：改完这台手机的无线调试端口失效，等用户给新端口后按
> "录 5 秒 IQ → 看自定义目录里是否同时出现 `.wav` 与 `.json`" 验一遍。
