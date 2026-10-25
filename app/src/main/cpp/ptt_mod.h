#pragma once
/**
 * 对讲发射的语音调理链（纯 DSP，不碰 JNI、不碰全局状态）。
 *
 * 单独抽出来是为了能在 PC 上验证：FM 的频偏就是"音频幅度 × 常数"，
 * 调小了接收端听不见（对讲机静噪都不开）、调大了溅到隔壁信道，
 * 靠两只耳朵在手机上试错太慢。tools/ptt_sim.cpp 直接驱动这套代码量化。
 *
 * 音频侧的顺序是固定的，改顺序等于改音色：
 *
 *   限带（高通 300Hz + 低通语音带宽）
 *     → 预加重（搁架，抬高频补偿接收端去加重）
 *     → AGC（把电平拉到用户设的目标，太小放大、太大缩小）
 *     → 软限幅（峰值收在满幅以内，绝不溢出信道）
 *
 * 全部在 48kHz 域跑；插值到 2MS/s 与 FM/AM 调制在调用方做。
 */
#include <cmath>
#include <cstdint>

namespace pttmod {

/** 不用 M_PI：它在严格 ISO 模式下不一定有定义（MSVC/MinGW 就是），自己写死更省事。 */
constexpr double kPi = 3.14159265358979323846;

/**
 * 三种模式的调制参数。数值取自各自的标准：
 * NFM  —— 12.5k 信道，Δf 2.5k，语音 300~3000，6dB/oct 预加重（转角 530Hz）
 * WFM  —— 广播，Δf 75k，音频 30~15000，50µs 预加重，含 19k 导频/38k 差信号/57k RDS
 * AM   —— 语音 300~3000，调制深度 0.9（AM 无预加重）
 *
 * preemphUs 是**预加重时间常数**，不是"加重多少 dB"：接收端的去加重是
 * 1/(1+jωτ) 的低通（τ 同值），发端用它的倒数抬高频正好抵消。
 * preemphDb 是语音高端最终的提升量，用来限制搁架的斜率上限（严格的一阶预加重
 * 在 3kHz 处要抬 15dB，抬这么多会把齿音顶进限幅）。
 */
struct Profile {
    const char* name;
    bool fm;
    double deviation;
    double lpHz;
    double hpHz;
    double preemphUs;
    double preemphDb;
    bool stereo;     // 19k 导频 + 38k DSB
    float amDepth;
};

// NFM 原来是 preemphUs = 0，等于完全不加重：接收端照样做去加重，高频被压掉
// 15dB 以上——听感就是"又小又闷，还以为没收到信号"。这里补上。
inline constexpr Profile kProfileNfm = { "NFM", true,  2500.0,  3000.0, 300.0, 300.0, 12.0, false, 0.0f };
inline constexpr Profile kProfileWfm = { "WFM", true, 75000.0, 15000.0,  30.0,  50.0, 13.6, true,  0.0f };
inline constexpr Profile kProfileAm  = { "AM",  false,      0.0,  3000.0, 300.0,   0.0,  0.0, false, 0.9f };

/** 正弦查表：19k/38k/57k 共用一个相位累加器（57k = 19k×3），省掉 2/3 的三角函数。 */
struct SinTable {
    static constexpr int N = 8192;
    float v[N];
    SinTable() {
        for (int i = 0; i < N; i++) {
            v[i] = (float)sin(2.0 * kPi * (double)i / (double)N);
        }
    }
    inline float at(double phase01) const {
        int i = (int)(phase01 * N) & (N - 1);
        return v[i];
    }
};
inline const SinTable g_sin;

/**
 * 语音预调理（48k 域，一阶足够——二阶的相位失真反而让声音发闷）。
 *
 *   band()      高通（去直流/低频嗡声）→ 低通（限带，给调制度留空间）
 *   emphasis()  预加重：一阶**搁架**，直流 0dB，高频按 6dB/oct 抬起来
 *
 * 预加重不能用 "y = x - a·x[n-1]" 那种差分式：它在直流处是 -30dB，
 * 等于把整条语音压掉二十多 dB，被 AGC 拉回来时齿音和底噪一起放大。
 * 搁架式（x + G·(x - lowpass)）低频是 0dB、只抬高频，才是能用的。
 */
struct VoiceChain {
    double hpA = 0.0, lpA = 0.0;
    double hpX1 = 0.0, hpY1 = 0.0, lpY1 = 0.0;
    double preA = 0.0, preLp = 0.0;
    double preGain = 0.0;      // 高频相对低频的提升倍数 - 1

