# droidSDR

[简体中文](README.md) · [English](README.en.md)

Android 平台的原生软件无线电客户端：通过 USB OTG 直接驱动 HackRF、RSP1、RTL-SDR 与 PlutoSDR，提供频谱瀑布、多通道解调、录音与回放发射、ADS-B、POCSAG、SSTV 解码，以及局域网网页控制。

![Platform](https://img.shields.io/badge/platform-Android%208.0%2B%20%7C%20arm64--v8a-lightgrey)
![Version](https://img.shields.io/badge/version-1.2.7%20(121)-blue)
![Kotlin](https://img.shields.io/badge/Kotlin-Jetpack%20Compose-7F52FF?logo=kotlin&logoColor=white)
![C++](https://img.shields.io/badge/C%2B%2B-17-00599C?logo=cplusplus&logoColor=white)
[![License](https://img.shields.io/badge/license-GPL--3.0-orange)](LICENSE)

[构建与签名](docs/BUILD.md) · [许可证](LICENSE) · [第三方组件声明](NOTICE)

![droidSDR 平板横屏接收 100.8 MHz FM 广播](docs/img/fm-1008.jpg)

*平板横屏：最左侧为通道设置（WFM、带宽 150 kHz、单通道），右侧为 100.8 MHz 的频谱与瀑布。*

## 它是什么

droidSDR 将手机变为一台直连硬件的 SDR 接收机与信号分析工具。应用由 Kotlin / Jetpack Compose 界面与 C++ 原生引擎组成，DSP 与 USB 驱动运行在本地，不依赖桌面电脑或网络信号源。

项目的灵感来自桌面端 SDR 软件 [SDR++](https://github.com/AlexandreRouma/SDRPlusPlus)，部分 DSP 与 RDS 实现派生自该项目（GPL-3.0），详见[致谢](#致谢)与 [NOTICE](NOTICE)。

- **四种 USB 设备**：HackRF（收发半双工）、RSP1 / MSi2500（含国内复刻版）、RTL-SDR（RTL2832U + R820T / R828D / E4000）、PlutoSDR（ADALM-PLUTO / AD9363，IIO-over-USB 直连，1T1R 全双工收发）。
- **8 种解调模式**：NFM、WFM、AM、DSB、USB、LSB、CW、RAW；最多 50 路并行 VFO，各自拥有独立的频率、模式、带宽、静噪与音量。
- **扩展解码**：ADS-B（1090 MHz 航空器报文与地图）、POCSAG 寻呼（含铁路列车接近预警解析）、SSTV（14 种模式收发）与区间扫描。
- **录放与发射**：IQ 原始带宽录制、通道音频录制（WAV / OGG Opus）、调音台与混音内录；HackRF 与 PlutoSDR 支持按住说话、SSTV 电台发送与 IQ 文件回放发射（HackRF 半双工，PlutoSDR 全双工）。
- **远程控制**：单端口局域网网页控制（HTTP + WebSocket，端口 8090）与 rigctld 服务（端口 4532，供 [Look4Sat](https://github.com/rt-bishop/Look4Sat) 等卫星跟踪软件联动）。
- **多国语言**：内置 14 种界面语言（简体中文、English、日本語、Deutsch、Español、Português、Русский、Français、한국어、Italiano、Polski、ไทย、Türkçe、Bahasa Indonesia），默认跟随系统语言，可在侧栏即时切换、不中断接收，详见[界面语言](#界面语言)。
- **接收优先**：发射默认关闭，需开启总开关并确认应用内安全须知；仅带发射链路的 HackRF 与 PlutoSDR 显示发射入口。发射功能仅供测试和学习使用，且仅限已取得合法授权的频率与场景，详见[发射功能与免责声明](#发射功能与免责声明)。

## 下载与安装

预编译 APK 发布在 [GitHub Releases](https://github.com/pokebox/droid-sdr/releases) 页面，按版本下载对应资产即可；也可由源码构建，`tools/build_release.sh` 一次生成四个变体：

| 变体 | 底图 | 依赖 | 适用 |
|---|---|---|---|
| `droidSDR-<版本>-amap-release-<时间>.apk` | 高德 3D / OpenStreetMap / 经纬网格 | 高德 SDK + 自备 Key | 完整版（推荐日常使用） |
| `droidSDR-<版本>-grid-release-<时间>.apk` | OpenStreetMap / 经纬网格 | 无 | 开源版（无需 Key，可自由分发） |
| `droidSDR-<版本>-amap-debug-<时间>.apk` | 高德 3D / OpenStreetMap / 经纬网格 | 同上 | 完整版调试 |
| `droidSDR-<版本>-grid-debug-<时间>.apk` | OpenStreetMap / 经纬网格 | 无 | 开源版调试 |

系统要求：Android 8.0（API 26）及以上，arm64-v8a。两个版本功能一致，仅地图后端不同：`amap` 为完整版，内置高德 3D 底图（需 SDK 与 Key），同时支持 OpenStreetMap 瓦片与纯离线经纬网格；`grid` 为开源版，不含高德 SDK，提供 OpenStreetMap 瓦片与经纬网格两种底图。地图页顶栏的「底图」下拉框可随时切换：完整版可选 高德 / OpenStreetMap / 经纬网格，开源版可选 OpenStreetMap / 经纬网格，选择会被记住。OpenStreetMap 模式无需 Key，按需联网并缓存到应用缓存目录，保留 30 天、上限 256 MB；可在侧栏「地图缓存」查看占用并一键清除，系统设置里的「清除缓存」也会一并清掉地图数据；无网络时自动回落到自绘黑底经纬网格。高德 jar 与 Key 不入库，缺失时自动回退 `grid` 开放版。高德 SDK 为专有软件，不在本仓库源码中，也不适用本项目的 GPL-3.0 许可；`amap` 变体由使用者自行获取 SDK 构建，其二进制受高德开发者许可约束；可自由分发的开源产物为不含专有 SDK 的 `grid` 变体。

安装方式：将 APK 复制到手机，用文件管理器打开并允许安装未知来源应用（侧载）。配置了 `keystore.properties` 时，release 与 debug 均使用同一发布密钥签名；应用启动时校验签名指纹，重签或被篡改的安装包将被拒绝运行。构建与签名细节见 [docs/BUILD.md](docs/BUILD.md)。

## 快速开始

1. 通过 OTG 接入设备与天线，启动 droidSDR，按提示授予该 USB 设备的访问权限。
2. 打开侧栏菜单，在「设备」分区选择已识别的设备并点击「连接」。
3. 在频谱上拖动调谐、双指缩放；也可直接输入频率（支持 `145.5 MHz`、`433920 kHz` 等单位后缀）。
4. 切换到「解调」标签，选择解调模式、带宽、静噪与音量；默认按频段自动匹配模式与步进。
5. 点击通道条「+」新增 VFO（最多 50 路）；右上角进入调音台，调节各通道音量、静音、独奏与录制。
6. 在「录制」标签操作 IQ 录制与文件管理，或在通道 / 调音台中开始通道音频录制。
7. 扩展解码：ADS-B 需先将采样率设为 2 MS/s，再在「ADS-B」标签开启；SSTV、POCSAG 标签提供各自的开关与输出。
8. 网页控制：在侧栏「网页控制」开启服务，浏览器访问 `http://<手机局域网 IP>:8090`；建议先设置登录鉴权。

## 界面语言

应用默认跟随系统语言：中文系语言（`zh`、粤语 `yue` 等）显示中文，命中支持列表时显示对应语言，其余语言默认英文。也可在侧栏菜单底部的「语言」中手动固定，选择立即生效、不中断接收，重启后保留。

支持的语言：`简体中文`、`English`、`日本語`、`Deutsch`、`Español`、`Português`、`Русский`、`Français`、`한국어`、`Italiano`、`Polski`、`ไทย`、`Türkçe`、`Bahasa Indonesia`。

界面文案以中文原文为 key、各语言独立译文表按需加载，缺失词条回落到英文再回落到中文；设置页的界面语言随选项即时重组，不重建 Activity。ADS-B 航司与机型在非中文界面使用离线库中的英文官方名。

## 支持的设备

| 设备 | USB 标识 | 采样率档位 | 模拟带宽 | 增益与供电 | 发射 |
|---|---|---|---|---|---|
| HackRF | `1d50:*` | 2 / 4 / 5 / 8 / 10 / 16 / 20 MS/s | MAX2837 17 档 + Auto | LNA 0–40 dB（8 dB 步进）、VGA 0–62 dB（2 dB 步进）、AMP +14 dB、Bias Tee | 支持，半双工 |
| RSP1 / MSi2500（含复刻版） | `1df7:*` | 1.536 / 2 / 2.4 / 3.2 / 4 / 6 / 8 / 10 MS/s | MSi001 8 档（200 kHz–8 MHz） | 基带 0–59 dB、LNA 衰减 −24 dB、混频器衰减 −19 dB | 仅接收，无 Bias Tee |
| RTL-SDR（RTL2832U） | `0bda:2832` / `0bda:2838` | 1.024 / 1.2 / 1.536 / 2 / 2.048 / 2.4 / 3.2 MS/s | 无（由 tuner 与采样率决定） | tuner 0–49.6 dB（自动 / 手动，驱动吸附档位）、Bias Tee | 仅接收 |
| PlutoSDR（ADALM-PLUTO） | `0456:b673` | 2.56 / 3.84 / 5.12 / 7.68 / 10.24 / 15.36 / 20.48 / 30.72 / 61.44 MS/s（61.44 MHz 整数分频，全部 AD9361 合法档） | AD9363 模拟低通 6 档（Auto / 1 / 2 / 4 / 8 / 16 MHz） | 手动硬件增益 −10–71 dB、slow_attack 自动增益 | 支持，全双工（TX 衰减 0–89 dB；收发共用采样率与 USB 2.0 带宽） |

说明：

- 仅支持 USB OTG 直连，不包含 rtl_tcp、SpyServer、SDR++ server、SoapySDR 等网络信号源。
- RSP1 使用开源 [libmirisdr](https://github.com/f4exb/libmirisdr-4) 驱动而非 SDRplay 官方 API，因此兼容官方白名单之外的复刻版硬件；USB 传输 BULK 优先，单个 URB 为 128 KB。
- PlutoSDR 不链接 libiio：native 侧用 libusb 直连设备的 IIO-over-USB 接口，实现 iiod 文本协议的最小收发子集（PRINT / READ / WRITE / OPEN / READBUF / WRITEBUF），启动时解析上下文 XML 定位 AD9361 PHY、cf-ad9361-lpc（RX）与 cf-ad9361-dds-core-lpc（TX）通道。RX 走 pipe 1、TX 走 pipe 2 并发工作，实现 1T1R 全双工：TX 使用独立 TX_LO，接收流不中断；AD9361 收发共用采样时钟，因此 PTT/SSTV 调制速率跟随当前接收采样率，IQ 回放若文件速率不同会临时统一切换再恢复。USB 仅为 2.0 高速且收发共享带宽。受 AD9361 时钟链约束只能使用 61.44 MHz 整数分频且 ADC 时钟不低于 25 MHz，合法档位 2.56–61.44 MS/s 全部列出，不设人为上限；能否跑满取决于主机 USB 控制器与设备端 iiod 的 READBUF 吞吐（本平板 65536 帧/块实测约 6.05 MS/s，32768 帧/块 5.51 MS/s，因此本机选 7.68 MS/s 及以上会因供数不足出现音频欠载卡顿；USB 2.0 理论上限约 10 MS/s ≈ 40 MB/s）。请求其它速率会被驱动拒绝（native 侧吸附到最近合法档）。全双工建议使用 2.56–3.84 MS/s 档。发射功率由衰减 0–89 dB 控制（0 为最大输出，默认 10 dB）。
- PlutoSDR 的射频芯片是 **AD9363**（1T1R，原生 325–3800 MHz、20 MHz 带宽），不是 AD9361。native 侧打开设备时读取 `altvoltage0` / `altvoltage1` 的 `frequency_available`，把真实调谐范围上报给控制层；拖动、步进、直接输入以及连接时恢复的已保存通道频率都会夹在该范围内，避免越界写 RX_LO 返回 -EINVAL 后界面与硬件频率不一致（以设备上报为准，本机固件扩频后为 70–6000 MHz，实测 107.5 MHz FM 广播可正常接收）。若固件按 ADI 扩频方式改成 AD9364（U-Boot 执行 `fw_setenv attr_name compatible; fw_setenv attr_val ad9364; pluto_reboot reset`），同一逻辑会自动读到 70–6000 MHz 并放开 FM 广播等低频段；该修改依赖固件，不在本应用内自动执行。
- 「断开设备」不释放 USB 句柄，仅重新停流；退出应用或切换设备时才真正关闭。应用运行期间该设备由 droidSDR 持有，其它 SDR 软件无法打开，详见 [docs/BUILD.md](docs/BUILD.md) 第 5.1 节。
- 四种设备的采样率档位来自硬件能力表，界面与网页 `/api/state` 的 `source.caps` 使用同一份数据。

## 解调模式

| 模式 | 默认带宽 | 可调范围 | 专属控制 |
|---|---|---|---|
| NFM | 12.5 kHz | 1–50 kHz | 解调器低通、去加重、FM IF 降噪 |
| WFM | 150 kHz | 50–250 kHz | 立体声、RDS（PS / RadioText / PI / PTY）、去加重、15 kHz 低通、300 Hz 高通、FM IF 降噪 |
| AM | 10 kHz | 1–15 kHz | 载波 AGC / 音频 AGC、AGC 攻击与释放 |
| DSB | 4.6 kHz | 1–12 kHz | AGC 攻击与释放 |
| USB | 2.8 kHz | 0.5–12 kHz | AGC 攻击与释放；参考点位于下边带边沿 |
| LSB | 2.8 kHz | 0.5–12 kHz | AGC 攻击与释放；参考点位于上边带边沿 |
| CW | 200 Hz | 50–500 Hz | 侧音 250–1250 Hz、AGC |
| RAW | 48 kHz | 固定 | 原始 IQ 直接作为音频输出 |

通用信号处理与通道参数：

- **前端**：抽取 1×–64×（在 IQ 域降采样，降低 CPU 与 FFT 开销）、IQ 校正（抑制 0 Hz 本振泄漏）、调谐偏移（`±120 MHz`、`±9.75 GHz` 预设与自定义，用于变频器 / LNB）。
- **降噪与静噪**：噪声抑制（脉冲噪声，强度 1.5–8）、静噪四档（关 / 功率 / CTCSS 静音 / CTCSS 解码，51 个标准 CTCSS 音调）、FM IF 降噪（预设 NOAA APT、Voice、Narrow Band；仅 NFM / WFM）。
- **解调后处理**：去加重 22 / 50 / 75 µs（可关）、AGC 攻击 1–200 ms 与释放 1–20 ms（AM / DSB / USB / LSB / CW）、CW 侧音。
- **通道控制**：独立调谐步进（1 Hz–1 MHz）、扬声器输出延时 10–20000 ms、音量、静音、独奏、通道配色。

## 扩展解码

### ADS-B（1090 MHz）

- 采样率必须不低于 2 MS/s，开启后占用全带宽并切至 1090 MHz，音频通道暂停（HackRF / RSP1 / RTL-SDR 用 2 MS/s，PlutoSDR 用 2.56 MS/s）。
- 解调器按块扣除 I/Q 直流均值，消除零中频残余直流（本振泄漏 / ADC 失配）对 PPM 包络的高低电平差压缩。
- 面板提供「本振偏移」三档（−500 kHz / 居中 / +500 kHz）：偏移时本振相对 1090 MHz 挪开 500 kHz，让直流偏置离开信号中心，信号在瀑布上反向偏移 500 kHz；采样率自动取能容纳偏移后带宽的最小档（PlutoSDR 3.84 MS/s，HackRF / RSP1 4 MS/s；RTL-SDR 档位不足不提供该选项）。
- 解调与解码派生自 [dump1090](https://github.com/antirez/dump1090)，处理 DF11 / 17 / 18 报文；支持 ICAO 地址、呼号、高度、位置（CPR 全局与局部解码）、地速、航迹、垂直速率、应答机编码与信号强度。
- 目标列表显示航司、机型、注册号、类别、信号强度（逐帧平滑与峰值）与累计帧数；离线航司库与机型库随应用分发。
- 飞机地图支持高德 3D（完整版）、OpenStreetMap 在线瓦片（无需 Key，离线自动回落自绘经纬网格）与纯离线经纬网格，地图界面顶栏底图下拉框可随时切换、航迹按高度渐变着色、三维垂距抽稀、天线覆盖范围图层、公制 / 英制切换、北向上 / 跟随手机切换。
- 定位权限仅用于计算目标相对本机的方位与距离，以及单帧 CPR 的本地解码；未授权时 ADS-B 照常工作，仅不显示距离与方位。
- 开启网页控制后，可由 `/data/aircraft.json`（字段风格与 dump1090-fa 的 `aircraft.json` 一致）获取目标数据。

### POCSAG 寻呼

- 自动识别 512 / 1200 / 2400 bps，解析数字与文字两类消息。
- 「铁路」视图对列车接近预警（LBJ）报文做专用解析，输出报文类型、车次、列车种类、公里标（`K1176+100` 形式）、授时同步与车载扩展等信息。
- 建议使用 NFM、12.5 kHz 带宽并关闭去加重。

### SSTV（慢扫描电视）

- 支持 14 种模式：Martin M1 / M2、Scottie S1 / S2 / DX、Robot 36 / 72、PD 50 / 90 / 120 / 160 / 180 / 240 / 290、Wraase SC2-180。
- 接收：信号源可选电台通道或麦克风；支持指定模式硬解与自动识别、持续解码、自动保存、存图、解码 WAV 文件。
- 发送：选择图片后经电台发射，或走扬声器 / 自环输出用于测试；可保存为 WAV。经电台发射受发射总开关与设备发射能力约束。

### 扫描器

- 在当前可视跨度内设置起止频率、步进、通带比、调谐等待、停留时间与绝对电平门限。
- 命中后停留在该频率，电平跌破门限并超过停留时间后继续扫描；统计累计命中次数。

## 功能亮点

- **频谱与瀑布**：FFT 1024–65536，刷新率 10 / 20 / 30 / 60 行每秒，窗函数矩形 / Blackman / Nuttall；逐 bin 峰值保持（Hold）、dB 域平滑、自动 / 手动量程、瀑布时间刻度；四种色图（Turbo、Viridis、GrayScale、Deep Cold）；书签可叠加在频谱顶部或底部，点击跳转。
- **频率刻度与频段表**：内置频段表绘制刻度色带，调谐时按频段自动匹配解调模式与步进；频段表支持 CSV 导入、导出与恢复内置；频率刻度单位可选自动 / Hz / kHz / MHz。
- **多通道与调音台**：最多 50 路 VFO 并行解调与混音；调音台按通道显示 dBFS 电平、推子、静音、独奏与录制，总推子对应系统媒体音量，支持总静音与混音内录（MIX 通道）。
- **IQ 录制与发射**：录制原始全带宽 IQ（1:1 无重采样，WAV 并附带记录频率的 sidecar）；文件支持改名、移动、分享与回收站撤销。HackRF 可按文件头参数原样回放发射，发射期间接收暂停，结束后恢复原参数。
- **通道音频录制**：WAV（PCM16，可选采样率与单声道）或 OGG（Opus，48 kHz，需 Android 10+ 且本机具备 Opus 编码器）；支持忽略数字静音、多路并行录制与自定义保存目录（SAF）。设备被拔掉时录制自动收尾并提示「已自动保存」。
- **按住说话（PTT）**：NFM / WFM / AM / DSB 模式可用；支持发射音量自动 AGC、NFM 频偏（2.5 / 4 / 5 kHz）、CTCSS 亚音、频率微调、增益 / AMP 调节与 1 kHz 测试音。
- **发射总开关**：默认关闭，开启前须确认安全须知；PTT、SSTV 电台发送与 IQ 回放共用同一开关，RSP1 / RTL-SDR 不显示任何发射入口。PlutoSDR 为全双工：发射期间接收继续，界面按源显示"全双工/半双工"提示。
- **书签与频道分组**：书签支持文件夹、名称与备注，应用时一并恢复模式与带宽；支持 JSON 导入导出，删除与移动提供 5 秒撤销。频道分组保存通道集合、可视范围与硬件中心，也可从当前可视范围建立临时组。
- **网页控制**：HTTP API 与 WebSocket 同端口（8090）；内置控制台覆盖通道、设备、显示、录制、扫描、分组与飞机地图（Leaflet，可选高德或 OpenStreetMap 在线瓦片）；支持自定义前端目录与 `index.template.html` 模板导出；鉴权可选（HTTP Basic、`X-Api-Key: base64(user:pass)` 或 `?api_key=`）。服务开关持久化，重启应用自动恢复；明确禁止任何发射命令。
  脚本示例：`curl "http://<手机IP>:8090/api/cmd?action=setFreq&hz=145800000"`。
- **rigctld 卫星联动**：在 `0.0.0.0:4532` 提供 rigctld 服务，[Look4Sat](https://github.com/rt-bishop/Look4Sat) 等跟踪软件可联动当前通道的频率与模式；需手动开启，ADS-B 模式下不可用。
- **外部输入映射**：键盘、手柄与蓝牙输入按动作绑定（调谐、视图、通道、音频、录制、模式），支持短按 / 长按比例、步进值、摇杆死区与最大速率、扳机通道裁决，以及蓝牙接管策略。
- **外观与保活**：深色 / 浅色主题；接收期间通过前台服务（`mediaPlayback`）与 `PARTIAL_WAKE_LOCK` 保持运行。
- **完整性校验**：启动时比对签名证书 SHA-256，阻止重签或改包运行。
- **许可与版本**：侧栏底部显示当前版本与 `LICENSE` 入口；许可证页面列出本应用 GPL-3.0 声明、版本信息、第三方组件清单及各许可全文。

## 从源码构建

环境：JDK 17、Android SDK Platform 35、CMake 3.22.1、Gradle 8.14，ABI 为 arm64-v8a。仓库未提交 Gradle Wrapper，需自备 Gradle 或先生成。

```bash
./tools/fetch_amap_sdk.sh          # 可选：获取高德 SDK（不入库）
./tools/build_release.sh           # {完整版, 开源版} × {release, debug}
./tools/build_release.sh debug     # 仅高德 debug
```

`-PwithNative` 不可省略（脚本已包含），否则 `libsdrhost.so` 不会编入 APK，无法连接硬件。高德 Key、签名配置、native 依赖重编译与常见报错处理见 [docs/BUILD.md](docs/BUILD.md)。

## 发射功能与免责声明

> **警告**：无线电发射受法律严格管制。本应用的发射功能**仅供测试和学习使用**，且仅面向已取得合法授权的场景；未取得授权时请勿开启，不得用于实际通信、商业运营或任何违法活动。开启总开关前必须阅读应用内《无线电发射 · 安全须知》并滑到底部确认。

- **功能定位**：发射功能仅供测试和学习使用，不构成实际通信工具，也不代表开发者认可任何具体发射用途。
- **默认仅接收**：发射总开关默认关闭；仅带发射链路的 HackRF 与 PlutoSDR 显示发射入口，RSP1 / RTL-SDR 不提供发射。PTT、SSTV 电台发送与 IQ 回放共用同一总开关，关闭后立即停止任何发射。
- **合法前提**：应依法取得无线电台执照与频率指配，使用取得型号核准的发射设备，不擅自改变核定的频率、功率、带宽与天线参数；使用业余频段时须持有相应操作证书并按规定发送呼号；仅在本人或权利人授权的范围内发射。
- **禁止行为**：不得在航空、铁路、水上、公安、消防、应急、电力、广播、卫星、射电天文等专用频率发射或对其造成干扰；不得在机场、车站、港口、军事管理区等敏感区域周边发射；不得干扰、压制、冒充他人合法无线电业务，不得发射虚假呼号或用于违法内容。
- **调试建议**：优先使用假负载或屏蔽箱；发现可能造成干扰时立即停止发射。

**免责声明**

- 本应用按 GPL-3.0“现状”提供，不附带任何明示或暗示担保，包括适销性、特定用途适用性与不侵权担保。
- 开发者与贡献者仅提供软件工具，不申请、不提供无线电台执照、频率指配或设备型号核准，不参与、不控制、不审核、不批准任何用户的具体发射行为。
- 用户开启发射总开关或实施任何发射行为，即视为已阅读、理解并同意：由本人独立判断发射的合法性与安全性，并自行承担全部法律责任与后果。
- 在法律允许的最大范围内，开发者与贡献者不对因使用、误用或无法使用本应用发射功能造成的任何直接或间接损失、无线电干扰、设备损坏、行政处罚、民事赔偿或刑事责任承担责任。
- 如不认同上述条款，请勿开启发射总开关，并停止使用相关功能。

## 已知限制

- 仅支持 Android 8.0+ 与 arm64-v8a；不提供桌面端、iOS 端或 32 位构建。
- 仅支持 USB 直连 HackRF / RSP1 / RTL-SDR / PlutoSDR，不支持网络 SDR 协议（含 Pluto 的 `ip:` 网络 IIO 接口），也不支持从 IQ 文件离线回放「接收」（仅支持 IQ 录制与发射回放）。
- 发射支持 HackRF（半双工）与 PlutoSDR（1T1R 全双工，收发共用采样率与 USB 2.0 带宽）；RSP1 / RTL-SDR 仅接收。Pluto/NanoSDR 的发射需要固件带 `cf-ad9361-dds-core-lpc` 且 iiod 提供 3 条 USB pipe（默认 `--nb-pipes 3`，6 个 bulk 端点），否则仅接收可用。
- ADS-B 独占全带宽，期间音频通道暂停；仅处理 DF11 / 17 / 18 报文。HackRF / RSP1 / RTL-SDR 使用 2 MS/s；PlutoSDR 的时钟链无法生成精确 2 MS/s，改用 2.56 MS/s 并由 native 解调器按 0.5 µs 符号中心插值采样（不依赖整数抽取）。解调器对每块 IQ 扣除直流均值；ADS-B 面板可再叠加本振偏移 ±500 kHz（自动升到 3.84 / 4 MS/s 以容纳偏移后的边带），用于让零中频残余直流离开信号中心。
- 不含 DVB、DMR、P25、D-STAR 等数字电视与数字语音解码，也不支持 FLEX 寻呼。
- 高德底图需自备 Key（仅完整版提供）；OpenStreetMap 底图无需 Key，但需要联网，已加载瓦片缓存在应用缓存目录，无网络时显示黑底经纬网格；经纬网格底图纯离线可用。
- 应用运行期间持有已连接设备的 USB 句柄，「断开设备」不会释放；退出应用或切换设备后才释放，期间其它 SDR 软件无法占用该设备。
- 网页控制为局域网明文 HTTP / WebSocket，暂未提供 HTTPS；未设置鉴权时局域网内任意主机均可读取状态并修改接收参数（发射命令被拒绝）。
- 内置网页控制台（`assets/web/`）与铁路 LBJ / 机车车型等中文专有数据目前仅提供中文，不随界面语言切换。

## 隐私与权限

- 无账号体系、无广告、无统计或遥测上报；默认运行不访问互联网。
- 联网仅用于在线地图瓦片（完整版的高德底图或 OpenStreetMap 底图、开源版的 OpenStreetMap 底图，以及内置网页中的高德 / OpenStreetMap 瓦片）以及本机局域网服务；网页控制（8090）与 rigctld（4532）均由用户开启。
- 定位权限仅用于 ADS-B 页面的相对方位与距离计算、单帧 CPR 本地解码；位置数据不写入磁盘、不参与联网请求。
- 麦克风权限用于按住说话与 SSTV 麦克风接收；存储 / 媒体音频权限用于列出自定义目录中的录音文件与选择保存位置。
- 前台服务、通知与唤醒锁权限用于接收期间的保活与录制状态展示。
- 发射功能默认关闭，需显式开启总开关并确认应用内安全须知；使用者的合规义务与责任界限见[发射功能与免责声明](#发射功能与免责声明)。

## 许可证与第三方组件

droidSDR 以 GNU General Public License v3.0（GPL-3.0）发布，完整条款见根目录 [LICENSE](LICENSE)，应用内对应 `app/src/main/assets/licenses/LICENSE`。

应用包含或链接多个第三方组件，其来源、修改说明与许可见 [NOTICE](NOTICE) 与 `app/src/main/assets/licenses/`。对外分发构建产物时须遵守 GPL-3.0 与各组件的许可义务（包括提供对应源码、保留声明）。应用内通过「菜单 → LICENSE」打开许可证页面，可查看本应用声明、第三方组件清单与各许可全文。

高德 3D 地图 SDK 为专有软件，不在本仓库源码中，也不适用本项目的 GPL-3.0 许可。`tools/fetch_amap_sdk.sh` 仅在构建时由使用者自行下载 SDK；`amap` 变体 APK 及其中的高德二进制受高德开发者许可约束，不属于本项目以 GPL-3.0 分发的开源产物。开源构建请使用不含专有依赖的 `grid` 变体。

| 组件 | 位置 | 许可与说明 |
|---|---|---|
| SDR++ DSP / RDS | `app/src/main/cpp/sdrpp/`、`app/src/main/cpp/rds/` | GPL-3.0；派生自 SDR++，部分文件有修改，详见 [NOTICE](NOTICE) |
| dump1090 | `app/src/main/cpp/adsb_demod.cpp`、`core/AdsbDecoder.kt` | BSD-3-Clause；ADS-B 解调与解码派生 |
| libhackrf | `app/src/main/jniLibs/arm64-v8a/libhackrf.so` | GPL-2.0-or-later；AlexandreRouma/hackrf 分支，增加 `hackrf_open_by_fd()` |
| libusb 1.0.27 | `app/src/main/jniLibs/arm64-v8a/libusb-1.0.so` | LGPL-2.1-or-later |
| libmirisdr-4 | `libmirisdr.so`、`tools/patches/libmirisdr-open-fd.patch` | GPL-2.0-or-later；增加 `mirisdr_open_fd()` |
| rtl-sdr 2.0.2 | `librtlsdr.so`、`tools/patches/librtlsdr-open-fd.patch` | GPL-2.0-or-later；增加 `rtlsdr_open_fd()` |
| libiio（协议参考） | `app/src/main/cpp/sdr_source_plutosdr.cpp` | LGPL-2.1-or-later；IIO-over-USB（iiod）命令格式参考 libiio 0.25/0.26 的 `usb.c`、`iiod-client.c` 与 `iiod/parser.y`，未链接、未复制其代码 |
| Leaflet 1.9.4 | `app/src/main/assets/web/` | BSD-2-Clause；内置网页地图 |
| OpenStreetMap 瓦片数据 | 运行时按需加载 `tile.openstreetmap.org`（完整版与开源版的 OSM 底图） | 地图数据 © OpenStreetMap contributors，ODbL 1.0；遵循 OSM 瓦片使用政策，不随 APK 分发 |
| SSTV 模式参数与解调架构参考 | `app/src/main/java/cn/pokebox/droidsdr/core/sstv/` | 参考 J. L. Barber、SSTVEncoder2（Apache-2.0）、robot36（0BSD），未复制其代码 |
| 高德 3D 地图 SDK | 构建时由 `tools/fetch_amap_sdk.sh` 获取，不在本仓库中 | 专有软件，不适用 GPL-3.0；按高德开发者许可使用 |
| tar1090-db | `tools/build_aircraft_db.py`、`tools/build_airline_db.py` | 离线机型库与航司库的数据来源 |

## 致谢

**特别致谢 [SDR++](https://github.com/AlexandreRouma/SDRPlusPlus)**：本项目由 SDR++ 启发而来，部分 DSP 与 RDS 实现派生自 SDR++（GPL-3.0）。谨向 SDR++ 作者 Alexandre Rouma 及全体贡献者致以特别感谢。

- [dump1090](https://github.com/antirez/dump1090)（Salvatore Sanfilippo）：ADS-B 解调与解码基础。
- [AlexandreRouma/hackrf](https://github.com/AlexandreRouma/hackrf)、[libusb](https://github.com/libusb/libusb)、[f4exb/libmirisdr-4](https://github.com/f4exb/libmirisdr-4)、[osmocom/rtl-sdr](https://gitea.osmocom.org/sdr/rtl-sdr)：USB 设备驱动。
- [libiio](https://github.com/analogdevicesinc/libiio)、[plutosdr-fw](https://github.com/analogdevicesinc/plutosdr-fw)：PlutoSDR 的 IIO-over-USB（iiod）协议与固件参考。
- [Olga Miller（SSTVEncoder2）](https://github.com/olgamiller/SSTVEncoder2)、[Ahmet Inan（robot36）](https://github.com/xdsopl/robot36)、[J. L. Barber](http://www.barberdsp.com/downloads/Dayton%20Paper.pdf)：SSTV 模式参数与实现参考。
- [Leaflet](https://leafletjs.com)：网页地图渲染。
- [OpenStreetMap](https://www.openstreetmap.org/copyright)：ADS-B 地图的 OSM 底图与内置网页地图的免费瓦片数据（© OpenStreetMap contributors，ODbL）。
- [wiedehopf/tar1090-db](https://github.com/wiedehopf/tar1090-db)：离线机型库与航司库数据。

## 赞赏

如果本项目对你有帮助，欢迎扫码赞赏。

![PokeBox 的赞赏码](docs/img/appreciation-qr.png)
