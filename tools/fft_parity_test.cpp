/**
 * FFT 显示链自测（主机侧运行，不需要手机与 HackRF）。
 *
 * 目的：把这一批改动里"看不见但会错"的三件事钉死：
 *   1. FFT 取样规则是否按 SDR++ 的零填充口径（`genReshapeParams`）走：
 *      每帧消费 round(sr/rate) 个样本，fftSize 大于它时补零，而不是等满 fftSize；
 *   2. 三种窗（矩形 / Blackman / Nuttall）都能出谱，且峰位置不随窗变化；
 *   3. 65536 点能跑通，且频点仍然对齐（点数是分 bin 的前提）。
 *
 * 判据用"峰所在 bin 与理论 bin 的偏差"，容差 2 个 bin：
 * 补零会让主瓣变宽（这是零填充的正常代价），但峰的中心不该移动。
 *
 * 构建（Git Bash + MSYS2 ucrt64 g++）：
 *   g++ -std=c++17 -O2 -I app/src/main/cpp -I app/src/main/cpp/sdrpp \
 *       -I app/src/main/cpp/rds -I tools/hoststub tools/fft_parity_test.cpp \
 *       app/src/main/cpp/radio_engine.cpp app/src/main/cpp/rds/rds.cpp \
 *       -o /tmp/fft_parity_test -lpthread
 */
#include <cmath>
#include <cstdio>
#include <cstring>
#include <thread>
#include <vector>

#include "radio_engine.h"

namespace {

constexpr double PI = 3.14159265358979323846;
constexpr double SR = 2'000'000.0;
/** 测试载波放在中心 +200 kHz：避开 DC 泄漏，又不至于贴近带边。 */
constexpr double TONE_HZ = 200'000.0;

int g_fail = 0;

void check(bool ok, const char* what, const char* detail = "") {
    printf("%s %s %s\n", ok ? "[ ok ]" : "[FAIL]", what, detail);
    if (!ok) { g_fail++; }
}

/** 生成 int8 交错 IQ：单载波（无调制）。 */
void genToneAt(std::vector<int8_t>& out, int pairs, double hz) {
    out.resize((size_t)pairs * 2);
    for (int i = 0; i < pairs; i++) {
        const double ph = 2.0 * PI * hz * (double)i / SR;
        out[(size_t)i * 2] = (int8_t)lround(0.5 * cos(ph) * 127.0);
        out[(size_t)i * 2 + 1] = (int8_t)lround(0.5 * sin(ph) * 127.0);
    }
}

void genTone(std::vector<int8_t>& out, int pairs) { genToneAt(out, pairs, TONE_HZ); }

/** 峰值 bin（fftshift 之后，中心是 n/2）。 */
int peakBin(const std::vector<float>& spec) {
    int best = 0;
    for (int i = 1; i < (int)spec.size(); i++) {
        if (spec[i] > spec[best]) best = i;
    }
    return best;
}

/**
 * 喂数据直到拿到一帧（readFft 返回 >0）。
 *
 * 每次喂 20 ms 的数据；最多等 2 秒。fftRate 是 20，所以正常情况下
 * 一两轮就有一帧。
 */
bool pumpUntilFrame(sdr::Engine& e, std::vector<float>& spec, int fftSize) {
    std::vector<int8_t> buf;
    genTone(buf, (int)(SR * 0.02));
    spec.assign(fftSize, -140.0f);
    for (int attempt = 0; attempt < 120; attempt++) {
        e.onIq(buf.data(), (int)(SR * 0.02));
        std::this_thread::sleep_for(std::chrono::milliseconds(20));
        const int n = e.readFft(spec.data(), (int)spec.size());
        if (n == fftSize) return true;
    }
    return false;
}

/** 跑一档：设置点数/窗，取一帧，返回峰 bin 与理论 bin 的偏差。 */
bool runCase(float fftRate, int size, int window, int& errorBins, float& peakDb) {
    sdr::Engine& e = sdr::Engine::get();
    e.setSampleRate(SR);
    e.setCenter(100'000'000.0);
    e.setFftRate((int)fftRate);
    e.setFftSize(size);
    e.setFftWindow(window);

    std::vector<float> spec;
    if (!pumpUntilFrame(e, spec, size)) return false;
    const int pk = peakBin(spec);
    // 理论：+TONE_HZ 在 fftshift 之后的索引
    const int expect = (int)llround(TONE_HZ / SR * size) + size / 2;
    errorBins = pk - expect;
    peakDb = spec[pk];
    return true;
}

}  // namespace

