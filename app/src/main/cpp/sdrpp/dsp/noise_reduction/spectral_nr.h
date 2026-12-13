#pragma once
#include "../processor.h"
#include <algorithm>
#include <cmath>
#include <cstring>
#include <vector>

namespace dsp::noise_reduction {

/**
 * 音频域谱减降噪。
 *
 * 目的是压低解调之后的稳态底噪——短波 AM 最明显：进入解调器的信噪比由天线和
 * 环境决定，软件改不了；但"噪声听起来很响"有一半是宽带噪声被均匀铺在音频带里。
 * 按帧估计每个频点的噪声底，把明显低于噪声底的部分压掉，节目本身保留。
 *
 * 参数取舍：
 * - 过减因子越大压得越狠，代价是"音乐噪声"和弱谐波被削，听感发闷、发金属；
 * - 下限是每个频点最多压到原幅度的比例，太小会把气声、尾音一起抹平。
 * 这里取 1.2 / 0.25，偏保守：宁可少压一点，也不要把广播里的音乐削坏。
 *
 * 512 点、hop 128（75% 重叠）在 48 kHz 下延迟约 512 个样本 ≈ 10.7 ms，
 * 与默认播放延迟同量级，不会让人察觉。
 */
class SpectralNr : public Processor<dsp::stereo_t, dsp::stereo_t> {
    using base_type = Processor<dsp::stereo_t, dsp::stereo_t>;

public:
    static constexpr int N = 512;
    static constexpr int HOP = 128;

    void init(dsp::stream<dsp::stereo_t>* in, double samplerate, float strength) {
        _strength = std::clamp(strength, 0.0f, 1.0f);
        _bins = N / 2 + 1;
        _win.resize(N);
        for (int i = 0; i < N; i++) {
            _win[i] = 0.5f - 0.5f * (float)std::cos(2.0 * M_PI * i / N);
        }
        _hist.assign(N, 0.0f);
        _hopIn.assign(HOP, 0.0f);
        _ola.assign(N, 0.0f);
        _out.assign(HOP, 0.0f);
        _noise.assign(_bins, 1e-4f);
        _gain.assign(_bins, 1.0f);
        _gainTmp.assign(_bins, 1.0f);
        _prevPower.assign(_bins, 0.0f);
        _re.assign(N, 0.0f);
        _im.assign(N, 0.0f);
        _hopFill = 0;
        _outPos = 0;
        _rate = samplerate;
        base_type::init(in);
    }

    void setStrength(float strength) {
        assert(base_type::_block_init);
        std::lock_guard<std::recursive_mutex> lck(base_type::ctrlMtx);
        _strength = std::clamp(strength, 0.0f, 1.0f);
    }

    /** 重新起流时清空历史，避免把上一段的噪声底带过来。 */
    void reset() {
        assert(base_type::_block_init);
        std::lock_guard<std::recursive_mutex> lck(base_type::ctrlMtx);
        std::fill(_hist.begin(), _hist.end(), 0.0f);
        std::fill(_hopIn.begin(), _hopIn.end(), 0.0f);
        std::fill(_ola.begin(), _ola.end(), 0.0f);
        std::fill(_out.begin(), _out.end(), 0.0f);
        std::fill(_noise.begin(), _noise.end(), 1e-4f);
        std::fill(_gain.begin(), _gain.end(), 1.0f);
        std::fill(_prevPower.begin(), _prevPower.end(), 0.0f);
        _hopFill = 0;
        _outPos = 0;
        _frames = 0;
    }

    inline int process(int count, dsp::stereo_t* in, dsp::stereo_t* out) {
        for (int i = 0; i < count; i++) {
            _hopIn[_hopFill++] = in[i].l;

            // 输出取自上一帧的结果：满一个 hop 才更新一次，所以这里恒有数据可取
            const float y = _out[_outPos];
            if (++_outPos >= HOP) { _outPos = 0; }
            out[i].l = y;
            out[i].r = y;

            if (_hopFill >= HOP) {
                _hopFill = 0;
                pushHop();
            }
        }
        return count;
    }

