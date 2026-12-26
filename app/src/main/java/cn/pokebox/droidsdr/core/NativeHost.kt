package cn.pokebox.droidsdr.core

import android.util.Log

/**
 * JNI 宿主。
 *
 * 设计要点：native 库加载失败不能导致应用启动失败，[available] 是运行时算出来的，
 * 不是编译期常量。
 *
 * native 侧（`sdr_host.cpp` + `sdr_source_*.cpp` + `radio_engine.cpp`）负责：
 * 四套设备驱动（HackRF / RSP1 / RTL-SDR / PlutoSDR）、FFT、每条 VFO 的解调链、音频混音、IQ 录制。
 * Kotlin 侧只做参数转发、手势、绘制。
 */
object SdrNative {

    private const val TAG = "SdrNative"

    /** 加载失败的原因，null 表示可用。 */
    val loadError: String?

    val available: Boolean

    init {
        var err: String? = null
        try {
            // 顺序不能反：libsdrhost 依赖 libusb-1.0 / libhackrf / libmirisdr / librtlsdr
            System.loadLibrary("usb-1.0")
            System.loadLibrary("hackrf")
            System.loadLibrary("mirisdr")
            System.loadLibrary("rtlsdr")
            System.loadLibrary("sdrhost")
        } catch (t: Throwable) {
            err = t.message ?: t.javaClass.simpleName
            Log.w(TAG, "native host unavailable: $err")
        }
        loadError = err
        available = err == null
    }

    external fun initialize(root: String, resDir: String): Boolean

    /** 编进库里的源 id 列表（`hackrf_source` / `rsp1_source` / `rtlsdr_source` / `plutosdr_source`）。 */
    external fun availableSources(): Array<String>

    /**
     * USB 设备句柄。
     *
     * Android 不允许 native 枚举 /dev/bus/usb，必须先由 Kotlin 侧
     * UsbManager.requestPermission → openDevice → getFileDescriptor，
     * 再把 fd 交给 libusb_wrap_sys_device（四套驱动各自包装）。
     *
     * 具体走哪套驱动由 VID/PID 决定（复刻版 RSP1 与正品同为 1df7:2500）。
     */
    external fun setUsbDevice(fd: Int, vid: Int, pid: Int): Boolean

    /** 选择信号源（在 [setUsbDevice] 之前调用）。参数是 [SourceKind.id]。 */
    external fun selectSource(moduleName: String): Boolean

    /** 当前打开的源 id；空串 = 没有设备。 */
    external fun currentSource(): String

    /** 当前源能不能发射。RSP1 / RTL-SDR 恒为 false；PlutoSDR 按固件 TX 设备与空闲 USB pipe 决定。 */
    external fun canTransmit(): Boolean

    /**
     * 当前设备的真实调谐范围 `[minHz, maxHz]`；源不提供时返回 null。
     * PlutoSDR：AD9363 stock 固件为 325–3800 MHz，固件改成 AD9364 后为 70–6000 MHz。
     */
    external fun sourceFreqRange(): LongArray?

    external fun start(): Boolean

    /** 只停 rx，设备句柄仍开着；要真正释放设备必须调 [release]。 */
    external fun stop()

    /**
     * 结束会话但**保留设备**：停流、拆解调链、收录制，USB 句柄不动。
     *
     * "断开设备"走这条：RSP1 复刻版在关闭句柄后重新打开时设备会停在未配置状态
     * （SET_INTERFACE 报 EPROTO / babble），只有拔插能恢复。保留句柄后，
     * 重连就是在同一设备上重新起流。
     */
    external fun stopSession()

    /** stop_rx + 关设备。退出应用、切换设备时必须调，否则下次 open 会报"设备被占用"。 */
    external fun release()

    /** 设备已被拔掉：丢弃句柄且不做任何 USB 操作（关一个死句柄会让 libusb abort）。 */
    external fun abandonDevice()

    external fun setCenterFrequency(hz: Long)
    /**
     * 设置采样率。
     *
     * @return false = 设备在改速率时失联（RSP1 起流失败 / 读线程卡死）。
     *         调用方必须丢弃当前 USB 句柄，下次连接重新 openDevice。
     */
    external fun setSampleRate(hz: Int): Boolean

    // ---------------- HackRF 的三个独立增益 ----------------
    // 与 HackRF 模块一一对应，不存在"总增益"。非 HackRF 源上是空操作。
    external fun setLnaGain(db: Int)
    external fun setVgaGain(db: Int)
    external fun setAmpEnable(on: Boolean)
    external fun setBiasTee(on: Boolean)

    // ---------------- RSP1（MSi2500 + MSi001）----------------