    void setup(const Profile& p, double sr) {
        hpA = 1.0 / (1.0 + 2.0 * kPi * p.hpHz / sr);
        lpA = 1.0 - exp(-2.0 * kPi * p.lpHz / sr);
        if (p.preemphUs > 0.0) {
            // 转角 f = 1/(2πτ)：τ=300µs → 530Hz；τ=50µs → 3.2kHz
            const double fc = 1.0 / (2.0 * kPi * p.preemphUs * 1e-6);
            preA = 1.0 - exp(-2.0 * kPi * fc / sr);
            preGain = pow(10.0, p.preemphDb / 20.0) - 1.0;
        }
    }

    /** 限带：高通 + 低通。 */
    inline float band(float x0) {
        const double y1 = hpA * (hpY1 + x0 - hpX1);
        hpX1 = x0; hpY1 = y1;
        lpY1 += lpA * (y1 - lpY1);
        return (float)lpY1;
    }

    /** 预加重搁架。 */
    inline float emphasis(float x) {
        if (preGain <= 0.0) { return x; }
        preLp += preA * ((double)x - preLp);
        return (float)((double)x + preGain * ((double)x - preLp));
    }
};

/**
 * 语音自动增益（AGC）。
 *
 * 为什么必须有：FM 的频偏正比于瞬时音频幅度，而手机麦克风的原始电平完全不可控
 * （同样一句话，有的机型 -40dBFS、有的 -15dBFS）。同一个"满幅 1.0 = 2.5kHz 频偏"
 * 的映射，在不同机器上差 20dB 以上：小的那台在 NFM 上只有两三百 Hz 频偏，
 * 对讲机的静噪根本不打开；大的那台在 WFM 上直接过调制。
 *
 * 用 RMS 而不是峰值：峰值检测会跟着每个音节跳，听感是一抽一抽的。
 * 压得快（20ms）——一开口就不能过调制；放得慢（250ms）——字与字之间别把底噪抬起来。
 */
struct TxAgc {
    float gain = 1.0f;
    /** 目标 RMS（线性）。由 UI 的"发射音量"算出来。 */
    float targetRms = 0.21f;
    /** 低于这个电平认为没人说话，增益保持不动，免得把底噪吹起来。 */
    float gateRms = 1.8e-3f;        // ≈ -55 dBFS

    // 供 UI 显示：输入电平 / AGC 之后电平 / 当前增益
    float inRmsDb = -120.0f;
    float outRmsDb = -120.0f;
    float gainDb = 0.0f;

    static constexpr float kMinGain = 0.25f;    // -12 dB
    static constexpr float kMaxGain = 20.0f;    // +26 dB

