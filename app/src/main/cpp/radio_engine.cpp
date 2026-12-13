#include "radio_engine.h"

#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <thread>
#include <vector>

#include <dsp/channel/rx_vfo.h>
#include <dsp/demod/am.h>
#include <dsp/demod/broadcast_fm.h>
#include <dsp/demod/cw.h>
#include <dsp/demod/fm.h>
#include <dsp/demod/quadrature.h>
#include <dsp/demod/ssb.h>
#include <dsp/filter/deephasis.h>
#include <dsp/filter/fir.h>
#include <dsp/multirate/power_decimator.h>
#include <dsp/multirate/rational_resampler.h>
#include <dsp/correction/dc_blocker.h>
#include <dsp/noise_reduction/noise_blanker.h>
#include <dsp/noise_reduction/spectral_nr.h>
#include <dsp/noise_reduction/rnnoise_nr.h>
#include <dsp/sink/handler_sink.h>
#include <dsp/taps/high_pass.h>
#include <dsp/taps/low_pass.h>

#include "rds/rds.h"
#include "rds/rds_demod.h"
#include "adsb_demod.h"

#define TAG "sdr-engine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace sdr {
namespace {

// 点数决定"能放大到多细"：4096 点在 2 MS/s 下是 488 Hz/bin，看不出窄带载波的形状。
constexpr int MAX_FFT_SIZE = 65536;
// 不用 M_PI：MinGW 下要 _USE_MATH_DEFINES 才有，Android 有，统一自带一个更省事
constexpr double PI_D = 3.14159265358979323846;
constexpr int IQ_QUEUE_SAMPLES = 1 << 21;   // 2M 采样 ≈ 1 秒 @2MS/s
constexpr int FEED_BLOCK = 32768;           // 单次送入 VFO 链的样本上限（< stream 缓冲）
constexpr int AUDIO_RING_FRAMES = 96000;    // 2 秒 @48k

/**
 * 通道输出延迟线：把解调后的音频存起来，延迟 N 帧再吐出来。
 *
 * 只作用于**扬声器输出**——录音抽头在这之前，录到的仍是原速音频。
 * 最长 20 秒（48k × 2ch × int16 ≈ 3.8 MB/通道），所以按需分配：
 * 延迟调小时不重建，调大时才重新开一块。
 *
 * 重建会在 UI 线程做，音频线程只用 try_lock：拿不到锁就直通，
 * 宁可这一次不延迟，也不能让 sink 线程卡在锁上。
 */
struct DelayLine {
    std::vector<int16_t> buf;    // 交错立体声
    int cap = 0;                 // 容量（帧）
    int w = 0;                   // 写指针
    std::atomic<int> frames{0};  // 当前延迟帧数，0 = 直通
    std::mutex mtx;

    void setFrames(int f) {
        if (f <= 0) { frames.store(0); return; }
        // 留 100ms 余量：cap 正好等于延迟帧数时，读写指针会落在同一位置，
        // 边界判断一收紧就整段失效（表现为"拖到某个值之后延迟就没了"）
        const int need = f + Engine::AUDIO_SAMPLE_RATE / 10;   // 100ms 余量
        if (need <= cap) { frames.store(f); return; }
        std::lock_guard<std::mutex> lk(mtx);
        frames.store(0);                       // 先让音频线程走直通
        cap = need;
        buf.assign((size_t)cap * 2, 0);
        w = 0;
        frames.store(f);
    }

    /** 丢掉已缓存的历史样本（换链时用），延迟帧数设置保持不变。 */
    void flush() {
        std::lock_guard<std::mutex> lk(mtx);
        std::fill(buf.begin(), buf.end(), (int16_t)0);
        w = 0;
    }

    /** 就地延迟：读旧样本 → 输出 → 再写入新样本（两趟，避免延迟小于一块时读到刚写的数据）。 */
    void process(dsp::stereo_t* io, int count, dsp::stereo_t* scratch) {
        const int d = frames.load();
        if (d <= 0 || cap <= 0 || d > cap) { return; }
        std::unique_lock<std::mutex> lk(mtx, std::try_to_lock);
        if (!lk.owns_lock()) { return; }        // 正在重建，这次直通

        int r = (w - d + cap * 2) % cap;
        for (int i = 0; i < count; i++) {
            scratch[i].l = (float)buf[2 * r] / 32768.0f;
            scratch[i].r = (float)buf[2 * r + 1] / 32768.0f;
            r++;
            if (r >= cap) { r = 0; }
        }
        for (int i = 0; i < count; i++) {
            float l = io[i].l, rr = io[i].r;
            l = l > 1.0f ? 1.0f : (l < -1.0f ? -1.0f : l);
            rr = rr > 1.0f ? 1.0f : (rr < -1.0f ? -1.0f : rr);
            buf[2 * w] = (int16_t)lrintf(l * 32767.0f);
            buf[2 * w + 1] = (int16_t)lrintf(rr * 32767.0f);
            w++;
            if (w >= cap) { w = 0; }
        }
        for (int i = 0; i < count; i++) { io[i] = scratch[i]; }
    }
};

/**
 * 每个 VFO 一个音频环形缓冲。
 *
 * **必须覆盖写，不能累加**：累加会把环里残留的旧样本一起加进来，
 * 听感是回声、越叠越吵。多路混音在读取端按帧求和。
 */
struct AudioRing {
    std::mutex mtx;
    std::vector<int16_t> buf;
    int head = 0;
    int fill = 0;

    AudioRing() : buf((size_t)AUDIO_RING_FRAMES * 2, 0) {}

    uint64_t pushed = 0;      // 累计写入帧数，用来量"解调链产出是否跟得上实时"

    void push(const float* in, int frames) {
        if (frames <= 0) { return; }
        if (frames > AUDIO_RING_FRAMES) { frames = AUDIO_RING_FRAMES; }
        // pushed 必须与真正写进环的帧数一致：混音按 pushed 对齐，
        // 这里多算会让该通道的时间轴永久偏移
        pushed += (uint64_t)frames;
        std::lock_guard<std::mutex> lk(mtx);
        for (int i = 0; i < frames; i++) {
            float l = in[2 * i];
            float r = in[2 * i + 1];
            l = l > 1.0f ? 1.0f : (l < -1.0f ? -1.0f : l);
            r = r > 1.0f ? 1.0f : (r < -1.0f ? -1.0f : r);
            int idx = (head + i) % AUDIO_RING_FRAMES;
            buf[2 * idx] = (int16_t)lrintf(l * 32767.0f);
            buf[2 * idx + 1] = (int16_t)lrintf(r * 32767.0f);
        }
        head = (head + frames) % AUDIO_RING_FRAMES;
        fill = std::min(AUDIO_RING_FRAMES, fill + frames);
    }

    /** 直接写 stereo_t（录制抽头用）。 */
    void pushStereo(const dsp::stereo_t* in, int frames) {
        if (frames <= 0) { return; }
        if (frames > AUDIO_RING_FRAMES) { frames = AUDIO_RING_FRAMES; }
        pushed += (uint64_t)frames;
        std::lock_guard<std::mutex> lk(mtx);
        for (int i = 0; i < frames; i++) {
            float l = in[i].l;
            float r = in[i].r;
            l = l > 1.0f ? 1.0f : (l < -1.0f ? -1.0f : l);
            r = r > 1.0f ? 1.0f : (r < -1.0f ? -1.0f : r);
            int idx = (head + i) % AUDIO_RING_FRAMES;
            buf[2 * idx] = (int16_t)lrintf(l * 32767.0f);
            buf[2 * idx + 1] = (int16_t)lrintf(r * 32767.0f);
        }
        head = (head + frames) % AUDIO_RING_FRAMES;
        fill = std::min(AUDIO_RING_FRAMES, fill + frames);
    }

    void flush() {
        std::lock_guard<std::mutex> lk(mtx);
        head = 0;
        fill = 0;
        std::fill(buf.begin(), buf.end(), (int16_t)0);
    }

    /** 直接推已量化的 int16 帧（混音总线抽头用，省一次浮点转换）。 */
    void pushI16(const int16_t* in, int frames) {
        if (frames <= 0) { return; }
        if (frames > AUDIO_RING_FRAMES) { frames = AUDIO_RING_FRAMES; }
        pushed += (uint64_t)frames;
        std::lock_guard<std::mutex> lk(mtx);
        for (int i = 0; i < frames; i++) {
            int idx = (head + i) % AUDIO_RING_FRAMES;
            buf[2 * idx] = in[2 * i];
            buf[2 * idx + 1] = in[2 * i + 1];
        }
        head = (head + frames) % AUDIO_RING_FRAMES;
        fill = std::min(AUDIO_RING_FRAMES, fill + frames);
    }

    /**
     * 清空并重新对齐时间轴。
     *
     * 换解调链时必须调用：环里还压着旧链的音频（最多 0.5 s），
     * 不清的话切完模式头几帧仍然是"上一个模式的声音"，很容易被当成
     * "两个解调叠在一起"。pushed 接回当前播放位置，避免时间轴跳变。
     */
    void flushRing(uint64_t timeline) {
        std::lock_guard<std::mutex> lk(mtx);
        head = 0;
        fill = 0;
        pushed = timeline;
        std::fill(buf.begin(), buf.end(), (int16_t)0);
    }

    /** 单环读取（录制用，独立于播放混音）。 */
    int read(int16_t* out, int maxFrames) {
        if (maxFrames <= 0) { return 0; }
        std::lock_guard<std::mutex> lk(mtx);
        const int n = std::min(maxFrames, fill);
        if (n <= 0) { return 0; }
        const int base = (head - fill + AUDIO_RING_FRAMES) % AUDIO_RING_FRAMES;
        for (int i = 0; i < n; i++) {
            int idx = (base + i) % AUDIO_RING_FRAMES;
            out[2 * i] = buf[2 * idx];
            out[2 * i + 1] = buf[2 * idx + 1];
        }
        fill -= n;
        return n;
    }

    void pushSilence(int frames) {
        if (frames <= 0) { return; }
        if (frames > AUDIO_RING_FRAMES) { frames = AUDIO_RING_FRAMES; }
        pushed += (uint64_t)frames;
        std::lock_guard<std::mutex> lk(mtx);
        for (int i = 0; i < frames; i++) {
            int idx = (head + i) % AUDIO_RING_FRAMES;
            buf[2 * idx] = 0;
            buf[2 * idx + 1] = 0;
        }
        head = (head + frames) % AUDIO_RING_FRAMES;
        fill = std::min(AUDIO_RING_FRAMES, fill + frames);
    }
};

/**
 * 通用音频抽头。
 *
 * 一个环 + 开关 + 可选重采样，消费者按 id 挂/摘/取数，
 * native 只负责"往每个开着的抽头里推一份"，加新消费者不用改 Vfo 结构。
 *
 * 抽头位置固定在**静噪之后、音量与静音之前**：静音只影响扬声器，
 * 抽头拿到的永远是解调结果（所以通道静音时 SSTV 照样能解）。
 */
struct Tap {
    int id = 0;
    AudioRing ring;
    std::atomic<bool> on{false};
    /** 0 = 直接用 48 kHz；>0 = 重采样到这个采样率（录音用）。 */
    int rate = 0;
    dsp::multirate::RationalResampler<dsp::stereo_t>* resamp = nullptr;
    std::vector<dsp::stereo_t> out;
    std::mutex mtx;      // 只保护 resamp 指针的替换
};


/** int8 → float 查表。-128..127 只有 256 种取值，省掉每秒数百万次除法。 */
float kIqToFloat[256];

/** 诊断用：VFO 之前的 IQ 平均幅度（dB）。用来判断静噪电平是否被链路增益放大。 */
std::atomic<float> gPreIqLevelDb{-140.0f};

/** 环形缓冲里已用的元素数（head/tail 都取过模）。 */
inline int ringUsed(int head, int tail) {
    int used = head - tail;
    if (used < 0) { used += IQ_QUEUE_SAMPLES; }
    return used;
}

/**
 * FFT 窗：0 = Rectangular，1 = Blackman，2 = Nuttall。
 *
 * 窗决定旁瓣高度：矩形窗频率分辨率最高但旁瓣只 -13 dB，强台旁边的弱信号会被盖住；
 * Nuttall 旁瓣 -93 dB，代价是主瓣宽一倍。
 *
 * 分母用 N 而不是 N-1：差这一个 1 会让窗两端不为零，旁瓣抬起来，
 * 弱信号就被邻道泄漏盖住了。
 */
static float fftWindowValue(int kind, int i, int n) {
    const double x = 2.0 * PI_D * (double)i / (double)n;
    switch (kind) {
        case 1:
            return (float)(0.42 - 0.5 * cos(x) + 0.08 * cos(2.0 * x));
        case 2:
            return (float)(0.355768 - 0.487396 * cos(x) + 0.144232 * cos(2.0 * x)
                           - 0.012604 * cos(3.0 * x));
        default:
            return 1.0f;
    }
}

/** 迭代 radix-2 FFT。点数 256–65536，20 fps 下开销可忽略，不引 fftw。 */
class Fft {
public:
    void configure(int n, int window) {
        if (n == _n && window == _window) { return; }
        const bool sizeChanged = (n != _n);
        _n = n;
        _window = window;
        _win.resize(n);
        for (int i = 0; i < n; i++) {
            _win[i] = fftWindowValue(window, i, n);
        }
        if (!sizeChanged) { return; }
        _rev.resize(n);
        int bits = 0;
        while ((1 << bits) < n) { bits++; }
        for (int i = 0; i < n; i++) {
            int r = 0;
            for (int b = 0; b < bits; b++) {
                if (i & (1 << b)) { r |= 1 << (bits - 1 - b); }
            }
            _rev[i] = r;
        }
        _twRe.resize(n / 2);
        _twIm.resize(n / 2);
        for (int i = 0; i < n / 2; i++) {
            double a = -2.0 * PI_D * i / n;
            _twRe[i] = (float)cos(a);
            _twIm[i] = (float)sin(a);
        }
        _re.resize(n);
        _im.resize(n);
    }

    int size() const { return _n; }
    int window() const { return _window; }

    /**
     * in: n 个复数样本（按时间顺序）
     * outDb: n 个 dBFS，已做 fftshift（0 Hz 在中心）
     */
    void compute(const float* iq, float* outDb) {
        const int n = _n;
        for (int i = 0; i < n; i++) {
            int s = _rev[i];
            _re[i] = iq[2 * s] * _win[s];
            _im[i] = iq[2 * s + 1] * _win[s];
        }
        for (int len = 2; len <= n; len <<= 1) {
            int half = len >> 1;
            int step = n / len;
            for (int i = 0; i < n; i += len) {
                for (int k = 0; k < half; k++) {
                    float wr = _twRe[k * step];
                    float wi = _twIm[k * step];
                    int a = i + k;
                    int b = a + half;
                    float tr = _re[b] * wr - _im[b] * wi;
                    float ti = _re[b] * wi + _im[b] * wr;
                    _re[b] = _re[a] - tr;
                    _im[b] = _im[a] - ti;
                    _re[a] += tr;
                    _im[a] += ti;
                }
            }
        }
        // 归一化用 1/N：等效于功率谱的 |X|²/N²，满幅正弦的谱线读 -6.02 dBFS。
        // 用 2/N 会让整条曲线高出 6.02 dB，读数和其它 SDR 软件对不上。
        const float norm = 1.0f / (float)n;
        for (int i = 0; i < n; i++) {
            int s = (i + n / 2) % n;
            float mag = sqrtf(_re[s] * _re[s] + _im[s] * _im[s]) * norm;
            float db = 20.0f * log10f(mag + 1e-9f);
            outDb[i] = db < -140.0f ? -140.0f : (db > 10.0f ? 10.0f : db);
        }
    }

private:
    int _n = 0;
    int _window = 2;
    std::vector<float> _win, _twRe, _twIm, _re, _im;
    std::vector<int> _rev;
};

/**
 * 功率静噪：按通道功率门限决定整块信号放行还是置零。
 *
 *   逐样本取模 → 求平均幅度 → `10*log10(mean)` 与门限比较
 *   高于门限：整块原样输出；低于门限：整块写 0
 *
 * 接在通道滤波器之后、解调之前，按块判决，没有回差、平滑或渐变。
 * 电平口径为 `10*log10(平均幅度)`（不是 20*log10），范围 -100..0 dB。
 *
 * 判决窗口就是一次 process 的块长；块越短，临界点抖动越频繁。
 */
class PowerSquelch : public dsp::Processor<dsp::complex_t, dsp::complex_t> {
    using base_type = dsp::Processor<dsp::complex_t, dsp::complex_t>;

public:
    /** 门限取值范围：-100 dB 等于不静音，0 dB 为上限。 */
    static constexpr float MIN_LEVEL = -100.0f;
    static constexpr float MAX_LEVEL = 0.0f;

