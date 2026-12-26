/**
 * ADS-B 解调器主机侧自测。
 *
 * 不需要手机、不需要 HackRF：把已知的 Mode S 报文按 PPM 规则调制成 2 MSPS 的
 * 复数 IQ（可选加噪、整体反相、换采样率），再喂给 AdsbDemod，检查能否原样解回来。
 *
 *   cd app/src/main/cpp
 *   g++ -std=c++17 -O2 -I . ../../tools/adsb_selftest.cpp adsb_demod.cpp -o /tmp/adsb_selftest
 *   /tmp/adsb_selftest
 *
 * 覆盖的点：
 *   - CRC-24 对真实 ADS-B 报文是否算得出 0
 *   - 2.0 / 2.4 / 4.0 MSPS 三种采样率（验证插值取样不是只对 2.4M 有效）
 *   - 弱信号（SNR 约 10 dB）
 *   - PPM 整体反相（极性自适应）
 *   - 连续多条报文不串包、不重复输出
 *   - 直流偏置（零中频残余 DC）与载波偏移（本振偏离 1090 MHz 时的基带落点）
 */
#include "adsb_demod.h"

#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <random>
#include <string>
#include <vector>

namespace {

int g_failures = 0;

#define CHECK(cond, ...)                          \
    do {                                          \
        if (!(cond)) {                            \
            std::printf("  \033[31mFAIL\033[0m "); \
            std::printf(__VA_ARGS__);             \
            std::printf("\n");                    \
            g_failures++;                         \
        }                                         \
    } while (0)

int hexVal(char c) {
    if (c >= '0' && c <= '9') { return c - '0'; }
    if (c >= 'A' && c <= 'F') { return c - 'A' + 10; }
    if (c >= 'a' && c <= 'f') { return c - 'a' + 10; }
    return -1;
}

bool fromHex(const std::string& s, std::vector<uint8_t>& out) {
    if (s.size() % 2 != 0) { return false; }
    out.assign(s.size() / 2, 0);
    for (size_t i = 0; i < out.size(); i++) {
        const int hi = hexVal(s[2 * i]);
        const int lo = hexVal(s[2 * i + 1]);
        if (hi < 0 || lo < 0) { return false; }
        out[i] = (uint8_t)((hi << 4) | lo);
    }
    return true;
}

std::string toHex(const std::string& line) {
    const size_t comma = line.find(',');
    return comma == std::string::npos ? line : line.substr(0, comma);
}

/** 报文里第 [b] 个比特（MSB-first）。 */
inline int bitAt(const std::vector<uint8_t>& m, int b) {
    return (m[(size_t)(b >> 3)] >> (7 - (b & 7))) & 1;
}

struct Burst {
    double startUs = 0.0;
    int nbits = 0;
    std::vector<uint8_t> bytes;
};

/**
 * 把报文调制成交错 IQ。
 *
 * @param sr        采样率（Hz）
 * @param noiseAmp  I/Q 各一路的高斯噪声标准差；0 表示无噪声
 * @param invert    整体反相，模拟反相放大链路
 * @param gapUs     报文之间的空白间隔
 * @param phase     采样相位（单位：样本）。真实硬件的取样点不会正好落在脉冲中心，
 *                  这个参数把整条时间轴平移半个样本，验证判决对相位不敏感。
 * @param jitter    样本幅度抖动（相对值），模拟 AGC 波动与量化噪声
 * @param dcI/dcQ   叠加的恒定直流偏置（零中频接收机的残余本振泄漏）
 * @param carrierHz 基带载波频率（本振偏离 1090 MHz 时信号在基带中的落点）；0 = 正好在基带中心
 */
std::vector<float> modulate(const std::vector<std::vector<uint8_t>>& messages,
                            double sr, float noiseAmp, bool invert, double gapUs,
                            double phase = 0.0, float jitter = 0.0f,
                            float dcI = 0.0f, float dcQ = 0.0f, double carrierHz = 0.0) {
    std::vector<Burst> bursts;
    double t = 100.0;   // 前面留 100 µs 纯噪声，模拟"扫描起点不是报文边界"
    for (const auto& m : messages) {
        Burst b;
        b.startUs = t;
        b.nbits = (int)m.size() * 8;
        b.bytes = m;
        bursts.push_back(b);
        t += 8.0 + (double)b.nbits + gapUs;
    }
    const double totalUs = t + 100.0;

    const double spu = sr / 1e6;
    const size_t n = (size_t)std::llround(totalUs * spu);
    std::vector<float> iq(n * 2, 0.0f);

    std::mt19937 rng(12345);
    std::normal_distribution<float> nd(0.0f, noiseAmp > 0 ? noiseAmp : 1.0f);
    std::uniform_real_distribution<float> ud(-1.0f, 1.0f);

    const double amp = 0.5;
    for (size_t i = 0; i < n; i++) {
        const double tu = ((double)i + 0.5 + phase) / spu;
        bool high = false;
        for (const auto& b : bursts) {
            const double rel = tu - b.startUs;
            if (rel < 0 || rel >= 8.0 + (double)b.nbits) { continue; }
            if (rel < 8.0) {
                // 前导码：4 个 0.5 µs 脉冲，位置 0 / 1.0 / 3.5 / 4.5 µs
                static const double pos[4] = {0.0, 1.0, 3.5, 4.5};
                for (double p : pos) {
                    if (rel >= p && rel < p + 0.5) { high = true; break; }
                }
            } else {
                const int bit = (int)(rel - 8.0);
                if (bit < b.nbits) {
                    const double ph = rel - 8.0 - (double)bit;
                    const bool one = bitAt(b.bytes, bit) != 0;
                    // PPM：bit=1 脉冲在前半比特，bit=0 在后半比特
                    high = one ? (ph < 0.5) : (ph >= 0.5);
                }
            }
            break;
        }
        float v = high ? amp : 0.0f;
        if (jitter > 0 && v > 0) { v *= (1.0f + jitter * ud(rng)); }
        if (invert) { v = -v; }
        float re = v;
        float im = 0.0f;
        if (carrierHz != 0.0) {
            static const double kTwoPi = 6.283185307179586;
            const double ang = kTwoPi * carrierHz * ((double)i / sr);
            re = (float)((double)v * std::cos(ang));
            im = (float)((double)v * std::sin(ang));
        }
        if (noiseAmp > 0) {
            re += nd(rng);
            im += nd(rng);
        }
        re += dcI;
        im += dcQ;
        iq[2 * i] = re;
        iq[2 * i + 1] = im;
    }
    return iq;
}

/** 跑一遍解调，返回解出的报文（hex 字符串）。 */
std::vector<std::string> run(const std::vector<float>& iq, double sr, bool fixErrors = true) {
    sdr::AdsbDemod demod;
    demod.configure(sr);
    demod.setErrorCorrection(fixErrors, true);

    std::string out;
    // 按 4096 个样本一块喂，模拟引擎的 FEED_BLOCK，顺便验证跨块拼接
    const size_t total = iq.size() / 2;
    for (size_t off = 0; off < total; off += 4096) {
        const size_t n = std::min<size_t>(4096, total - off);
        demod.process(iq.data() + off * 2, (int)n);
    }

    std::vector<std::string> result;
    demod.drain(out);
    size_t start = 0;
    while (start < out.size()) {
        const size_t nl = out.find('\n', start);
        if (nl == std::string::npos) { break; }
        result.push_back(toHex(out.substr(start, nl - start)));
        start = nl + 1;
    }

    const auto st = demod.stats();
    if (result.empty() || std::getenv("ADSB_STATS")) {
        std::printf("    stats: cand=%llu decoded=%llu bad=%llu noise=%.1f dB peak=%.1f dB\n",
                    (unsigned long long)st.candidates, (unsigned long long)st.decoded,
                    (unsigned long long)st.badCrc, st.noiseDb, st.peakDb);
    }
    return result;
}

// 公开教程里的真实报文（DF17）。用来交叉验证 CRC 实现，不依赖本工程的调制器。
const char* kReal[] = {
    "8D4840D6202CC371C32CE0576098",   // 识别报文：KLM1023
    "8D40621D58C382D690C8AC2863A7",   // 位置（even）
    "8D40621D58C386435CC412692AD6",   // 位置（odd）
    "8D485020994409940838175B284F",   // 速度
};

/**
 * 按 CRC-24 补上 parity。
 *
 * 先把末尾 24 位清零，对整条算余数，余数就是该填的 parity —— CRC 的线性性质决定的，
 * 与"发端先算数据 CRC 再附在后面"完全等价。
 */
void appendCrc(std::vector<uint8_t>& m, int nbits) {
    for (int i = nbits - 24; i < nbits; i++) {
        m[(size_t)(i >> 3)] &= (uint8_t)~(0x80u >> (i & 7));
    }
    const uint32_t rem = sdr::AdsbDemod::checksum(m.data(), nbits);
    for (int i = 0; i < 24; i++) {
        if ((rem >> (23 - i)) & 1u) {
            const int b = nbits - 24 + i;
            m[(size_t)(b >> 3)] |= (uint8_t)(0x80u >> (b & 7));
        }
    }
}

void testCrc() {
    std::printf("[1] CRC-24\n");
    for (const char* h : kReal) {
        std::vector<uint8_t> m;
        if (!fromHex(h, m)) {
            CHECK(false, "hex 解析失败: %s", h);
            continue;
        }
        const uint32_t rem = sdr::AdsbDemod::checksum(m.data(), (int)m.size() * 8);
        CHECK(rem == 0, "%s 的 CRC 余数 = 0x%06X（应为 0）", h, rem);
    }

    // 故意翻一位，余数必须非 0
    std::vector<uint8_t> m;
    fromHex(kReal[0], m);
    m[4] ^= 0x01;
    CHECK(sdr::AdsbDemod::checksum(m.data(), (int)m.size() * 8) != 0, "单比特错误未被检出");
}

void realMessages(std::vector<std::vector<uint8_t>>& msgs, std::vector<std::string>& expect) {
    for (const char* h : kReal) {
        std::vector<uint8_t> m;
        fromHex(h, m);
        msgs.push_back(m);
        expect.push_back(h);
    }

    // 短报文（DF11，56 bit）：验证"先解 56 bit 判 DF、DF>=16 才续解到 112"这条分支。
    // 真实环境里 DF11 是 all-call reply，长度只有长报文的一半。
    {
        std::vector<uint8_t> m = {0x5D, 0x48, 0x40, 0xD6, 0x00, 0x00, 0x00};
        appendCrc(m, 56);
        char buf[8];
        std::string h;
        for (uint8_t b : m) {
            std::snprintf(buf, sizeof(buf), "%02X", b);
            h += buf;
        }
        msgs.push_back(m);
        expect.push_back(h);
    }
}

void testOneRate(double sr, float noise, bool invert, double phase = 0.0, float jitter = 0.0f) {
    std::printf("[2] %.1f MSPS  noise=%.3f  invert=%d  phase=%.1f  jitter=%.2f\n",
                sr / 1e6, noise, (int)invert, phase, jitter);

    std::vector<std::vector<uint8_t>> msgs;
    std::vector<std::string> expect;
    realMessages(msgs, expect);

    const auto iq = modulate(msgs, sr, noise, invert, 400.0, phase, jitter);
    const auto got = run(iq, sr);

    CHECK(!got.empty(), "一条报文都没解出来");
    for (const auto& e : expect) {
        bool found = false;
        for (const auto& g : got) {
            if (g == e) { found = true; break; }
        }
        CHECK(found, "未解出 %s", e.c_str());
    }
    // 不能有重复
    for (size_t i = 0; i < got.size(); i++) {
        for (size_t j = i + 1; j < got.size(); j++) {
            CHECK(got[i] != got[j], "重复输出 %s", got[i].c_str());
        }
    }
    std::printf("    解出 %zu 条 / 期望 %zu 条\n", got.size(), expect.size());
}

/**
 * 直流偏置与载波偏移。
 *
 * 零中频接收机在基带 0 Hz 留有残余直流（本振泄漏、ADC 失配），它会抬高低电平、
 * 压缩 PPM 两个半比特的落差。硬件侧可以把本振挪开 500 kHz 让直流偏置不再压在
 * 信号中心（PlutoSDR 等能提供 ≥3.5 MS/s 的源），解调器自身则按块扣除 I/Q 均值。
 * 这里同时验证两种措施：直流偏置下仍能解出，且基带载波不在 0 Hz（落在 ±500 kHz）
 * 且采样率不是 2 MSPS 时也照样解出。
 */
void testDcAndCarrierOffset() {
    std::vector<std::vector<uint8_t>> msgs;
    std::vector<std::string> expect;
    realMessages(msgs, expect);

    struct Case {
        const char* name;
        double sr;
        float dcI, dcQ;
        double carrierHz;
        float noise;
    };
    const Case cases[] = {
        {"2.0 MSPS 直流偏置 (+0.35,-0.25)",       2.0e6,  0.35f, -0.25f,      0.0, 0.0f},
        {"2.0 MSPS 直流偏置 (-0.20,+0.15) + 弱噪声", 2.0e6, -0.20f, 0.15f,     0.0, 0.03f},
        {"2.56 MSPS 直流偏置 (+0.10,+0.10)",      2.56e6,  0.10f,  0.10f,      0.0, 0.0f},
        {"3.84 MSPS 载波 +500 kHz + 直流偏置",    3.84e6,  0.20f,  0.15f,  5.0e5, 0.0f},
        {"3.84 MSPS 载波 -500 kHz + 直流偏置",    3.84e6, -0.15f,  0.20f, -5.0e5, 0.0f},
    };
    for (const auto& c : cases) {
        std::printf("[5] %s\n", c.name);
        const auto iq = modulate(msgs, c.sr, c.noise, false, 400.0, 0.0, 0.0f,
                                 c.dcI, c.dcQ, c.carrierHz);
        const auto got = run(iq, c.sr);
        CHECK(!got.empty(), "一条报文都没解出来");
        for (const auto& e : expect) {
            bool found = false;
            for (const auto& g : got) {
                if (g == e) { found = true; break; }
            }
            CHECK(found, "未解出 %s", e.c_str());
        }
        std::printf("    解出 %zu 条 / 期望 %zu 条\n", got.size(), expect.size());
    }
}

}  // namespace