    int run() {
        int count = base_type::_in->read();
        if (count < 0) { return -1; }
        process(count, base_type::_in->readBuf, base_type::out.writeBuf);
        base_type::_in->flush();
        if (!base_type::out.swap(count)) { return -1; }
        return count;
    }

private:
    /** 处理一个 hop：历史窗口 → 加窗 FFT → 谱减 → IFFT → 重叠相加。 */
    void pushHop() {
        std::memmove(_hist.data(), _hist.data() + HOP, (N - HOP) * sizeof(float));
        std::memcpy(_hist.data() + N - HOP, _hopIn.data(), HOP * sizeof(float));

        for (int i = 0; i < N; i++) {
            _re[i] = _hist[i] * _win[i];
            _im[i] = 0.0f;
        }
        fft(false);

        // 过减因子与下限随强度联动：强度不只决定"压多少"，也决定压的深浅。
        // 固定 1.2/0.25 时实测最多只能压 3 dB 左右，滑块拉满也听不出区别。
        // 过减与下限随强度联动：强度不只决定"压多少"，也决定压的深浅
        const float over = 1.2f + 0.9f * _strength;
        const float floorGain = 0.25f - 0.10f * _strength;
        // 判决导向的平滑系数：越大越依赖上一帧，音乐噪声越少，但对突变的跟随越慢
        constexpr float DD_ALPHA = 0.95f;
        _frames++;

        for (int k = 0; k < _bins; k++) {
            const float re = _re[k];
            const float im = _im[k];
            const float power = re * re + im * im;

            // 噪声功率估计：往下走快（跟着噪声消失），往上走慢（不被一帧节目带跑）。
            // 头几帧双向收敛，否则从 1e-10 一路涨上来要十几秒，那段时间等于没开降噪。
            float& n = _noise[k];
            if (_frames < 8) {
                n = 0.5f * n + 0.5f * power;
            } else {
                n = (power < n) ? (0.8f * n + 0.2f * power) : (n * 1.004f);
            }
            n = std::max(n, 1e-10f);

            // 维纳增益 = ξ/(1+ξ)，而不是 1 - over·N/P：
            // 前者在高能量频点保留更多（信号衰减小），低能量频点压得更狠（噪声降得多），
            // 实测能把"信号也一起被压"的那 3 dB 找回来。
            const float gamma = power / (over * n);
            const float prior = _gain[k] * _gain[k] * _prevPower[k] / (over * n);
            float xi = DD_ALPHA * prior + (1.0f - DD_ALPHA) * std::max(gamma - 1.0f, 0.0f);
            xi = std::min(xi, 1000.0f);

            float g = xi / (1.0f + xi);
            g = std::clamp(g, floorGain, 1.0f);
            _gainTmp[k] = g;
            _prevPower[k] = power;
        }

        // 频率方向平滑：音乐噪声的根源是相邻 bin 的增益差异过大，
        // 只做帧间平滑压不住——高频段噪声功率小、估计抖动大，最容易出现"鸟鸣"。
        // 三点加权 [0.25 0.5 0.25]，接近 1/3 倍频程的平滑量级。
        for (int k = 0; k < _bins; k++) {
            const float l = _gainTmp[k > 0 ? k - 1 : 0];
            const float c = _gainTmp[k];
            const float r = _gainTmp[k < _bins - 1 ? k + 1 : _bins - 1];
            const float g = 0.25f * l + 0.5f * c + 0.25f * r;
            // 再叠一层帧间平滑，避免逐帧抖动
            _gain[k] = 0.5f * _gain[k] + 0.5f * g;
        }

        for (int k = 0; k < _bins; k++) {
            const float g = _gain[k];
            // 强度是"压多少"的插值：0 = 原样，1 = 完整增益
            const float gs = 1.0f - _strength * (1.0f - g);
            _re[k] *= gs;
            _im[k] *= gs;
            if (k > 0 && k < N / 2) {
                _re[N - k] = _re[k];
                _im[N - k] = -_im[k];
            }
        }
        fft(true);

        // Hann 窗 + 75% 重叠的重建归一化：sum(w²)/hop = 0.375·N / (N/4) = 1.5，
        // 逆变换本身没除 N，一起并进 scale
        constexpr float SCALE = 1.0f / ((float)N * 1.5f);
        for (int i = 0; i < N; i++) {
            _ola[i] += _re[i] * _win[i] * SCALE;
        }
        for (int i = 0; i < HOP; i++) {
            _out[i] = _ola[i];
        }
        std::memmove(_ola.data(), _ola.data() + HOP, (N - HOP) * sizeof(float));
        std::memset(_ola.data() + N - HOP, 0, HOP * sizeof(float));
    }

    /** 就地 radix-2 FFT，正逆都不归一化（归一化在 SCALE 里统一处理）。 */
    void fft(bool inverse) {
        for (int i = 1, j = 0; i < N; i++) {
            int bit = N >> 1;
            for (; j & bit; bit >>= 1) { j ^= bit; }
            j |= bit;
            if (i < j) {
                std::swap(_re[i], _re[j]);
                std::swap(_im[i], _im[j]);
            }
        }
        for (int len = 2; len <= N; len <<= 1) {
            const double ang = (inverse ? 2.0 : -2.0) * M_PI / len;
            for (int i = 0; i < N; i += len) {
                for (int k = 0; k < len / 2; k++) {
                    const double wr = std::cos(ang * k);
                    const double wi = std::sin(ang * k);
                    const int a = i + k;
                    const int b = a + len / 2;
                    const double vr = _re[b] * wr - _im[b] * wi;
                    const double vi = _re[b] * wi + _im[b] * wr;
                    const double ur = _re[a];
                    const double ui = _im[a];
                    _re[a] = (float)(ur + vr);
                    _im[a] = (float)(ui + vi);
                    _re[b] = (float)(ur - vr);
                    _im[b] = (float)(ui - vi);
                }
            }
        }
    }

    std::vector<float> _win;
    std::vector<float> _hist;
    std::vector<float> _hopIn;
    std::vector<float> _ola;
    std::vector<float> _out;
    std::vector<float> _noise;
    std::vector<float> _gain;
    /** 本帧算出的原始增益，做频域平滑前的暂存 */
    std::vector<float> _gainTmp;
    /** 上一帧的输入功率，判决导向估计要用 */
    std::vector<float> _prevPower;
    std::vector<float> _re;
    std::vector<float> _im;
    int _bins = 0;
    int _hopFill = 0;
    int _outPos = 0;
    int _frames = 0;


    float _strength = 0.0f;
    double _rate = 0.0;
};

}
