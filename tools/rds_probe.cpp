/**
 * BroadcastFM 的 RDS 输出级测试（主机侧）。
 *
 * 现象：设备上开了 RDS，`RDSDemod` 一个块都收不到（blk=0），怀疑
 * `rdsOutCount = rdsResamp.process(...)` 一直返回 0。
 *
 * 这里直接构造 BroadcastFM(rdsOut=true) 并打印每块的 rdsOutCount，
 * 不经过任何线程/队列，只测这一级。
 *
 * 构建：
 *   g++ -std=c++17 -O2 -I app/src/main/cpp/sdrpp tools/rds_probe.cpp -o /tmp/rds_probe -lpthread
 */
#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>

#include <dsp/channel/frequency_xlator.h>
#include <dsp/filter/fir.h>
#include <dsp/demod/broadcast_fm.h>

namespace {
constexpr double PI = 3.14159265358979323846;
constexpr double IF_SR = 250000.0;
constexpr double DEV = 75000.0;

/** 生成带 RDS 副载波的 MPX：单声道 1kHz + 19k 导频 + 38k 差信号 + 57k RDS(2kHz 单音当数据)。 */
void genBlock(dsp::complex_t* iq, int n, double& phase, double& t) {
    for (int i = 0; i < n; i++) {
        double tt = t + (double)i / IF_SR;
        double mpx = 0.05 * sin(2.0 * PI * 1000.0 * tt) +
                     0.09 * cos(2.0 * PI * 19000.0 * tt) +
                     0.02 * cos(2.0 * PI * 57000.0 * tt);
        phase += 2.0 * PI * DEV * mpx / IF_SR;
        iq[i].re = (float)cos(phase);
        iq[i].im = (float)sin(phase);
    }
    t += (double)n / IF_SR;
}
}

int main() {
    // 真机上 VFO 链一次只喂 4096 个 10MS/s 样本，RxVFO 降到 250k 后
    // 到解调器只剩 ~102 个（2MS/s 时是 ~512）。块太小会让后面的重采样器
    // 频繁吐 0 个输出，所以这里把几种块长都试一遍。
    for (int BLOCK : {4096, 1024, 512, 256, 128, 102, 64}) {
    std::vector<dsp::complex_t> iq((size_t)BLOCK);
    std::vector<dsp::stereo_t> af((size_t)BLOCK);
    std::vector<dsp::complex_t> rdsOut((size_t)BLOCK);
    int zeros = 0, blocks = 20;

    for (int stereo = 0; stereo <= 0; stereo++) {
        // 对照组：用**构造函数**传 rdsOut（上游构造函数会把它丢掉）
        dsp::demod::BroadcastFM demod(nullptr, DEV, IF_SR, stereo != 0, true, true);   // 最后一位 = rdsOut
        double phase = 0, t = 0;
        int total = 0;
        for (int b = 0; b < blocks; b++) {
            genBlock(iq.data(), BLOCK, phase, t);
            int rdsCount = 0;
            demod.process(BLOCK, iq.data(), af.data(), rdsCount, rdsOut.data());
            total += rdsCount;
            if (rdsCount == 0) { zeros++; }
        }
        printf("  块长 %4d: %2d 块里 %2d 块输出 0，累计 %d 样点（期望 ≈ %d）\n",
               BLOCK, blocks, zeros, total, (int)(blocks * BLOCK * 5000.0 / IF_SR));
    }
    }
    return 0;
}