    void init(dsp::stream<dsp::complex_t>* in) { base_type::init(in); }

    void setThreshold(float db) {
        _level.store(std::max(MIN_LEVEL, std::min(MAX_LEVEL, db)));
    }

    /** 最近一块的判决电平（dB，10*log10(平均幅度)），界面直接显示它。 */
    float level() const { return _levelDb.load(std::memory_order_relaxed); }

    bool isOpen() const { return _open.load(std::memory_order_relaxed); }

    /** 开关状态变化次数，仅用于诊断临界点是否在抖。 */
    uint32_t transitions() const { return _transitions.load(std::memory_order_relaxed); }

    int run() override {
        int count = base_type::_in->read();
        if (count < 0) { return -1; }

        const dsp::complex_t* in = base_type::_in->readBuf;
        dsp::complex_t* dst = base_type::out.writeBuf;

        float sum = 0.0f;
        for (int i = 0; i < count; i++) {
            sum += sqrtf(in[i].re * in[i].re + in[i].im * in[i].im);
        }
        sum /= (float)count;
        const float db = 10.0f * log10f(sum + 1e-12f);

        // 逐块判决：不平滑、不回差、不渐变，门限附近会随块间噪声自然通断。
        _levelDb.store(db, std::memory_order_relaxed);
        const bool open = db >= _level.load(std::memory_order_relaxed);
        if (_open.exchange(open, std::memory_order_relaxed) != open) {
            _transitions.fetch_add(1, std::memory_order_relaxed);
        }

        if (open) {
            memcpy(dst, in, sizeof(dsp::complex_t) * (size_t)count);
        } else {
            memset(dst, 0, sizeof(dsp::complex_t) * (size_t)count);
        }

        base_type::_in->flush();
        if (!base_type::out.swap(count)) { return -1; }
        return count;
    }

private:
    std::atomic<float> _level{MIN_LEVEL};
    std::atomic<float> _levelDb{-140.0f};
    std::atomic<bool> _open{true};
    std::atomic<uint32_t> _transitions{0};
};

/**
 * FM IF 噪声抑制。
 *
 * 每个输入样本取最近 bins 个样本、乘 Nuttall 窗、做 FFT，只保留幅度最大的
 * 那一个 bin，其余清零后逆变换，取中心样本作为输出。效果是"每时每刻只放行
 * 最强的那根谱线"——弱信号和噪声被压掉，语音仍然连得上。
 *
 * 使用 radix-2 FFT，N 取最近的 2 的幂（预设 9/15/31/32 → 8/16/32/32），
 * 窗长与等效带宽差不到 10%。
 *
 * 只保留一个 bin 后，逆变换在 m=N/2 处就是 X[k]*(-1)^k（逆变换不归一化），
 * 因此不需要真的做 IFFT：算出 X[k] 取最大幅度再乘个符号即可。
 */
class FmIfNr : public dsp::Processor<dsp::complex_t, dsp::complex_t> {
    using base_type = dsp::Processor<dsp::complex_t, dsp::complex_t>;

public:
    void init(dsp::stream<dsp::complex_t>* in, int bins) {
        _bins = std::max(4, bins);
        _n = nextPow2(_bins);
        buildTables();
        base_type::init(in);
    }

    /** 改点数：只置标志，由处理线程在块边界重建表，避免与运算并发。 */
    void setBins(int bins) {
        if (bins != _pending.load(std::memory_order_relaxed)) {
            _pending.store(std::max(4, bins), std::memory_order_relaxed);
        }
    }

    int bins() const { return _bins; }

    int run() override {
        int count = base_type::_in->read();
        if (count < 0) { return -1; }

        const int pend = _pending.load(std::memory_order_relaxed);
        if (pend != _bins) {
            _bins = pend;
            _n = nextPow2(_bins);
            buildTables();
        }

        const dsp::complex_t* in = base_type::_in->readBuf;
        dsp::complex_t* dst = base_type::out.writeBuf;

        for (int i = 0; i < count; i++) {
            _hist[_pos] = in[i];
            if (++_pos == _n) { _pos = 0; }

            // 按时间顺序（最旧 → 最新）加窗
            int idx = _pos;
            for (int j = 0; j < _n; j++) {
                const dsp::complex_t s = _hist[idx];
                _re[j] = s.re * _win[j];
                _im[j] = s.im * _win[j];
                if (++idx == _n) { idx = 0; }
            }

            fft();

            int best = 0;
            float bestAmp = -1.0f;
            for (int k = 0; k < _n; k++) {
                const float a = _re[k] * _re[k] + _im[k] * _im[k];
                if (a > bestAmp) { bestAmp = a; best = k; }
            }

            // 逆变换取 m = N/2：e^{+j2πk(N/2)/N} = (-1)^k
            const float sign = (best & 1) ? -1.0f : 1.0f;
            dst[i].re = _re[best] * sign;
            dst[i].im = _im[best] * sign;
        }

        base_type::_in->flush();
        if (!base_type::out.swap(count)) { return -1; }
        return count;
    }

private:
    static int nextPow2(int v) {
        int n = 4;
        while (n < v && n < 256) { n <<= 1; }
        return n;
    }

    void buildTables() {
        _win.resize(_n);
        // Nuttall 窗，分母取 N-1 让两端落到 0
        const double denom = (double)std::max(1, _n - 1);
        for (int i = 0; i < _n; i++) {
            const double x = 2.0 * PI_D * (double)i / denom;
            _win[i] = (float)(0.355768 - 0.487396 * cos(x)
                              + 0.144232 * cos(2.0 * x) - 0.012604 * cos(3.0 * x));
        }

        _rev.resize(_n);
        int bits = 0;
        while ((1 << bits) < _n) { bits++; }
        for (int i = 0; i < _n; i++) {
            int r = 0;
            for (int b = 0; b < bits; b++) {
                if (i & (1 << b)) { r |= 1 << (bits - 1 - b); }
            }
            _rev[i] = r;
        }

        _twRe.resize(_n / 2);
        _twIm.resize(_n / 2);
        for (int i = 0; i < _n / 2; i++) {
            const double a = -2.0 * PI_D * (double)i / (double)_n;
            _twRe[i] = (float)cos(a);
            _twIm[i] = (float)sin(a);
        }

        _re.assign(_n, 0.0f);
        _im.assign(_n, 0.0f);
        _hist.assign(_n, dsp::complex_t{0.0f, 0.0f});
        _pos = 0;
    }

    /** 就地 radix-2 FFT，**不做归一化**（与 FFTW_FORWARD 一致）。 */
    void fft() {
        const int n = _n;
        for (int i = 0; i < n; i++) {
            const int s = _rev[i];
            if (s > i) {
                std::swap(_re[i], _re[s]);
                std::swap(_im[i], _im[s]);
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            const int half = len >> 1;
            const int step = n / len;
            for (int i = 0; i < n; i += len) {
                for (int k = 0; k < half; k++) {
                    const float wr = _twRe[k * step];
                    const float wi = _twIm[k * step];
                    const int a = i + k;
                    const int b = a + half;
                    const float tr = _re[b] * wr - _im[b] * wi;
                    const float ti = _re[b] * wi + _im[b] * wr;
                    _re[b] = _re[a] - tr;
                    _im[b] = _im[a] - ti;
                    _re[a] += tr;
                    _im[a] += ti;
                }
            }
        }
    }

    int _bins = 15;
    int _n = 16;
    int _pos = 0;
    std::atomic<int> _pending{15};
    std::vector<float> _win;
    std::vector<float> _twRe, _twIm;
    std::vector<int> _rev;
    std::vector<float> _re, _im;
    std::vector<dsp::complex_t> _hist;
};

/**
 * CTCSS 静噪：检测解调音频里的亚音频率，按"是否为要求音调"决定放行或静音。
 *
 * 1. 把音频当复数用（L=I、R=Q），正交下变频 + 抽取到 500 Hz、
 *    带宽 200 Hz、中心偏移 160.55 Hz（音调 67–254 Hz 正好落在这个窗口内）；
 * 2. 四相鉴频得到音调的瞬时频率；
 * 3. 均值 / 方差各做 0.95-0.05 递归，对方差跑 Schmitt（进 1000 / 出 1100）；
 * 4. 方差稳定且频率跳出上次的匹配区间时，二分匹配 51 个标准音调，
 *    并按「是否等于要求音调」决定是否静音；方差上升沿立刻静音并清空音调。
 *
 * `requiredTone == NONE`（仅解码）时只检测不门控；`ANY` 时任何有效音调都放行。
 */
class CtcssSquelch : public dsp::Processor<dsp::stereo_t, dsp::stereo_t> {
    using base_type = dsp::Processor<dsp::stereo_t, dsp::stereo_t>;

public:
    static constexpr int TONE_ANY = -2;
    static constexpr int TONE_NONE = -1;
    static constexpr int TONE_COUNT = 51;

    static const float* tones() {
        static const float kTones[TONE_COUNT] = {
            67.0f, 69.3f, 71.9f, 74.4f, 77.0f, 79.7f, 82.5f, 85.4f, 88.5f, 91.5f,
            94.8f, 97.4f, 100.0f, 103.5f, 107.2f, 110.9f, 114.8f, 118.8f, 123.0f, 127.3f,
            131.8f, 136.5f, 141.3f, 146.2f, 150.0f, 151.4f, 156.7f, 159.8f, 162.2f, 165.5f,
            167.9f, 171.3f, 173.8f, 177.3f, 179.9f, 183.5f, 186.2f, 189.9f, 192.8f, 196.6f,
            199.5f, 203.5f, 206.5f, 210.7f, 218.1f, 225.7f, 229.1f, 233.6f, 241.8f, 250.3f,
            254.1f
        };
        return kTones;
    }

    void init(dsp::stream<dsp::stereo_t>* in, double samplerate) {
        _samplerate = samplerate;
        ddc.init(nullptr, samplerate, 500.0, 200.0, 160.55);
        fm.init(nullptr, 1.0, 500.0);
        base_type::init(in);
    }

    void setRequiredTone(int tone) { _required.store(tone); }
    int currentTone() const { return _current.load(std::memory_order_relaxed); }
    bool isMuted() const { return _mute.load(std::memory_order_relaxed); }

    int run() override {
        int count = base_type::_in->read();
        if (count < 0) { return -1; }
        process(count, base_type::_in->readBuf, base_type::out.writeBuf);
        base_type::_in->flush();
        if (!base_type::out.swap(count)) { return -1; }
        return count;
    }

    void process(int count, const dsp::stereo_t* in, dsp::stereo_t* out) {
        if ((int)_ddcBuf.size() < count) {
            _ddcBuf.resize(count);
            _fmBuf.resize(count);
        }
        // stereo_t 的 L/R 直接当作 I/Q 送进下变频
        const int ddcOutCount = ddc.process(
                count, reinterpret_cast<const dsp::complex_t*>(in), _ddcBuf.data());
        fm.process(ddcOutCount, _ddcBuf.data(), _fmBuf.data());

        const int rtone = _required.load(std::memory_order_relaxed);
        const float* tones = CtcssSquelch::tones();

        for (int i = 0; i < ddcOutCount; i++) {
            const float val = _fmBuf[i];
            _mean = 0.95f * _mean + 0.05f * val;
            const float err = val - _mean;
            _var = 0.95f * _var + 0.05f * err * err;

            const bool nvarOk = _varOk ? (_var < 1100.0f) : (_var < 1000.0f);

            if (nvarOk && (!_varOk || _mean < _minFreq || _mean > _maxFreq)) {
                const float freq = _mean + 160.55f;
                int tone;
                if (freq < tones[0] - 2.5f || freq > tones[TONE_COUNT - 1] + 2.5f) {
                    tone = TONE_NONE;
                } else if (freq < tones[0]) {
                    tone = 0;
                } else if (freq > tones[TONE_COUNT - 1]) {
                    tone = TONE_COUNT - 1;
                } else {
                    int a = 0;
                    int b = TONE_COUNT - 1;
                    while (b - a > 1) {
                        const int c = (a + b) >> 1;
                        if (tones[c] < freq) { a = c; } else { b = c; }
                    }
                    tone = (freq - tones[a] < tones[b] - freq) ? a : b;
                }
                _current.store(tone, std::memory_order_relaxed);

                _mute.store(!(tone == rtone || (tone != TONE_NONE && rtone == TONE_ANY)),
                            std::memory_order_relaxed);

                if (tone != TONE_NONE) {
                    const float c = tones[tone];
                    const float l = (tone > 0) ? tones[tone - 1] : c - 2.5f;
                    const float r = (tone < TONE_COUNT - 1) ? tones[tone + 1] : c + 2.5f;
                    _minFreq = (l + c) / 2.0f;
                    _maxFreq = (r + c) / 2.0f;
                }
            }

            if (!nvarOk && _varOk) {
                _mute.store(true, std::memory_order_relaxed);
                _current.store(TONE_NONE, std::memory_order_relaxed);
            }
            _varOk = nvarOk;
        }

        // 仅解码模式（NONE）永不门控
        if (rtone != TONE_NONE && _mute.load(std::memory_order_relaxed)) {
            memset(out, 0, sizeof(dsp::stereo_t) * (size_t)count);
        } else {
            memcpy(out, in, sizeof(dsp::stereo_t) * (size_t)count);
        }
    }

private:
    double _samplerate = 48000.0;
    std::atomic<int> _required{TONE_ANY};
    std::atomic<int> _current{TONE_NONE};
    std::atomic<bool> _mute{true};

    float _mean = 0.0f;
    float _var = 0.0f;
    bool _varOk = false;
    float _minFreq = 0.0f;
    float _maxFreq = 0.0f;

    dsp::channel::RxVFO ddc;
    dsp::demod::Quadrature fm;
    std::vector<dsp::complex_t> _ddcBuf;
    std::vector<float> _fmBuf;
};

/**
 * 电平平滑：上升快、回落慢。
 *
 * 信号一上来立刻顶到位，消失时缓缓落回去——视觉灵敏，又不会抖成一片。
 */
static inline float smoothLevelDb(float prev, float now) {
    const float a = (now > prev) ? 0.7f : 0.12f;
    return prev + (now - prev) * a;
}

/** RAW 解调：把 IQ 原样当双声道输出（I 左 / Q 右），不做任何处理。 */
class RawDemod : public dsp::Processor<dsp::complex_t, dsp::stereo_t> {
    using base_type = dsp::Processor<dsp::complex_t, dsp::stereo_t>;

public:
    void init(dsp::stream<dsp::complex_t>* in) override { base_type::init(in); }

