/**
 * 接收设备的统一接口。
 *
 * 四套硬件在 USB 层完全不相干：
 *   HackRF     —— libhackrf，收发半双工，2–20 MS/s
 *   RSP1 系列   —— MSi2500 + MSi001（libmirisdr），收only，1.3–15 MS/s
 *   RTL-SDR    —— RTL2832U + R820T/E4000（librtlsdr），收only，0.9–3.2 MS/s
 *   PlutoSDR   —— ADALM-PLUTO（AD9363），libusb 直连 IIO-over-USB（iiod 文本协议），收only
 *
 * 但上层只关心这几件事：开设备、起停数据流、调频率/采样率/带宽、转增益旋钮。
 * 四条路径都在各自的回调里把样本转成 **8 bit 交错 IQ**（int8），
 * 直接喂给 sdr::Engine::onIq —— 引擎与解调链因此完全不感知硬件差异。
 */
#pragma once

/** libhackrf 的不透明句柄（hackrf.h 里的同名结构）。 */
struct hackrf_device;

namespace sdrsrc {

class Source {
public:
    virtual ~Source() = default;

    /** 与 Kotlin 侧 SourceKind.id 一致的标识。 */
    virtual const char* id() const = 0;

    /** 能不能发射。RSP1 / RTL-SDR 只有接收链路，恒为 false；Pluto 打开后按固件 TX 设备是否存在决定。 */
    virtual bool canTx() const = 0;

    /**
     * 发射能否与接收同时进行（全双工）。
     *
     * HackRF 半双工 false（发射前必须停接收）；PlutoSDR 1T1R 全双工 true，
     * 收发共用采样时钟与 USB 2.0 带宽。
     */
    virtual bool fullDuplexTx() const { return false; }

    /**
     * 发射数据拉取回调：填充最多 frames 帧交错 int8 IQ（每帧 2 字节：I, Q）。
     *
     * 返回：
     *   >0  实际填充帧数（不足 frames 的部分由源层补零）
     *   =0  暂无数据（源层补零并计入欠载）
     *   <0  发射结束（源层写完当前块后停流）
     */
    using TxPullFn = int (*)(void* ctx, int8_t* dst, int frames);

    /**
     * 启动拉流式发射（HackRF 不走这里，仍用 libhackrf 回调）。
     *
     * @param centerHz   TX LO 频率
     * @param sampleRate 发射采样率（Pluto 与 RX 共用时钟；调用方需保证整机采样率已对齐）
     * @param txGainDb   增益语义由源定义：Pluto 为衰减幅度 dB（0 最大输出，89 最小）
     * @param amp        仅 HackRF 的 +14 dB 功放；Pluto 忽略
     *
     * @return false = 发射流打不开（设备无 TX 设备 / 无空闲 USB pipe / OPEN 失败）。
     */
    virtual bool txStart(double, int, int, bool, TxPullFn, void*) { return false; }

    /** 停止发射流并回收发射线程（可重复调用）。 */
    virtual void txStop() {}

    /** 发射中实时改 TX 频率（PTT 微调滑块）。 */
    virtual void txSetFreq(double) {}

    /* ---- 生命周期 ---- */

    /**
     * 用 Java 层打开的 USB fd 取设备。
     *
     * Android 不允许 libusb 枚举 /dev/bus/usb，四条实现都靠
     * libusb_wrap_sys_device()（libhackrf 里是 hackrf_open_by_fd）绕过。
     */
    virtual bool openFd(int fd, int vid, int pid) = 0;

    /** 停流 + 关设备，把 fd 还给系统。可重复调用。 */
    virtual void close() = 0;

    /**
     * 丢弃设备句柄：不做任何 USB 操作，只释放自己的内存。
     *
     * 用于"设备已经被拔掉"——此时 fd 已失效，libusb_close 会撞已销毁的 mutex。
     * 默认实现退回 [close]（HackRF/RTL-SDR 上关闭死句柄相对安全）。
     */
    virtual void abandon() { close(); }

    /** 起数据流。引擎在此之前已经 start() —— 它是 IQ 的消费者。 */
    virtual bool start() = 0;

    /** 只停数据流，句柄仍开着（改采样率、发射前都会用到）。 */
    virtual void stop() = 0;

