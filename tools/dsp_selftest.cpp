/**
 * DSP 自测（主机侧运行，不需要手机也不需要 HackRF）。
 *
 * 目的：在真机之前把"解调链是不是通的"这件事钉死。
 * 用合成的 FM/AM 基带喂给 radio_engine，检查：
 *   1. FFT 输出在载波位置有峰，且频率轴对齐（缩放的前提）；
 *   2. NFM 解调出的音频确实是一个 1kHz 正弦（过零率 ≈ 2000/s）；
 *   3. 两个 VFO 同时解调都有音频（多通道）；
 *   4. 切模式不会崩，AM 也能出声；
 *   5. IQ 录制的 WAV 头与长度正确。
 *
 * 构建（Git Bash + MSYS2 ucrt64 g++）：
 *   g++ -std=c++17 -O2 -I sdrpp -I /tmp/hoststub \
 *       ../tools/dsp_selftest.cpp radio_engine.cpp -o /tmp/dsp_selftest -lpthread
 */
#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>
#include <thread>
#include <vector>
#include <unistd.h>

#include "radio_engine.h"

namespace {
constexpr double PI = 3.14159265358979323846;
constexpr int SR = 2'000'000;

int g_fail = 0;

void check(bool ok, const char* what, const char* detail = "") {
    printf("%s %s %s\n", ok ? "[ ok ]" : "[FAIL]", what, detail);
    if (!ok) { g_fail++; }
}

/** 生成一段 IQ：carrierOffset 处一个 A 幅度的载波，FM 调制 1kHz 正弦。 */
void genFm(std::vector<int8_t>& out, int pairs, double t0, double carrierOffset,
           double deviation, double fmTone, double amp) {
    out.resize((size_t)pairs * 2);
    for (int i = 0; i < pairs; i++) {
        double t = t0 + (double)i / SR;
        double phase = 2.0 * PI * carrierOffset * t +
                       (deviation / fmTone) * sin(2.0 * PI * fmTone * t);
        double re = amp * cos(phase);
        double im = amp * sin(phase);
        int vi = (int)lrint(re * 127.0);
        int vq = (int)lrint(im * 127.0);
        out[2 * i] = (int8_t)std::max(-128, std::min(127, vi));
        out[2 * i + 1] = (int8_t)std::max(-128, std::min(127, vq));
    }
}

/** 读一段音频，返回 RMS 与过零次数。 */
void measure(std::vector<int16_t>& audio, int frames, double& rms, int& zeroCross) {
    audio.resize((size_t)frames * 2);
    int got = sdr::Engine::get().readAudio(audio.data(), frames);
    double acc = 0;
    int zc = 0;
    int prev = 0;
    for (int i = 0; i < got; i++) {
        int v = audio[2 * i];
        acc += (double)v * v;
        if (i > 0 && ((prev < 0 && v >= 0) || (prev > 0 && v <= 0))) { zc++; }
        prev = v;
    }
    rms = got > 0 ? sqrt(acc / (2.0 * got)) / 32768.0 : 0.0;
    zeroCross = zc;
}
}  // namespace