    int run() override {
        int count = base_type::_in->read();
        if (count < 0) { return -1; }
        for (int i = 0; i < count; i++) {
            out.writeBuf[i].l = base_type::_in->readBuf[i].re;
            out.writeBuf[i].r = base_type::_in->readBuf[i].im;
        }
        base_type::_in->flush();
        if (!out.swap(count)) { return -1; }
        return count;
    }
};

size_t wavHeader(uint8_t* h, uint32_t sampleRate, uint32_t frames, uint16_t channels) {
    const uint32_t dataBytes = frames * channels * 2;
    memcpy(h + 0, "RIFF", 4);
    uint32_t riff = 36 + dataBytes;
    memcpy(h + 4, &riff, 4);
    memcpy(h + 8, "WAVEfmt ", 8);
    uint32_t fmtSize = 16;
    memcpy(h + 16, &fmtSize, 4);
    uint16_t audioFmt = 1;   // PCM
    memcpy(h + 20, &audioFmt, 2);
    uint16_t ch = channels;
    memcpy(h + 22, &ch, 2);
    memcpy(h + 24, &sampleRate, 4);
    uint32_t byteRate = sampleRate * channels * 2;
    memcpy(h + 28, &byteRate, 4);
    uint16_t blockAlign = channels * 2;
    memcpy(h + 32, &blockAlign, 2);
    uint16_t bits = 16;
    memcpy(h + 34, &bits, 2);
    memcpy(h + 36, "data", 4);
    memcpy(h + 40, &dataBytes, 4);
    return 44;
}

/**
 * 去加重时间常数：None / 22µs / 50µs / 75µs。None 用一个极小 tau（≈直通）。
 */
constexpr double DEEMP_TAUS[DEEMP_MODE_COUNT] = { 1e-9, 22e-6, 50e-6, 75e-6 };

double deempTau(int mode) {
    if (mode < 0 || mode >= DEEMP_MODE_COUNT) { return 50e-6; }
    return DEEMP_TAUS[mode];
}

/** 各解调模式的 IF 采样率。rebuildVfo 与 setVfoBandwidth 必须用同一份，别再抄一遍。 */
double ifRateForMode(int mode) {
    switch (mode) {
        case DEMOD_WFM: return 250000.0;
        case DEMOD_AM: return 15000.0;
        case DEMOD_DSB:
        case DEMOD_USB:
        case DEMOD_LSB: return 24000.0;
        case DEMOD_CW: return 3000.0;
        case DEMOD_RAW: return 48000.0;
        default: return 50000.0;
    }
}

/**
 * 通道滤波器的实际带宽上限。
 *
 * `RxVFO` 里 `filterNeeded = (bandwidth != outSamplerate)`：带宽正好等于 IF 采样率时
 * 通道滤波器会被**整体旁路**。注意这不是 bug —— 旁路后的有效带宽就是整个 ±sr/2，
 * 与"按标称带宽建一个滤波器"是同一件事，实测频响也一致。
 *
 * 之所以还是留 2% 余量：NFM/AM/WFM 的带宽上限恰好等于各自的 IF 采样率
 * （50k / 15k / 250k），拖到最大时会切到"无滤波器"那条代码路径，此时
 * `deviation = bw/2` 与滤波器不再对应，同一档带宽在不同采样率下行为也不一致。
 * 钳一下只保留一条路径，代价是上限比标称小 2%，对听感没有影响。
 */
double channelBandwidth(double requested, double ifRate) {
    return std::min(requested, ifRate * 0.98);
}

/**
 * 用户调谐点 → `RxVFO` 的通道偏移。
 *
 * SSB 的"频率"是**载波/边带边沿**，而 `RxVFO` 的 offset 是**通带中心**：
 * USB 的通带在载波之上（中心 = 载波 + bw/2），LSB 在载波之下（中心 = 载波 - bw/2）。
 *
 * 少了这一步，SSB 会在错误的频点上取信号：拨到 7.050 MHz USB，
 * 实际解出来的是 7.0486–7.0514 那一段，听起来"能出声但人声发闷、串到邻道"。
 */
double vfoCenterOffset(const VfoParams& p, double bw, double center) {
    double off = p.freqHz - center;
    if (p.mode == DEMOD_USB) { off += bw / 2.0; }
    else if (p.mode == DEMOD_LSB) { off -= bw / 2.0; }
    return off;
}

/**
 * IF 降噪预设 → 滑窗点数。
 * 0=NOAA APT 9，1=Voice 15，2=Narrow Band 31，其它（WFM 固定）32。
 */
int ifNrBinsForPreset(int preset) {
    switch (preset) {
        case 0: return 9;
        case 2: return 31;
        case 3: return 32;
        case 1:
        default: return 15;
    }
}

}  // namespace

/** 单条 VFO 链。成员顺序即创建顺序，析构自动逆序释放。 */
struct Engine::Vfo {
    int id = 0;
    VfoParams p;

    dsp::stream<dsp::complex_t> in;

    /**
     * 通道输入投递队列。
     *
     * 采集线程只把样本 memcpy 进来就返回，不等这条链消化完。若在采集线程里直接
     * swap，多个通道会串行争用同一个线程：每喂一块都要等该通道整条链跑完，
     * 通道一多就必然出现队列长期满、整个带宽丢样本。
     *
     * 槽位满时丢最老的一块：链跟不上时宁可缺一小段，也不让采集线程停下来。
     */
    struct Feed {
        /**
         * 槽位数决定能吸收多少调度抖动，也决定投递延迟上限。
         * 4 块 × 32768 样本在 16 MS/s 下约 8 ms，够覆盖常规调度延迟。
         */
        static constexpr int SLOTS = 4;
        dsp::stream<dsp::complex_t>* in = nullptr;
        std::vector<dsp::complex_t> buf;   // SLOTS * FEED_BLOCK
        int sizes[SLOTS] = {0};
        int head = 0;
        int tail = 0;
        int count = 0;
        std::mutex mtx;
        std::condition_variable cv;
        bool quit = false;
        std::thread thread;
        std::atomic<uint64_t> overrun{0};

        void start(dsp::stream<dsp::complex_t>* s) {
            if (thread.joinable()) { return; }
            in = s;
            if (buf.empty()) {
                buf.assign((size_t)SLOTS * FEED_BLOCK, dsp::complex_t{0.0f, 0.0f});
            }
            {
                std::lock_guard<std::mutex> lk(mtx);
                quit = false;
                head = tail = count = 0;
            }
            thread = std::thread([this] { run(); });
        }

        /** 停线程。swap 可能正阻塞在等下游，靠 stopWriter 让它返回。 */
        void stop() {
            {
                std::lock_guard<std::mutex> lk(mtx);
                quit = true;
            }
            cv.notify_all();
            if (in) { in->stopWriter(); }
            if (thread.joinable()) { thread.join(); }
            if (in) { in->clearWriteStop(); }
        }

        /** 采集线程调用；n 必须 ≤ FEED_BLOCK。 */
        void push(const dsp::complex_t* src, int n) {
            if (n <= 0) { return; }
            {
                std::lock_guard<std::mutex> lk(mtx);
                if (count == SLOTS) {
                    tail = (tail + 1) % SLOTS;
                    count--;
                    overrun.fetch_add(1, std::memory_order_relaxed);
                }
                memcpy(&buf[(size_t)head * FEED_BLOCK], src, sizeof(dsp::complex_t) * (size_t)n);
                sizes[head] = n;
                head = (head + 1) % SLOTS;
                count++;
            }
            cv.notify_one();
        }

    private:
        void run() {
            while (true) {
                int n = 0;
                {
                    std::unique_lock<std::mutex> lk(mtx);
                    cv.wait(lk, [this] { return count > 0 || quit; });
                    if (count == 0) {
                        if (quit) { return; }
                        continue;
                    }
                    n = sizes[tail];
                    // 先拷进链的写缓冲再归还槽位：swap 阻塞期间采集线程还能继续写
                    memcpy(in->writeBuf, &buf[(size_t)tail * FEED_BLOCK],
                           sizeof(dsp::complex_t) * (size_t)n);
                    tail = (tail + 1) % SLOTS;
                    count--;
                }
                if (!in->swap(n)) { return; }
            }
        }
    };

    Feed feed;

    dsp::channel::RxVFO* rx = nullptr;
    PowerSquelch* squelch = nullptr;
    /** FM IF 降噪（仅 NFM/WFM 且开启时存在），接在静噪之后、解调之前。 */
    FmIfNr* fmnr = nullptr;
    /** CTCSS 静噪（静噪模式为 CTCSS 时存在），挂在解调之后、重采样之前。 */
    CtcssSquelch* ctcss = nullptr;
    /**
     * 噪声抑制：削掉脉冲尖峰。放在静噪之前——尖峰会顶开整块静噪，
     * 先削掉再判决，静噪才不会被单个脉冲打开。
     */
    dsp::noise_reduction::NoiseBlanker* blanker = nullptr;
    /**
     * AM 音频降噪，挂在重采样之后、去加重之前。其它模式为 null。
     * 用基类指针是因为有两种实现：频谱类（SpectralNr）与 RNNoise。
     */
    /**
     * 调试导出：把最终音频按 48k/16bit 立体声写成 WAV。
     * 只在诊断时打开（adbd 可读 getExternalFilesDir 下的文件）。
     */
    FILE* dumpFp = nullptr;
    int64_t dumpFrames = 0;
    std::mutex dumpMtx;

    dsp::Processor<dsp::stereo_t, dsp::stereo_t>* amnr = nullptr;
    dsp::Processor<dsp::complex_t, dsp::stereo_t>* demod = nullptr;
    // ---- RDS 支路（仅 WFM 且开启 RDS 时存在）----
    // BroadcastFM::run() 会阻塞在 rdsOut.swap() 上，所以开了 RDS 就必须有消费者，
    // 否则整条解调线程卡死（表现出来就是"声音突然没了"）。
    RDSDemod* rdsDemod = nullptr;
    dsp::sink::Handler<uint8_t>* rdsSink = nullptr;
    /** 每次重建都换一个新的解码器：换台之后不该还挂着上一个台的节目名。 */
    rds::Decoder* rdsDec = nullptr;
    /** RDS 硬判符号计数（1187.5 bit/s）。为 0 说明 57k 支路没通，不是电台不发。 */
    std::atomic<uint32_t> rdsSymbols{0};
    /** RDSDemod 输出块计数（用来区分"没有数据"和"数据里没符号"）。 */
    std::atomic<uint32_t> rdsBlocks{0};
    // ---- AF 链 ----
    dsp::multirate::RationalResampler<dsp::stereo_t>* afResamp = nullptr;
    dsp::filter::FIR<dsp::stereo_t, float>* hpf = nullptr;
    dsp::filter::Deemphasis<dsp::stereo_t>* deemp = nullptr;
    dsp::sink::Handler<dsp::stereo_t>* sink = nullptr;
    dsp::tap<float> hpfTaps;

    AudioRing audio;                 // 播放环（静音时写静音）
    DelayLine delay;                 // 扬声器输出延迟（录音不受影响）
    // 通用抽头表：录音、SSTV、以后的 FT8 之类都挂在这里
    std::vector<std::unique_ptr<Tap>> taps;
    std::mutex tapMtx;
    int nextTapId = 1;

    std::atomic<bool> muted{false};
    /** 通道中心落在采样带宽之外：混出来的只有带外噪声/混叠，不该出声。 */
    std::atomic<bool> outOfBand{false};
    std::atomic<float> rfLevelDb{-140.0f};   // 通道功率（dBFS），界面上设门限要看它
    std::atomic<float> levelDb{-140.0f};      // 输出电平（音量之后）
    std::atomic<float> rawLevelDb{-140.0f};   // 通道电平（解调后、音量前，静音时仍有值）
    /** 左右声道分开的同一组电平：调音台要分 L/R 显示，合并值看不出单边失衡。 */
    std::atomic<float> levelDbL{-140.0f};
    std::atomic<float> levelDbR{-140.0f};
    std::atomic<float> rawLevelDbL{-140.0f};
    std::atomic<float> rawLevelDbR{-140.0f};
    std::atomic<bool> sawAudio{false};
    std::atomic<bool> muteSeen{false};

    void destroy() {
        // 停止顺序有讲究：BroadcastFM 会往 rdsOut 里写，而 rdsOut **没有**注册成
        // block 的 output —— doStop() 只会 stopWriter(out)，不会碰 rdsOut。
        // 所以必须先把 rdsOut 的写端掐掉，再停解调线程；否则它永远卡在 rdsOut.swap() 上，
        // join 不返回，界面表现为"切一次模式就卡住"。
        if (demod && rdsDemod) {
            static_cast<dsp::demod::BroadcastFM*>(demod)->rdsOut.stopWriter();
        }
        if (demod) { demod->stop(); }
        if (rdsSink) { rdsSink->stop(); }
        if (rdsDemod) { rdsDemod->stop(); }
        if (sink) { sink->stop(); }
        if (deemp) { deemp->stop(); }
        if (hpf) { hpf->stop(); }
        if (afResamp) { afResamp->stop(); }
        if (ctcss) { ctcss->stop(); }
        if (fmnr) { fmnr->stop(); }

        // 释放顺序反过来：下游先删，免得它的 _in 指向已经释放的流
        if (sink) { delete sink; sink = nullptr; }
        if (rdsSink) { delete rdsSink; rdsSink = nullptr; }
        if (rdsDemod) { delete rdsDemod; rdsDemod = nullptr; }
        // 解码器必须在 rdsSink 停掉（线程已 join）之后才能删
        delete rdsDec;
        rdsDec = nullptr;
        {
            std::lock_guard<std::mutex> lk(tapMtx);
            for (auto& t : taps) {
                t->on.store(false);
                if (t->resamp) { delete t->resamp; t->resamp = nullptr; }
            }
            taps.clear();
        }

        if (deemp) { delete deemp; deemp = nullptr; }
        if (hpf) { delete hpf; hpf = nullptr; }
        if (amnr) { amnr->stop(); delete amnr; amnr = nullptr; }
        if (afResamp) { delete afResamp; afResamp = nullptr; }
        if (ctcss) { delete ctcss; ctcss = nullptr; }
        if (demod) { delete demod; demod = nullptr; }
        // 释放顺序必须从后级往前级：先删前级会留下仍在跑的后级去读已释放的流。
        if (fmnr) { fmnr->stop(); delete fmnr; fmnr = nullptr; }
        if (squelch) { squelch->stop(); delete squelch; squelch = nullptr; }
        if (blanker) { blanker->stop(); delete blanker; blanker = nullptr; }
        // 投递线程要最先停：它阻塞在 in.swap 上，得靠 stopWriter 唤醒，
        // 而 rx 一停就没人再 flush 这块，永远等不到返回。
        feed.stop();
        if (rx) { rx->stop(); delete rx; rx = nullptr; }
        dsp::taps::free(hpfTaps);
    }
};

struct Engine::Impl {
    Fft fft;
    /** ADS-B 解调支路。自带上限缓冲与报文队列，见 adsb_demod.h。 */
    AdsbDemod adsb;
    /**
     * IQ 预处理：抽取 → 直流抑制。
     *
     * 两个块都由 worker 线程直接调 `process()` 驱动，不单独起线程——
     * 只有一级链，起线程反而多一次交接和一处死锁面。
     */
    dsp::multirate::PowerDecimator<dsp::complex_t> decim;
    dsp::correction::DCBlocker<dsp::complex_t> dcBlock;
    std::vector<dsp::complex_t> preBuf;   // 抽取/去直流后的块，供 feedVfos 与 FFT 共用
    // ---- FFT 线程（worker 只负责把这一帧的样本填进 snapshot 并唤醒它）----
    std::thread fftThread;
    std::mutex fftJobMtx;
    std::condition_variable fftJobCv;
    bool fftJobPending = false;
    bool fftQuit = false;
    /** snapshot 正被 FFT 线程使用；worker 此时跳过本帧，而不是等它算完。 */
    std::atomic<bool> fftBusy{false};
    /** 因为上一帧还没算完而跳过的帧数（诊断用）。 */
    std::atomic<uint32_t> fftSkipped{0};
    int jobSize = 0;
    int jobNz = 0;
    std::vector<float> fftRing;      // 最近 fftSize 个复数，环形
    int fftWrite = 0;
    int sinceFft = 0;
    std::vector<float> snapshot;