    void process(float* buf, int n, double sr) {
        if (n <= 0) { return; }
        double sum = 0.0;
        for (int i = 0; i < n; i++) { sum += (double)buf[i] * (double)buf[i]; }
        const float rms = (float)sqrt(sum / (double)n) + 1e-12f;
        // 电平表用：上升即时、下落慢一点，否则每 10ms 一个数，界面上跳得没法看
        const float db = 20.0f * log10f(rms);
        inRmsDb = db > inRmsDb ? db : inRmsDb + (db - inRmsDb) * 0.08f;

        float next = gain;
        if (rms >= gateRms) {
            float want = targetRms / rms;
            if (want < kMinGain) { want = kMinGain; }
            if (want > kMaxGain) { want = kMaxGain; }
            const double t = (double)n / sr;
            const double tau = want < gain ? 0.020 : 0.250;
            const float coef = (float)(1.0 - exp(-t / tau));
            next = gain + (want - gain) * coef;
        }
        // 块内线性过渡，避免增益台阶在调制上留下"咔"声
        const float step = (next - gain) / (float)n;
        float g = gain;
        for (int i = 0; i < n; i++) {
            buf[i] *= g;
            g += step;
        }
        gain = next;
        gainDb = 20.0f * log10f(gain);
        outRmsDb = inRmsDb + gainDb;
    }
};

/**
 * 软限幅：膝点以下原样通过，以上按 tanh 收到 1.0。
 *
 * 过调制不只是"声音大"——频偏超出信道宽度会溅到隔壁信道，NFM 上尤其明显
 * （±2.5kHz 的信道塞 ±5kHz 频偏，接收端听成破音）。宁可压峰。
 */
inline float softLimit(float x) {
    constexpr float kKnee = 0.7f;
    const float a = fabsf(x);
    if (a <= kKnee) { return x; }
    const float over = (a - kKnee) / (1.0f - kKnee);
    const float y = kKnee + (1.0f - kKnee) * tanhf(over);
    return x > 0.0f ? y : -y;
}

/** 发射音量（0~100）→ AGC 目标 RMS。100% = 满频偏，峰值因数按 12dB 算。 */
inline float levelToTargetRms(int level) {
    int pct = level < 5 ? 5 : (level > 100 ? 100 : level);
    return (float)pct / 100.0f * 0.25f;
}

/**
 * 标准 CTCSS 亚音频率（EIA/TIA 38 个频点，外加关闭）。
 *
 * 这是"对讲机信号灯亮、但一点声音都没有"的头号原因：对讲机开了亚音接收，
 * 就只认带对应亚音的载波 —— 没有亚音它就一直是静音状态，灯照亮（载波检测
 * 在中频，和亚音解码是两套电路）。所以要么在对讲机上关掉亚音，要么在这里发。
 *
 * 数值是 EIA 标准频点，别按"整数"自己编：67.0/69.3/71.9 这些非整数频点
 * 是刻意的，接收机的解码器带宽只有 ±1% 左右，偏了就解不出来。
 */
inline constexpr float kCtcssHz[] = {
    0.0f,                                                            // 关闭
    67.0f,  69.3f,  71.9f,  74.4f,  77.0f,  79.7f,  82.5f,  85.4f,  88.5f,  91.5f,
    94.8f,  97.4f, 100.0f, 103.5f, 107.2f, 110.9f, 114.8f, 118.8f, 123.0f,
    127.3f, 131.8f, 136.5f, 141.3f, 146.2f, 151.4f, 156.7f, 162.2f, 167.9f,
    173.8f, 179.9f, 186.2f, 192.8f, 203.5f, 210.7f, 218.1f, 225.7f, 233.6f,
    241.8f, 250.3f
};
inline constexpr int kCtcssCount = (int)(sizeof(kCtcssHz) / sizeof(kCtcssHz[0]));

/**
 * 亚音占的频偏比例。
 *
 * 标准写的是"峰值频偏的 15%"，但那只是下限参考：不少对讲机的亚音解码器
 * （尤其是便宜的手台）实际门限在 450~500Hz 频偏，15%（2.5k 信道上 375Hz）
 * 正好卡在边缘——它认得载波、但解码器判不出亚音，于是继续静音。
 * 这里取 20%（2.5k 信道 → 500Hz），语音让出同样的比例，总和仍是满频偏。
 */
inline constexpr float kCtcssAmp = 0.20f;

/** 对讲信道宽度档位。频偏取信道的 20%，剩下的留给亚音与话音频谱。 */
struct ChannelDev {
    const char* label;
    int channelHz;
    double deviation;
};

inline constexpr ChannelDev kChannels[] = {
    { "12.5k", 12500, 2500.0 },
    { "20k",   20000, 4000.0 },
    { "25k",   25000, 5000.0 },
};
inline constexpr int kChannelCount = (int)(sizeof(kChannels) / sizeof(kChannels[0]));

}  // namespace pttmod