    /**
     * 三段增益。
     *
     * @param basebandDb 基带增益 0–59 dB（连续）
     * @param lnaReduced LNA 衰减 24 dB（射频端，直接影响灵敏度）
     * @param mixerReduced 混频器衰减 19 dB
     */
    external fun setRsp1Gain(basebandDb: Int, lnaReduced: Boolean, mixerReduced: Boolean)

    // ---------------- RTL-SDR ----------------

    /**
     * tuner 增益（0.1 dB）。驱动只有离散档位，会吸附到"最接近且不超过"的值，
     * 返回实际生效值——界面照实显示，不假装连续可调。
     */
    external fun setRtlTunerGain(tenthDb: Int): Int

    /** tuner 自动增益（R820T 内部 AGC）。 */
    external fun setRtlGainAuto(on: Boolean)

    // ---------------- PlutoSDR（ADALM-PLUTO，AD9363）----------------

    /**
     * RX 增益。
     *
     * @param db manual 模式硬件增益，-10–71 dB（驱动按频段吸附到增益表档位）
     * @param autoGain true = slow_attack（片内 AGC），false = manual
     */
    external fun setPlutoGain(db: Int, autoGain: Boolean)

    /** 抽取比（1/2/4/8/16/32/64）。返回实际生效值。 */
    external fun setDecimation(ratio: Int): Int
    /** IQ 校正（直流抑制）。 */
    external fun setIqCorrection(on: Boolean): Boolean
    /** 抽取后的有效采样率（Hz）。 */
    external fun effectiveSampleRate(): Double
    /**
     * 模拟基带滤波器带宽。传 0 = Auto（仅 HackRF 有 Auto）。
     * HackRF 走 MAX2837 的 17 档；RSP1 走 MSi001 的 8 档；RTL-SDR 无此旋钮。
     */
    external fun setBasebandFilter(hz: Int)

    // ---- FFT ----
    external fun setFftSize(n: Int): Int
    external fun setFftRate(hz: Int): Int
    /** FFT 窗：0=矩形 1=Blackman 2=Nuttall。返回实际生效值。 */
    external fun setFftWindow(w: Int): Int

    /** 当前显示窗口（仅记录；音频门控不按它判断，见 native `setViewWindow` 注释）。 */
    external fun setViewWindow(startHz: Long, endHz: Long)

    /**
     * 读一帧 FFT（dBFS）。
     * @return 写入的 bin 数；0 表示自上次读取以来没有新帧（**不是**静音）。
     */
    external fun readFft(out: FloatArray): Int

    // ---------------- IQ 录制 / 发射 ----------------

    /**
     * 播放 WAV 里的 IQ。
     *
     * HackRF 半双工（发射期间接收暂停，结束后恢复原参数）；PlutoSDR 全双工
     * （接收继续，若文件采样率与当前不同会临时统一切到文件速率再恢复）。
     *
     * @param vgaGain HackRF：TX VGA 增益 dB（0–47）；PlutoSDR：发射衰减 dB（0–89，0 最大输出）
     * @param amp     HackRF +14 dB 功放；PlutoSDR 忽略
     */
    external fun txPlay(path: String, centerHz: Long, vgaGain: Int, amp: Boolean): Boolean

    external fun txStop()

    external fun txRunning(): Boolean

    /** 发射进度 0..1。 */
    external fun txProgress(): Float

    // ---------------- 对讲（PTT）----------------

    /**
     * 开始对讲发射（HackRF 半双工先停接收；PlutoSDR 全双工保持接收）。
     *
     * @param mode 0=NFM 1=WFM 2=AM。三种模式的频偏、音频带宽、预加重、
     *             是否带 19k 立体声导频都由 native 侧的 profile 决定，
     *             调用方不需要（也不应该）自己算频偏。
     * @param level 发射音量 0~100：native 侧的 AGC 把语音拉到这个电平上，
     *              小了自动放大、大了自动缩小，100% ≈ 满频偏。
     * @param devHz 频偏（Hz），0 = 用该模式的默认值。对讲机 12.5k/20k/25k
     *              信道分别对应 2500/4000/5000。
     * @param ctcssIdx CTCSS 亚音下标（0 = 不发）。对讲机开了亚音接收时，
     *              没有亚音就一直是静音——载波灯照亮，但一点声音都没有。
     * @param testTone 发 1kHz 单音（忽略麦克风），用来判断链路通不通。
     * @param trimHz 频率微调（Hz）。HackRF 晶振误差到 430MHz 有 ±8.6kHz，
     *               比 12.5k 信道的一半还宽——偏了就是"灯亮、完全没声"。
     *               发射中还能用 pttSetTrim 继续改。
     * @param vgaGain HackRF：TX VGA dB；PlutoSDR：发射衰减 dB（0–89，0 最大输出）
     * @param amp     HackRF +14 dB 功放；PlutoSDR 忽略
     *
     * HackRF 走半双工（先停接收）；PlutoSDR 全双工：调制速率跟随当前接收采样率，
     * RX 流不中断，TX 走独立 pipe 与独立 TX_LO。
     */
    external fun pttStart(
        mode: Int,
        centerHz: Long,
        vgaGain: Int,
        amp: Boolean,
        level: Int,
        devHz: Int,
        ctcssIdx: Int,
        testTone: Boolean,
        trimHz: Int
    ): Boolean