    std::mutex qMtx;
    std::condition_variable qCv;
    std::vector<float> queue;        // 交错复数 float
    int qHead = 0;
    int qTail = 0;
    bool quit = false;
    uint64_t dropped = 0;            // 队列满丢掉的采样数
    std::thread worker;


    FILE* rec = nullptr;
    uint64_t recBytes = 0;
    std::string recPath;

    /**
     * 混音总线抽头：内录用。位置在 readAudio 把各通道相加之后，
     * 所以它拿到的是调音台推出来的最终混音（不含手机音量）。
     */
    AudioRing mixTap;
    std::atomic<bool> mixTapOn{false};

    Impl() {
        fftRing.assign((size_t)MAX_FFT_SIZE * 2, 0.0f);
        snapshot.assign((size_t)MAX_FFT_SIZE * 2, 0.0f);
        queue.assign((size_t)IQ_QUEUE_SAMPLES * 2, 0.0f);
    }
};

Engine::~Engine() { shutdown(); }

Engine& Engine::get() {
    static Engine e;
    return e;
}

bool Engine::init(const std::string&) {
    if (_inited.exchange(true)) {
        // 二次 initialize：上一次会话没走 release/shutdown 时，旧通道链还在跑
        // （只停过喂数据线程）。这里必须先拆干净，否则新连接会叠在旧链之上，
        // 表现为同一频率听到两种解调。
        LOGW("engine init: 引擎已在运行，先拆掉残留的通道链");
        removeAllVfos();
        return true;
    }
    for (int i = 0; i < 256; i++) {
        kIqToFloat[i] = (i < 128 ? (float)i : (float)(i - 256)) / 128.0f;
    }
    _impl = std::make_unique<Impl>();
    _impl->fft.configure(4096, 2);
    // 抽取器用 ratio=1 建好（等价直通），后面 setDecimation 只改比值不重建
    _impl->decim.init(nullptr, 1);
    // rate=0 → offset 恒为 0 → 直通；打开 IQ 校正时再改成 50/effSr
    _impl->dcBlock.init(nullptr, 0.0);
    _impl->preBuf.assign((size_t)FEED_BLOCK * 2, dsp::complex_t{0.0f, 0.0f});
    _fftOut.assign(MAX_FFT_SIZE, -140.0f);
    LOGI("engine init");
    return true;
}

void Engine::removeAllVfos() {
    std::lock_guard<std::mutex> feedLock(_feedMtx);
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) { v->destroy(); }
    _vfos.clear();
    _liveVfos.store(0);
    _audioClock = 0;
    LOGI("所有通道链已拆除");
}

void Engine::shutdown() {
    if (!_inited.exchange(false)) { return; }
    stop();
    stopRecord();
    removeAllVfos();
    if (_impl) {
        {
            std::lock_guard<std::mutex> lk(_impl->qMtx);
            _impl->quit = true;
        }
        _impl->qCv.notify_all();
        if (_impl->worker.joinable()) { _impl->worker.join(); }
        _impl.reset();
    }
    LOGI("engine shutdown");
}

void Engine::setSampleRate(double sr) {
    _sampleRate.store(sr);
    const double eff = sr / (double)std::max(1, _decimRatio.load());
    _effSr.store(eff);
    // ADS-B 的取样网格跟着硬件采样率走，换档必须重配（否则 spu 还是旧的，
    // 前导码窗口全部错位，一条都解不出）。
    if (_adsbOn.load() && _impl) { _impl->adsb.configure(sr); }
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (!v->rx) { continue; }
        v->rx->setInSamplerate(eff);
        // 偏移要按 SSB 语义重算（±bw/2），不能只写 freqHz - center
        const double ifRate = ifRateForMode(v->p.mode);
        const double bw = (v->p.mode == DEMOD_RAW)
                ? ifRate : channelBandwidth(v->p.bandwidthHz, ifRate);
        v->rx->setOffset(vfoCenterOffset(v->p, bw, _center.load()));
        updateBandState(v.get());
    }
    // 去直流的拐点也跟着采样率走（50 / sr）
    {
        std::lock_guard<std::mutex> pre(_preMtx);
        if (_iqCorrection.load()) { _impl->dcBlock.setRate(50.0 / eff); }
    }
}

void Engine::setDecimation(int ratio) {
    // 只接受 2 的幂，上限 64×
    int r = 1;
    while (r * 2 <= ratio && r < 64) { r *= 2; }
    if (r == _decimRatio.load()) { return; }

    const double eff = _sampleRate.load() / (double)r;
    {
        std::lock_guard<std::mutex> pre(_preMtx);
        // 没 start 过这个块，setRatio 内部的 tempStop/tempStart 是空操作；
        // 真正重要的是别和 worker 的 process() 并发。
        _impl->decim.setRatio((unsigned)r);
        if (_iqCorrection.load()) { _impl->dcBlock.setRate(50.0 / eff); }
    }
    _decimRatio.store(r);
    _effSr.store(eff);

    // 所有 VFO 的输入采样率跟着变（RxVFO 内部会重新设计它的重采样与滤波）
    {
        std::lock_guard<std::mutex> lk(_vfoMtx);
        for (auto& v : _vfos) {
            if (!v->rx) { continue; }
            v->rx->setInSamplerate(eff);
            const double ifRate = ifRateForMode(v->p.mode);
            const double bw = (v->p.mode == DEMOD_RAW)
                    ? ifRate : channelBandwidth(v->p.bandwidthHz, ifRate);
            v->rx->setOffset(vfoCenterOffset(v->p, bw, _center.load()));
        }
    }
    LOGI("decimation=%d (effective %.0f Hz)", r, eff);
}

void Engine::setIqCorrection(bool on) {
    {
        std::lock_guard<std::mutex> pre(_preMtx);
        _iqCorrection.store(on);
        // rate=0 时 DCBlocker 是数学上的直通（offset 恒为 0），不用摘出链路
        _impl->dcBlock.setRate(on ? 50.0 / _effSr.load() : 0.0);
    }
    LOGI("iq correction %s", on ? "on" : "off");
}

void Engine::updateBandState(Vfo* v) {
    if (!v) { return; }
    const double ifRate = ifRateForMode(v->p.mode);
    const double bw = (v->p.mode == DEMOD_RAW)
            ? ifRate : channelBandwidth(v->p.bandwidthHz, ifRate);
    const double half = _effSr.load() / 2.0;
    const double off = std::fabs(v->p.freqHz - _center.load());
    // 整个通道落在采样带宽之外：混频之后只剩带外噪声和混叠，不该出声。
    // 只判断到通道边缘，跨在边界上的通道仍然放行（还有一部分在带内）。
    v->outOfBand.store(off - bw / 2.0 >= half, std::memory_order_relaxed);
}

void Engine::setCenter(double hz) {
    _center.store(hz);
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (!v->rx) { continue; }
        const double ifRate = ifRateForMode(v->p.mode);
        const double bw = (v->p.mode == DEMOD_RAW)
                ? ifRate : channelBandwidth(v->p.bandwidthHz, ifRate);
        v->rx->setOffset(vfoCenterOffset(v->p, bw, hz));
        updateBandState(v.get());
    }
}

void Engine::setFftSize(int n) {
    n = std::max(256, std::min(MAX_FFT_SIZE, n));
    // 只接受 2 的幂
    int p = 256;
    while (p * 2 <= n) { p *= 2; }
    if (p == _fftSize.load()) { return; }
    /*
     * 这里**只写目标值**，不碰 Fft 内部缓冲。
     *
     * 本函数由 JNI 在 UI 线程调用，而 Fft::compute 正在 worker 线程里用同一组
     * _win/_re/_im。在这里直接 configure() 会把这些 vector 重新分配，
     * 与 compute 抢指针——点几下点数档位就可能崩或卡住。
     * 真正的重配放在 publishFft（worker）里，由它发现目标值变了再切换。
     */
    _fftSize.store(p);
}

void Engine::setFftRate(int hz) {
    _fftRate.store(std::max(2, std::min(60, hz)));
}

void Engine::setFftWindow(int w) {
    // 同上：只记目标值，重配由 worker 完成
    _fftWindow.store(std::max(0, std::min(2, w)));
}

void Engine::onIq(const int8_t* buf, int pairs) {
    if (!_impl) { return; }
    auto& q = *_impl;
    int written = 0;
    while (written < pairs) {
        int n;
        {
            std::lock_guard<std::mutex> lk(q.qMtx);
            int used = ringUsed(q.qHead, q.qTail);
            if (used >= IQ_QUEUE_SAMPLES - 1) {
                // 队列满说明下游跟不上；丢最旧的一半，保证 UI 永远看到最新频谱
                q.qTail = (q.qHead + IQ_QUEUE_SAMPLES / 2) % IQ_QUEUE_SAMPLES;
                used = IQ_QUEUE_SAMPLES / 2;
                q.dropped += (uint64_t)(IQ_QUEUE_SAMPLES / 2);
            }
            n = std::min(pairs - written, IQ_QUEUE_SAMPLES - 1 - used);
            if (n <= 0) { break; }
            for (int i = 0; i < n; i++) {
                // 索引必须**有界**：head/tail 一直自增会在 17 分钟后溢出 int，
                // 溢出后 (qHead+i)%N 变负数，写到环形缓冲之前 → SIGSEGV。
                int idx = q.qHead + i;
                if (idx >= IQ_QUEUE_SAMPLES) { idx -= IQ_QUEUE_SAMPLES; }
                const int8_t vi = buf[2 * (written + i)];
                const int8_t vq = buf[2 * (written + i) + 1];
                q.queue[2 * idx] = kIqToFloat[(uint8_t)vi];
                q.queue[2 * idx + 1] = kIqToFloat[(uint8_t)vq];
            }
            q.qHead = (q.qHead + n) % IQ_QUEUE_SAMPLES;
        }
        written += n;
    }
    if (written) { _impl->qCv.notify_one(); }
}

void Engine::start() {
    if (!_impl) { return; }
    if (_running.exchange(true)) { return; }
    _impl->quit = false;
    {
        std::lock_guard<std::mutex> lk(_impl->fftJobMtx);
        _impl->fftQuit = false;
    }
    _impl->fftThread = std::thread([this] { fftLoop(); });
    _impl->worker = std::thread([this] { workerLoop(); });
    LOGI("engine started");
}

void Engine::stop() {
    if (!_running.exchange(false)) { return; }
    if (!_impl) { return; }
    {
        std::lock_guard<std::mutex> lk(_impl->qMtx);
        _impl->quit = true;
    }
    _impl->qCv.notify_all();
    {
        std::lock_guard<std::mutex> lk(_impl->fftJobMtx);
        _impl->fftQuit = true;
    }
    _impl->fftJobCv.notify_all();
    if (_impl->worker.joinable()) { _impl->worker.join(); }
    if (_impl->fftThread.joinable()) { _impl->fftThread.join(); }
    LOGI("engine stopped");
}

void Engine::workerLoop() {
    auto& q = *_impl;
    std::vector<float> block((size_t)FEED_BLOCK * 2, 0.0f);
    while (true) {
        int n = 0;
        {
            std::unique_lock<std::mutex> lk(q.qMtx);
            q.qCv.wait_for(lk, std::chrono::milliseconds(200),
                           [&] { return ringUsed(q.qHead, q.qTail) > 0 || q.quit; });
            n = std::min(FEED_BLOCK, ringUsed(q.qHead, q.qTail));
            if (q.quit && n <= 0) { break; }
            if (n <= 0) { continue; }
            // 环形缓冲跨尾时分两段拷贝；逐样本搬在 16 MS/s 下就是 3200 万次/秒的纯开销
            const int first = std::min(n, IQ_QUEUE_SAMPLES - q.qTail);
            memcpy(&block[0], &q.queue[2 * (size_t)q.qTail], sizeof(float) * 2 * (size_t)first);
            if (n > first) {
                memcpy(&block[2 * (size_t)first], &q.queue[0],
                       sizeof(float) * 2 * (size_t)(n - first));
            }
            q.qTail = (q.qTail + n) % IQ_QUEUE_SAMPLES;
        }
        const float(*iqRaw)[2] = reinterpret_cast<const float(*)[2]>(block.data());

        // IQ 通道：原始全带宽 IQ 按槽位分发给所有消费者。
        //
        // 放在抽取之前是为了让每个消费者拿到的都是原始速率：IQ 录制才能原样发回去，
        // ADS-B 的 1 Mbit/s PPM 抽取后每比特也不足一个样本。
        // 槽位是原子指针，设备线程遍历不加锁。
        for (int k = 0; k < IQ_SLOT_COUNT; k++) {
            if (auto* c = _iqSlots[k].load(std::memory_order_acquire)) {
                c->onIq(iqRaw, n);
            }
        }

        // 抽取 → 直流抑制，之后的 FFT 与 VFO 都用有效采样率
        int dn = n;
        {
            std::lock_guard<std::mutex> lk(_preMtx);
            auto* src = reinterpret_cast<const dsp::complex_t*>(block.data());
            if (_decimRatio.load() > 1) {
                dn = q.decim.process(n, src, q.preBuf.data());
            } else {
                memcpy(q.preBuf.data(), src, sizeof(dsp::complex_t) * (size_t)n);
                dn = n;
            }
            if (_iqCorrection.load()) {
                dn = q.dcBlock.process(dn, q.preBuf.data(), q.preBuf.data());
            }
        }
        feedVfos(q.preBuf.data(), dn);
        // 只把这一帧的样本摆好并唤醒 FFT 线程；计算不在本线程做
        publishFft(reinterpret_cast<const float*>(q.preBuf.data()), dn);
    }
}

void Engine::feedVfos(const dsp::complex_t* iq, int count) {
    // 诊断：VFO 之前的平均幅度，用来和静噪电平比较，判断链路有没有额外增益。
    // 每块都算的话是 2M 次 sqrt/秒（实测量级 ~5% 单核），只为看一眼日志不值当，
    // 这里每 128 块（约 250 ms）算一次。
    static std::atomic<uint32_t> preTick{0};
    if (count > 0 && (preTick.fetch_add(1, std::memory_order_relaxed) & 127) == 0) {
        float sum = 0.0f;
        for (int i = 0; i < count; i++) {
            sum += sqrtf(iq[i].re * iq[i].re + iq[i].im * iq[i].im);
        }
        gPreIqLevelDb.store(10.0f * log10f(sum / (float)count + 1e-12f));
    }
    // _feedMtx 保证遍历期间没有 VFO 被删除或重建；结构快照用 _vfoMtx
    std::lock_guard<std::mutex> feedLock(_feedMtx);
    std::vector<Vfo*> list;
    {
        std::lock_guard<std::mutex> lk(_vfoMtx);
        list.reserve(_vfos.size());
        for (auto& v : _vfos) { list.push_back(v.get()); }
    }
    // 只投递不等待：每个通道有自己的投递线程，互相不再串行
    for (auto* v : list) {
        if (!v->sink || !v->rx) { continue; }
        int done = 0;
        while (done < count) {
            int n = std::min(FEED_BLOCK, count - done);
            v->feed.push(iq + done, n);
            done += n;
        }
    }
}

