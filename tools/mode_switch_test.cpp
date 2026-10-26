/**
 * 模式切换压力测试（主机侧，不需要手机与 HackRF）。
 *
 * 目的：验证「切换解调模式后旧链没死」这一类问题。
 * 判据很硬：一条 VFO 链每秒只产出 48000 帧音频；如果切换后旧链还在跑，
 * 同一个音频环会被两条链按各自节奏写入，readAudio 的可得帧数会明显超过实时，
 * 听感就是"两种解调的声音叠在一起"。所以这里直接测「每秒能读到多少帧」。
 *
 * 同时记录每次切模式的耗时：切模式要等 feedVfos 放开 _feedMtx，
 * 卡上几百毫秒也是同类问题的信号。
 *
 * 构建（Git Bash + MSYS2 ucrt64 g++）：
 *   g++ -std=c++17 -O2 -I app/src/main/cpp -I app/src/main/cpp/sdrpp -I app/src/main/cpp/rds \
 *       -I tools/hoststub tools/mode_switch_test.cpp app/src/main/cpp/radio_engine.cpp \
 *       app/src/main/cpp/rds/rds.cpp -o /tmp/mode_switch_test -lpthread
 * （tools/hoststub/android/log.h 是给 __android_log_print 用的空桩）
 */
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <thread>
#include <vector>

#include "radio_engine.h"

namespace {

constexpr double PI = 3.14159265358979323846;
constexpr double SR = 2'000'000.0;
constexpr double CARRIER_OFFSET = 100'000.0;   // VFO 放在中心 +100k，避开 DC 泄漏
constexpr int BLOCK = 20000;                   // 10 ms @2MS/s

std::atomic<bool> g_stop{false};

/** 生成 FM 调制的 IQ（1 kHz 单音，指定频偏），按 int8 打包。 */
void genFm(int8_t* out, int pairs, double t0, double dev, double tone) {
    for (int i = 0; i < pairs; i++) {
        double t = t0 + (double)i / SR;
        double phase = 2.0 * PI * CARRIER_OFFSET * t + (dev / tone) * sin(2.0 * PI * tone * t);
        double re = 100.0 * cos(phase);
        double im = 100.0 * sin(phase);
        out[2 * i] = (int8_t)std::max(-128.0, std::min(127.0, re));
        out[2 * i + 1] = (int8_t)std::max(-128.0, std::min(127.0, im));
    }
}

/** 实时喂 IQ：每 10ms 一块，保证生产速率就是 48 kHz 而不是"CPU 能跑多快"。 */
void feeder() {
    std::vector<int8_t> buf((size_t)BLOCK * 2);
    double t = 0.0;
    auto next = std::chrono::steady_clock::now();
    const auto step = std::chrono::milliseconds(10);
    while (!g_stop.load()) {
        genFm(buf.data(), BLOCK, t, 25000.0, 1000.0);
        t += (double)BLOCK / SR;
        sdr::Engine::get().onIq(buf.data(), BLOCK);
        next += step;
        std::this_thread::sleep_until(next);
    }
}

/** 测 1 秒内能从音频口读到多少帧（实时速率）。 */
double measureFramesPerSecond(double seconds, double& rmsOut) {
    std::vector<int16_t> audio(48000 * 2);
    auto t0 = std::chrono::steady_clock::now();
    long long frames = 0;
    double acc = 0.0;
    long long nsamp = 0;
    while (true) {
        double el = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
        if (el >= seconds) { break; }
        int got = sdr::Engine::get().readAudio(audio.data(), 4800);
        if (got <= 0) {
            std::this_thread::sleep_for(std::chrono::microseconds(500));
            continue;
        }
        frames += got;
        for (int i = 0; i < got * 2; i++) {
            double v = audio[(size_t)i] / 32768.0;
            acc += v * v;
            nsamp++;
        }
    }
    double el = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    rmsOut = nsamp ? sqrt(acc / (double)nsamp) : 0.0;
    return (double)frames / el;
}

}  // namespace

