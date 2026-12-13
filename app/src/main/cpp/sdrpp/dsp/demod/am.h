#pragma once
#include "../processor.h"
#include "../loop/agc.h"
#include "../correction/dc_blocker.h"
#include "../convert/mono_to_stereo.h"
#include "../filter/fir.h"
#include "../taps/low_pass.h"

namespace dsp::demod {
    template <class T>
    class AM : public Processor<dsp::complex_t, T> {
        using base_type = Processor<dsp::complex_t, T>;
    public:
        enum AGCMode {
            CARRIER,
            AUDIO,
        };

        /**
         * 检波方式。
         *
         * 包络检波（ENVELOPE）实现简单，但短波上两个毛病躲不掉：
         * 调制深或载波衰落时，输出跟不上包络变化，产生对角线失真（听感发尖、刺耳）；
         * 载波先于边带衰减时，解调出来的音频忽大忽小、忽闷忽亮（选择性衰落）。
         * 同步检波（SYNC）用一个锁相环恢复载波再做相干解调，两个问题都从原理上消掉。
         */
        enum DetectMode {
            ENVELOPE,
            SYNC,
        };

        AM() {}

        AM(stream<complex_t>* in, AGCMode agcMode, double bandwidth, double agcAttack, double agcDecay, double dcBlockRate, double samplerate) { init(in, agcMode, bandwidth, agcAttack, agcDecay, dcBlockRate, samplerate); }

        ~AM() {
            if (!base_type::_block_init) { return; }
            base_type::stop();
            taps::free(lpfTaps);
        }

        void init(stream<complex_t>* in, AGCMode agcMode, double bandwidth, double agcAttack, double agcDecay, double dcBlockRate, double samplerate) {
            _agcMode = agcMode;
            _bandwidth = bandwidth;
            _samplerate = samplerate;

            // setPoint 是目标**平均**幅度，不是增益：取 1.0 时峰值必然超过满幅，
            // 一路削波——削顶产生的高次谐波就是"刺耳"的来源，跟噪声没关系。
            // 留 0.18（约 -15 dBFS）给峰值余量，后面的音量控制再补偿响度。
            // maxGain 也不能给 10e6：弱台时它会把底噪放大到满幅，听着就是"沙沙声很大"。
            carrierAgc.init(NULL, 0.50, agcAttack, agcDecay, 1000.0, 0.98, INFINITY);
            audioAgc.init(NULL, 0.18, agcAttack, agcDecay, 1000.0, 0.98, INFINITY);
            // 环路带宽 80 Hz：足够跟上调谐误差与多普勒级的漂移，
            // 又窄到不会去追音频调制（短波 AM 音频 50 Hz 起）。
            const double wn = 2.0 * M_PI * 80.0 / samplerate;
            _alpha = (float)(2.0 * 0.707 * wn);
            _beta = (float)(wn * wn);
            _freqLimit = (float)(2.0 * M_PI * 300.0 / samplerate);
            _phase = 0.0f;
            _freq = 0.0f;
            _cosv = 1.0f;
            _sinv = 0.0f;

            dcBlock.init(NULL, dcBlockRate);
            lpfTaps = taps::lowPass(bandwidth / 2.0, (bandwidth / 2.0) * 0.1, samplerate);
            lpf.init(NULL, lpfTaps);

            if constexpr (std::is_same_v<T, float>) {
                audioAgc.out.free();
            }
            dcBlock.out.free();
            lpf.out.free();
            
            base_type::init(in);
        }

        void setDetectMode(DetectMode detect) {
            assert(base_type::_block_init);
            std::lock_guard<std::recursive_mutex> lck(base_type::ctrlMtx);
            base_type::tempStop();
            _detect = detect;
            _phase = 0.0f;
            _freq = 0.0f;
            _cosv = 1.0f;
            _sinv = 0.0f;
            reset();
            base_type::tempStart();
        }

        /** 仅在刚构造、还没 start 时使用（链路重建时由上层调用）。 */
        void setDetectModeInitial(DetectMode detect) {
            _detect = detect;
            _phase = 0.0f;
            _freq = 0.0f;
            _cosv = 1.0f;
            _sinv = 0.0f;
        }

        void setAGCMode(AGCMode agcMode) {
            assert(base_type::_block_init);
            std::lock_guard<std::recursive_mutex> lck(base_type::ctrlMtx);
            base_type::tempStop();
            _agcMode = agcMode;
            reset();
            base_type::tempStart();
        }

        void setBandwidth(double bandwidth) {
            assert(base_type::_block_init);
            std::lock_guard<std::recursive_mutex> lck(base_type::ctrlMtx);
            if (bandwidth == _bandwidth) { return; }
            _bandwidth = bandwidth;
            std::lock_guard<std::mutex> lck2(lpfMtx);
            taps::free(lpfTaps);
            lpfTaps = taps::lowPass(_bandwidth / 2.0, (_bandwidth / 2.0) * 0.1, _samplerate);
            lpf.setTaps(lpfTaps);
        }