/**
 * 吞吐：**这是手机能不能用的硬指标**。
 *
 * 解调是挂在引擎 worker 线程上的同步处理，慢一块就等于丢一块 IQ —— 表现不是"卡"，
 * 而是"解码率莫名偏低"。所以要求至少 2 倍实时余量（手机单核比 PC 慢 3~5 倍，
 * PC 上 2 倍 ≈ 手机上刚好跟得上）。
 */
void testPerformance() {
    std::printf("[4] 吞吐（2 MSPS）\n");

    std::vector<std::vector<uint8_t>> msgs;
    for (int i = 0; i < 200; i++) {
        std::vector<uint8_t> m;
        fromHex(kReal[i % (int)(sizeof(kReal) / sizeof(kReal[0]))], m);
        msgs.push_back(m);
    }
    // 报文间隔 4 ms → 约 240 条/秒，接近 1090 MHz 繁忙空域的实际上限
    const auto iq = modulate(msgs, 2.0e6, 0.02f, false, 4000.0);
    const double audioSec = (double)(iq.size() / 2) / 2.0e6;

    const auto t0 = std::chrono::steady_clock::now();
    const auto got = run(iq, 2.0e6);
    const auto t1 = std::chrono::steady_clock::now();
    const double sec = std::chrono::duration<double>(t1 - t0).count();

    std::printf("    %.2f s 音频 / %.3f s 处理 → %.1fx 实时\n",
                audioSec, sec, audioSec / sec);
    std::printf("    %.2f µs/样本\n", sec * 1e6 / (double)(iq.size() / 2));
    CHECK(got.size() == msgs.size(), "解出 %zu 条，期望 %zu 条", got.size(), msgs.size());
    CHECK(sec < audioSec * 0.5, "处理只有 %.1fx 实时，手机上会丢数据",
          audioSec / sec);
}

