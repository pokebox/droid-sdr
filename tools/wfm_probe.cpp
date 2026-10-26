/**
 * WFM 接收链频响探针（主机侧运行，不需要手机与 HackRF）。
 *
 * 目的：把「droidSDR 听 WFM 声音单薄、没低音」这件事变成数字，并作为改动的回归证据。
 *
 * 做法：合成标准 FM 立体声复合信号（MPX：L+R、19k 导频、38k 差信号，
 *       音源先过 50us 预加重 —— 广播发射端就是这么做的），用它调制成 250k 复基带，
 *       再喂进与 radio_engine 相同的 AF 链（BroadcastFM → 重采样 → [300Hz 高通] → 去加重），
 *       逐频点测输出幅度。预加重与去加重互相抵消，所以理想频响是一条平线；
 *       哪里掉下去，就是哪一级在吃频响。
 *
 * 结论（2026-10-26 实测，相对 1 kHz）：
 *   [A] HPF 300Hz 常开：100 Hz ≈ -118 dB、200 Hz ≈ -103 dB —— 整段低音被削掉，
 *       "声音单薄、发空"就是这一级造成的。
 *   [B] HPF 关掉（SDR++ 默认）：50 Hz–12 kHz 平坦在 ±0.5 dB 内，14.5 kHz 处 -3.3 dB
 *       （解调器内部 15 kHz 低通的正常滚降）。
 *
 * 构建（Git Bash + MSYS2 ucrt64 g++）：
 *   g++ -std=c++17 -O2 -I app/src/main/cpp/sdrpp \
 *       tools/wfm_probe.cpp -o /tmp/wfm_probe -lpthread
 */
#include <cmath>
#include <cstdio>
#include <cstring>
#include <algorithm>
#include <vector>

// broadcast_fm.h 依赖先包含 FrequencyXlator（上游靠包含顺序，单独编译时要显式给）
#include <dsp/channel/frequency_xlator.h>
#include <dsp/filter/fir.h>
#include <dsp/demod/broadcast_fm.h>
#include <dsp/filter/deephasis.h>
#include <dsp/multirate/rational_resampler.h>
#include <dsp/taps/high_pass.h>

namespace {

constexpr double PI = 3.14159265358979323846;
constexpr double IF_SR = 250000.0;   // 与 radio_engine 的 WFM ifRate 一致
constexpr double AF_SR = 48000.0;    // Engine::AUDIO_SAMPLE_RATE
constexpr double DEV = 75000.0;      // SDR++ WFM 默认带宽 150k → 频偏 75k
constexpr double TAU = 50e-6;        // 预加重 / 去加重时间常数（欧洲、中国）

/** 50us 预加重：H(f) = 1 + j2πfτ，离散域用一阶差分近似（按 IF 采样率离散化）。 */
struct Preemph {
    double prev = 0.0;