void Engine::publishFft(const float* iq, int count) {
    auto& q = *_impl;
    const int fftSize = _fftSize.load();
    // 环形写入
    for (int i = 0; i < count; i++) {
        int idx = q.fftWrite;
        q.fftRing[2 * idx] = iq[2 * i];
        q.fftRing[2 * idx + 1] = iq[2 * i + 1];
        q.fftWrite = (idx + 1) % MAX_FFT_SIZE;
    }
    q.sinceFft += count;

    // 有效采样率（抽取之后）：FFT 的 bin 宽度、每帧样本数都按它算
    const double sr = _effSr.load();
    /*
     * 取样规则：
     *   interval = round(sr / rate)        每帧间隔的样本数
     *   nz       = min(interval, fftSize)  这一帧真正取用的样本数
     *   skip     = interval - nz           丢掉的样本数
     * fftSize 大于 interval 时补零，而不是硬等满 fftSize 个样本。
     * 后者会拉长时间窗（快速变化被抹平），而且瀑布帧率会掉到 sr/fftSize。
     */
    const int interval = std::max(1, (int)std::llround(sr / (double)_fftRate.load()));
    const int nz = std::min(interval, fftSize);
    if (q.sinceFft < interval) { return; }
    q.sinceFft = 0;

    // 上一帧还在算就跳过本帧：宁可少一帧频谱，也不能把 IQ 消费线程拖住
    // （16 MS/s 下队列只有 0.125 s，拖十几毫秒就会开始丢样本）。
    if (q.fftBusy.exchange(true)) {
        q.fftSkipped.fetch_add(1);
        return;
    }

    // 取最近 nz 个样本（按时间顺序），其余补零
    const int start = (q.fftWrite - nz + MAX_FFT_SIZE) % MAX_FFT_SIZE;
    for (int i = 0; i < nz; i++) {
        int idx = (start + i) % MAX_FFT_SIZE;
        q.snapshot[2 * i] = q.fftRing[2 * idx];
        q.snapshot[2 * i + 1] = q.fftRing[2 * idx + 1];
    }
    if (nz < fftSize) {
        memset(q.snapshot.data() + 2 * nz, 0, sizeof(float) * 2 * (size_t)(fftSize - nz));
    }
    q.jobSize = fftSize;
    {
        std::lock_guard<std::mutex> lk(q.fftJobMtx);
        q.fftJobPending = true;
    }
    q.fftJobCv.notify_one();
}

void Engine::fftLoop() {
    auto& q = *_impl;
    while (true) {
        {
            std::unique_lock<std::mutex> lk(q.fftJobMtx);
            q.fftJobCv.wait(lk, [&] { return q.fftJobPending || q.fftQuit; });
            if (q.fftQuit) { break; }
            q.fftJobPending = false;
        }
        const int fftSize = q.jobSize;

        // 点数/窗的目标值变了就在这里重配——只有本线程会碰 Fft 的内部缓冲
        const int win = _fftWindow.load();
        if (q.fft.size() != fftSize || q.fft.window() != win) {
            q.fft.configure(fftSize, win);
            LOGI("fft reconfigured: size=%d window=%d", fftSize, win);
        }

        {
            std::lock_guard<std::mutex> lk(_fftMtx);
            if ((int)_fftOut.size() != fftSize) { _fftOut.assign(fftSize, -140.0f); }
            q.fft.compute(q.snapshot.data(), _fftOut.data());
            // 不做平滑：平滑属于显示选项，由界面层按开关处理；
            // 而且静噪要读原始电平，平滑会把门限反应拖慢。
            _fftSeq.fetch_add(1, std::memory_order_release);
        }
        // snapshot 现在可以交还给 worker 了
        q.fftBusy.store(false);

    // 每 2 秒打一行诊断：出问题时（没声音/卡）先看这里
    static std::atomic<int> dbg{0};
    if ((dbg.fetch_add(1) % (int)std::max(1, _fftRate.load() * 2)) == 0) {
        int used;
        uint64_t dropped;
        {
            std::lock_guard<std::mutex> ql(q.qMtx);
            used = ringUsed(q.qHead, q.qTail);
            dropped = q.dropped;
        }
        double v0freq = 0.0;
        double v0off = 0.0;
        {
            std::lock_guard<std::mutex> vl(_vfoMtx);
            if (!_vfos.empty()) {
                v0freq = _vfos[0]->p.freqHz;
                v0off = v0freq - _center.load();
            }
        }
        uint64_t aproduced = 0;
        uint32_t sqCount = 0;
        int ifnrBins = 0;
        float sqLevel = -140.0f;
        float sqThr = -100.0f;
        bool sqOpen = true;
        int afill = 0;
        int afillSpread = 0;
        {
            std::lock_guard<std::mutex> vl(_vfoMtx);
            if (!_vfos.empty()) {
                std::lock_guard<std::mutex> al(_vfos[0]->audio.mtx);
                aproduced = _vfos[0]->audio.pushed;
                afill = _vfos[0]->audio.fill;
                sqCount = _vfos[0]->squelch ? _vfos[0]->squelch->transitions() : 0;
                ifnrBins = _vfos[0]->fmnr ? _vfos[0]->fmnr->bins() : 0;
                if (_vfos[0]->squelch) {
                    sqLevel = _vfos[0]->squelch->level();
                    sqThr = _vfos[0]->p.rfSquelchDb;
                    sqOpen = _vfos[0]->squelch->isOpen();
                }
                // 逐通道打印：电平尺度出问题时，先看是哪条链、多少 dB
                for (auto& v : _vfos) {
                    LOGI("  vfo %d mode=%d bw=%.0f sqlvl=%.1f sqthr=%.1f open=%d pre=%.1f",
                         v->id, v->p.mode, v->p.bandwidthHz,
                         v->squelch ? v->squelch->level() : -140.0f,
                         v->p.rfSquelchDb,
                         (v->squelch && v->squelch->isOpen()) ? 1 : 0,
                         gPreIqLevelDb.load());
                }
                // 各链积压差：混音按帧序号对齐后它不影响相位，但能看出哪条链跟不上
                int fmin = INT_MAX;
                int fmax = 0;
                for (auto& v : _vfos) { fmin = std::min(fmin, v->audio.fill); fmax = std::max(fmax, v->audio.fill); }
                afillSpread = (fmin == INT_MAX) ? 0 : (fmax - fmin);
            }
        }
        LOGI("status: center=%.0f sr=%.0f fft=%d vfos=%d vfo0=%.0f(off %.0f) q=%d drop=%llu "
             "idle=%d afill=%d spread=%d aframes=%llu sq=%u ifnr=%d sqlvl=%.1f sqthr=%.1f sqopen=%d",
             _center.load(), _effSr.load(), fftSize, _liveVfos.load(), v0freq, v0off, used,
             (unsigned long long)dropped, _audioUnderruns.load(), afill, afillSpread,
             (unsigned long long)aproduced, sqCount, ifnrBins, sqLevel, sqThr, sqOpen ? 1 : 0);
        // 每条通道的 (模式, 带宽) 一起打出来：出"两种声音叠在一起"这类问题时，
        // 先看这里是一条通道还是两条，以及带宽是不是顶到了会旁路滤波器的值。
        {
            std::lock_guard<std::mutex> vl(_vfoMtx);
            for (auto& v : _vfos) {
                LOGI("  vfo %d: mode=%d bw=%.0f(实际%.0f) freq=%.0f st=%d lp=%d hp=%d rds=%d sym=%u blk=%u feed=%llu",
                     v->id, v->p.mode, v->p.bandwidthHz,
                     channelBandwidth(v->p.bandwidthHz, ifRateForMode(v->p.mode)), v->p.freqHz,
                     v->p.stereo ? 1 : 0, v->p.lowPass ? 1 : 0, v->p.highPass ? 1 : 0,
                     v->p.rds ? 1 : 0,
                     v->rdsSymbols.load(std::memory_order_relaxed),
                     v->rdsBlocks.load(std::memory_order_relaxed),
                     (unsigned long long)v->feed.overrun.load(std::memory_order_relaxed));
            }
        }
    }
}
}

int Engine::readFft(float* out, int maxLen) {
    if (!_impl) { return 0; }
    std::lock_guard<std::mutex> lk(_fftMtx);
    uint32_t seq = _fftSeq.load(std::memory_order_acquire);
    if (seq == _fftReadSeq) { return 0; }
    _fftReadSeq = seq;
    int n = std::min<int>(maxLen, (int)_fftOut.size());
    memcpy(out, _fftOut.data(), sizeof(float) * n);
    return n;
}

// ---------------------------------------------------------------- VFO

static void sinkHandler(dsp::stereo_t* data, int count, void* ctx);
/** RDS 符号流出口：一个 uint8 = 1 bit（差分解码之后的硬判结果）。 */
static void rdsHandler(uint8_t* data, int count, void* ctx);

int Engine::addVfo(const VfoParams& p) {
    if (!_impl) { return -1; }
    std::lock_guard<std::mutex> feedLock(_feedMtx);
    std::lock_guard<std::mutex> lk(_vfoMtx);
    auto v = std::make_unique<Vfo>();
    v->id = ++_nextVfoId;
    v->p = p;
    v->in.setBufferSize(FEED_BLOCK * 4);
    Vfo* raw = v.get();
    _vfos.push_back(std::move(v));
    rebuildVfo(raw);
    // 新链从当前时间轴起算：否则它的 pushed 从 0 开始，和老链差出几十万帧，
    // 混音对齐时会一直被当成"还没产出"
    raw->audio.pushed = _audioClock;
    _liveVfos.store((int)_vfos.size());
    LOGI("vfo %d added: %.0f Hz mode %d bw %.0f offset=%.0f",
         raw->id, p.freqHz, p.mode, p.bandwidthHz, p.freqHz - _center.load());
    return raw->id;
}

void Engine::removeVfo(int id) {
    std::unique_ptr<Vfo> dead;
    {
        std::lock_guard<std::mutex> feedLock(_feedMtx);
        std::lock_guard<std::mutex> lk(_vfoMtx);
        for (auto it = _vfos.begin(); it != _vfos.end(); ++it) {
            if ((*it)->id == id) {
                (*it)->destroy();
                dead = std::move(*it);
                _vfos.erase(it);
                _liveVfos.store((int)_vfos.size());
                break;
            }
        }
    }
    LOGI("vfo %d removed", id);
}

void Engine::rebuildVfo(Vfo* v) {
    // 关闭旧链
    v->destroy();

    const double sr = _effSr.load();
    const double center = _center.load();

    const double ifRate = ifRateForMode(v->p.mode);
    // 通道带宽必须小于 IF 采样率，否则 RxVFO 会把通道滤波器整个旁路（见 channelBandwidth）
    double bw = (v->p.mode == DEMOD_RAW) ? ifRate : channelBandwidth(v->p.bandwidthHz, ifRate);
    if (v->p.mode != DEMOD_RAW && bw < v->p.bandwidthHz - 1.0) {
        LOGW("vfo %d: 带宽 %.0f 达到该模式上限，按 %.0f 处理（避免切到 RxVFO 的无滤波器路径）",
             v->id, v->p.bandwidthHz, bw);
    }
    const double offset = vfoCenterOffset(v->p, bw, center);

    v->rx = new dsp::channel::RxVFO();
    v->rx->init(&v->in, sr, ifRate, bw, offset);

    // IF 链顺序：
    //   NoiseBlanker → PowerSquelch → FMIF 降噪 → 解调
    dsp::stream<dsp::complex_t>* ifOut = &v->rx->out;

    if (v->p.noiseBlanker) {
        // 一阶包络跟随器的系数：1/1000 样本的时间常数（50 kHz IF 下约 20 ms），
        // 够慢到不被单个脉冲带走、够快到能跟住语音包络。
        v->blanker = new dsp::noise_reduction::NoiseBlanker();
        v->blanker->init(nullptr, 0.001, (double)v->p.noiseBlankerLevel);
        v->blanker->setInput(ifOut);
        ifOut = &v->blanker->out;
    }

    v->squelch = new PowerSquelch();
    v->squelch->init(ifOut);
    // 只有 Power 模式才真正设门限；其它模式把它压到最小值，等于永远放行。
    v->squelch->setThreshold(v->p.squelchMode == 1 ? v->p.rfSquelchDb
                                                  : PowerSquelch::MIN_LEVEL);
    ifOut = &v->squelch->out;

    // IF 降噪只对 NFM/WFM 开放；NFM 用用户选的预设，其余模式固定 32 点。
    const bool ifnrAllowed = (v->p.mode == DEMOD_NFM || v->p.mode == DEMOD_WFM);
    if (ifnrAllowed && v->p.ifNrOn) {
        const int bins = (v->p.mode == DEMOD_NFM) ? ifNrBinsForPreset(v->p.ifNrPreset) : 32;
        v->fmnr = new FmIfNr();
        v->fmnr->init(ifOut, bins);
        ifOut = &v->fmnr->out;
    }

    switch (v->p.mode) {
        case DEMOD_WFM: {
            // 必须用 init() 显式传满参数，不能用构造函数：
            // BroadcastFM 的构造函数只转发前 5 个参数，rdsOut 会被丢掉，
            // 结果 RDS 支路一个样本都收不到。
            auto* bfm = new dsp::demod::BroadcastFM();
            bfm->init(nullptr, bw / 2.0, ifRate, v->p.stereo, v->p.lowPass, v->p.rds);
            v->demod = bfm;
            break;
        }
        case DEMOD_AM:
            // AM 的 AGC 三项都可调：载波/音频模式、攻击、释放。
            {
                auto* amDemod = new dsp::demod::AM<dsp::stereo_t>(
                        nullptr,
                        v->p.carrierAgc ? dsp::demod::AM<dsp::stereo_t>::AGCMode::CARRIER
                                        : dsp::demod::AM<dsp::stereo_t>::AGCMode::AUDIO,
                        bw, v->p.agcAttackMs / ifRate, v->p.agcDecayMs / ifRate,
                        100.0 / ifRate, ifRate);
                amDemod->setDetectModeInitial(
                        v->p.amSync ? dsp::demod::AM<dsp::stereo_t>::SYNC
                                    : dsp::demod::AM<dsp::stereo_t>::ENVELOPE);
                v->demod = amDemod;
            }
            break;
        case DEMOD_USB:
            v->demod = new dsp::demod::SSB<dsp::stereo_t>(
                    nullptr, dsp::demod::SSB<dsp::stereo_t>::Mode::USB, bw, ifRate,
                    v->p.agcAttackMs / ifRate, v->p.agcDecayMs / ifRate);
            break;
        case DEMOD_LSB:
            v->demod = new dsp::demod::SSB<dsp::stereo_t>(
                    nullptr, dsp::demod::SSB<dsp::stereo_t>::Mode::LSB, bw, ifRate,
                    v->p.agcAttackMs / ifRate, v->p.agcDecayMs / ifRate);
            break;
        case DEMOD_DSB:
            v->demod = new dsp::demod::SSB<dsp::stereo_t>(
                    nullptr, dsp::demod::SSB<dsp::stereo_t>::Mode::DSB, bw, ifRate,
                    v->p.agcAttackMs / ifRate, v->p.agcDecayMs / ifRate);
            break;
        case DEMOD_CW:
            v->demod = new dsp::demod::CW<dsp::stereo_t>(
                    nullptr, v->p.cwToneHz, v->p.agcAttackMs / ifRate,
                    v->p.agcDecayMs / ifRate, ifRate);
            break;
        case DEMOD_RAW: {
            auto* raw = new RawDemod();
            raw->init(nullptr);
            v->demod = raw;
            break;
        }
        default:
            // NFM：内部低通可开关，默认开。
            v->demod = new dsp::demod::FM<dsp::stereo_t>(nullptr, ifRate, bw, v->p.nfmLowPass);
            break;
    }
    v->demod->setInput(ifOut);

    // ---- RDS 支路 ----
    // 必须在 demod->start() 之前建好，并且一定要有消费者：
    // BroadcastFM::run() 结尾会 rdsOut.swap()，没人读就永远阻塞在换缓冲上。
    if (v->p.mode == DEMOD_WFM && v->p.rds) {
        auto* bfm = static_cast<dsp::demod::BroadcastFM*>(v->demod);
        v->rdsDec = new rds::Decoder();
        v->rdsSymbols.store(0);
        LOGI("vfo %d: RDS 支路已建立", v->id);
        v->rdsDemod = new RDSDemod();
        v->rdsDemod->init(&bfm->rdsOut, false);
        v->rdsSink = new dsp::sink::Handler<uint8_t>();
        v->rdsSink->init(&v->rdsDemod->out, rdsHandler, v);
        v->rdsSink->setInput(&v->rdsDemod->out);
    }

    // CTCSS 在 AF 链首位：解调之后、重采样之前。
    // CW/RAW 没有可用的音调信息，这两种模式不挂 CTCSS。
    const bool ctcssOn = (v->p.squelchMode == 2 || v->p.squelchMode == 3) &&
                         v->p.mode != DEMOD_CW && v->p.mode != DEMOD_RAW;
    if (ctcssOn) {
        v->ctcss = new CtcssSquelch();
        v->ctcss->init(nullptr, ifRate);
        v->ctcss->setInput(&v->demod->out);
        v->ctcss->setRequiredTone(v->p.squelchMode == 3 ? CtcssSquelch::TONE_NONE
                                                        : v->p.ctcssTone);
    }
    dsp::stream<dsp::stereo_t>* afSrc = v->ctcss ? &v->ctcss->out : &v->demod->out;

    v->afResamp = new dsp::multirate::RationalResampler<dsp::stereo_t>();
    v->afResamp->init(nullptr, ifRate, AUDIO_SAMPLE_RATE);
    v->afResamp->setInput(afSrc);

    // AM 音频降噪：接在重采样之后（固定 48 kHz）、高通/去加重之前。
    // 放在 48 kHz 上算是因为 STFT 的帧长按采样率定，链里只有这里是恒定速率。
    dsp::stream<dsp::stereo_t>* afPost = &v->afResamp->out;
    if (v->p.mode == DEMOD_AM && v->p.amNrLevel > 0.0f) {
        if (v->p.amNrMode == 1) {
            auto* rnn = new dsp::noise_reduction::RnnNr();
            rnn->init(nullptr, (double)AUDIO_SAMPLE_RATE, v->p.amNrLevel);
            v->amnr = rnn;
        } else {
            auto* spec = new dsp::noise_reduction::SpectralNr();
            spec->init(nullptr, (double)AUDIO_SAMPLE_RATE, v->p.amNrLevel);
            v->amnr = spec;
        }
        v->amnr->setInput(&v->afResamp->out);
        afPost = &v->amnr->out;
    }

    // 300 Hz 高通：默认关。过渡带只有 100 Hz、约 1800 抽头，
    // 对 200 Hz 以下几乎是砖墙，开着听广播只剩中高频，声音发薄。
    if (v->p.highPass) {
        v->hpfTaps = dsp::taps::highPass(300.0, 100.0, (double)AUDIO_SAMPLE_RATE);
        v->hpf = new dsp::filter::FIR<dsp::stereo_t, float>();
        v->hpf->init(nullptr, v->hpfTaps);
        v->hpf->setInput(afPost);
    }

    v->deemp = new dsp::filter::Deemphasis<dsp::stereo_t>();
    v->deemp->init(nullptr, deempTau(v->p.deempMode), (double)AUDIO_SAMPLE_RATE);
    v->deemp->setInput(v->hpf ? &v->hpf->out : afPost);

    v->sink = new dsp::sink::Handler<dsp::stereo_t>();
    v->sink->init(&v->deemp->out, sinkHandler, v);
    v->sink->setInput(&v->deemp->out);

    // 按信号流向从前级往后级启动：前级先跑，后级才有数据可读。
    v->rx->start();
    if (v->blanker) { v->blanker->start(); }
    v->squelch->start();
    if (v->fmnr) { v->fmnr->start(); }
    v->demod->start();
    if (v->ctcss) { v->ctcss->start(); }
    if (v->rdsDemod) { v->rdsDemod->start(); }
    if (v->rdsSink) { v->rdsSink->start(); }
    v->afResamp->start();
    if (v->amnr) { v->amnr->start(); }
    if (v->hpf) { v->hpf->start(); }
    v->deemp->start();
    v->sink->start();

    // 新链从"当前播放位置"重新起算：环里旧模式的残留必须丢掉，
    // 否则切完模式还能听到上一段（最多 0.5 s），像是两条链在同时出声。
    v->audio.flushRing(_audioClock);
    v->delay.flush();

    // 链全部启动后再开投递线程：它往 in 里写，需要下游已经有人读
    v->feed.start(&v->in);
    updateBandState(v);
}