int main() {
    auto& e = sdr::Engine::get();
    e.init(".");
    e.setSampleRate(SR);
    e.setCenter(100'000'000);
    e.setFftSize(4096);
    e.start();

    // VFO1：+100 kHz，NFM；VFO2：-150 kHz，AM（第二个用于验证多通道）
    sdr::VfoParams p1;
    p1.freqHz = 100'100'000;
    p1.mode = sdr::DEMOD_NFM;
    p1.bandwidthHz = 12'500;
    p1.volume = 1.0f;
    p1.squelchDb = -120.0f;
    int vfo1 = e.addVfo(p1);

    std::vector<int8_t> iq;
    std::vector<int16_t> audio;
    double t = 0.0;
    const int block = 8192;

    // 先喂 0.2s 让滤波器与 AGC 稳定
    for (int n = 0; n < SR / 5; n += block) {
        genFm(iq, block, t, 100'000.0, 2500.0, 1000.0, 0.35);
        t += (double)block / SR;
        e.onIq(iq.data(), block);
    }
    // 丢弃启动期音频
    for (int i = 0; i < 20; i++) {
        std::vector<int16_t> sink(960 * 2);
        e.readAudio(sink.data(), 960);
    }

    double rms1 = 0;
    int zc1 = 0;
    const int perIter = SR / 50;   // 20ms 射频 → 20ms 音频
    for (int i = 0; i < 30; i++) { // 30 × 20ms = 0.6s
        for (int n = 0; n < perIter; n += block) {
            genFm(iq, block, t, 100'000.0, 2500.0, 1000.0, 0.35);
            t += (double)block / SR;
            e.onIq(iq.data(), block);
        }
        double r;
        int zc;
        measure(audio, 960, r, zc);
        rms1 = r;
        zc1 += zc;
    }
    char buf[160];
    snprintf(buf, sizeof(buf), "(vfo1=%d, rms=%.4f, zeroCross=%.0f/s)", vfo1, rms1, zc1 / 0.6);
    check(rms1 > 0.02, "NFM 解调有音频输出", buf);
    // 1kHz 正弦每秒约 2000 次过零；容许 ±25%
    check(zc1 / 0.6 > 1500 && zc1 / 0.6 < 2500, "NFM 音频是 ~1kHz 单音", buf);

    // FFT：载波在 +100kHz，应落在中心右侧 1/10 处
    std::vector<float> fft(4096, -140.0f);
    int frames = 0;
    for (int i = 0; i < 14; i++) {
        genFm(iq, block, t, 100'000.0, 2500.0, 1000.0, 0.35);
        t += (double)block / SR;
        e.onIq(iq.data(), block);
        std::this_thread::sleep_for(std::chrono::milliseconds(120));
        if (e.readFft(fft.data(), (int)fft.size()) > 0) { frames++; }
    }
    int peakBin = 0;
    for (int i = 1; i < (int)fft.size(); i++) {
        if (fft[i] > fft[peakBin]) { peakBin = i; }
    }
    // bin 宽度 = 2MHz/4096 ≈ 488Hz，+100kHz ≈ bin 2048+205
    int expect = 2048 + (int)llround(100'000.0 / (double(SR) / fft.size()));
    snprintf(buf, sizeof(buf), "(frames=%d, peakBin=%d, expect≈%d, %.1f dB)",
             frames, peakBin, expect, fft[peakBin]);
    check(abs(peakBin - expect) <= 4, "FFT 峰值落在 VFO 载波频率上", buf);

    // 多通道：再加一个 AM 通道，两边都要有音频
    sdr::VfoParams p2;
    p2.freqHz = 99'850'000;
    p2.mode = sdr::DEMOD_AM;
    p2.bandwidthHz = 10'000;
    p2.volume = 1.0f;
    p2.squelchDb = -120.0f;
    int vfo2 = e.addVfo(p2);
    check(vfo2 > 0, "第二个 VFO 创建成功", "");

    double rmsMulti = 0;
    for (int i = 0; i < 24; i++) {
        // -150kHz 处放一个 AM 载波（幅度随 1kHz 变化），+100kHz 保持 NFM
        iq.resize((size_t)block * 2);
        double amp = 0.5 + 0.45 * sin(2.0 * PI * 1000.0 * t);
        for (int k = 0; k < block; k++) {
            double tt = t + (double)k / SR;
            double ph1 = 2.0 * PI * 100'000.0 * tt +
                         2.5 * sin(2.0 * PI * 1000.0 * tt);
            double ph2 = 2.0 * PI * (-150'000.0) * tt;
            double re = 0.35 * cos(ph1) + amp * 0.5 * cos(ph2);
            double im = 0.35 * sin(ph1) + amp * 0.5 * sin(ph2);
            iq[2 * k] = (int8_t)std::max(-128, std::min(127, (int)lrint(re * 127)));
            iq[2 * k + 1] = (int8_t)std::max(-128, std::min(127, (int)lrint(im * 127)));
        }
        t += (double)block / SR;
        e.onIq(iq.data(), block);
        for (int n = block; n < perIter; n += block) {
            iq.resize((size_t)block * 2);
            for (int k = 0; k < block; k++) {
                double tt = t + (double)k / SR;
                double ph1 = 2.0 * PI * 100'000.0 * tt + 2.5 * sin(2.0 * PI * 1000.0 * tt);
                double ph2 = 2.0 * PI * (-150'000.0) * tt;
                double re = 0.35 * cos(ph1) + amp * 0.5 * cos(ph2);
                double im = 0.35 * sin(ph1) + amp * 0.5 * sin(ph2);
                iq[2 * k] = (int8_t)std::max(-128, std::min(127, (int)lrint(re * 127)));
                iq[2 * k + 1] = (int8_t)std::max(-128, std::min(127, (int)lrint(im * 127)));
            }
            t += (double)block / SR;
            e.onIq(iq.data(), block);
        }
        double r;
        int zc;
        measure(audio, 960, r, zc);
        rmsMulti = r;
    }
    snprintf(buf, sizeof(buf), "(rms=%.4f)", rmsMulti);
    check(rmsMulti > 0.02, "两个 VFO 混音后仍有音频", buf);
    check(e.vfoCount() == 2, "引擎报告的 VFO 数为 2", "");

    // 切模式：AM / USB / WFM 都要能重建链而不崩
    e.setVfoMode(vfo1, sdr::DEMOD_AM);
    e.setVfoMode(vfo1, sdr::DEMOD_USB);
    e.setVfoMode(vfo1, sdr::DEMOD_WFM);
    e.setVfoMode(vfo1, sdr::DEMOD_NFM);
    for (int i = 0; i < 8; i++) {
        genFm(iq, block, t, 100'000.0, 2500.0, 1000.0, 0.35);
        t += (double)block / SR;
        e.onIq(iq.data(), block);
    }
    check(true, "模式切换（AM→USB→WFM→NFM）未崩溃", "");

    // AM：1kHz 调幅载波，解调出来也应该是 1kHz
    e.removeVfo(vfo2);
    e.setVfoMode(vfo1, sdr::DEMOD_AM);
    e.setVfoBandwidth(vfo1, 10'000);
    // 等一拍让新链跑起来
    for (int n = 0; n < SR / 10; n += block) {
        genFm(iq, block, t, 100'000.0, 0.0, 1000.0, 0.5);
        t += (double)block / SR;
        e.onIq(iq.data(), block);
    }
    for (int i = 0; i < 20; i++) {
        std::vector<int16_t> sink(960 * 2);
        e.readAudio(sink.data(), 960);
    }
    double rmsAm = 0;
    int zcAm = 0;
    for (int i = 0; i < 30; i++) {
        iq.resize((size_t)block * 2);
        for (int done = 0; done < perIter; done += block) {
            for (int k = 0; k < block; k++) {
                double tt = t + (double)k / SR;
                double amp = 0.55 + 0.4 * sin(2.0 * PI * 1000.0 * tt);
                double re = amp * cos(2.0 * PI * 100'000.0 * tt);
                double im = amp * sin(2.0 * PI * 100'000.0 * tt);
                iq[2 * k] = (int8_t)std::max(-128, std::min(127, (int)lrint(re * 127)));
                iq[2 * k + 1] = (int8_t)std::max(-128, std::min(127, (int)lrint(im * 127)));
            }
            t += (double)block / SR;
            e.onIq(iq.data(), block);
        }
        double r;
        int zc;
        measure(audio, 960, r, zc);
        rmsAm = r;
        zcAm += zc;
    }
    snprintf(buf, sizeof(buf), "(rms=%.4f, zeroCross=%.0f/s)", rmsAm, zcAm / 0.6);
    check(rmsAm > 0.02, "AM 解调有音频输出", buf);
    check(zcAm / 0.6 > 800, "AM 音频含 1kHz 分量", buf);

    // 音频环自测：同一段信号连播 6 秒（环长 2 秒，要滚三圈），幅度必须稳定。
    // 旧实现把新样本"加"到环里残留的旧值上，每滚一圈就更响，最后削顶成噪音——
    // 听感正是"回声 + 越叠越吵"。所以这里比的是第 1 秒和第 6 秒的电平。
    e.setVfoMode(vfo1, sdr::DEMOD_NFM);
    e.setVfoBandwidth(vfo1, 12'500);
    double rmsEarly = 0.0;
    double rmsLate = 0.0;
    for (int i = 0; i < 300; i++) {               // 6 秒
        for (int n = 0; n < perIter; n += block) {
            genFm(iq, block, t, 100'000.0, 2500.0, 1000.0, 0.35);
            t += (double)block / SR;
            e.onIq(iq.data(), block);
        }
        double r;
        int zc;
        measure(audio, 960, r, zc);
        if (i >= 40 && i < 60) { rmsEarly = std::max(rmsEarly, r); }      // 第 1 秒
        if (i >= 280) { rmsLate = std::max(rmsLate, r); }                 // 第 6 秒
    }
    snprintf(buf, sizeof(buf), "(1s=%.4f, 6s=%.4f)", rmsEarly, rmsLate);
    check(rmsEarly > 0.02, "持续信号有音频", buf);
    check(rmsLate < rmsEarly * 1.35, "连播 3 圈幅度不增长（音频环不累加）", buf);

    // 射频静噪：门限高于信号电平时必须安静，调回去必须立刻恢复。
    // 判据是解调后音频的 rms——静噪在解调前切断，解调器收到的就是零。
    e.setVfoMode(vfo1, sdr::DEMOD_NFM);
    e.setVfoBandwidth(vfo1, 12'500);
    e.setVfoRfSquelch(vfo1, -120.0f);
    double rmsOpenA = 0.0;
    for (int i = 0; i < 40; i++) {
        for (int n = 0; n < perIter; n += block) {
            genFm(iq, block, t, 100'000.0, 2500.0, 1000.0, 0.35);
            t += (double)block / SR;
            e.onIq(iq.data(), block);
        }
        double r; int zc;
        measure(audio, 960, r, zc);
        if (i >= 20) { rmsOpenA = std::max(rmsOpenA, r); }
    }
    snprintf(buf, sizeof(buf), "(rf=%.1f dBFS, rms=%.4f)", e.vfoRfLevel(vfo1), rmsOpenA);
    check(rmsOpenA > 0.02, "射频静噪关闭时正常出声", buf);

    e.setVfoRfSquelch(vfo1, 0.0f);          // 0 dBFS 门限：任何真实信号都在它之下
    double rmsMuted = 0.0;
    for (int i = 0; i < 40; i++) {
        for (int n = 0; n < perIter; n += block) {
            genFm(iq, block, t, 100'000.0, 2500.0, 1000.0, 0.35);
            t += (double)block / SR;
            e.onIq(iq.data(), block);
        }
        double r; int zc;
        measure(audio, 960, r, zc);
        if (i >= 30) { rmsMuted = std::max(rmsMuted, r); }
    }
    snprintf(buf, sizeof(buf), "(rms=%.5f)", rmsMuted);
    check(rmsMuted < 0.005, "射频静噪门限高于信号时完全静音", buf);

    e.setVfoRfSquelch(vfo1, -120.0f);
    double rmsBack = 0.0;
    for (int i = 0; i < 40; i++) {
        for (int n = 0; n < perIter; n += block) {
            genFm(iq, block, t, 100'000.0, 2500.0, 1000.0, 0.35);
            t += (double)block / SR;
            e.onIq(iq.data(), block);
        }
        double r; int zc;
        measure(audio, 960, r, zc);
        if (i >= 20) { rmsBack = std::max(rmsBack, r); }
    }
    snprintf(buf, sizeof(buf), "(rms=%.4f)", rmsBack);
    check(rmsBack > 0.02, "关掉射频静噪后恢复出声", buf);

    // 录制
    const char* path = "/tmp/iq_selftest.wav";
    remove(path);
    bool rec = e.startRecord(path);
    check(rec, "开始录制", path);
    for (int i = 0; i < 10; i++) {
        genFm(iq, block, t, 100'000.0, 2500.0, 1000.0, 0.35);
        t += (double)block / SR;
        e.onIq(iq.data(), block);
    }
    std::this_thread::sleep_for(std::chrono::milliseconds(300));
    long long recFrames = e.recordedFrames();
    e.stopRecord();
    FILE* f = fopen(path, "rb");
    check(f != nullptr, "录制文件已生成", path);
    if (f) {
        unsigned char hdr[44];
        size_t rd = fread(hdr, 1, 44, f);
        fseek(f, 0, SEEK_END);
        long size = ftell(f);
        fclose(f);
        snprintf(buf, sizeof(buf), "(frames=%lld, fileSize=%ld)", recFrames, size);
        check(rd == 44 && memcmp(hdr, "RIFF", 4) == 0 && memcmp(hdr + 8, "WAVEfmt", 7) == 0,
              "WAV 头正确", buf);
        check(size > 44 && recFrames > 0, "录制长度非零", buf);
    }

    e.shutdown();
    printf("\n%s (%d failures)\n", g_fail == 0 ? "ALL PASS" : "FAILED", g_fail);
    return g_fail == 0 ? 0 : 1;
}
