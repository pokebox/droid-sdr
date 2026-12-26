#include "adsb_demod.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>

namespace sdr {
namespace {

/**
 * Mode S 前导码长度（µs）与两种报文长度（bit）。
 * 名字与 dump1090 的 MODES_PREAMBLE_US / MODES_LONG_MSG_BITS 一一对应。
 */
constexpr int kPreambleUs = 8;
constexpr int kPreambleSamples = kPreambleUs * 2;   // 2 MSPS：0.5 µs/样本
constexpr int kShortBits = 56;
constexpr int kLongBits = 112;
constexpr int kLongBytes = kLongBits / 8;

/**
 * CRC-24 的按位贡献表，逐字取自 dump1090 的 modes_checksum_table[]。
 *
 * 用法：报文第 j 位为 1 就 XOR 表中第 j 项；最后 24 项为 0，因为 parity 本身
 * 不参与计算。56 位报文用表的后 56 项（offset = 112 - 56）。
 */
const uint32_t kCrcTable[kLongBits] = {
    0x3935ea, 0x1c9af5, 0xf1b77e, 0x78dbbf, 0xc397db, 0x9e31e9, 0xb0e2f0, 0x587178,
    0x2c38bc, 0x161c5e, 0x0b0e2f, 0xfa7d13, 0x82c48d, 0xbe9842, 0x5f4c21, 0xd05c14,
    0x682e0a, 0x341705, 0xe5f186, 0x72f8c3, 0xc68665, 0x9cb936, 0x4e5c9b, 0xd8d449,
    0x939020, 0x49c810, 0x24e408, 0x127204, 0x093902, 0x049c81, 0xfdb444, 0x7eda22,
    0x3f6d11, 0xe04c8c, 0x702646, 0x381323, 0xe3f395, 0x8e03ce, 0x4701e7, 0xdc7af7,
    0x91c77f, 0xb719bb, 0xa476d9, 0xadc168, 0x56e0b4, 0x2b705a, 0x15b82d, 0xf52612,
    0x7a9309, 0xc2b380, 0x6159c0, 0x30ace0, 0x185670, 0x0c2b38, 0x06159c, 0x030ace,
    0x018567, 0xff38b7, 0x80665f, 0xbfc92b, 0xa01e91, 0xaff54c, 0x57faa6, 0x2bfd53,
    0xea04ad, 0x8af852, 0x457c29, 0xdd4410, 0x6ea208, 0x375104, 0x1ba882, 0x0dd441,
    0xf91024, 0x7c8812, 0x3e4409, 0xe0d800, 0x706c00, 0x383600, 0x1c1b00, 0x0e0d80,
    0x0706c0, 0x038360, 0x01c1b0, 0x00e0d8, 0x00706c, 0x003836, 0x001c1b, 0xfff409,
    0x000000, 0x000000, 0x000000, 0x000000, 0x000000, 0x000000, 0x000000, 0x000000,
    0x000000, 0x000000, 0x000000, 0x000000, 0x000000, 0x000000, 0x000000, 0x000000,
    0x000000, 0x000000, 0x000000, 0x000000, 0x000000, 0x000000, 0x000000, 0x000000
};

constexpr const char* kHex = "0123456789ABCDEF";

/**
 * 幅度查找表：128×128 的 |I|/|Q| 组合 → 幅度。
 *
 * dump1090 也是查表（Modes.maglut），因为每秒钟要做几百万次 hypot。
 * 表按 0-127 的整数 I/Q 建，幅度最大 sqrt(127²+127²)≈180，不会越界 255。
 */
const uint16_t* magLut() {
    static const std::vector<uint16_t> lut = [] {
        std::vector<uint16_t> v(129 * 129);
        for (int i = 0; i <= 128; i++) {
            for (int q = 0; q <= 128; q++) {
                // 与 dump1090 的 round(sqrt(i*i+q*q)*360) 逐字一致
                const double m = std::sqrt((double)i * i + (double)q * q) * 360.0;
                int s = (int)(m + 0.5);
                if (s > 65535) { s = 65535; }
                v[(size_t)i * 129 + q] = (uint16_t)s;
            }
        }
        return v;
    }();
    return lut.data();
}

/** dump1090 modesChecksum()：数据 CRC 与传输 parity 的异或，即 syndrome。 */
uint32_t syndromeOf(const uint8_t* msg, int bits) {
    const int offset = (bits == kLongBits) ? 0 : (kLongBits - kShortBits);
    uint32_t crc = 0;
    for (int j = 0; j < bits - 24; j++) {
        if (msg[j >> 3] & (0x80u >> (j & 7))) {
            crc ^= kCrcTable[j + offset];
        }
    }
    const int n = bits / 8;
    const uint32_t rem = ((uint32_t)msg[n - 3] << 16) |
                         ((uint32_t)msg[n - 2] << 8) |
                          (uint32_t)msg[n - 1];
    return (crc ^ rem) & 0x00FFFFFFu;
}

/** dump1090 scaleSample()：定点缩放并钳位（16 位幅度）。 */
inline uint16_t scaleSample(uint16_t v, uint16_t scale) {
    const uint32_t r = (uint32_t)v * scale / 16384u;
    return (uint16_t)(r > 65535 ? 65535 : r);
}

struct ErrEntry {
    uint32_t syndrome;
    uint8_t bits;
    uint8_t pos[2];
};

/**
 * dump1090 modesInitErrorInfo()：预计算 1/2 比特错误的 syndrome 表。
 *
 * **从第 5 位开始**：DF 类型字段出错会改变报文长度，纠它反而更危险。
 * 107 个单比特 + C(107,2)=5671 个双比特 = 5778 项。
 *
 * 相同 syndrome 时按「比特数少的优先」排序 —— 单比特 i 与双比特 (i, parity)
 * 的 syndrome 相同（parity 位的表项是 0），先命中单比特才能通过 maxfix=1 的检查。
 */
const std::vector<ErrEntry>& errorTable() {
    static const std::vector<ErrEntry> table = [] {
        std::vector<ErrEntry> t;
        t.reserve(5778);
        uint8_t msg[kLongBytes] = {0};
        for (int i = 5; i < kLongBits; i++) {
            msg[i >> 3] ^= (uint8_t)(0x80u >> (i & 7));

            ErrEntry e1{};
            e1.syndrome = syndromeOf(msg, kLongBits);
            e1.bits = 1;
            e1.pos[0] = (uint8_t)i;
            e1.pos[1] = 0xFF;
            t.push_back(e1);

            for (int j = i + 1; j < kLongBits; j++) {
                msg[j >> 3] ^= (uint8_t)(0x80u >> (j & 7));
                ErrEntry e2{};
                e2.syndrome = syndromeOf(msg, kLongBits);
                e2.bits = 2;
                e2.pos[0] = (uint8_t)i;
                e2.pos[1] = (uint8_t)j;
                t.push_back(e2);
                msg[j >> 3] ^= (uint8_t)(0x80u >> (j & 7));
            }
            msg[i >> 3] ^= (uint8_t)(0x80u >> (i & 7));
        }
        std::sort(t.begin(), t.end(), [](const ErrEntry& a, const ErrEntry& b) {
            if (a.syndrome != b.syndrome) { return a.syndrome < b.syndrome; }
            return a.bits < b.bits;
        });
        return t;
    }();
    return table;
}

}  // namespace

// ---------------------------------------------------------------- 配置

void AdsbDemod::configure(double sampleRateHz) {
    std::lock_guard<std::recursive_mutex> dlck(_dataMtx);
    _inRate = sampleRateHz > 1e5 ? sampleRateHz : 2.0e6;
    // 2 MSPS 直接走 dump1090 固定网格；高于 2 MSPS（Pluto 的 2.56 MSPS 等）走
    // 符号中心插值通用路径；低于 2 MSPS 每比特不足两个样本，rateOk=false。
    _rateOk = _inRate >= 2.0e6 - 1.0e3;
    _general = _rateOk && std::fabs(_inRate - 2.0e6) >= 1.0e3;
    _sps = _inRate / 2.0e6;
    reset();
}

void AdsbDemod::setErrorCorrection(bool on, bool aggressive) {
    _fixErrors.store(on);
    _aggressive.store(aggressive);
}

void AdsbDemod::reset() {
    std::lock_guard<std::recursive_mutex> dlck(_dataMtx);
    std::lock_guard<std::mutex> lk(_outMtx);
    _mag.clear();
    _scan = 0;
    _noise = 0.0f;
    _peak = 0.0f;
    _dcMag = 0.0f;
    _primed = false;
    _out.clear();
    std::lock_guard<std::mutex> sk(_statMtx);
    _stats = Stats{};
}

// ---------------------------------------------------------------- 幅度

void AdsbDemod::appendMagnitude(const float* iq, int count) {
    const uint16_t* lut = magLut();
    const size_t oldSize = _mag.size();
    _mag.reserve(_mag.size() + (size_t)count + 2);

    /*
     * 按块扣除 I/Q 直流均值。
     *
     * 零中频接收机（尤其是 PlutoSDR 的 AD9363 在高增益手动档下）在基带 0 Hz
     * 留有残余直流：本振泄漏与 ADC 失配混在一起，无法完全靠片上校准消掉。
     * 它在包络上叠加一个恒定向量 —— 抬高低电平、压缩 PPM 两个半比特的落差，
     * 强直流下前导码的"高点 > 低点"判据会直接失效。
     *
     * 用块均值而不是高通滤波器：ADS-B 报文占空比极低（每块几毫秒里只有
     * 百微秒量级的脉冲，且随机相位），块均值的主分量就是直流本身；直接减掉
     * 不改变脉冲形状，也不会像低阶 IIR 那样在脉冲尾部留下垂坠。
     */
    double sumI = 0.0;
    double sumQ = 0.0;
    for (int i = 0; i < count; i++) {
        sumI += (double)iq[2 * i];
        sumQ += (double)iq[2 * i + 1];
    }
    const float dcI = count > 0 ? (float)(sumI / (double)count) : 0.0f;
    const float dcQ = count > 0 ? (float)(sumQ / (double)count) : 0.0f;
    _dcMag = std::sqrt(dcI * dcI + dcQ * dcQ);

    for (int i = 0; i < count; i++) {
        int ii = (int)(std::fabs(iq[2 * i] - dcI) * 127.0f + 0.5f);
        int qq = (int)(std::fabs(iq[2 * i + 1] - dcQ) * 127.0f + 0.5f);
        if (ii > 128) { ii = 128; }
        if (qq > 128) { qq = 128; }
        _mag.push_back(lut[(size_t)ii * 129 + qq]);
    }

    // 噪声底/峰值：只用于界面显示与诊断，不参与判决（dump1090 的门限是绝对值）
    if (_mag.size() > oldSize) {
        float sum = 0.0f;
        const size_t from = _mag.size() > 4096 ? _mag.size() - 4096 : 0;
        for (size_t k = from; k < _mag.size(); k++) {
            sum += _mag[k];
        }
        const float mean = sum / (float)(_mag.size() - from);
        if (!_primed) {
            _noise = mean;
            _primed = true;
        } else {
            _noise += (mean - _noise) * 0.05f;
        }
        _peak = std::max(_peak * 0.98f, (float)_mag.back());
    }
}

// ---------------------------------------------------------------- 前导码

bool AdsbDemod::detectPreamble(int j, int& high) const {
    const uint16_t* m = &_mag[(size_t)j];

    /*
     * dump1090 detectModeS() 的前 10 个样本关系式，逐项照抄。
     * 2 MSPS 下前导码 4 个脉冲落在样本 0 / 2 / 7 / 9：
     *
     *   0  ▔▔▔        4  ▁        7  ▔▔▔
     *   1  ▁          5  ▁        8  ▁
     *   2  ▔▔▔        6  ▁        9  ▔▔▔
     *   3  ▁▁▁▁▁▁▁▁▁▁
     *
     * 逐点比较而不是取窗口积分：脉冲只有 0.5 µs（1 个样本），
     * 任何平滑都会把相邻比特的能量混进来。
     */
    if (!(m[0] > m[1] && m[1] < m[2] && m[2] > m[3] && m[3] < m[0] &&
          m[4] < m[0] && m[5] < m[0] && m[6] < m[0] &&
          m[7] > m[8] && m[8] < m[9] && m[9] > m[6])) {
        return false;
    }

    // 两个脉冲之间的样本必须低于高点平均值的 2/3。
    // 不测紧贴高点的样本（相位偏时那里本来就有能量）。
    high = (m[0] + m[2] + m[7] + m[9]) / 6;
    if (m[4] >= high || m[5] >= high) { return false; }

    // 前导码与数据之间（样本 10-15）也必须是空的
    if (m[11] >= high || m[12] >= high || m[13] >= high || m[14] >= high) { return false; }

    return true;
}

// ---------------------------------------------------------------- 比特

void AdsbDemod::demodBits(int j, uint8_t* bits, int& errors) const {
    errors = 0;
    const int base = j + kPreambleSamples;

    for (int i = 0; i < kLongBits * 2; i += 2) {
        const int low = _mag[(size_t)(base + i)];
        const int high = _mag[(size_t)(base + i + 1)];
        int delta = low - high;
        if (delta < 0) { delta = -delta; }

        if (i > 0 && delta < 256) {
            // 两个半比特几乎一样 —— 极可能是噪声，沿用上一比特（dump1090 原逻辑）
            bits[i / 2] = bits[i / 2 - 1];
        } else if (low == high) {
            // 完全相等在真实信号里不可能出现，判定为解调错误
            bits[i / 2] = 2;
            if (i < kShortBits * 2) { errors++; }
        } else if (low > high) {
            bits[i / 2] = 1;   // PPM：脉冲在前半比特 = 1
        } else {
            bits[i / 2] = 0;
        }
    }
}

// ---------------------------------------------------------------- 相位校正

void AdsbDemod::applyPhaseCorrection(int j) {
    /*
     * dump1090 applyPhaseCorrection()，原始算法由 Oliver Jowett 提出。
     *
     * 前导码里有 4 个已知的 1（样本 0/2/7/9）。如果采样点偏早，能量会漏到
     * 前一个样本（-1 和 6）；偏晚则漏到后一个（3 和 10）。用这两组泄漏量
     * 估算相位偏差，然后按每个比特的值把相邻样本缩放回去。
     *
     * 与"搜索最佳相位"的区别：这是事后修正，不需要重采样，也不改变时间轴。
     */
    uint16_t* m = &_mag[(size_t)j];

    const uint32_t onTime = (uint32_t)m[0] + m[2] + m[7] + m[9];
    const uint32_t early = ((uint32_t)m[-1] + m[6]) * 2;
    const uint32_t late = ((uint32_t)m[3] + m[10]) * 2;
    const int base = kPreambleSamples;
    const int end = base + kLongBits * 2;

    if (early > late) {
        const uint32_t denom = early + onTime;
        const uint16_t scaleUp = (uint16_t)(16384u + 16384u * early / denom);
        const uint16_t scaleDown = (uint16_t)(16384u - 16384u * early / denom);

        m[end - 1] = scaleSample(m[end - 1], scaleUp);
        for (int k = end - 2; k > base; k -= 2) {
            if (m[k] > m[k + 1]) {
                m[k - 1] = scaleSample(m[k - 1], scaleDown);
            } else {
                m[k - 1] = scaleSample(m[k - 1], scaleUp);
            }
        }
    } else {
        const uint32_t denom = late + onTime;
        const uint16_t scaleUp = (uint16_t)(16384u + 16384u * late / denom);
        const uint16_t scaleDown = (uint16_t)(16384u - 16384u * late / denom);

        m[base] = scaleSample(m[base], scaleUp);
        for (int k = base; k < end - 2; k += 2) {
            if (m[k] > m[k + 1]) {
                m[k + 2] = scaleSample(m[k + 2], scaleUp);
            } else {
                m[k + 2] = scaleSample(m[k + 2], scaleDown);
            }
        }
    }
}

// ---------------------------------------------------------------- 纠错

int AdsbDemod::fixBitErrors(uint8_t* msg, int bits, int maxfix, int* fixedbits) const {
    const uint32_t syn = syndromeOf(msg, bits);
    if (syn == 0) { return 0; }

    const auto& table = errorTable();
    auto it = std::lower_bound(
        table.begin(), table.end(), syn,
        [](const ErrEntry& e, uint32_t s) { return e.syndrome < s; });
    if (it == table.end() || it->syndrome != syn) { return 0; }
    if ((int)it->bits > maxfix) { return 0; }

    // 表是按 112 位建的；56 位报文的位置要减去 offset，越界的说明命中了长报文的位
    const int offset = kLongBits - bits;
    for (int k = 0; k < it->bits; k++) {
        const int p = (int)it->pos[k] - offset;
        if (p < 0 || p >= bits) { return 0; }
    }

    for (int k = 0; k < it->bits; k++) {
        const int p = (int)it->pos[k] - offset;
        msg[p >> 3] ^= (uint8_t)(0x80u >> (p & 7));
        if (fixedbits) { fixedbits[k] = p; }
    }
    return it->bits;
}

int AdsbDemod::msgLenByType(int df) {
    switch (df) {
        case 16: case 17: case 18: case 19: case 20: case 21:
            return kLongBits;
        default:
            return kShortBits;
    }
}

// ---------------------------------------------------------------- 输出

void AdsbDemod::emit(const uint8_t* msg, int bytes, int level, bool corrected) {
    char line[96];
    int n = 0;
    for (int i = 0; i < bytes; i++) {
        line[n++] = kHex[msg[i] >> 4];
        line[n++] = kHex[msg[i] & 0x0F];
    }

    // 8 位幅度满量程 255：换算成 dBFS 只用于列表排序和"信号弱不弱"的直观判断，
    // 不是校准过的 dBm（那需要知道天线增益与馈线损耗）。
    const float db = level > 0 ? 20.0f * std::log10((float)level / 65160.0f) : -140.0f;
    const int db10 = (int)std::lround(std::max(-140.0f, std::min(0.0f, db)) * 10.0f);
    std::snprintf(line + n, sizeof(line) - (size_t)n, ",%d,%d\n", db10, corrected ? 1 : 0);

    std::lock_guard<std::mutex> lk(_outMtx);
    if (_out.size() > 512 * 1024) {
        _out.clear();
        std::lock_guard<std::mutex> sk(_statMtx);
        _stats.dropped++;
    }
    _out.append(line);
}

// ---------------------------------------------------------------- 主循环

void AdsbDemod::process(const float* iqInterleaved, int count) {
    if (iqInterleaved == nullptr || count <= 0) { return; }
    // 与 configure()/reset() 互斥：换采样率会清空 _mag，而这里正在往里追加
    std::lock_guard<std::recursive_mutex> dlck(_dataMtx);
    appendMagnitude(iqInterleaved, count);

    // 通用路径：输入不是 2 MSPS（如 Pluto 2.56 MSPS）。
    // dump1090 原文按 2 MSPS 的 0.5 µs 样本网格写死索引；这里不重采样到 2 MSPS
    // （2.56M 下的 0.5 µs 脉冲只占 1.28 个样本，插值到 2M 会把脉冲抹宽/振铃），
    // 而是在原始 2.56M 幅度上按符号中心（每 0.5 µs 槽的中点）做线性插值采样：
    // 前导码槽 0/2/7/9 高、槽 1/3/4/5/6/8 低，随后每比特比较前/后半槽中心。
    // 起始点按输入样本扫描，候选前导码再在 ±0.5 输入样本的细分相位上重试。
    if (_general) {
        const double sps = _sps;
        const int n = (int)_mag.size();
        const int need = (int)std::ceil((double)(kPreambleUs + kLongBits) * 2.0 * sps) + 8;
        auto interpMag = [&](double pos) -> float {
            if (pos <= 0.0) { return (float)_mag.front(); }
            const int i = (int)pos;
            if (i + 1 >= n) { return (float)_mag[(size_t)std::min(i, n - 1)]; }
            const float f = (float)(pos - (double)i);
            const float a = (float)_mag[(size_t)i];
            const float b = (float)_mag[(size_t)(i + 1)];
            return a + (b - a) * f;
        };
        auto slotAt = [&](double start, int slot) -> float {
            return interpMag(start + ((double)slot + 0.5) * sps);
        };
        auto checkPreamble = [&](double start, float& high) -> bool {
            const float m0 = slotAt(start, 0);
            const float m1 = slotAt(start, 1);
            const float m2 = slotAt(start, 2);
            const float m3 = slotAt(start, 3);
            const float m4 = slotAt(start, 4);
            const float m5 = slotAt(start, 5);
            const float m6 = slotAt(start, 6);
            const float m7 = slotAt(start, 7);
            const float m8 = slotAt(start, 8);
            const float m9 = slotAt(start, 9);
            if (!(m0 > m1 && m1 < m2 && m2 > m3 && m3 < m0 &&
                  m4 < m0 && m5 < m0 && m6 < m0 &&
                  m7 > m8 && m8 < m9 && m9 > m6)) {
                return false;
            }
            high = (m0 + m2 + m7 + m9) / 6.0f;
            if (m4 >= high || m5 >= high) { return false; }
            if (slotAt(start, 11) >= high || slotAt(start, 12) >= high ||
                slotAt(start, 13) >= high || slotAt(start, 14) >= high) {
                return false;
            }
            return true;
        };

        int candidates = 0;
        int decoded = 0;
        int correctedCount = 0;
        int badCrc = 0;
        static const double kOffs[5] = {0.0, -0.5, 0.5, -0.25, 0.25};
        int j = _scan;
        while (j + need < n) {
            float high = 0.0f;
            if (!checkPreamble((double)j, high)) { j++; continue; }
            candidates++;
            bool good = false;
            int advance = 1;
            for (int oi = 0; oi < 5 && !good; oi++) {
                const double start = (double)j + kOffs[oi];
                float h = high;
                if (kOffs[oi] != 0.0 && !checkPreamble(start, h)) { continue; }

                uint8_t bits[kLongBits];
                int errors = 0;
                for (int b = 0; b < kLongBits; b++) {
                    const float a = slotAt(start, 16 + 2 * b);
                    const float c = slotAt(start, 17 + 2 * b);
                    float d = a - c;
                    if (d < 0.0f) { d = -d; }
                    if (b > 0 && d < 256.0f) {
                        bits[b] = bits[b - 1];
                    } else if (a == c) {
                        bits[b] = 2;
                        if (b < kShortBits) { errors++; }
                    } else if (a > c) {
                        bits[b] = 1;
                    } else {
                        bits[b] = 0;
                    }
                }
                uint8_t msg[kLongBytes];
                for (int i = 0; i < kLongBits; i += 8) {
                    msg[i / 8] = (uint8_t)(((bits[i] & 1) << 7) |
                                           ((bits[i + 1] & 1) << 6) |
                                           ((bits[i + 2] & 1) << 5) |
                                           ((bits[i + 3] & 1) << 4) |
                                           ((bits[i + 4] & 1) << 3) |
                                           ((bits[i + 5] & 1) << 2) |
                                           ((bits[i + 6] & 1) << 1) |
                                            (bits[i + 7] & 1));
                }
                const int df = msg[0] >> 3;
                const int msgbits = msgLenByType(df);
                const int bytes = msgbits / 8;

                float dsum = 0.0f;
                for (int b = 0; b < msgbits; b++) {
                    float d = slotAt(start, 16 + 2 * b) - slotAt(start, 17 + 2 * b);
                    if (d < 0.0f) { d = -d; }
                    dsum += d;
                }
                const float delta = dsum / (msgbits / 2.0f);
                if (delta < 10.0f * 255.0f) { continue; }
                if (errors != 0 && !(_aggressive.load() && errors < 3)) { continue; }

                bool crcok = syndromeOf(msg, msgbits) == 0;
                bool corrected = false;
                if (!crcok && _fixErrors.load() && (df == 11 || df == 17 || df == 18)) {
                    const int maxfix = _aggressive.load() ? 2 : 1;
                    int fixedPos[2] = {-1, -1};
                    const int nfixed = fixBitErrors(msg, msgbits, maxfix, fixedPos);
                    if (nfixed > 0) {
                        crcok = syndromeOf(msg, msgbits) == 0;
                        corrected = crcok;
                    }
                }
                if (!crcok && df == 11 && syndromeOf(msg, msgbits) < 80) {
                    crcok = true;
                }
                if (crcok) {
                    if (df == 11 || df == 17 || df == 18) {
                        emit(msg, bytes, (int)h, corrected);
                        decoded++;
                        if (corrected) { correctedCount++; }
                    }
                    advance = (int)std::llround((double)(kPreambleUs + msgbits) * 2.0 * sps);
                    good = true;
                }
            }
            if (!good) { badCrc++; }
            j += good ? advance : 1;
        }
        _scan = j;
        if (_scan > 65536) {
            _mag.erase(_mag.begin(), _mag.begin() + _scan);
            _scan = 0;
        }
        {
            std::lock_guard<std::mutex> lk(_statMtx);
            _stats.blocks++;
            _stats.samples += (uint64_t)count;
            _stats.candidates += (uint64_t)candidates;
            _stats.decoded += (uint64_t)decoded;
            _stats.corrected += (uint64_t)correctedCount;
            _stats.badCrc += (uint64_t)badCrc;
            _stats.noiseDb = _noise > 0.5f ? 20.0f * std::log10(_noise / 65160.0f) : -140.0f;
            _stats.peakDb = _peak > 0.5f ? 20.0f * std::log10(_peak / 65160.0f) : -140.0f;
            _stats.rateOk = _rateOk;
            _stats.dcMag = _dcMag;
        }
        return;
    }

    const int need = kPreambleSamples + kLongBits * 2;   // 240 个样本 = 120 µs
    const int n = (int)_mag.size();

    uint8_t bits[kLongBits];
    uint8_t msg[kLongBytes];
    uint16_t backup[kLongBits * 2];

    int candidates = 0;
    int decoded = 0;
    int correctedCount = 0;
    int badCrc = 0;
    int phaseFixed = 0;

    int j = _scan;
    while (j + need < n) {
        int high = 0;
        if (!detectPreamble(j, high)) {
            j++;
            continue;
        }
        candidates++;

        bool good = false;
        int advance = 1;

        // dump1090：第一次按原样解，失败则做相位校正再解一次
        for (int attempt = 0; attempt < 2 && !good; attempt++) {
            if (attempt == 1) {
                if (j == 0) { break; }   // 校正要读 m[-1]
                std::memcpy(backup, &_mag[(size_t)(j + kPreambleSamples)], sizeof(backup));
                applyPhaseCorrection(j);
                phaseFixed++;
            }

            int errors = 0;
            demodBits(j, bits, errors);

            // 打包成字节（bits 里的 2 表示解调错误，按 dump1090 的做法当 0 处理）
            for (int i = 0; i < kLongBits; i += 8) {
                msg[i / 8] = (uint8_t)(((bits[i] & 1) << 7) |
                                       ((bits[i + 1] & 1) << 6) |
                                       ((bits[i + 2] & 1) << 5) |
                                       ((bits[i + 3] & 1) << 4) |
                                       ((bits[i + 4] & 1) << 3) |
                                       ((bits[i + 5] & 1) << 2) |
                                       ((bits[i + 6] & 1) << 1) |
                                        (bits[i + 7] & 1));
            }

            const int df = msg[0] >> 3;
            const int msgbits = msgLenByType(df);
            const int bytes = msgbits / 8;

            // 信噪比门限：两个半比特的平均落差太小说明只是噪声被误判成前导码。
            // dump1090 用 delta < 10*255（8 位幅度），这里数值完全一致。
            int delta = 0;
            for (int i = 0; i < msgbits * 2; i += 2) {
                delta += std::abs((int)_mag[(size_t)(j + kPreambleSamples + i)] -
                                  (int)_mag[(size_t)(j + kPreambleSamples + i + 1)]);
            }
            delta /= msgbits / 2;
            if (delta < 10 * 255) {
                if (attempt == 1) {
                    std::memcpy(&_mag[(size_t)(j + kPreambleSamples)], backup, sizeof(backup));
                }
                continue;
            }

            // 前 56 位里出现"两半完全相等"就当前导码误判处理；
            // aggressive 时容忍少量（dump1090 的 errors < 3）
            if (errors != 0 && !(_aggressive.load() && errors < 3)) {
                if (attempt == 1) {
                    std::memcpy(&_mag[(size_t)(j + kPreambleSamples)], backup, sizeof(backup));
                }
                continue;
            }

            bool crcok = syndromeOf(msg, msgbits) == 0;
            bool corrected = false;
            if (!crcok && _fixErrors.load() &&
                (df == 11 || df == 17 || df == 18)) {
                const int maxfix = _aggressive.load() ? 2 : 1;
                int fixedPos[2] = {-1, -1};
                const int nfixed = fixBitErrors(msg, msgbits, maxfix, fixedPos);
                if (nfixed > 0) {
                    crcok = syndromeOf(msg, msgbits) == 0;
                    corrected = crcok;
                }
            }

            // DF11 的 parity 里 XOR 了询问机识别码（0..79），余数落在该范围内
            // 且报文本身可信时按好帧处理（dump1090 还要先确认 ICAO 见过，
            // 我们不做地址缓存，所以只在余数很小的时候接受）
            if (!crcok && df == 11 && syndromeOf(msg, msgbits) < 80) {
                crcok = true;
            }

            if (attempt == 1) {
                std::memcpy(&_mag[(size_t)(j + kPreambleSamples)], backup, sizeof(backup));
            }

            if (crcok) {
                // 只上报 ADS-B 的三种帧，其余（DF4/5/20/21）parity 含地址，无法可靠校验
                if (df == 11 || df == 17 || df == 18) {
                    emit(msg, bytes, high, corrected);
                    decoded++;
                    if (corrected) { correctedCount++; }
                }
                advance = (kPreambleUs + msgbits) * 2;   // 跳过整条报文
                good = true;
            }
        }

        if (!good) { badCrc++; }
        j += advance;
    }

    _scan = j;

    // 丢掉已扫描的前缀；一次 64k 字节，每 30 ms 一次
    if (_scan > 65536) {
        _mag.erase(_mag.begin(), _mag.begin() + _scan);
        _scan = 0;
    }

    {
        std::lock_guard<std::mutex> lk(_statMtx);
        _stats.blocks++;
        _stats.samples += (uint64_t)count;
        _stats.candidates += (uint64_t)candidates;
        _stats.decoded += (uint64_t)decoded;
        _stats.corrected += (uint64_t)correctedCount;
        _stats.phaseFixed += (uint64_t)phaseFixed;
        _stats.badCrc += (uint64_t)badCrc;
        _stats.noiseDb = _noise > 0.5f ? 20.0f * std::log10(_noise / 65160.0f) : -140.0f;
        _stats.peakDb = _peak > 0.5f ? 20.0f * std::log10(_peak / 65160.0f) : -140.0f;
        _stats.rateOk = _rateOk;
        _stats.dcMag = _dcMag;
    }
}

int AdsbDemod::drain(std::string& out) {
    std::lock_guard<std::mutex> lk(_outMtx);
    if (_out.empty()) { return 0; }
    out.swap(_out);
    _out.clear();
    return (int)out.size();
}

AdsbDemod::Stats AdsbDemod::stats() const {
    std::lock_guard<std::mutex> lk(_statMtx);
    return _stats;
}

uint32_t AdsbDemod::checksum(const uint8_t* msg, int bits) {
    return syndromeOf(msg, bits);
}

}  // namespace sdr