    double step(double x) {
        double y = x + (TAU * IF_SR) * (x - prev);
        prev = x;
        return y;
    }
};

struct Tone {
    double lFreq = 0.0;
    double rFreq = 0.0;
    double amp = 0.0;
};

/**
 * 生成 MPX（**按 IF 采样率**，因为导频 19k / 副载波 38k 必须落在 250k 的带宽里）。
 *   mpx = (L+R)/2 + pilot + (L-R)/2 · cos(2π·38k·t)
 * 幅度按 ±1 归一，对应 ±DEV 的频偏。
 */
std::vector<float> genMpx(double seconds, const Tone& t) {
    const int n = (int)(seconds * IF_SR);
    std::vector<float> mpx((size_t)n, 0.0f);
    Preemph pl, pr;
    for (int i = 0; i < n; i++) {
        double tt = (double)i / IF_SR;
        double l = t.amp * sin(2.0 * PI * t.lFreq * tt);
        double r = t.amp * sin(2.0 * PI * t.rFreq * tt);
        l = pl.step(l);
        r = pr.step(r);
        // 预加重的增益随频率上升，这里把整体压回来，保证不越调
        const double pre = 0.18;
        double mono = 0.5 * (l + r) * pre;
        double diff = 0.5 * (l - r) * pre;
        mpx[(size_t)i] = (float)(mono + 0.09 * cos(2.0 * PI * 19000.0 * tt) +
                                 diff * cos(2.0 * PI * 38000.0 * tt));
    }
    return mpx;
}

struct ChainOut {
    std::vector<dsp::stereo_t> audio;
};

/**
 * 跑一条与 radio_engine 相同的 AF 链：
 *   BroadcastFM(stereo, lowPass) → RationalResampler(250k→48k) → [HPF] → Deemphasis
 * hpfFreq <= 0 表示不接高通（修复后的默认状态）。
 */
ChainOut runChain(const std::vector<float>& mpx, bool stereo, bool lowPass,
                  double hpfFreq, double deempTau) {
    ChainOut res;

    dsp::demod::BroadcastFM demod;
    demod.init(nullptr, DEV, IF_SR, stereo, lowPass, false);

    dsp::multirate::RationalResampler<dsp::stereo_t> resamp;
    resamp.init(nullptr, IF_SR, AF_SR);

    dsp::tap<float> hpfTaps;
    dsp::filter::FIR<dsp::stereo_t, float> hpf;
    bool useHpf = hpfFreq > 0.0;
    if (useHpf) {
        hpfTaps = dsp::taps::highPass(hpfFreq, 100.0, AF_SR);
        hpf.init(nullptr, hpfTaps);
    }

    dsp::filter::Deemphasis<dsp::stereo_t> deemp;
    deemp.init(nullptr, deempTau, AF_SR);

    const int CHUNK = 4096;
    std::vector<dsp::complex_t> iq((size_t)CHUNK);
    std::vector<dsp::stereo_t> mpxOut((size_t)CHUNK);
    std::vector<dsp::stereo_t> af1((size_t)CHUNK);
    std::vector<dsp::stereo_t> af2((size_t)CHUNK);
    std::vector<dsp::stereo_t> af3((size_t)CHUNK);
    res.audio.reserve((size_t)((double)mpx.size() / IF_SR * AF_SR) + 8);

    double phase = 0.0;
    for (size_t off = 0; off < mpx.size(); off += CHUNK) {
        int n = (int)std::min<size_t>(CHUNK, mpx.size() - off);
        for (int i = 0; i < n; i++) {
            double dev = DEV * (double)mpx[off + (size_t)i];
            phase += 2.0 * PI * dev / IF_SR;
            if (phase > 2.0 * PI) { phase -= 2.0 * PI; }
            if (phase < -2.0 * PI) { phase += 2.0 * PI; }
            iq[(size_t)i].re = (float)cos(phase);
            iq[(size_t)i].im = (float)sin(phase);
        }

        int rdsCount = 0;
        demod.process(n, iq.data(), mpxOut.data(), rdsCount, nullptr);

        int afN = resamp.process(n, mpxOut.data(), af1.data());
        if (afN <= 0) { continue; }

        const dsp::stereo_t* stage = af1.data();
        if (useHpf) {
            hpf.process(afN, stage, af2.data());
            stage = af2.data();
        }
        deemp.process(afN, stage, af3.data());

        res.audio.insert(res.audio.end(), af3.begin(), af3.begin() + afN);
    }
    return res;
}

/** 单频点幅度（Goertzel），返回线性幅度。 */
double goertzel(const std::vector<dsp::stereo_t>& buf, int start, int n, bool right, double freq) {
    double w = 2.0 * PI * freq / AF_SR;
    double cw = cos(w), coeff = 2.0 * cw;
    double s0 = 0, s1 = 0, s2 = 0;
    for (int i = 0; i < n; i++) {
        double x = right ? (double)buf[(size_t)(start + i)].r : (double)buf[(size_t)(start + i)].l;
        s0 = x + coeff * s1 - s2;
        s2 = s1;
        s1 = s0;
    }
    double re = s1 - s2 * cw;
    double im = s2 * sin(w);
    return 2.0 * sqrt(re * re + im * im) / (double)n;
}

double db(double x) { return 20.0 * log10(x + 1e-12); }

/** 稳态窗：跳过前 0.4s（各滤波器建立），取 0.5s。 */
void window(const ChainOut& c, int& start, int& n) {
    start = (int)(0.4 * AF_SR);
    n = (int)(0.5 * AF_SR);
    if (start + n > (int)c.audio.size()) {
        start = (int)c.audio.size() / 3;
        n = (int)c.audio.size() - start;
    }
    n &= ~1;
}

/** 逐频点扫一遍，全部相对 1 kHz 归一（低频那段才是要看的）。 */
void printResponse(const char* title, double hpf, double tau, const std::vector<double>& freqs) {
    printf("\n%s\n", title);
    printf("  %9s %10s %10s\n", "freq", "L(dB)", "R(dB)");
    double ref = 1.0;
    std::vector<double> al(freqs.size()), ar(freqs.size());
    for (size_t k = 0; k < freqs.size(); k++) {
        Tone t;
        t.lFreq = freqs[k];
        t.rFreq = freqs[k];
        t.amp = 0.25;
        auto c = runChain(genMpx(1.4, t), true, true, hpf, tau);
        int s, n;
        window(c, s, n);
        al[k] = goertzel(c.audio, s, n, false, freqs[k]);
        ar[k] = goertzel(c.audio, s, n, true, freqs[k]);
        if (freqs[k] == 1000.0) { ref = al[k]; }
    }
    for (size_t k = 0; k < freqs.size(); k++) {
        printf("  %6.0fHz %10.2f %10.2f\n", freqs[k], db(al[k] / ref), db(ar[k] / ref));
    }
}

}  // namespace

int main() {
    printf("WFM chain probe: IF %.0f Hz, AF %.0f Hz, dev %.0f Hz, 预加重 %.1f us\n",
           IF_SR, AF_SR, DEV, TAU * 1e6);

    std::vector<double> freqs = {50, 80, 100, 150, 200, 300, 500, 800, 1000, 2000, 4000, 8000, 12000, 14500};

    printResponse("[A] 修复前：300Hz 高通常开 + 去加重 50us（相对 1 kHz）", 300.0, TAU, freqs);
    printResponse("[B] 修复后：高通关闭 + 去加重 50us（SDR++ 默认状态）", -1.0, TAU, freqs);

    // 对照：去加重选错档位只是高音忽亮忽闷，都不该削低频
    printResponse("[C] 去加重 75us（美洲标准，仅作对照）", -1.0, 75e-6, freqs);
    printResponse("[D] 去加重关闭（应随频率上扬，验证预加重确实存在）", -1.0, 1e-9, freqs);

    printf("\n注：L/R 两列应当一致——信号左右声道给的是同一个正弦。\n");
    return 0;
}