void Engine::setVfoFreq(int id, double hz) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        v->p.freqHz = hz;
        if (v->rx) {
            const double ifRate = ifRateForMode(v->p.mode);
            const double bw = (v->p.mode == DEMOD_RAW)
                    ? ifRate : channelBandwidth(v->p.bandwidthHz, ifRate);
            v->rx->setOffset(vfoCenterOffset(v->p, bw, _center.load()));
            updateBandState(v.get());
        }
        return;
    }
}

void Engine::setVfoMode(int id, int mode) {
    std::lock_guard<std::mutex> feedLock(_feedMtx);
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        if (v->p.mode == mode) { return; }
        v->p.mode = mode;
        // 换解调类型必须重建链：滤波器抽头与解调器实例都变了
        rebuildVfo(v.get());
        return;
    }
}

void Engine::setVfoBandwidth(int id, double hz) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        v->p.bandwidthHz = hz;
        // RxVFO 的通带与 demod 的带宽必须同步，否则滤波器通带和检波器对不上。
        // 两者都要用**钳过**的带宽，免得带宽正好等于 IF 采样率时切到 RxVFO 的无滤波器路径。
        const double ifRate = ifRateForMode(v->p.mode);
        const double bw = (v->p.mode == DEMOD_RAW) ? ifRate : channelBandwidth(hz, ifRate);
        if (v->rx) {
            v->rx->setBandwidth(bw);
            // SSB 的通带中心随带宽移动（载波固定在参考点上），带宽改了必须重算偏移，
            // 否则会出现"调宽带之后声音跑偏"——听感像频率被拖走了几百 Hz。
            v->rx->setOffset(vfoCenterOffset(v->p, bw, _center.load()));
        }
        switch (v->p.mode) {
            case DEMOD_NFM: if (auto* d = dynamic_cast<dsp::demod::FM<dsp::stereo_t>*>(v->demod)) { d->setBandwidth(bw); } break;
            case DEMOD_WFM: if (auto* d = dynamic_cast<dsp::demod::BroadcastFM*>(v->demod)) { d->setDeviation(bw / 2.0); } break;
            case DEMOD_AM: if (auto* d = dynamic_cast<dsp::demod::AM<dsp::stereo_t>*>(v->demod)) { d->setBandwidth(bw); } break;
            case DEMOD_USB: if (auto* d = dynamic_cast<dsp::demod::SSB<dsp::stereo_t>*>(v->demod)) { d->setBandwidth(bw); } break;
            case DEMOD_LSB: if (auto* d = dynamic_cast<dsp::demod::SSB<dsp::stereo_t>*>(v->demod)) { d->setBandwidth(bw); } break;
            case DEMOD_DSB: if (auto* d = dynamic_cast<dsp::demod::SSB<dsp::stereo_t>*>(v->demod)) { d->setBandwidth(bw); } break;
            default: break;
        }
        updateBandState(v.get());
        return;
    }
}

void Engine::setVfoVolume(int id, float vol) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id == id) { v->p.volume = std::max(0.0f, std::min(1.0f, vol)); }
    }
}

void Engine::setVfoSquelch(int id, float db) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id == id) { v->p.squelchDb = db; }
    }
}

void Engine::setVfoMuted(int id, bool muted) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        v->muted.store(muted);
        if (muted) {
            // 丢掉这个通道已经缓冲的音频：否则按下静音后还要把环里积压的
            // 最多半秒放完才安静，用户会以为"静音没生效"。
            // pushed 对齐到当前时间轴，之后照常推进，和其它通道不错位。
            std::lock_guard<std::mutex> al(v->audio.mtx);
            v->audio.fill = 0;
            v->audio.pushed = _audioClock;
        }
        return;
    }
}

namespace {
/** 抽头 id 约定：1 = 录音，2 = SSTV。以后新增消费者往后排。 */
constexpr int TAP_RECORD = 1;
constexpr int TAP_SSTV = 2;
}

void Engine::setVfoRecord(int id, bool on, int rate) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        std::lock_guard<std::mutex> tl(v->tapMtx);
        auto findTap = [&](int tapId) -> Tap* {
            for (auto& t : v->taps) { if (t->id == tapId) { return t.get(); } }
            return nullptr;
        };
        auto ensureTap = [&](int tapId, int r) -> Tap* {
            if (Tap* t = findTap(tapId)) { return t; }
            auto up = std::make_unique<Tap>();
            up->id = tapId; up->rate = r;
            Tap* t = up.get();
            v->taps.push_back(std::move(up));
            return t;
        };
        Tap* t = ensureTap(TAP_RECORD, rate);
        std::lock_guard<std::mutex> rl(t->mtx);
        t->on.store(false);
        if (t->resamp) { delete t->resamp; t->resamp = nullptr; }
        t->rate = rate > 0 ? rate : 48000;
        if (on && t->rate != AUDIO_SAMPLE_RATE) {
            auto* rs = new dsp::multirate::RationalResampler<dsp::stereo_t>();
            rs->init(nullptr, (double)AUDIO_SAMPLE_RATE, (double)t->rate);
            rs->out.free();     // 只借用 process()，不参与流式调度
            t->resamp = rs;
        }
        t->out.assign(STREAM_BUFFER_SIZE, dsp::stereo_t{0.0f, 0.0f});
        t->ring.flush();
        t->on.store(on);
        LOGI("vfo %d 录制抽头 %s（%d Hz）", id, on ? "打开" : "关闭", t->rate);
        return;
    }
}

void Engine::setVfoTap(int id, int tapId, bool on) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        std::lock_guard<std::mutex> tl(v->tapMtx);
        auto findTap = [&](int wanted) -> Tap* {
            for (auto& t : v->taps) { if (t->id == wanted) { return t.get(); } }
            return nullptr;
        };
        Tap* t = findTap(tapId);
        if (!t) {
            if (!on) { return; }
            auto up = std::make_unique<Tap>();
            up->id = tapId;
            up->rate = AUDIO_SAMPLE_RATE;
            t = up.get();
            v->taps.push_back(std::move(up));
        }
        t->ring.flush();
        t->on.store(on);
        LOGI("vfo %d 抽头 %d %s", id, tapId, on ? "打开" : "关闭");
        return;
    }
}

void Engine::setVfoSstvTap(int id, bool on) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        std::lock_guard<std::mutex> tl(v->tapMtx);
        auto findTap = [&](int tapId) -> Tap* {
            for (auto& t : v->taps) { if (t->id == tapId) { return t.get(); } }
            return nullptr;
        };
        Tap* t = findTap(TAP_SSTV);
        if (!t) {
            auto up = std::make_unique<Tap>();
            up->id = TAP_SSTV; up->rate = AUDIO_SAMPLE_RATE;
            t = up.get();
            v->taps.push_back(std::move(up));
        }
        t->ring.flush();
        t->on.store(on);
        LOGI("vfo %d SSTV 抽头 %s", id, on ? "打开" : "关闭");
        return;
    }
}

int Engine::tapPull(int id, int tapId, int16_t* out, int maxFrames) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id == id) {
            std::lock_guard<std::mutex> tl(v->tapMtx);
            for (auto& t : v->taps) {
                if (t->id == tapId) { return t->ring.read(out, maxFrames); }
            }
            return 0;
        }
    }
    return 0;
}

int Engine::sstvPull(int id, int16_t* out, int maxFrames) {
    return tapPull(id, TAP_SSTV, out, maxFrames);
}

int Engine::vfoRecordPull(int id, int16_t* out, int maxFrames) {
    return tapPull(id, TAP_RECORD, out, maxFrames);
}

void Engine::setVfoNoiseBlanker(int id, bool on, float level) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        const bool changed = (v->p.noiseBlanker != on);
        v->p.noiseBlanker = on;
        v->p.noiseBlankerLevel = std::max(1.5f, std::min(8.0f, level));
        if (changed) {
            // 开关改变了链的拓扑，必须重建（强度只是参数，重建也没多少钱，一并重建）
            rebuildVfo(v.get());
        }
        return;
    }
}

void Engine::setVfoAmNr(int id, float level, int mode) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        const float lv = std::clamp(level, 0.0f, 1.0f);
        const int md = (mode == 1) ? 1 : 0;
        if (std::abs(v->p.amNrLevel - lv) < 0.001f && v->p.amNrMode == md) { return; }
        v->p.amNrLevel = lv;
        v->p.amNrMode = md;
        // 开关、强度、实现类型都会改变这段链，统一重建最省事
        rebuildVfo(v.get());
        return;
    }
}

void Engine::setVfoAmSync(int id, bool on) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        if (v->p.amSync == on) { return; }
        v->p.amSync = on;
        rebuildVfo(v.get());
        return;
    }
}

bool Engine::startDump(int id, const char* path) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        std::lock_guard<std::mutex> dl(v->dumpMtx);
        if (v->dumpFp) { fclose(v->dumpFp); v->dumpFp = nullptr; }
        FILE* f = fopen(path, "wb");
        if (!f) { return false; }
        setvbuf(f, nullptr, _IOFBF, 256 * 1024);
        // 44 字节 WAV 头占位，停止时回填长度
        const uint32_t zero = 0;
        const uint16_t one = 1, ch = 2, align = 4, bits = 16;
        const uint32_t rate = AUDIO_SAMPLE_RATE, byteRate = AUDIO_SAMPLE_RATE * 4;
        fwrite("RIFF", 1, 4, f); fwrite(&zero, 4, 1, f); fwrite("WAVEfmt ", 1, 8, f);
        fwrite(&zero, 4, 1, f);       // fmt 块长（16）
        fwrite(&one, 2, 1, f);        // PCM
        fwrite(&ch, 2, 1, f);
        fwrite(&rate, 4, 1, f);
        fwrite(&byteRate, 4, 1, f);
        fwrite(&align, 2, 1, f);
        fwrite(&bits, 2, 1, f);
        fwrite("data", 1, 4, f); fwrite(&zero, 4, 1, f);
        const uint32_t fmtLen = 16;
        fseek(f, 16, SEEK_SET); fwrite(&fmtLen, 4, 1, f); fseek(f, 0, SEEK_END);
        v->dumpFp = f;
        v->dumpFrames = 0;
        return true;
    }
    return false;
}

void Engine::stopDump(int id) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        std::lock_guard<std::mutex> dl(v->dumpMtx);
        if (!v->dumpFp) { return; }
        FILE* f = v->dumpFp;
        v->dumpFp = nullptr;
        const uint32_t dataSize = (uint32_t)(v->dumpFrames * 4);
        const uint32_t riffSize = 36 + dataSize;
        fseek(f, 4, SEEK_SET); fwrite(&riffSize, 4, 1, f);
        fseek(f, 40, SEEK_SET); fwrite(&dataSize, 4, 1, f);
        fflush(f);
        fclose(f);
        return;
    }
}