/** 单比特纠错：人为翻一位，开启纠错应能还原，关闭纠错则必须解不出。 */void testErrorCorrection() {
    std::printf("[3] 单比特纠错\n");
    std::vector<uint8_t> m;
    fromHex(kReal[1], m);
    m[5] ^= 0x10;   // 数据区翻一位

    const auto iq = modulate({m}, 2.0e6, 0.02f, false, 400.0);

    const auto fixed = run(iq, 2.0e6, true);
    CHECK(fixed.size() == 1, "开启纠错应解出 1 条，实际 %zu 条", fixed.size());
    if (fixed.size() == 1) {
        CHECK(fixed[0] == kReal[1], "纠错后应还原为 %s，实际 %s", kReal[1], fixed[0].c_str());
    }

    const auto raw = run(iq, 2.0e6, false);
    CHECK(raw.empty(), "关闭纠错时不应解出，实际解出 %zu 条", raw.size());
}

int main(int argc, char** argv) {
    std::printf("=== ADS-B 解调器自测（dump1090 移植）===\n");

    // 只跑最刁钻的那一档，配合 -DADSB_DEBUG 看内部状态
    if (argc > 1 && std::strcmp(argv[1], "dbg") == 0) {
        const double sr = argc > 2 ? std::atof(argv[2]) : 2.0e6;
        testOneRate(sr, 0.0f, false, 0.5, 0.0f);
        std::printf("=== 结束 ===\n");
        return 0;
    }

    testCrc();

    testOneRate(2.0e6, 0.0f, false);

    // 噪声：信号幅度 0.5，I/Q 噪声各 0.05 → 单路 SNR ≈ 20 dB，包络上看约 10 dB
    testOneRate(2.0e6, 0.05f, false);
    // 反相链路
    testOneRate(2.0e6, 0.0f, true);
    // 采样相位偏半个样本 + 10% 幅度抖动：真实硬件的取样点不会正好落在脉冲中心
    testOneRate(2.0e6, 0.02f, false, 0.5, 0.10f);

    testErrorCorrection();
    testDcAndCarrierOffset();
    testPerformance();

    std::printf("=== %s（%d 项失败）===\n", g_failures == 0 ? "通过" : "失败", g_failures);
    return g_failures == 0 ? 0 : 1;
}
