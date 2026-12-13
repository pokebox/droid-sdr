#pragma once
/**
 * 接收引擎：把设备的 IQ 流分发给「FFT / 每个 VFO 的解调链 / 录制器」。
 *
 *   callback ──► 队列 ──► 分发线程 ──┬─► FFT 环形缓冲 ──► dB 频谱
 *                                   ├─► VFO[0] chain ──► 音频环
 *                                   ├─► VFO[1] chain ──► 音频环
 *                                   └─► 录制器（IQ WAV, cs16）
 *
 * 单条 VFO 链：
 *
 *   RxVFO(xlator → rational resampler → lowpass)
 *     → demod (FM / BroadcastFM / AM / SSB / CW / RAW)
 *     → RationalResampler(IF → 48k) → [highpass 300Hz] → deemphasis
 *     → Handler sink（电平表 / 静噪 / 音量 / 混音）
 *
 * BroadcastFM 另有一条 57 kHz 的 RDS 支路：demod.rdsOut → RDSDemod → rds::Decoder。
 * 300 Hz 高通会削掉低频，非 WFM 场景按需开启，声音会变薄。
 *
 * offset 一律以绝对频率对外，内部再算 `freq - center`，改中心频率时 VFO 不跟着漂。
 */
#include <atomic>
#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace dsp { struct complex_t; }

namespace sdr {

/** 解调模式。JNI 侧按 int 传，顺序不能改。 */
enum DemodId {
    DEMOD_NFM = 0,
    DEMOD_WFM = 1,
    DEMOD_AM = 2,
    DEMOD_DSB = 3,
    DEMOD_USB = 4,
    DEMOD_CW = 5,
    DEMOD_LSB = 6,
    DEMOD_RAW = 7,
    DEMOD_COUNT = 8
};

/** 去加重档位。 */
enum DeempModeId {
    DEEMP_NONE = 0,
    DEEMP_22US = 1,
    DEEMP_50US = 2,
    DEEMP_75US = 3,
    DEEMP_MODE_COUNT = 4
};

/**
 * IQ 通道的消费者。
 *
 * 设备线程每收一块原始 IQ 就按槽位分发给所有消费者：IQ 录制、ADS-B，
 * 以后新增（raw dump、其他解码器）只需占一个槽位，不用改设备线程。
 *
 * 回调跑在**设备线程**上，实现里不能阻塞。
 */
struct IqConsumer {
    virtual ~IqConsumer() = default;
    virtual void onIq(const float (*iq)[2], int count) = 0;
};

/** 消费者 id（与 Kotlin 侧 IqChannel.Consumer 对应）。 */
enum IqConsumerId {
    IQ_RECORD = 1,
    IQ_ADSB = 2,
    IQ_SLOT_COUNT = 4
};

struct VfoParams {
    int mode = DEMOD_NFM;
    double freqHz = 100000000.0;
    double bandwidthHz = 12500.0;
    float volume = 0.7f;
    /** 静音（只影响扬声器，不影响录制）。 */
    bool muted = false;
    /** 音频静噪门限（dBFS，解调后 RMS）。<= -120 表示关闭。 */
    float squelchDb = -120.0f;
    /**
     * 功率静噪门限。口径为 `10*log10(平均幅度)`，
     * 范围 -100..0 dB，默认 -100（等于不静音）。
     */
    float rfSquelchDb = -100.0f;
    /** FM IF 噪声抑制开关与预设（0=NOAA APT 9 / 1=Voice 15 / 2=Narrow Band 31）。 */
    bool ifNrOn = false;
    int ifNrPreset = 1;
    /** 静噪模式：0=Off、1=Power、2=CTCSS (Mute)、3=CTCSS (Decode Only)。 */
    int squelchMode = 0;
    /** CTCSS 音调：-2=Any、-1=None、0..50 为 51 个标准音调的索引（默认 0 = 67.0 Hz）。 */
    int ctcssTone = 0;
    /** 去加重档位（None / 22µs / 50µs / 75µs），仅 FM 系模式有意义。 */
    int deempMode = DEEMP_50US;
    /** 扬声器输出延迟（毫秒）：10~20000。只影响播放，录音不受影响。 */
    int delayMs = 10;
    /**
     * 噪声抑制（Noise Blanker）开关与强度。
     *
     * 接在静噪之后、解调之前，把脉冲尖峰削掉。强度是允许的瞬时/平均幅度比，
     * 越小压得越狠（1.5–8，默认 3）。
     */
    bool noiseBlanker = false;
    float noiseBlankerLevel = 3.0f;