void Engine::setVfoDelay(int id, int ms) {
    // 分配可能有几 MB，在调用方线程（UI）做完；音频线程那边用 try_lock 兜底
    int frames = 0;
    if (ms > 0) {
        frames = (int)((int64_t)AUDIO_SAMPLE_RATE * (int64_t)ms / 1000);
        frames = std::min(frames, AUDIO_SAMPLE_RATE * 20);   // 上限 20 秒
    }
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        v->p.delayMs = ms;
        v->delay.setFrames(frames);
        LOGI("vfo %d 输出延迟 %d ms (%d 帧, %.1f MB)", id, ms, frames,
             (double)frames * 2 * sizeof(int16_t) / 1048576.0);
        return;
    }
}

void Engine::setVfoRfSquelch(int id, float db) {
    const float level = std::max(PowerSquelch::MIN_LEVEL, std::min(PowerSquelch::MAX_LEVEL, db));
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        v->p.rfSquelchDb = level;
        if (v->squelch) { v->squelch->setThreshold(level); }
        return;
    }
}

void Engine::setVfoSquelchMode(int id, int mode, int tone) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        const int m = std::max(0, std::min(3, mode));
        const bool wasCtcss = (v->p.squelchMode == 2 || v->p.squelchMode == 3);
        const bool willCtcss = (m == 2 || m == 3);
        v->p.squelchMode = m;
        v->p.ctcssTone = tone;

        // Power 模式才设门限，其它模式压到最小值（等于永远放行）
        if (v->squelch) {
            v->squelch->setThreshold(m == 1 ? v->p.rfSquelchDb : PowerSquelch::MIN_LEVEL);
        }

        if (v->ctcss && willCtcss) {
            // 只是换音调/切换 Decode：热改，不用重建整条链
            v->ctcss->setRequiredTone(m == 3 ? CtcssSquelch::TONE_NONE : tone);
        } else if (wasCtcss != willCtcss) {
            // 需要或不再需要 CTCSS 块：AF 链拓扑变了，必须重建
            rebuildVfo(v.get());
        }
        LOGI("vfo %d squelch mode=%d tone=%d ctcss=%d", id, m, tone, willCtcss ? 1 : 0);
        return;
    }
}

int Engine::vfoCtcssTone(int id) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id == id) {
            return v->ctcss ? v->ctcss->currentTone() : CtcssSquelch::TONE_NONE;
        }
    }
    return CtcssSquelch::TONE_NONE;
}

void Engine::setVfoIfNr(int id, bool on, int preset) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        // 只在 NFM/WFM 上生效；非 NFM 模式预设无意义，固定 32 点
        if (v->p.mode != DEMOD_NFM && v->p.mode != DEMOD_WFM) { return; }
        const bool changed = (v->p.ifNrOn != on) ||
                             (preset != v->p.ifNrPreset && v->p.mode == DEMOD_NFM);
        v->p.ifNrOn = on;
        if (v->p.mode == DEMOD_NFM) { v->p.ifNrPreset = preset; }
        if (!changed) { return; }
        if (v->fmnr) {
            // 只是换预设：块会自己在下一个块边界重建，不必重连整条链
            if (on) {
                v->fmnr->setBins(v->p.mode == DEMOD_NFM
                        ? ifNrBinsForPreset(v->p.ifNrPreset) : 32);
            } else {
                rebuildVfo(v.get());
            }
        } else if (on) {
            rebuildVfo(v.get());
        }
        return;
    }
}

float Engine::vfoRawLevel(int id) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id == id) { return v->rawLevelDb.load(); }
    }
    return -140.0f;
}

float Engine::vfoRfLevel(int id) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id == id) {
            return v->squelch ? v->squelch->level() : -140.0f;
        }
    }
    return -140.0f;
}

void Engine::setVfoDeemp(int id, bool on) {
    setVfoDeempMode(id, on ? DEEMP_50US : DEEMP_NONE);
}

void Engine::setVfoDeempMode(int id, int mode) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        v->p.deempMode = mode;
        if (v->deemp) { v->deemp->setTau(deempTau(mode)); }
        return;
    }
}

/**
 * WFM 的三个开关（立体声/低通/高通/RDS）都要重建整条链：
 * 解调器把这几项做进了构造函数（滤波器抽头、立体声支路、RDS 重采样器），
 * 运行时只能改其中一部分，而 RDS 输出还要求消费者已经在跑。
 * 重建一次几百毫秒以内，比维护两套路径可靠。
 */
void Engine::setVfoStereo(int id, bool on) {
    std::lock_guard<std::mutex> feedLock(_feedMtx);
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        if (v->p.stereo == on) { return; }
        v->p.stereo = on;
        rebuildVfo(v.get());
        LOGI("vfo %d 立体声 %s", v->id, on ? "开" : "关（强制单声道）");
        return;
    }
}

void Engine::setVfoLowPass(int id, bool on) {
    std::lock_guard<std::mutex> feedLock(_feedMtx);
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        if (v->p.lowPass == on) { return; }
        v->p.lowPass = on;
        rebuildVfo(v.get());
        LOGI("vfo %d 音频低通 %s", v->id, on ? "开（15 kHz）" : "关");
        return;
    }
}

/**
 * NFM 的解调器低通。
 *
 * 与 WFM 的低通不同，这一项可以热改（只换解调器内部标志），
 * 不需要重建链——重建会断音几百毫秒，而用户是在边听边比较"关掉低通能不能听清"。
 */
void Engine::setVfoNfmLowPass(int id, bool on) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        v->p.nfmLowPass = on;
        if (v->p.mode != DEMOD_NFM || !v->demod) { return; }
        static_cast<dsp::demod::FM<dsp::stereo_t>*>(v->demod)->setLowPass(on);
        LOGI("vfo %d NFM 低通 %s", v->id, on ? "开" : "关");
        return;
    }
}

/**
 * AM / SSB / CW 的 AGC。三个模式各有独立的 attack/decay，单位毫秒，
 * 内部统一除以 IF 采样率换算成"每样本系数"；
 * 否则同一个 50 ms 在 24k 与 15k 的 IF 下会得到不同的实际时间常数。
 */
void Engine::setVfoAgc(int id, float attackMs, float decayMs, bool carrierAgc) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        const float a = std::max(1.0f, std::min(200.0f, attackMs));
        const float d = std::max(1.0f, std::min(20.0f, decayMs));
        v->p.agcAttackMs = a;
        v->p.agcDecayMs = d;
        v->p.carrierAgc = carrierAgc;
        if (!v->demod) { return; }
        const double ifRate = ifRateForMode(v->p.mode);
        switch (v->p.mode) {
            case DEMOD_AM: {
                auto* am = static_cast<dsp::demod::AM<dsp::stereo_t>*>(v->demod);
                am->setAGCMode(carrierAgc ? dsp::demod::AM<dsp::stereo_t>::AGCMode::CARRIER
                                          : dsp::demod::AM<dsp::stereo_t>::AGCMode::AUDIO);
                am->setAGCAttack(a / ifRate);
                am->setAGCDecay(d / ifRate);
                break;
            }
            case DEMOD_USB:
            case DEMOD_LSB:
            case DEMOD_DSB: {
                auto* ssb = static_cast<dsp::demod::SSB<dsp::stereo_t>*>(v->demod);
                ssb->setAGCAttack(a / ifRate);
                ssb->setAGCDecay(d / ifRate);
                break;
            }
            case DEMOD_CW: {
                auto* cw = static_cast<dsp::demod::CW<dsp::stereo_t>*>(v->demod);
                cw->setAGCAttack(a / ifRate);
                cw->setAGCDecay(d / ifRate);
                break;
            }
            default:
                break;
        }
        return;
    }
}

/** CW 侧音。范围 250–1250 Hz，改音调等于改拍频，内部会重算移频。 */
void Engine::setVfoCwTone(int id, float hz) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        const float t = std::max(250.0f, std::min(1250.0f, hz));
        v->p.cwToneHz = t;
        if (v->p.mode != DEMOD_CW || !v->demod) { return; }
        static_cast<dsp::demod::CW<dsp::stereo_t>*>(v->demod)->setTone(t);
        LOGI("vfo %d CW 音调 %.0f Hz", v->id, t);
        return;
    }
}

void Engine::setVfoHighPass(int id, bool on) {    std::lock_guard<std::mutex> feedLock(_feedMtx);
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        if (v->p.highPass == on) { return; }
        v->p.highPass = on;
        rebuildVfo(v.get());
        LOGI("vfo %d 300Hz 高通 %s", v->id, on ? "开" : "关");
        return;
    }
}

void Engine::setVfoRds(int id, bool on) {
    std::lock_guard<std::mutex> feedLock(_feedMtx);
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        if (v->p.rds == on) { return; }
        v->p.rds = on;
        rebuildVfo(v.get());
        LOGI("vfo %d RDS 解码 %s", v->id, on ? "开" : "关");
        return;
    }
}

std::string Engine::vfoRdsInfo(int id) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        if (v->p.mode != DEMOD_WFM || !v->p.rds || !v->rdsDec) { return std::string(); }
        rds::Decoder& d = *v->rdsDec;
        bool ps = d.PSNameValid();
        bool rt = d.radioTextValid();
        bool pi = d.piCodeValid();
        bool pty = d.programTypeValid();
        if (!ps && !rt && !pi && !pty) { return std::string(); }

        // 电台发的 PS/RT 里可能有 0x0D 之类的控制字符或 8 位扩展字符。
        // 直接丢给 NewStringUTF 会因为不是合法的 modified-UTF-8 而抛异常/乱码，
        // 所以这里统一压成可打印 ASCII（RDS 的字符集本来就只有这一档）。
        auto clean = [](const std::string& s) {
            std::string out;
            out.reserve(s.size());
            for (unsigned char c : s) {
                out.push_back((c >= 0x20 && c <= 0x7E) ? (char)c : ' ');
            }
            while (!out.empty() && out.back() == ' ') { out.pop_back(); }
            return out;
        };

        std::string psName = ps ? clean(d.getPSName(true)) : std::string();
        std::string radioText = rt ? clean(d.getRadioText(true)) : std::string();
        std::string ptyName = pty ? clean(rds::PROGRAM_TYPE_EU_TO_STR[d.getProgramType()]) : std::string();
        char piBuf[8] = "----";
        if (pi) { snprintf(piBuf, sizeof(piBuf), "%04X", d.getPICode()); }

        std::string out;
        out.reserve(psName.size() + radioText.size() + 24);
        out += psName;
        out += '\x01';
        out += radioText;
        out += '\x01';
        out += piBuf;
        out += '\x01';
        out += ptyName;
        out += '\x01';
        out += ps ? '1' : '0';
        out += rt ? '1' : '0';
        out += pi ? '1' : '0';
        out += pty ? '1' : '0';
        return out;
    }
    return std::string();
}

int Engine::vfoCount() {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    return (int)_vfos.size();
}

float Engine::vfoLevel(int id) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id == id) { return v->levelDb.load(); }
    }
    return -140.0f;
}

float Engine::vfoChannelLevel(int id, int ch, bool raw) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        if (raw) { return ch == 0 ? v->rawLevelDbL.load() : v->rawLevelDbR.load(); }
        return ch == 0 ? v->levelDbL.load() : v->levelDbR.load();
    }
    return -140.0f;
}

// ---------------------------------------------------------------- 音频

/** RDS 符号流：每字节 1 bit，送入 rds::Decoder 做 CRC 与组解析。 */
static void rdsHandler(uint8_t* data, int count, void* ctx) {
    auto* v = static_cast<Engine::Vfo*>(ctx);
    v->rdsBlocks.fetch_add(1, std::memory_order_relaxed);
    if (count <= 0 || !v->rdsDec) { return; }
    v->rdsSymbols.fetch_add((uint32_t)count, std::memory_order_relaxed);
    v->rdsDec->process(data, count);
}

static void sinkHandler(dsp::stereo_t* data, int count, void* ctx) {
    auto* v = static_cast<Engine::Vfo*>(ctx);
    if (count <= 0) { return; }

    double accL = 0.0;
    double accR = 0.0;
    for (int i = 0; i < count; i++) {
        const double l = data[i].l;
        const double r = data[i].r;
        accL += l * l;
        accR += r * r;
    }
    const float rmsL = (float)sqrt(accL / (double)count);
    const float rmsR = (float)sqrt(accR / (double)count);
    // 调试导出：抓的是最终送播放的音频（去加重之后），与耳朵听到的一致
    if (v->dumpFp) {
        std::lock_guard<std::mutex> dl(v->dumpMtx);
        if (v->dumpFp) {
            int16_t buf[512];
            for (int i = 0; i < count; i += 256) {
                const int n = std::min(256, count - i);
                for (int j = 0; j < n; j++) {
                    float l = data[i + j].l;
                    float r = data[i + j].r;
                    buf[j * 2] = (int16_t)(std::max(-1.0f, std::min(1.0f, l)) * 32767.0f);
                    buf[j * 2 + 1] = (int16_t)(std::max(-1.0f, std::min(1.0f, r)) * 32767.0f);
                }
                fwrite(buf, sizeof(int16_t) * 2 * n, 1, v->dumpFp);
            }
            v->dumpFrames += count;
        }
    }

    // 合并值沿用两声道平均，静噪与首次出声判断都读它，口径不能变
    float rms = (rmsL + rmsR) * 0.5f;
    // 这个 db 是"解调出来的音频电平"（音量之前），静噪门限与首次出声判断用它；
    // 界面上那个电平条不用它——那个走音量之后，见下面"播放"段。
    float db = 20.0f * log10f(rms + 1e-9f);

    // 通道电平：解调出来多强，和音量无关。静音/出界时也照常更新，
    // 这样"静音录制"时还能看这个通道到底有没有信号。
    {
        float prevRaw = v->rawLevelDb.load();
        v->rawLevelDb.store(smoothLevelDb(prevRaw, db));
        v->rawLevelDbL.store(smoothLevelDb(v->rawLevelDbL.load(), 20.0f * log10f(rmsL + 1e-9f)));
        v->rawLevelDbR.store(smoothLevelDb(v->rawLevelDbR.load(), 20.0f * log10f(rmsR + 1e-9f)));
    }

    if (db > -60.0f && !v->sawAudio.exchange(true)) {
        LOGI("vfo %d: 首次解调出音频 (%.1f dBFS)", v->id, db);
    }

    // 静噪在 IF 链上完成（整块置零），这里不再做音频域门控，避免多一套门限。
    static thread_local std::vector<dsp::stereo_t> norm;
    norm.resize((size_t)count);
    memcpy(norm.data(), data, sizeof(dsp::stereo_t) * (size_t)count);
    // 通道整体在采样带宽之外：喂给混音的是带外噪声，直接按静音进环，
    // 时间轴照常推进，其它通道不受影响。
    if (v->outOfBand.load(std::memory_order_relaxed)) {
        memset(norm.data(), 0, sizeof(dsp::stereo_t) * (size_t)count);
    }

    // ---- 录制抽头 ----
    // 位置固定在静噪之后、音量与静音之前：静音只影响扬声器，抽头照常取数；
    // 静噪是解调级的决定，录下来自然也静音。每个开着的抽头各推一份。
    if (!v->taps.empty()) {
        std::lock_guard<std::mutex> tl(v->tapMtx);
        for (auto& t : v->taps) {
            if (!t->on.load(std::memory_order_relaxed)) { continue; }
            if (t->resamp) {
                std::lock_guard<std::mutex> rl(t->mtx);
                if (t->out.empty()) { t->out.assign(STREAM_BUFFER_SIZE, dsp::stereo_t{0.0f, 0.0f}); }
                int outN = t->resamp->process(count, norm.data(), t->out.data());
                if (outN > 0) { t->ring.pushStereo(t->out.data(), outN); }
            } else {
                t->ring.pushStereo(norm.data(), count);
            }
        }
    }

    // ---- 播放 ----
    // 只有用户显式静音才停扬声器。**不能按“是否在可见窗口内”静音**：
    // 显示窗口只是屏幕上的裁剪范围，通道仍在硬件采样带内、仍有完整解调数据；
    // 把视图移开就切断声音，会在移回时因播放环时间轴与混音对齐发生跳变，
    // 表现为音量变小或短暂无声。通道真的落到硬件带宽之外时，
    // Java 侧的 refreshBandGate() 会按 outOfBand 显式静音，那条路径才是“没有数据”。
    const bool isMuted = v->muted.load(std::memory_order_relaxed);
    if (isMuted != v->muteSeen.load()) {
        v->muteSeen.store(isMuted);
        LOGI("vfo %d %s", v->id, isMuted ? "静音：播放环写 0" : "解除静音");
    }
    if (isMuted) {
        // 静音：照样推进播放环，只是全是 0，避免时间轴错位
        v->audio.pushSilence(count);
        // 电平条跟着归零：它显示的是"实际听到多响"，静音了就该是 0
        v->levelDb.store(-140.0f);
        v->levelDbL.store(-140.0f);
        v->levelDbR.store(-140.0f);
        return;
    }
    // 输出延迟：只改扬声器这一路，录音抽头在上面已经取过了，录下来仍是原速
    {
        static thread_local std::vector<dsp::stereo_t> delayTmp;
        if ((int)delayTmp.size() < count) { delayTmp.resize((size_t)count); }
        v->delay.process(norm.data(), count, delayTmp.data());
    }

    const float g = v->p.volume;
    static thread_local std::vector<float> tmp;
    tmp.resize((size_t)count * 2);
    double outAccL = 0.0;
    double outAccR = 0.0;
    for (int i = 0; i < count; i++) {
        const float l = norm[i].l * g;
        const float r = norm[i].r * g;
        tmp[2 * i] = l;
        tmp[2 * i + 1] = r;
        outAccL += (double)l * l;
        outAccR += (double)r * r;
    }
    v->audio.push(tmp.data(), count);

    // 电平条走**音量之后**的电平：显示"实际输出多响"。
    // 之前取的是音量之前的解调电平，用户调音量看到它不动，自然觉得坏了。
    {
        const float rmsL = (float)sqrt(outAccL / (double)count);
        const float rmsR = (float)sqrt(outAccR / (double)count);
        const float rms = (rmsL + rmsR) * 0.5f;
        const float outDb = 20.0f * log10f(rms + 1e-9f);
        float prevOut = v->levelDb.load();
        v->levelDb.store(smoothLevelDb(prevOut, outDb));
        v->levelDbL.store(smoothLevelDb(v->levelDbL.load(), 20.0f * log10f(rmsL + 1e-9f)));
        v->levelDbR.store(smoothLevelDb(v->levelDbR.load(), 20.0f * log10f(rmsR + 1e-9f)));
    }
}

