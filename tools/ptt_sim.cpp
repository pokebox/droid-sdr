/**
 * ptt_sim —— 在 PC 上验证对讲发射的语音调理链（不接设备、不需要 Android）。
 *
 * 为什么需要：FM 的频偏就是"音频幅度 × 常数"。麦克风电平不可控，频偏小了对讲机
 * 静噪不开（听不到），大了会溅到隔壁信道（破音）。这些数字在手机上只能靠耳朵猜，
 * 而算一遍就知道 AGC 有多少增益余量、峰值会不会顶到限幅。
 *
 * 用法：
 *   g++ -std=c++17 -O2 -o ptt_sim tools/ptt_sim.cpp
 *   ./ptt_sim
 *
 * 输出的四项分别对应：
 *   gain   —— AGC 实际加了多少增益（太大说明麦克风太小声，接近上限会顶不住）
 *   out    —— AGC 之后的语音 RMS（dBFS）
 *   峰值   —— 调理后音频的绝对值峰值，乘频偏常数就是峰值频偏
 *   占宽   —— 卡森带宽 2(Δf+fm)，NFM 必须 < 12.5kHz 才算不占邻道
 */
#include <cmath>
#include <cstdio>
#include <vector>

#include "../app/src/main/cpp/ptt_mod.h"

namespace {

constexpr double kSr = 48000.0;
constexpr int kBlock = 512;          // 与 SdrNative.pttPush 的块大小一致

/**
 * 合成一段"像语音"的信号：谐波堆 + 音节包络 + 停顿。
 *
 * 不用白噪声——噪声的峰值因数只有 10dB 左右，语音能到 12~15dB，
 * 用噪声测出来的峰值频偏会偏乐观。
 */
std::vector<float> makeSpeech(double seconds, double rmsDbfs) {
    const int n = (int)(seconds * kSr);
    std::vector<float> out((size_t)n, 0.0f);
    // 基音 120Hz，前 25 次谐波按 1/h 衰减（浊音的大致形状）
    const double f0 = 120.0;
    double phase[32] = {0};
    for (int i = 0; i < n; i++) {
        const double t = (double)i / kSr;
        // 音节包络：4Hz 起落，占空比 60%，中间有停顿
        const double syl = fmod(t * 4.0, 1.0);
        const double env = syl < 0.15 ? 0.0 : (syl < 0.35 ? (syl - 0.15) / 0.2 : 1.0 - (syl - 0.35) / 0.65);
        double v = 0.0;
        const int harms = (int)(3000.0 / f0);
        for (int h = 1; h <= harms && h < 32; h++) {
            phase[h] += 2.0 * pttmod::kPi * f0 * h / kSr;
            // 2~3 次谐波附近给个"共振峰"，听感更接近人声
            double w = 1.0 / h;
            if (h == 2 || h == 3) { w *= 2.2; }
            v += w * sin(phase[h]);
        }
        out[(size_t)i] = (float)(v * env);
    }
    // 归一到指定 RMS
    double sum = 0.0;
    for (float x : out) { sum += (double)x * x; }
    const double rms = sqrt(sum / (double)out.size());
    const double want = pow(10.0, rmsDbfs / 20.0);
    const double g = rms > 1e-12 ? want / rms : 0.0;
    for (float& x : out) { x = (float)(x * g); }
    return out;
}

struct Result {
    double inRmsDb = 0, outRmsDb = 0, peak = 0, gainDb = 0, limiterPct = 0;
};

Result run(const pttmod::Profile& p, int level, double rmsDbfs) {
    std::vector<float> sig = makeSpeech(4.0, rmsDbfs);
    pttmod::VoiceChain chain;
    chain.setup(p, kSr);
    pttmod::TxAgc agc;
    agc.targetRms = pttmod::levelToTargetRms(level);

    Result r;
    double inSum = 0.0, outSum = 0.0;
    size_t limited = 0;
    for (size_t i = 0; i + kBlock <= sig.size(); i += kBlock) {
        float* blk = sig.data() + i;
        for (int k = 0; k < kBlock; k++) {
            inSum += (double)blk[k] * blk[k];
            blk[k] = chain.emphasis(chain.band(blk[k]));
        }
        agc.process(blk, kBlock, kSr);
        for (int k = 0; k < kBlock; k++) {
            const float y = pttmod::softLimit(blk[k]);
            outSum += (double)y * y;
            if (fabsf(blk[k]) > 0.7f) { limited++; }
            if (fabsf(y) > r.peak) { r.peak = fabsf(y); }
            blk[k] = y;
        }
    }
    const double total = (double)(sig.size() / kBlock * kBlock);
    r.inRmsDb = 10.0 * log10(inSum / total + 1e-20);
    r.outRmsDb = 10.0 * log10(outSum / total + 1e-20);
    r.gainDb = agc.gainDb;
    r.limiterPct = 100.0 * (double)limited / total;
    return r;
}

}  // namespace