    /**
     * AM 音频降噪强度（0 = 关，0..1 越大压得越狠）。
     *
     * 谱减针对的是短波广播那种稳态宽带底噪，只对 AM 生效：FM 的噪声是限幅后
     * 的调幅噪声、SSB 是语音，套同一套估计反而伤信号。
     */
    float amNrLevel = 0.0f;
    /**
     * AM 同步检波（锁相环恢复载波后相干解调）。
     *
     * 短波上包络检波会因为载波衰落产生对角线失真（刺耳）与忽闷忽亮；
     * 相干解调不依赖载波幅度，两者都能消掉。载波太弱时 PLL 锁不住，
     * 这时输出会变差——所以做成开关，由用户按当前传播条件决定。
     */
    bool amSync = false;
    /**
     * 降噪实现：0 = 频谱类（对所有节目安全），1 = RNNoise（语音强、音乐会变薄）。
     */
    int amNrMode = 0;

    // ---- WFM 解调选项 ----
    /** 立体声解码（关掉＝强制单声道，弱信号时更干净）。 */
    bool stereo = true;
    /** 解调器内部 15 kHz 音频低通。 */
    bool lowPass = true;
    /**
     * NFM 解调器内部低通，默认开。
     *
     * 与 [lowPass] 分开是因为两者默认值不同、语义也不同：WFM 的 15 kHz 低通是立体声
     * 解码之后的音频低通；NFM 的这个是 FM 解调器输出端的低通，关掉会把 3 kHz 以上的
     * 噪声全放出来（听起来"沙沙的更响"，但弱信号的可懂度反而可能变好）。
     */
    bool nfmLowPass = true;

    // ---- AM / SSB / CW 的 AGC ----
    /** AGC 攻击时间（毫秒），1–200，AM/USB/LSB/DSB 默认 50，CW 默认 100。 */
    float agcAttackMs = 50.0f;
    /** AGC 释放时间（毫秒），1–20，默认 5。 */
    float agcDecayMs = 5.0f;
    /** AM 载波 AGC，默认关（＝使用音频 AGC）。 */
    bool carrierAgc = false;
    /** CW 侧音频率（Hz），250–1250，默认 800。 */
    float cwToneHz = 800.0f;
    /** AF 链 300 Hz 高通。默认关闭，打开会削掉 200 Hz 以下，声音明显变薄。 */
    bool highPass = false;
    /** RDS 解码（57 kHz 副载波上的差分数据）。WFM 默认开。 */
    bool rds = true;
};

class Engine {
public:
    static Engine& get();

    bool init(const std::string& root);
    void shutdown();
    /**
     * 拆掉所有通道链（并清空列表）。
     *
     * 断开/重连时必须走这里：链是独立线程，只停喂数据的话它们还在跑，
     * 下一次 connect 再建一套就会出现"同一频率两条链同时出声"。
     */
    void removeAllVfos();

    void setSampleRate(double sr);
    void setCenter(double hz);
    /**
     * 抽取比（1/2/4/8/16/32/64）。
     *
     * 在 IQ 前端降低采样率，FFT 与所有 VFO 都改跑在 `sr / ratio` 上，
     * CPU 与每 bin 的动态范围随之变化。频谱跨度、VFO 偏移、静噪门限
     * 都按新的有效采样率重算。
     */
    void setDecimation(int ratio);
    int decimation() const { return _decimRatio.load(); }
    /**
     * IQ 校正（直流抑制）。
     *
     * 设备的 LO 泄漏在 0 Hz 是一根尖峰；打开后它从频谱和音频里一起消失。
     * 代价是 0 Hz 附近的真实信号也会被削掉（一阶高通，拐点约 50 Hz）。
     */
    void setIqCorrection(bool on);
    bool iqCorrection() const { return _iqCorrection.load(); }
    /** 抽取后的有效采样率。界面上的跨度/缩放/频点映射都要按它算。 */
    double effectiveSampleRate() const { return _effSr.load(); }
    /** 设备回调线程调用，只做转换入队，不做重活。 */
    void onIq(const int8_t* buf, int pairs);

    void start();
    void stop();
    bool running() const { return _running.load(); }