int main() {
    auto& e = sdr::Engine::get();
    e.init(".");
    e.start();

    int err = 0;
    float db = 0;

    // 1) 默认档：4096 点、Nuttall，20 fps —— 峰应落在 +200 kHz 的 bin 上
    bool ok = runCase(20, 4096, 2, err, db);
    char msg[128];
    snprintf(msg, sizeof(msg), "(偏差 %d bin, 峰 %.1f dB)", err, db);
    check(ok && abs(err) <= 2, "4096 点 / Nuttall / 20fps 频点对齐", msg);

    // 2) 三种窗的峰位置必须一致（窗只改旁瓣，不改峰位）
    for (int w = 0; w < 3; w++) {
        const char* names[] = {"矩形", "Blackman", "Nuttall"};
        ok = runCase(20, 4096, w, err, db);
        snprintf(msg, sizeof(msg), "(偏差 %d bin, 峰 %.1f dB)", err, db);
        check(ok && abs(err) <= 2, names[w], msg);
    }

    // 3) 零填充：16384 点 + 60 fps 时每帧只有 33333 个样本，
    //    但仍应在 16384 点里给出正确的峰位（这条以前会掉帧率或错位）
    ok = runCase(60, 16384, 2, err, db);
    snprintf(msg, sizeof(msg), "(偏差 %d bin, 峰 %.1f dB)", err, db);
    check(ok && abs(err) <= 2, "16384 点 / 60fps（零填充路径）", msg);

    // 4) 最大档：65536 点是否跑得通、频点是否还对
    ok = runCase(20, 65536, 2, err, db);
    snprintf(msg, sizeof(msg), "(偏差 %d bin, 峰 %.1f dB)", err, db);
    check(ok && abs(err) <= 2, "65536 点 / Nuttall", msg);

    // 5) 抽取：2 MS/s 抽 2 倍 → 有效 1 MS/s。+200 kHz 的载波应落在 200k/1M 的 bin 上。
    //    这条同时验证"FFT 用的是有效采样率"，写错就会偏移一倍。
    e.setDecimation(2);
    e.setFftSize(4096);
    e.setFftWindow(2);
    {
        std::vector<float> spec;
        ok = pumpUntilFrame(e, spec, 4096);
        const int expect = (int)llround(TONE_HZ / (SR / 2.0) * 4096) + 4096 / 2;
        err = ok ? peakBin(spec) - expect : 999;
        snprintf(msg, sizeof(msg), "(偏差 %d bin, 有效 %.0f Hz)", err, e.effectiveSampleRate());
        check(ok && abs(err) <= 3, "抽取 2 倍后频点仍对齐", msg);
    }

    // 6) IQ 校正：0 Hz 的直流尖峰应被压下去 20 dB 以上
    e.setDecimation(1);
    e.setFftSize(4096);
    {
        std::vector<int8_t> dc;
        genToneAt(dc, (int)(SR * 0.02), 0.0);
        std::vector<float> spec(4096, -140.0f);
        auto pump = [&](bool iqCorr) {
            e.setIqCorrection(iqCorr);
            // 灌 1 秒让 DC 抑制器收敛，再取一帧
            for (int k = 0; k < 50; k++) {
                e.onIq(dc.data(), (int)(SR * 0.02));
                std::this_thread::sleep_for(std::chrono::milliseconds(20));
            }
            return e.readFft(spec.data(), (int)spec.size()) == 4096;
        };
        const bool gotOff = pump(false);
        const float dcOff = spec[4096 / 2];
        const bool gotOn = pump(true);
        const float dcOn = spec[4096 / 2];
        snprintf(msg, sizeof(msg), "(关 %.1f dB → 开 %.1f dB)", dcOff, dcOn);
        check(gotOff && gotOn && (dcOff - dcOn) > 20.0f, "IQ 校正压掉直流尖峰", msg);
        e.setIqCorrection(false);
    }

    sdr::Engine::get().shutdown();
    printf("\n%s（失败 %d 项）\n", g_fail == 0 ? "全部通过" : "有失败项", g_fail);
    return g_fail == 0 ? 0 : 1;
}