int main() {
    const pttmod::Profile* modes[] = { &pttmod::kProfileNfm, &pttmod::kProfileWfm, &pttmod::kProfileAm };
    const double levels[] = { -45.0, -35.0, -25.0, -15.0 };   // 麦克风原始电平
    const int uiLevel = 85;                                   // UI 上的"发射音量"

    printf("发射音量 %d%%（AGC 目标 RMS = %.1f dBFS）\n\n", uiLevel,
           20.0 * log10(pttmod::levelToTargetRms(uiLevel)));

    for (const pttmod::Profile* p : modes) {
        printf("%s（Δf %.0f Hz，语音 %.0f~%.0f Hz）\n", p->name, p->deviation, p->hpHz, p->lpHz);
        printf("  麦克风    AGC增益   调理后RMS    峰值音频   峰值频偏   占宽(卡森)  限幅占比\n");
        for (double lv : levels) {
            const Result r = run(*p, uiLevel, lv);
            const double peakDev = r.peak * p->deviation;
            const double bw = 2.0 * (peakDev + p->lpHz);
            printf("  %6.0f dBFS  %+6.1f dB  %8.1f dBFS  %8.2f  %7.0f Hz  %8.1f kHz  %6.1f%%\n",
                   lv, r.gainDb, r.outRmsDb, r.peak, peakDev, bw / 1000.0, r.limiterPct);
        }
        printf("\n");
    }
    printf("NFM 的占宽要控制在 12.5kHz 以内（信道间隔），WFM 广播接收机的标称频偏是 75kHz。\n");

    // ---- 亚音叠加后还占不占邻道 ----
    // 亚音是按峰值频偏的固定比例加的，所以信道越宽、亚音频偏越大（绝对 Hz）。
    // 语音让出同样的比例，两者相加不该超过满频偏。
    printf("\nCTCSS 亚音（占 %.0f%% 幅度）叠加后的占用：\n", pttmod::kCtcssAmp * 100.0);
    printf("  信道    语音峰值  合成峰值  语音频偏  亚音频偏  峰值频偏  卡森带宽  结论\n");
    const pttmod::Profile& nfm = pttmod::kProfileNfm;
    const Result base = run(nfm, uiLevel, -35.0);   // 取一个典型的麦克风电平
    for (int i = 0; i < pttmod::kChannelCount; i++) {
        const pttmod::ChannelDev& ch = pttmod::kChannels[i];
        const double voice = base.peak * (1.0 - pttmod::kCtcssAmp);
        const double tone = pttmod::kCtcssAmp;
        const double comp = voice + tone;
        const double bw = 2.0 * (comp * ch.deviation + nfm.lpHz);
        printf("  %-6s  %8.2f  %8.2f  %7.0f Hz  %7.0f Hz  %7.0f Hz  %6.1f kHz  %s\n",
               ch.label, voice, comp,
               voice * ch.deviation, tone * ch.deviation, comp * ch.deviation,
               bw / 1000.0,
               bw <= (double)ch.channelHz ? "OK" : "超了");
    }
    printf("亚音频偏 %.0f~%.0f Hz 都在对讲机亚音解码器的门限之上（它只看频率是否对）。\n",
           pttmod::kCtcssAmp * pttmod::kChannels[0].deviation,
           pttmod::kCtcssAmp * pttmod::kChannels[pttmod::kChannelCount - 1].deviation);
    return 0;
}