    // ---- FFT ----
    void setFftSize(int n);
    int fftSize() const { return _fftSize.load(); }
    /** 频谱刷新率（帧/秒）。它决定瀑布的时间跨度，不是性能选项。 */
    void setFftRate(int hz);
    int fftRate() const { return _fftRate.load(); }
    /**
     * FFT 窗：0=Rectangular 1=Blackman 2=Nuttall（默认 2）。
     *
     * 窗决定旁瓣高度：矩形窗频率分辨率最高但旁瓣只 -13 dB，强台旁边的弱信号会被盖住；
     * Nuttall 旁瓣 -93 dB，代价是主瓣宽一倍。
     */
    void setFftWindow(int w);
    /** 有新帧返回 bin 数，否则 0（UI 据此判断"这一帧是新的"）。 */
    int readFft(float* out, int maxLen);

    // ---- VFO ----
    int addVfo(const VfoParams& p);
    void removeVfo(int id);
    void setVfoFreq(int id, double hz);
    void setVfoMode(int id, int mode);
    void setVfoBandwidth(int id, double hz);
    void setVfoVolume(int id, float v);
    void setVfoSquelch(int id, float db);
    /** 射频静噪：解调前按通道功率门限切断信号（对讲机的静噪行为）。 */
    void setVfoRfSquelch(int id, float db);
    /** FM IF 噪声抑制：只对 NFM/WFM 生效，改完会重建该通道 IF 段。 */
    void setVfoIfNr(int id, bool on, int preset);
    /** 静噪模式与 CTCSS 音调（0=Off / 1=Power / 2=CTCSS Mute / 3=CTCSS Decode）。 */
    void setVfoSquelchMode(int id, int mode, int tone);
    /** 当前检测到的 CTCSS 音调：-2=Any、-1=无、0..50 为音调索引。 */
    int vfoCtcssTone(int id);
    /** 扬声器输出延迟（毫秒，10~20000）；<=0 表示直通。 */
    void setVfoDelay(int id, int ms);
    /** 噪声抑制开关与强度（1.5–8.0）。改完会重建该通道的 IF 段。 */
    void setVfoNoiseBlanker(int id, bool on, float level);
    /** AM 音频降噪强度（0 = 关）。变强度会重建该通道的音频段。 */
    /** mode: 0 = 频谱类（谱减/维纳），1 = RNNoise（语音） */
    void setVfoAmNr(int id, float level, int mode);

    /** AM 同步检波开关。改这个会重建整条 IF+AF 链。 */
    void setVfoAmSync(int id, bool on);

    /** 调试导出：把该通道最终音频写成 48k/16bit WAV。返回是否成功。 */
    bool startDump(int id, const char* path);
    void stopDump(int id);
    /** 静音：只停扬声器输出，解调与录制照常（与静噪是两回事）。 */
    void setVfoMuted(int id, bool muted);
    /** 打开/关闭该通道的音频录制抽头；rate 为录制采样率（48000 = 原样）。 */
    void setVfoRecord(int id, bool on, int rate);
    /** 取录制的 PCM（交错立体声 int16），返回帧数。 */
    int vfoRecordPull(int id, int16_t* out, int maxFrames);

    /**
     * 通用抽头取数：id = 通道，tapId = 消费者（1 录音 / 2 SSTV / 以后往后排）。
     *
     * 加一种新消费者只要申请一个 tapId，native 不用再改。
     */
    int tapPull(int id, int tapId, int16_t* out, int maxFrames);