int main() {
    auto& eng = sdr::Engine::get();
    eng.init(".");
    eng.setSampleRate(SR);
    eng.setCenter(100'000'000.0);
    eng.start();

    sdr::VfoParams p;
    p.freqHz = 100'000'000.0 + CARRIER_OFFSET;
    p.mode = sdr::DEMOD_NFM;
    p.bandwidthHz = 12500.0;
    int id = eng.addVfo(p);
    printf("vfo id=%d, count=%d\n", id, eng.vfoCount());

    std::thread feed(feeder);
    std::this_thread::sleep_for(std::chrono::milliseconds(800));

    double rms = 0;
    double base = measureFramesPerSecond(2.0, rms);
    printf("[基线] NFM 单链: %.0f 帧/s（实时 = 48000）, rms=%.4f\n", base, rms);

    // 反复切模式：WFM ↔ NFM ↔ AM。每次切完都测一段产出速率。
    const int modes[] = {sdr::DEMOD_WFM, sdr::DEMOD_NFM, sdr::DEMOD_AM, sdr::DEMOD_NFM};
    const double bws[] = {150000.0, 12500.0, 10000.0, 12500.0};
    int failures = 0;
    for (int round = 0; round < 6; round++) {
        for (int k = 0; k < 4; k++) {
            auto t0 = std::chrono::steady_clock::now();
            eng.setVfoBandwidth(id, bws[k]);
            eng.setVfoMode(id, modes[k]);
            double ms = std::chrono::duration<double, std::milli>(
                    std::chrono::steady_clock::now() - t0).count();

            double r = 0;
            double fps = measureFramesPerSecond(0.8, r);
            double ratio = fps / 48000.0;
            bool bad = (ratio > 1.35);
            if (bad) { failures++; }
            printf("  r%02d%s: 切模式 %6.1f ms, 产出 %6.0f 帧/s (x%.2f), rms=%.4f\n",
                   round, bad ? "  <== 异常" : "", ms, fps, ratio, r);
        }
    }

    // ---- 并发压测 ----
    // 真机上「自动选模式」和用户点模式会几乎同时发生，两条调用会挤在一起。
    // 这里用 3 个线程同时改模式/带宽/去加重，看有没有哪次重建漏掉了旧链。
    printf("\n[并发压测] 3 线程 × 40 次\n");
    std::atomic<int> phase{0};
    auto hammer = [&](int who) {
        for (int i = 0; i < 40; i++) {
            int k = (i + who) % 4;
            eng.setVfoBandwidth(id, bws[k]);
            eng.setVfoMode(id, modes[k]);
            eng.setVfoDeempMode(id, (i + who) % 4);
            std::this_thread::sleep_for(std::chrono::milliseconds(15));
        }
        phase.fetch_add(1);
    };
    std::thread h1(hammer, 0), h2(hammer, 1), h3(hammer, 2);
    double worst = 0;
    while (phase.load() < 3) {
        double r = 0;
        double fps = measureFramesPerSecond(0.7, r);
        double ratio = fps / 48000.0;
        if (ratio > worst) { worst = ratio; }
        if (ratio > 1.35) {
            failures++;
            printf("  <== 并发期间产出 %.0f 帧/s (x%.2f)\n", fps, ratio);
        }
    }
    h1.join(); h2.join(); h3.join();
    printf("  并发期间最高产出倍率 x%.2f，vfo 数量=%d\n", worst, eng.vfoCount());

    double r2 = 0;
    double after = measureFramesPerSecond(2.0, r2);
    printf("[收尾] 产出 %.0f 帧/s (x%.2f), rms=%.4f\n", after, after / 48000.0, r2);
    if (after / 48000.0 > 1.35) { failures++; }

    g_stop.store(true);
    feed.join();
    eng.stop();

    printf("\n结论：%s\n", failures == 0
           ? "顺序与并发切换后，音频产出速率都贴合实时，没有出现第二条链"
           : "检测到产出速率高于实时 —— 旧链没有真正退出");
    return failures == 0 ? 0 : 1;
}