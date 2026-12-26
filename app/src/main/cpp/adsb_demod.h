#pragma once
/**
 * ADS-B（Mode S）解调器。
 *
 * **本文件是 dump1090 的 C++ 移植**：
 *
 *   dump1090
 *   Copyright (c) 2012-present, Salvatore Sanfilippo <antirez@gmail.com>
 *   BSD-3-Clause — 完整许可见仓库根目录的 NOTICE。
 *
 * 与 dump1090 的对应关系：
 *
 *   | 本文件                    | dump1090.c                  |
 *   |---------------------------|-----------------------------|
 *   | detectPreamble()          | detectModeS() 的前导码判据  |
 *   | demodBits()               | detectModeS() 的比特判决    |
 *   | applyPhaseCorrection()    | applyPhaseCorrection()      |
 *   | crcTable()/syndromeOf()   | modes_checksum_table[]      |
 *   | fixBitErrors()            | fixBitErrors()              |
 *   | msgLenByType()            | modesMessageLenByType()     |
 *
 * 为嵌入 SDR 引擎做了三处改动：
 *
 * 1. **输入是 float IQ**（HackRF），`appendMagnitude()` 先按整数比抽取到 2 MSPS，
 *    再查表转成 0-255 的幅度 —— dump1090 假设设备本身就跑在 2 MSPS。
 * 2. **输出是文本队列**，由 JNI 每 100 ms 批量拉走，不走 stdout / SBS / TCP。
 * 3. **只上报 DF11/17/18**。DF4/5/20/21 的 parity 里 XOR 了 ICAO 地址，dump1090 靠
 *    bruteForceAP 猜地址；这里不做，否则误码会凭空造出飞机。
 *
 * 之所以整体移植而不是自己写：ADS-B 的前导码判据、相位校正、syndrome 纠错这三段
 * 是 dump1090 十几年实测调出来的，参数（2/3 电平、delta<256、10*255 信噪比门限）
 * 都带着现场经验，自己重新发明一遍只会更差。
 */
#include <atomic>
#include <cstdint>
#include <mutex>
#include <string>
#include <vector>

namespace sdr {

class AdsbDemod {
public:
    struct Stats {
        uint64_t blocks = 0;
        uint64_t samples = 0;
        /// 前导码命中次数（dump1090 的 stat_valid_preamble）。
        uint64_t candidates = 0;
        /// 解出并通过校验的报文数（stat_demodulated）。
        uint64_t decoded = 0;
        /// 其中靠纠错救回来的（stat_fixed）。
        uint64_t corrected = 0;
        /// 因相位偏差而做了校正重试的次数（stat_out_of_phase）。
        uint64_t phaseFixed = 0;
        uint64_t badCrc = 0;
        uint64_t dropped = 0;
        /// 噪声底（dBFS），界面显示用。
        float noiseDb = -100.0f;
        float peakDb = -100.0f;
        /// 最近一块扣除前的基带直流幅度（满量程为 1），诊断残余本振泄漏用。
        float dcMag = 0.0f;
        /** 采样率是否满足解调要求（≥ 2 MSPS）。false 时解调结果没有意义，界面要提示用户改。 */
        bool rateOk = true;
    };

    /**
     * 采样率变化时调用。
     *
     * dump1090 的整条链按「1 个样本 = 0.5 µs」写死了所有常量（前导码落在样本
     * 0/2/7/9、每比特 2 个样本），所以输入必须是 2 MSPS 网格。
     * - 正好 2 MSPS：直接走 dump1090 原文的 0.5 µs 样本网格；
     * - 高于 2 MSPS（主要是 PlutoSDR 的 2.56 MSPS：AD9361 时钟链无法生成精确 2.0M）：
     *   走通用路径：按 0.5 µs 符号中心对幅度线性插值采样（每个候选前导码再在
     *   ±0.5 输入样本的细分相位上重试），不依赖整数抽取；
     * - 低于 2 MSPS：每比特不足两个样本，[Stats.rateOk] 置 false，界面提示改档。
     */
    void configure(double sampleRateHz);

    /** 单/双比特纠错（dump1090 的 -fix / --aggressive）。 */
    void setErrorCorrection(bool on, bool aggressive = true);
    bool errorCorrection() const { return _fixErrors.load(); }

    /**
     * 解调一块交错 IQ（float，范围约 ±1）。
     * 必须是**未抽取**的原始 IQ —— 1 Mbit/s 的 PPM 抽到 1 MSPS 以下每比特不足一个样本。
     */
    void process(const float* iqInterleaved, int count);

    /**
     * 取走待处理报文，每行 `<hex>,<rssi 十分之一 dB>,<是否纠错>`。
     * hex 为 14 或 28 个十六进制字符。返回写入的字节数。
     */
    int drain(std::string& out);

    Stats stats() const;
    void reset();

    /** 供主机侧自测：整条报文的 syndrome，0 表示校验通过。 */
    static uint32_t checksum(const uint8_t* msg, int bits);

    /** 采样率是否满足解调要求（≥ 2 MSPS，高于 2M 时内部重采样）。 */
    bool rateOk() const { return _rateOk; }

private:
    /// 按整数比抽取到 2 MSPS 并转成幅度，追加到 _mag。
    void appendMagnitude(const float* iq, int count);

    /// dump1090 detectModeS() 的前导码判据。命中时 high 输出电平均值。
    bool detectPreamble(int j, int& high) const;

    /// dump1090 detectModeS() 的比特判决（含 delta<256 的沿用逻辑）。
    void demodBits(int j, uint8_t* bits, int& errors) const;

    /// dump1090 applyPhaseCorrection()：估计采样早晚并缩放各样本。
    void applyPhaseCorrection(int j);

    /// dump1090 fixBitErrors()：syndrome 查表，返回纠正的位数。
    int fixBitErrors(uint8_t* msg, int bits, int maxfix, int* fixedbits) const;

    static int msgLenByType(int df);

    void emit(const uint8_t* msg, int bytes, int level, bool corrected);

    // ---- 状态 ----
    /**
     * 保护下面这些处理状态，与 process() 互斥。
     *
     * 采样率变化时 configure() 会 reset() 清空 _mag，而 process() 正在另一条线程
     * （IQ 分发线程）里 append；清空与 push_back 并发会破坏 vector 内部指针。
     * 用 recursive 是因为 configure() 内部会调 reset()。
     */
    mutable std::recursive_mutex _dataMtx;
    bool _rateOk = true;
    double _inRate = 2.0e6;
    /** 输入非 2 MSPS（且 ≥ 2M）时走通用符号插值解调路径。 */
    bool _general = false;
    /** 每个 0.5 µs 符号对应的输入样本数（2.56M → 1.28）。 */
    double _sps = 1.0;
    std::atomic<bool> _fixErrors{true};
    std::atomic<bool> _aggressive{true};

    /**
     * 幅度（0-65160，dump1090 的 16 位尺度：round(sqrt(i²+q²) * 360)）。
     *
     * **不能用 8 位**：信噪比门限 `delta < 10*255` 是按 16 位幅度
     * 定的常数；压到 8 位后这个门限会把所有真实报文一起丢掉。
     */
    std::vector<uint16_t> _mag;
    int _scan = 0;

    float _noise = 0.0f;
    float _peak = 0.0f;
    /// 最近一块估计出的基带直流幅度（扣除前），只用于诊断日志。
    float _dcMag = 0.0f;
    bool _primed = false;

    mutable std::mutex _outMtx;
    std::string _out;

    mutable std::mutex _statMtx;
    Stats _stats;
};

}  // namespace sdr