    /** 打开/关闭某个通道上的指定抽头（通用版）。 */
    void setVfoTap(int id, int tapId, bool on);
    /**
     * SSTV 解码抽头。
     *
     * 与录制抽头分开是因为两者语义不同：录制是"存下来"，SSTV 是"当场解"，
     * 用户很可能一边听着一边录着，共用一个环就会互相偷样本。
     * 抽头位置在静噪之后、音量与静音之前——静音只是自己不听，解码不该跟着停。
     */
    void setVfoSstvTap(int id, bool on);
    int sstvPull(int id, int16_t* out, int maxFrames);
    /** 当前通道功率（dBFS），供界面显示与设门限。 */
    float vfoRfLevel(int id);
    /** 通道电平：解调之后的音频电平（音量之前），静音时仍有值。 */
    float vfoRawLevel(int id);
    void setVfoDeemp(int id, bool on);
    /** 去加重档位：0=None 1=22µs 2=50µs 3=75µs。 */
    void setVfoDeempMode(int id, int mode);
    /** WFM：立体声解码开关（重建该通道链）。 */
    void setVfoStereo(int id, bool on);
    /** WFM：解调器内部 15 kHz 音频低通。 */
    void setVfoLowPass(int id, bool on);
    /**
     * NFM：解调器内部低通。
     *
     * 不重建链：解调器本身就支持热改低通开关，重建反而会断音。
     */
    void setVfoNfmLowPass(int id, bool on);
    /** AM/SSB/CW：AGC 时间常数与 AM 载波 AGC（毫秒输入，内部按 IF 采样率换算）。 */
    void setVfoAgc(int id, float attackMs, float decayMs, bool carrierAgc);
    /** CW：侧音频率（Hz）。 */
    void setVfoCwTone(int id, float hz);
    /** 300 Hz 高通开关（默认关；打开会削低音）。 */
    void setVfoHighPass(int id, bool on);
    /** WFM：RDS 解码开关（重建该通道链，会建立 57 kHz 副载波支路）。 */
    void setVfoRds(int id, bool on);
    /**
     * RDS 状态，供界面显示。字段用 \u0001 分隔：
     * PS \u0001 RadioText \u0001 PI(hex) \u0001 PTY \u0001 有效位(ps|rt|pi|pty 各 1 位)
     * 未启用 RDS 或还没解出任何组时返回空串。
     */
    std::string vfoRdsInfo(int id);
    int vfoCount();
    /** 音频 RMS 电平（dBFS），供 UI 电平条与静噪指示。 */
    float vfoLevel(int id);
    /**
     * 分声道音频电平（dBFS）。[ch] 0=左 1=右；[raw] true=音量之前，false=音量之后。
     */
    float vfoChannelLevel(int id, int ch, bool raw);

    // ---- 音频 ----
    static constexpr int AUDIO_SAMPLE_RATE = 48000;
    /** 读取交错立体声 int16；不足部分补零（静音），返回实际写入的帧数。 */
    int readAudio(int16_t* out, int maxFrames);
    void flushAudio();

    // ---- 录制（IQ，cs16 WAV）----
    bool startRecord(const std::string& path);
    void stopRecord();
    bool recording() const { return _recActive.load(); }
    int64_t recordedFrames() const { return _recFrames.load(); }
    std::string recordPath();

    // ---- 总输出（混音总线）----
    /**
     * 混音总线抽头：内录"送去扬声器的内容"。
     *
     * 取数点在**各通道的音量、静音、独奏之后**，系统音量之前——所以录下来的
     * 就是调音台推出来的最终混音，但不含手机音量。开关关闭时读取路径只有一次
     * 原子读，不产生额外拷贝。
     */
    void setMixRecord(bool on);
    /** 取混音总线的 PCM（交错立体声 int16），返回帧数。 */
    int mixRecordPull(int16_t* out, int maxFrames);
    /** 混音总线输出电平（dBFS）：ch 0=左 1=右。 */
    float mixLevel(int ch);

    // ---------------------------------------------------------------- ADS-B
    /**
     * 打开/关闭 ADS-B（1090 MHz 扩展 squitter）解调支路。
     *
     * 支路吃的是**未抽取的原始 IQ**：ADS-B 是 1 Mbit/s 的 PPM，抽取到 1 MSPS 以下
     * 每比特不足一个样本，怎么插值都解不出来。所以它和 Decimation 设置无关
     * （开了抽取也不影响解码，只是白耗一点 CPU）。
     *
     * 采样率建议 2 MSPS，此时每比特正好 2 个样本。
     */
    void setAdsbEnabled(bool on);
    bool adsbEnabled() const { return _adsbOn.load(); }

    /**
     * 取走待处理报文，每行 `<hex>,<rssi 十分之一 dB>,<是否纠错>`。
     * 返回字节数；0 表示没有新报文。
     */
    int adsbDrain(std::string& out);

    /** 解调统计（JSON），界面 1 Hz 轮询用。 */
    std::string adsbStatsJson();

    /**
     * 当前显示窗口（只做记录，**不参与音频门控**）。
     *
     * 显示窗口只是裁剪范围，通道仍可能有完整解调数据；按它静音会造成
     * 移回时混音时间轴跳变。真正没数据的情况由 Kotlin 侧按硬件带宽设置 `outOfBand`。
     */
    void setViewWindow(int64_t startHz, int64_t endHz) {
        _viewStart.store(startHz);
        _viewEnd.store(endHz);
    }
    int64_t viewStart() const { return _viewStart.load(); }
    int64_t viewEnd() const { return _viewEnd.load(); }

    double center() const { return _center.load(); }
    double sampleRate() const { return _sampleRate.load(); }
    int audioUnderruns() const { return _audioUnderruns.load(); }