        void setAGCAttack(double attack) {
            assert(base_type::_block_init);
            std::lock_guard<std::recursive_mutex> lck(base_type::ctrlMtx);
            carrierAgc.setAttack(attack);
            audioAgc.setAttack(attack);
        }

        void setAGCDecay(double decay) {
            assert(base_type::_block_init);
            std::lock_guard<std::recursive_mutex> lck(base_type::ctrlMtx);
            carrierAgc.setDecay(decay);
            audioAgc.setDecay(decay);
        }

        void setDCBlockRate(double rate) {
            assert(base_type::_block_init);
            std::lock_guard<std::recursive_mutex> lck(base_type::ctrlMtx);
            dcBlock.setRate(rate);
        }

        // TODO: Implement setSamplerate

        void reset() {
            assert(base_type::_block_init);
            std::lock_guard<std::recursive_mutex> lck(base_type::ctrlMtx);
            base_type::tempStop();
            carrierAgc.reset();
            audioAgc.reset();
            dcBlock.reset();
            base_type::tempStart();
        }

        /**
         * 相干解调 + 二阶锁相环载波恢复。
         *
         * 载波在本振下变频后落在 0 Hz 附近（可能偏几十 Hz），PLL 把它锁回来：
         * 相位误差取解调输出的虚部（正确锁定时该分量应恒为 0），
         * 积分项吃掉频偏，比例项吃掉相位抖动。
         *
         * 输出直接就是音频，不需要幅度运算，所以没有包络检波的对角线失真。
         */
        inline void syncDemod(int count, complex_t* in, float* out) {
            for (int i = 0; i < count; i++) {
                const float re = in[i].re;
                const float im = in[i].im;

                // 混频到基带：y = x · conj(lo)
                const float yr = re * _cosv + im * _sinv;
                const float yi = im * _cosv - re * _sinv;

                const float e = yi;
                _freq += _beta * e;
                if (_freq > _freqLimit) { _freq = _freqLimit; }
                if (_freq < -_freqLimit) { _freq = -_freqLimit; }
                _phase += _freq + _alpha * e;
                if (_phase > (float)M_PI) { _phase -= (float)(2.0 * M_PI); }
                if (_phase < -(float)M_PI) { _phase += (float)(2.0 * M_PI); }
                _cosv = std::cos(_phase);
                _sinv = std::sin(_phase);

                out[i] = yr;
            }
        }

        int process(int count, complex_t* in, T* out) {
            // Apply carrier AGC if needed
            if (_agcMode == AGCMode::CARRIER) {
                carrierAgc.process(count, in, carrierAgc.out.writeBuf);
                in = carrierAgc.out.writeBuf;
            }

            if constexpr (std::is_same_v<T, float>) {
                if (_detect == SYNC) {
                    syncDemod(count, in, out);
                } else {
                    volk_32fc_magnitude_32f(out, (lv_32fc_t*)in, count);
                }
                dcBlock.process(count, out, out);
                if (_agcMode == AGCMode::AUDIO) {
                    audioAgc.process(count, out, out);
                }
                {
                    std::lock_guard<std::mutex> lck(lpfMtx);
                    lpf.process(count, out, out);
                }
            }
            if constexpr (std::is_same_v<T, stereo_t>) {
                if (_detect == SYNC) {
                    syncDemod(count, in, audioAgc.out.writeBuf);
                } else {
                    volk_32fc_magnitude_32f(audioAgc.out.writeBuf, (lv_32fc_t*)in, count);
                }
                dcBlock.process(count, audioAgc.out.writeBuf, audioAgc.out.writeBuf);
                if (_agcMode == AGCMode::AUDIO) {
                    audioAgc.process(count, audioAgc.out.writeBuf, audioAgc.out.writeBuf);
                }
                {
                    std::lock_guard<std::mutex> lck(lpfMtx);
                    lpf.process(count, audioAgc.out.writeBuf, audioAgc.out.writeBuf);
                }
                convert::MonoToStereo::process(count, audioAgc.out.writeBuf, out);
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

    protected:
        AGCMode _agcMode;
        DetectMode _detect = ENVELOPE;
        // 载波恢复（二阶锁相环）
        float _phase = 0.0f;
        float _freq = 0.0f;
        float _cosv = 1.0f;
        float _sinv = 0.0f;
        float _alpha = 0.0f;
        float _beta = 0.0f;
        float _freqLimit = 0.0f;

        double _samplerate;
        double _bandwidth;

        loop::AGC<complex_t> carrierAgc;
        loop::AGC<float> audioAgc;
        correction::DCBlocker<float> dcBlock;
        tap<float> lpfTaps;
        filter::FIR<float, float> lpf;
        std::mutex lpfMtx;

    };
}