    /** 发射中实时改频率微调（Hz），按住说话时滑滑块就能扫到正确频点。 */
    external fun pttSetTrim(hz: Int)

    /** 喂麦克风 PCM（48k 单声道，-1..1）。 */
    external fun pttPush(samples: FloatArray, count: Int)

    /**
     * 数据模式直通入队（SSTV 用）：不经过限带/预加重/AGC，只做软限幅。
     *
     * 语音链会把 SSTV 的波形改得认不出来——AGC 改幅度、削波加谐波，
     * 而 SSTV 的全部信息都在**频率**里。
     */
    external fun pttPushRaw(samples: FloatArray, count: Int)

    /** 发射队列里还没播出去的样本数。 */
    external fun pttQueued(): Int

    /**
     * 因 IQ 队列空而被补零的样本数（只增不减，调用方算差值）。
     *
     * 补零 = 这一刻没有调制信号发出去，接收端听到的就是"断一下"。
     * 实时发射时盯住它的增量，就能判断断续到底出在供数还是别处。
     */
    external fun pttZeroFilled(): Long

    /** 发射过程中改音量：AGC 在几十毫秒内跟到新目标。 */
    external fun pttSetLevel(level: Int)

    /**
     * AGC 的实时状态：[0] 麦克风原始电平 [1] AGC 之后电平（dBFS）[2] 当前增益（dB）。
     * 界面上的电平条与"AGC +12dB"就是读这个。
     */
    external fun pttStats(): FloatArray

    /** 停止发射并恢复接收。 */
    external fun pttStop()

    external fun pttActive(): Boolean

    // ---- VFO ----
    external fun vfoAdd(freqHz: Double, mode: Int, bandwidthHz: Double): Int
    external fun vfoRemove(id: Int)
    external fun vfoSetFreq(id: Int, hz: Double)
    external fun vfoSetMode(id: Int, mode: Int)
    external fun vfoSetBandwidth(id: Int, hz: Double)
    external fun vfoSetVolume(id: Int, v: Float)
    external fun vfoSetSquelch(id: Int, db: Float)
    /** 射频静噪门限（通道功率 dBFS，解调前）；<= -120 关闭。 */
    external fun vfoSetRfSquelch(id: Int, db: Float)

    /** FM IF 噪声抑制：preset 0/1/2 = NOAA APT / Voice / Narrow Band。 */
    external fun vfoSetIfNr(id: Int, on: Boolean, preset: Int)

    /** 静噪模式：0=Off / 1=Power / 2=CTCSS Mute / 3=CTCSS Decode；tone 见 CTCSS 音调表。 */
    external fun vfoSetSquelchMode(id: Int, mode: Int, tone: Int)

    /** 当前检测到的 CTCSS 音调：-1 = 无，-2 = Any，0..50 = 音调索引。 */
    external fun vfoCtcssTone(id: Int): Int
    /** 静音：只停扬声器，解调与录制照常（与静噪是两回事）。 */
    external fun vfoSetMuted(id: Int, muted: Boolean)

    /** 扬声器输出延迟（毫秒，10~20000）；只影响播放，录音仍是原速。 */
    external fun vfoSetDelay(id: Int, ms: Int)
    /** 打开/关闭该通道的音频录制抽头；rate 为录制采样率（48000 = 原样）。 */
    external fun vfoSetRecord(id: Int, on: Boolean, rate: Int)
    /** 取录制的 PCM（交错立体声 int16），返回帧数。 */
    external fun vfoRecordPull(id: Int, out: ShortArray): Int

    /**
     * 混音总线抽头（内录）：算在各通道音量/静音/独奏之后、系统音量之前，
     * 所以录到的就是送去扬声器的混音，但不受手机音量影响。
     */
    external fun setMixRecord(on: Boolean)
    /** 取混音总线的 PCM（交错立体声 int16），返回帧数。 */
    external fun mixRecordPull(out: ShortArray): Int
    /** 混音总线输出电平（dBFS）：ch 0=左 1=右。 */
    external fun mixLevel(ch: Int): Float
    /**
     * 打开/关闭该通道的 SSTV 解码抽头。
     *
     * 与录制抽头分开：一边听一边录一边解 SSTV 是正常用法，共用一个人环会互相偷样本。
     */
    external fun sstvTap(id: Int, on: Boolean)