    /* ---- 参数 ---- */

    /** 硬件中心频率（已含调谐偏移）。 */
    virtual void setCenter(double hz) = 0;

    /**
     * 采样率。
     *
     * RSP1 / RTL-SDR 改采样率必须停流再起流（驱动要重写 ADC/基带寄存器），
     * 实现内部会自己处理；调用方只需要保证不要从 USB 回调线程里调。
     *
     * @return false = 设备已不可用（改速率时起流失败 / 读线程卡死 / 已被复位）。
     *         此时实现内部已经丢弃设备句柄，调用方**必须**放弃当前 USB 句柄，
     *         下一次连接重新 openDevice，不要再对旧 fd 做任何操作。
     */
    virtual bool setSampleRate(double hz) = 0;

    /**
     * 句柄是否仍然可用。
     *
     * RSP1 在起流失败/读线程卡死后会把句柄丢掉并置 faulted，此时任何控制传输
     * 都会打进失效的 libusb 句柄（实测 SIGSEGV 在 libusb_submit_transfer）。
     * 其它源始终为 true。
     */
    virtual bool healthy() const { return true; }

    /** 模拟基带滤波器带宽。`0` = Auto（HackRF）；RSP1 走档位表；RTL-SDR 无此旋钮。 */
    virtual void setBasebandBw(int hz) = 0;

    /**
     * 设备实际可调谐的频率范围（Hz）。
     *
     * 只有能给出确切范围的源才返回 true：PlutoSDR 从 altvoltage0 的
     * `frequency_available` 读取（AD9363 为 325–3800 MHz，固件改成 AD9364 后
     * 为 70–6000 MHz）。返回 false 时上层按全局范围处理。
     */
    virtual bool freqRange(double&, double&) const { return false; }

    /* ---- 增益 ---- */
    //
    // 各硬件的增益结构完全不同，这里按硬件分组，没实现的保持空操作。
    // 刻意不做"总增益"：合成参数会让两个入口互相覆盖，所以分开暴露。

    /** HackRF：LNA，0–40 dB 步进 8 dB。 */
    virtual void setLnaGain(int) {}

    /** HackRF：VGA（基带），0–62 dB 步进 2 dB。 */
    virtual void setVgaGain(int) {}

    /** HackRF：RF 放大器 +14 dB。 */
    virtual void setAmp(bool) {}

    /** 天线端口供电：HackRF antenna enable / RTL-SDR Blog 的 bias tee。 */
    virtual void setBiasTee(bool) {}

    /**
     * RSP1（MSi2500 + MSi001）的三段增益。
     *
     * @param basebandDb 基带增益 0–59 dB（连续）
     * @param lnaRed     0 = 不衰减，1 = -24 dB
     * @param mixerRed   0 = 不衰减，1 = -19 dB
     *
     * 三段之和就是 EEPROM 里那条 0–102 dB 的增益链；分开是因为它们对噪声系数
     * 的影响不同：LNA 在射频端（决定灵敏度），基带在 ADC 前（只影响底噪）。
     */
    virtual void setRsp1Gain(int, int, int) {}

    /** RTL-SDR：手动 tuner 增益（0.1 dB）。返回实际生效值，驱动会吸附到最近档。 */
    virtual int setRtlTunerGain(int) { return 0; }

    /** RTL-SDR：自动增益（R820T 内部 AGC）。 */
    virtual void setRtlGainAuto(bool) {}

    /**
     * PlutoSDR（AD9363）：RX 增益。
     *
     * @param db       manual 模式下的硬件增益，-10–71 dB（驱动按当前频段吸附到增益表档位）
     * @param autoGain true = slow_attack（片内 AGC），false = manual
     */
    virtual void setPlutoGain(int, bool) {}
};

Source* createHackRf();
Source* createRsp1();
Source* createRtlSdr();
Source* createPlutoSdr();

/**
 * HackRF 的 device handle。
 *
 * 只有 HackRF 源非空；sdr_host.cpp 的发射/PTT 路径要用它（hackrf_start_tx 这一组
 * 跟接收参数面无关，没必要为了拿句柄去扩接口）。其它源返回 nullptr。
 */
hackrf_device* hackrfHandle();

}  // namespace sdrsrc