    /** 每条 VFO 链的尾部 sink 与它自己的音频环。 */
    struct Vfo;

private:
    Engine() = default;
    ~Engine();
    Engine(const Engine&) = delete;
    Engine& operator=(const Engine&) = delete;

    struct Impl;

    void workerLoop();
    /**
     * FFT 线程。
     *
     * 65536 点一帧要十几毫秒。放在 workerLoop 里同步算，这段时间没人抽 IQ 队列，
     * 16 MS/s 下队列（0.125 s）很快溢出——实测每秒丢 1.8 MS/s 的样本，音频断续。
     * 独立线程后 FFT 计算与取数不再互相阻塞。
     */
    void fftLoop();
    void feedVfos(const dsp::complex_t* iq, int count);
    void writeRecord(const float (*iq)[2], int count);
    void publishFft(const float* iqInterleaved, int available);

    void rebuildVfo(Vfo* v);
    /** 重算通道是否落在采样带宽内（改中心频率/采样率/带宽后都要刷）。 */
    void updateBandState(Vfo* v);

    std::atomic<bool> _inited{false};
    std::atomic<bool> _running{false};
    std::atomic<double> _center{100000000.0};
    std::atomic<double> _sampleRate{2000000.0};
    /** 抽取后的有效采样率；信号处理侧一律读它，只有录制 WAV 头写硬件率。 */
    std::atomic<double> _effSr{2000000.0};
    std::atomic<int> _decimRatio{1};
    std::atomic<bool> _iqCorrection{false};
    std::atomic<int64_t> _viewStart{0};
    std::atomic<int64_t> _viewEnd{0};
    std::atomic<int> _fftSize{4096};
    std::atomic<int> _fftRate{20};
    std::atomic<int> _fftWindow{2};

    /**
     * 喂数据与"重建/删除链"必须互斥：feedVfos 会在 stream::swap 上阻塞等待消费者，
     * 而消费者正是要被重建停掉的那条链。只用一把锁就会死锁（重建等锁 → 没人消费 → 喂不动）。
     * 所以分成两把：_feedMtx 串行化"读写数据通路"，_vfoMtx 只保护列表结构。
     */
    std::mutex _feedMtx;
    std::mutex _vfoMtx;
    /**
     * 保护"抽取 + 直流抑制"这一级：worker 线程在里面跑 process()，
     * UI 线程改抽取比/开关时拿同一把锁。两个块都由我们自己驱动（没有独立线程），
     * 只要配置变更与 process 不并发就安全。
     */
    std::mutex _preMtx;
    std::vector<std::unique_ptr<Vfo>> _vfos;

    /** IQ 消费者槽位：设备线程无锁遍历，注册/注销用原子指针。 */
    std::atomic<IqConsumer*> _iqSlots[IQ_SLOT_COUNT]{};

    /** 内置的两个 IQ 消费者。设备线程直接调它们，Kotlin 侧只负责挂/摘。 */
    struct RecordIq : IqConsumer {
        void onIq(const float (*iq)[2], int count) override;
    };
    struct AdsbIq : IqConsumer {
        void onIq(const float (*iq)[2], int count) override;
        uint32_t ticks = 0;      // 每秒打一次统计
    };
    RecordIq _recordIq;
    AdsbIq _adsbIq;
    /**
     * 音频时间轴（已播出的帧序号）。各 VFO 链是独立线程，产出节奏不同，
     * 混音必须按"累计产出帧序号"对齐，否则同频的两条通道会错位成回声。
     * 受 _vfoMtx 保护。
     */
    uint64_t _audioClock = 0;
    /** 给诊断日志用：_vfos.size() 不能在别的线程裸读（vector 可能正在扩容）。 */
    std::atomic<int> _liveVfos{0};
    int _nextVfoId = 0;

    std::mutex _fftMtx;
    std::vector<float> _fftOut;
    std::atomic<uint32_t> _fftSeq{0};
    uint32_t _fftReadSeq = 0;

    std::atomic<int> _audioUnderruns{0};

    /** ADS-B 支路开关。默认关：不是所有用户都在 1090 MHz 上。 */
    std::atomic<bool> _adsbOn{false};

    std::mutex _recMtx;
    std::atomic<bool> _recActive{false};
    std::atomic<int64_t> _recFrames{0};
    /** 混音总线输出电平（dBFS），供调音台总推子那一列显示。 */
    std::atomic<float> _mixLevelL{-140.0f};
    std::atomic<float> _mixLevelR{-140.0f};
    std::unique_ptr<Impl> _impl;
};

}  // namespace sdr