int Engine::readAudio(int16_t* out, int maxFrames) {
    if (!_impl || maxFrames <= 0) { return 0; }

    std::lock_guard<std::mutex> vl(_vfoMtx);
    if (_vfos.empty()) { return 0; }

    // 所有环一起锁住：混音期间任一条被 push 改动，都会让"同帧对齐"失真
    std::vector<std::unique_lock<std::mutex>> locks;
    locks.reserve(_vfos.size());
    for (auto& v : _vfos) { locks.emplace_back(v->audio.mtx); }

    // 以**累计产出帧序号**为共同时间轴，而不是各环自己的 fill。
    // 每个 VFO 是一条独立线程流水线（rx→demod→resamp→sink），产出节奏本来就不同，
    // fill 天然不等；若各自从"最旧帧"开始读，同频的两条通道就会在时间上错开，
    // 混起来是一层回声/梳状音。

    // 先把积压钳到上限，再判空。环写满之后 push 会持续覆盖最老帧、fill 停在
    // 上限不再增长，而 pushed 还在涨——两者的差就不再是真实可读量，后面的
    // 对齐会算到环外去。放在判空前面，返回 0 的路径也能把积压收住。
    for (auto& v : _vfos) {
        if (v->audio.fill > AUDIO_SAMPLE_RATE / 2) {
            v->audio.fill = AUDIO_SAMPLE_RATE / 2;
        }
    }

    int64_t oldest = 0;      // 活跃链都还留着的起点
    int64_t newest = INT64_MAX;  // 活跃链都已产出的终点
    int active = 0;
    // 掉队判定拿"和最快链的差距"做基准，不能拿 _audioClock：时钟一旦停住，
    // 用时钟判定就再也满足不了条件，落后的链会永久把所有人卡哑。
    int64_t maxPushed = 0;
    for (auto& v : _vfos) {
        maxPushed = std::max(maxPushed, (int64_t)v->audio.pushed);
    }
    const int64_t lagLimit = AUDIO_SAMPLE_RATE / 2;

    // 掉队超过 0.5 s 的链把时间轴拉齐到最快链，丢掉它的积压。
    // 只排除不拉齐会让它永久掉队：它和别人的产出速度一样，差距不会自己缩小，
    // 结果就是界面有电平、却始终没有声音（切换采样率后必现）。
    if (maxPushed > 0) {
        for (auto& v : _vfos) {
            if (maxPushed - (int64_t)v->audio.pushed > lagLimit) {
                v->audio.pushed = (uint64_t)maxPushed;
                v->audio.fill = 0;
            }
        }
    }
    for (auto& v : _vfos) {
        const int64_t p = (int64_t)v->audio.pushed;
        if (maxPushed - p > lagLimit) { continue; }
        const int64_t o = p - v->audio.fill;
        if (o > oldest) { oldest = o; }
        if (p < newest) { newest = p; }
        active++;
    }
    if (active == 0) {
        _audioUnderruns.fetch_add(1);
        return 0;
    }

    // 播放位置按 _audioClock 平滑推进；只有数据被覆盖（落后）时才被迫前移
    int64_t startP = (int64_t)_audioClock;
    if (startP < oldest) { startP = oldest; }
    if (newest - startP <= 0) {
        // 时钟被推到了所有链的产出之外（改采样率/重建链之后会这样）：
        // 拉回最新数据处，否则它永远追不上，界面有电平却没有声音。
        if (newest > 0 && _audioClock > (uint64_t)newest) {
            _audioClock = (uint64_t)newest;
        }
        _audioUnderruns.fetch_add(1);
        return 0;
    }
    const int avail = (int)std::min<int64_t>((int64_t)maxFrames, newest - startP);
    if (avail <= 0) {
        _audioUnderruns.fetch_add(1);
        return 0;
    }

    const int n = (int)_vfos.size();
    std::vector<int> rel(n);
    std::vector<int> off(n);
    for (int k = 0; k < n; k++) {
        auto& a = _vfos[k]->audio;
        int r = a.head - a.fill;
        if (r < 0) { r += AUDIO_RING_FRAMES; }
        rel[k] = r;
        // 该链在 startP 这一帧的环内偏移；startP 早于它的最旧帧时会是负数
        off[k] = (int)(startP - ((int64_t)a.pushed - a.fill));
    }

    // 混音：同一时间轴上把所有 VFO 相加后软限幅
    double accL = 0.0;
    double accR = 0.0;
    for (int i = 0; i < avail; i++) {
        int l = 0;
        int r = 0;
        for (int k = 0; k < n; k++) {
            auto& a = _vfos[k]->audio;
            const int o = off[k] + i;
            // 这条链还没产出到该时刻（或该段已被覆盖）就按静音算
            if (o < 0 || o >= a.fill) { continue; }
            int idx = rel[k] + o;
            if (idx >= AUDIO_RING_FRAMES) { idx -= AUDIO_RING_FRAMES; }
            l += a.buf[2 * idx];
            r += a.buf[2 * idx + 1];
        }
        l = l > 32767 ? 32767 : (l < -32768 ? -32768 : l);
        r = r > 32767 ? 32767 : (r < -32768 ? -32768 : r);
        out[2 * i] = (int16_t)l;
        out[2 * i + 1] = (int16_t)r;
        accL += (double)l * l;
        accR += (double)r * r;
    }

    // 总输出电平：调音台最右那一列用它显示"实际送出去多响"。
    // 统计在这里做，是因为这一块就是最终混音，不需要再遍历一次。
    {
        const float rmsL = (float)sqrt(accL / (double)avail) / 32768.0f;
        const float rmsR = (float)sqrt(accR / (double)avail) / 32768.0f;
        _mixLevelL.store(smoothLevelDb(_mixLevelL.load(), 20.0f * log10f(rmsL + 1e-9f)));
        _mixLevelR.store(smoothLevelDb(_mixLevelR.load(), 20.0f * log10f(rmsR + 1e-9f)));
    }
    // 内录抽头：关着的时候只有一次原子读，不产生拷贝
    if (_impl->mixTapOn.load(std::memory_order_relaxed)) {
        _impl->mixTap.pushI16(out, avail);
    }

    for (auto& v : _vfos) { v->audio.fill -= avail; }
    _audioClock += (uint64_t)avail;

    return avail;
}

void Engine::flushAudio() {
    if (!_impl) { return; }
    std::lock_guard<std::mutex> vl(_vfoMtx);
    for (auto& v : _vfos) {
        std::lock_guard<std::mutex> lk(v->audio.mtx);
        v->audio.fill = 0;
        v->audio.head = 0;
        // 时间轴一起归零：否则各链的 pushed 还停在旧值，对齐会算到越界
        v->audio.pushed = 0;
        std::fill(v->audio.buf.begin(), v->audio.buf.end(), (int16_t)0);
    }
    _audioClock = 0;
}

// ---------------------------------------------------------------- 录制

bool Engine::startRecord(const std::string& path) {
    if (!_impl) { return false; }
    stopRecord();
    FILE* f = fopen(path.c_str(), "wb");
    if (!f) {
        LOGE("record: cannot open %s", path.c_str());
        return false;
    }
    // 先写占位头，停止时回填真实长度（录制中途崩溃最多丢一帧长度信息，数据仍在）
    uint8_t hdr[44];
    wavHeader(hdr, (uint32_t)_sampleRate.load(), 0, 2);
    fwrite(hdr, 1, 44, f);
    {
        std::lock_guard<std::mutex> lk(_recMtx);
        _impl->rec = f;
        _impl->recBytes = 0;
        _impl->recPath = path;
    }
    _recFrames.store(0);
    _recActive.store(true);
    _iqSlots[IQ_RECORD - 1].store(&_recordIq, std::memory_order_release);
    LOGI("record start: %s @ %.0f Hz", path.c_str(), _sampleRate.load());
    return true;
}

void Engine::stopRecord() {
    _iqSlots[IQ_RECORD - 1].store(nullptr, std::memory_order_release);
    if (!_recActive.exchange(false)) { return; }
    if (!_impl) { return; }
    FILE* f = nullptr;
    uint64_t frames = 0;
    {
        std::lock_guard<std::mutex> lk(_recMtx);
        f = _impl->rec;
        _impl->rec = nullptr;
        frames = _impl->recBytes / 4;
    }
    if (f) {
        uint8_t hdr[44];
        wavHeader(hdr, (uint32_t)_sampleRate.load(), (uint32_t)frames, 2);
        fseek(f, 0, SEEK_SET);
        fwrite(hdr, 1, 44, f);
        fclose(f);
        LOGI("record stop: %llu frames", (unsigned long long)frames);
    }
}

void Engine::setAdsbEnabled(bool on) {
    if (!_impl) { return; }
    if (on) {
        // configure() 会按当前硬件采样率重算 samplesPerUs 并清空历史样本，
        // 所以每次打开都重新配一次，不用关心之前跑过什么。
        _impl->adsb.configure(_sampleRate.load());
    }
    _adsbOn.store(on);
    _iqSlots[IQ_ADSB - 1].store(on ? &_adsbIq : nullptr, std::memory_order_release);
    LOGI("adsb %s (sr=%.0f)", on ? "on" : "off", _sampleRate.load());
}

int Engine::adsbDrain(std::string& out) {
    if (!_impl) { return 0; }
    return _impl->adsb.drain(out);
}

std::string Engine::adsbStatsJson() {
    if (!_impl) { return "{}"; }
    const auto s = _impl->adsb.stats();
    char buf[320];
    std::snprintf(buf, sizeof(buf),
                  "{\"on\":%s,\"blocks\":%llu,\"samples\":%llu,\"candidates\":%llu,"
                  "\"decoded\":%llu,\"corrected\":%llu,\"badCrc\":%llu,"
                  "\"noiseDb\":%.1f,\"peakDb\":%.1f,\"rateOk\":%s}",
                  _adsbOn.load() ? "true" : "false",
                  (unsigned long long)s.blocks,
                  (unsigned long long)s.samples,
                  (unsigned long long)s.candidates,
                  (unsigned long long)s.decoded,
                  (unsigned long long)s.corrected,
                  (unsigned long long)s.badCrc,
                  s.noiseDb, s.peakDb, s.rateOk ? "true" : "false");
    return std::string(buf);
}

void Engine::RecordIq::onIq(const float (*iq)[2], int count) {
    Engine::get().writeRecord(iq, count);
}

void Engine::AdsbIq::onIq(const float (*iq)[2], int count) {
    Engine& e = Engine::get();
    if (!e._impl) { return; }
    e._impl->adsb.process(reinterpret_cast<const float*>(iq), count);
    // 每秒打一次解调统计：候选数（前导码命中）为 0 说明根本没信号，
    // 有候选但 decoded 为 0 才是解调/校验的问题。现场排查只能靠这一行。
    if ((++ticks % 600) == 0) {
        const auto s = e._impl->adsb.stats();
        LOGI("adsb: cand=%llu dec=%llu phase=%llu noise=%.1fdB peak=%.1fdB",
             (unsigned long long)s.candidates, (unsigned long long)s.decoded,
             (unsigned long long)s.phaseFixed, s.noiseDb, s.peakDb);
    }
}

void Engine::writeRecord(const float (*iq)[2], int count) {
    if (!_recActive.load() || !_impl) { return; }
    std::lock_guard<std::mutex> lk(_recMtx);
    if (!_impl->rec) { return; }
    static thread_local std::vector<int16_t> tmp;
    tmp.resize((size_t)count * 2);
    for (int i = 0; i < count; i++) {
        float l = iq[i][0] * 32767.0f;
        float r = iq[i][1] * 32767.0f;
        l = std::max(-32768.0f, std::min(32767.0f, l));
        r = std::max(-32768.0f, std::min(32767.0f, r));
        tmp[2 * i] = (int16_t)lrintf(l);
        tmp[2 * i + 1] = (int16_t)lrintf(r);
    }
    fwrite(tmp.data(), sizeof(int16_t), (size_t)count * 2, _impl->rec);
    _impl->recBytes += (uint64_t)count * 4;
    _recFrames.fetch_add(count);
}

std::string Engine::recordPath() {
    std::lock_guard<std::mutex> lk(_recMtx);
    return _impl ? _impl->recPath : std::string();
}

void Engine::setMixRecord(bool on) {
    if (!_impl) { return; }
    if (on) {
        // 起始点从"下一个混音块"算起：不清的话会把关闭期间残留的旧数据当开头
        _impl->mixTap.flush();
        _impl->mixTapOn.store(true, std::memory_order_release);
    } else {
        _impl->mixTapOn.store(false, std::memory_order_release);
        _impl->mixTap.flush();
    }
}

int Engine::mixRecordPull(int16_t* out, int maxFrames) {
    if (!_impl || maxFrames <= 0) { return 0; }
    return _impl->mixTap.read(out, maxFrames);
}

float Engine::mixLevel(int ch) {
    return ch == 0 ? _mixLevelL.load() : _mixLevelR.load();
}

}  // namespace sdr