    /** 通用抽头开关：tapId 见 [cn.pokebox.droidsdr.core.channel.ChannelHub.TapId]。 */
    external fun sstvTapOn(id: Int, tapId: Int, on: Boolean)

    /** 通用抽头取数，返回帧数。 */
    external fun tapPull(id: Int, tapId: Int, out: ShortArray): Int
    /** 取 SSTV 抽头的 PCM（交错立体声 int16，左右相同），返回帧数。 */
    external fun sstvPull(id: Int, out: ShortArray): Int
    /** 当前通道功率（dBFS），界面上显示与设门限用。 */
    external fun vfoRfLevel(id: Int): Float
    /** 通道电平：解调之后的音频电平（音量之前），静音时仍有值。 */
    external fun vfoRawLevel(id: Int): Float
    external fun vfoSetDeemp(id: Int, on: Boolean)
    /** 去加重档位：0=关 1=22µs 2=50µs 3=75µs（[DeempMode.id]）。 */
    external fun vfoSetDeempMode(id: Int, mode: Int)

    // ---- WFM 解码选项 ----
    /** 立体声解码；关掉＝强制单声道。 */
    external fun vfoSetStereo(id: Int, on: Boolean)
    /** 解调器内部 15 kHz 音频低通。 */
    external fun vfoSetLowPass(id: Int, on: Boolean)
    /** 300 Hz 高通（默认关，打开会削低音）。 */
    external fun vfoSetHighPass(id: Int, on: Boolean)
    /** RDS 解码。 */
    external fun vfoSetRds(id: Int, on: Boolean)

    // ---- NFM / AM / SSB / CW 的解调器参数 ----
    /** NFM 解调器内部低通（热改，不重建链）。 */
    external fun vfoSetNfmLowPass(id: Int, on: Boolean)
    /** AM/SSB/CW 的 AGC：attack/decay 单位为毫秒；AM 另外可选载波 AGC。 */
    /** 噪声抑制：开关 + 强度（1.5–8）。 */
    external fun vfoSetNoiseBlanker(id: Int, on: Boolean, level: Float)

    /** 调谐偏移（Hz）：硬件实际频率 = 显示频率 + offset。 */
    external fun setTuningOffset(hz: Long)
    external fun vfoSetAgc(id: Int, attackMs: Float, decayMs: Float, carrierAgc: Boolean)
    /** CW 侧音频率（Hz，250–1250）。 */
    external fun vfoSetCwTone(id: Int, hz: Float)
    /**
     * RDS 解出的内容，字段用 \u0001 分隔：
     * PS \u0001 RadioText \u0001 PI(hex) \u0001 PTY \u0001 有效位(ps|rt|pi|pty)。
     * 没开 RDS 或还没解出任何组时返回 null。
     */
    external fun vfoRdsInfo(id: Int): String?

    external fun vfoLevel(id: Int): Float

    /** 分声道电平：ch 0=左 1=右；raw=true 取音量之前的通道电平。 */
    external fun vfoChannelLevel(id: Int, ch: Int, raw: Boolean): Float

    // ---- 音频 ----
    external fun audioSampleRate(): Int

    /** 读交错立体声 int16；不足部分由 native 补零。返回实际有效帧数。 */
    external fun readAudio(out: ShortArray): Int
    external fun flushAudio()

    // ---- 录制 ----
    external fun recordStart(path: String): Boolean
    external fun recordStop()
    external fun recordedFrames(): Long

    // ---------------- ADS-B（1090 MHz）----------------

    /**
     * 打开/关闭 ADS-B 解调支路。
     *
     * 支路吃的是**未抽取的原始 IQ**（1 Mbit/s 的 PPM 抽取后每比特不足一个样本），
     * 所以与 [setDecimation] 无关。建议先把中心频率设到 1090 MHz、采样率设 2 MSPS，
     * 见 `SdrController.enterAdsbMode()`。
     */
    external fun adsbStart(): Boolean
    external fun adsbStop()
    external fun adsbActive(): Boolean

    /**
     * 取走这一批解出的报文，每行 `<hex>,<rssi×10>,<是否纠错>`。
     * 没有新报文时返回空串（不是 null）。
     */
    external fun adsbDrain(): String

    /** 解调统计 JSON（候选数/解码数/纠错数/噪声底）。 */
    external fun adsbStats(): String

    /** 运行时状态 JSON，1Hz 轮询用。 */
    external fun statusJson(): String
}
