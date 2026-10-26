/**
 * 通道带宽 vs 邻台串扰的测量工具（主机侧）。
 *
 * 起因：用户报"切换模式后能听到两种解调的声音"。先用「音频产出帧率」排除了
 * "同一 VFO 跑了两条链"（见 mode_switch_test.cpp：顺序与并发切换都稳定在 48 kHz），
 * 于是把怀疑转向"一个解调器同时收到两个电台"。
 *
 * 本工具喂两个载波：
 *   A：VFO 中心，1 kHz 单音
 *   B：偏离 110 kHz，3 kHz 单音
 * 分别测 150k 与 250k 带宽下输出里 3 kHz 成分的电平。
 *
 * 实测结论（是设计使然，不是 bug）：
 *   150k（通道 ±75k）    邻台约 -67 dBc —— 听不到
 *   250k（通道 ±122.5k） 邻台约 -30 dBc —— 清楚可闻
 * 也就是说，**把 WFM 带宽拖到最大就等于主动把邻台收进来**。这时换模式、
 * 关"按频段自动选模式"都不会有用——多出来的声音来自带宽，不是模式。
 *
 * 构建：
 *   g++ -std=c++17 -O2 -I app/src/main/cpp -I app/src/main/cpp/sdrpp -I app/src/main/cpp/rds \
 *       -I tools/hoststub tools/vfo_filter_test.cpp app/src/main/cpp/radio_engine.cpp \
 *       app/src/main/cpp/rds/rds.cpp -o /tmp/vfo_filter_test -lpthread
 */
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
constexpr double CENTER = 100'000'000.0;
constexpr double VFO_OFF = 100'000.0;      // VFO 在中心 +100k（避开 DC）
constexpr double NB_OFF = 110'000.0;       // 邻台再偏 110k（150k 带外，250k 无滤波时进来）
constexpr int BLOCK = 20000;

/** 两路 FM 载波叠加。 */
void genTwoCarriers(int8_t* out, int pairs, double t0, double dev) {
    for (int i = 0; i < pairs; i++) {
        double t = t0 + (double)i / SR;
        // A：1 kHz
        double pA = 2.0 * PI * VFO_OFF * t + (dev / 1000.0) * sin(2.0 * PI * 1000.0 * t);
        // B：3 kHz，偏离 VFO 80 kHz
        double pB = 2.0 * PI * (VFO_OFF + NB_OFF) * t +
                    (dev / 3000.0) * sin(2.0 * PI * 3000.0 * t);
        double re = 100.0 * cos(pA) + 100.0 * cos(pB);
        double im = 100.0 * sin(pA) + 100.0 * sin(pB);
        out[2 * i] = (int8_t)std::max(-128.0, std::min(127.0, re * 0.5));
        out[2 * i + 1] = (int8_t)std::max(-128.0, std::min(127.0, im * 0.5));
    }
}

/** 采一段音频，返回 1 kHz 与 3 kHz 的幅度。 */
void measure(double seconds, double& a1k, double& a3k) {
    std::vector<int16_t> buf(48000 * 2);
    std::vector<double> l;
    l.reserve((size_t)(seconds * 48000.0));
    auto t0 = std::chrono::steady_clock::now();
    while (std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count() < seconds) {
        int got = sdr::Engine::get().readAudio(buf.data(), 4800);
        if (got <= 0) {
            std::this_thread::sleep_for(std::chrono::microseconds(500));
            continue;
        }
        for (int i = 0; i < got; i++) { l.push_back(buf[(size_t)i * 2] / 32768.0); }
    }
    auto goertzel = [&](double f) {
        double w = 2.0 * PI * f / 48000.0, cw = cos(w), c = 2.0 * cw, s1 = 0, s2 = 0;
        for (double v : l) { double s0 = v + c * s1 - s2; s2 = s1; s1 = s0; }
        return 2.0 * hypot(s1 - s2 * cw, s2 * sin(w)) / (double)l.size();
    };
    a1k = goertzel(1000.0);
    a3k = goertzel(3000.0);
}

}  // namespace

int main() {
    auto& eng = sdr::Engine::get();
    eng.init(".");
    eng.setSampleRate(SR);
    eng.setCenter(CENTER);
    eng.start();

    sdr::VfoParams p;
    p.freqHz = CENTER + VFO_OFF;
    p.mode = sdr::DEMOD_WFM;
    p.bandwidthHz = 150000.0;
    p.stereo = false;      // 单声道，频谱更干净
    p.rds = false;
    int id = eng.addVfo(p);

    std::thread feeder([&] {
        std::vector<int8_t> buf((size_t)BLOCK * 2);
        double t = 0;
        auto next = std::chrono::steady_clock::now();
        for (int i = 0; i < 400; i++) {   // 4 秒
            genTwoCarriers(buf.data(), BLOCK, t, 25000.0);
            t += (double)BLOCK / SR;
            eng.onIq(buf.data(), BLOCK);
            next += std::chrono::milliseconds(10);
            std::this_thread::sleep_until(next);
        }
    });

    std::this_thread::sleep_for(std::chrono::milliseconds(600));

    double a1k, a3k;
    measure(1.0, a1k, a3k);
    double nb150 = 20.0 * log10(a3k / a1k + 1e-12);
    printf("带宽 150k（通道 ±75k，邻台在带外）: 邻台 %+.1f dBc\n", nb150);

    eng.setVfoBandwidth(id, 250000.0);
    std::this_thread::sleep_for(std::chrono::milliseconds(500));
    measure(1.0, a1k, a3k);
    double nb250 = 20.0 * log10(a3k / a1k + 1e-12);
    printf("带宽 250k（通道 ±122.5k，邻台在带内）: 邻台 %+.1f dBc\n", nb250);
    printf("差 %+.1f dB —— 带宽到顶就是主动把邻台收进来，与切换模式无关\n", nb250 - nb150);

    feeder.join();
    eng.stop();
    return 0;
}
