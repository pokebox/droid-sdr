#pragma once
#include "../processor.h"
#include <cmath>
#include <algorithm>
#include <cstring>
#include <vector>

extern "C" {
#include "rnnoise.h"
}

namespace dsp::noise_reduction {

/**
 * RNNoise 语音降噪。
 *
 * 与频谱类方法（谱减、维纳）的根本区别：它用训练好的 GRU 判断"这一小段像不像人声"，
 * 不像的部分直接压掉。所以语音类广播（新闻、评论、谈话）效果远超频域方法，
 * 代价是音乐节目会被当成非语音削薄——它不是通用降噪，是"语音提取"。
 *
 * 帧长固定 480 样本（48 kHz / 10 ms），由库自己定义；这里只负责攒帧、
 * 延迟 10 ms 输出，以及用强度做 dry/wet 混合（0 = 完全旁路）。
 */
class RnnNr : public Processor<dsp::stereo_t, dsp::stereo_t> {
    using base_type = Processor<dsp::stereo_t, dsp::stereo_t>;

public:
    static constexpr int FRAME = 480;

    void init(dsp::stream<dsp::stereo_t>* in, double samplerate, float strength) {
        _strength = std::clamp(strength, 0.0f, 1.0f);
        _st = rnnoise_create(nullptr);
        _frame.assign(FRAME, 0.0f);
        _proc.assign(FRAME, 0.0f);
        _out.assign(FRAME, 0.0f);
        _fill = 0;
        _outPos = 0;
        _rate = samplerate;
        base_type::init(in);
    }

    ~RnnNr() override {
        if (_st) {
            rnnoise_destroy(_st);
            _st = nullptr;
        }
    }

    void setStrength(float strength) {
        assert(base_type::_block_init);
        std::lock_guard<std::recursive_mutex> lck(base_type::ctrlMtx);
        _strength = std::clamp(strength, 0.0f, 1.0f);
    }

    void reset() {
        assert(base_type::_block_init);
        std::lock_guard<std::recursive_mutex> lck(base_type::ctrlMtx);
        std::fill(_frame.begin(), _frame.end(), 0.0f);
        std::fill(_proc.begin(), _proc.end(), 0.0f);
        std::fill(_out.begin(), _out.end(), 0.0f);
        _fill = 0;
        _outPos = 0;
    }

    inline int process(int count, dsp::stereo_t* in, dsp::stereo_t* out) {
        for (int i = 0; i < count; i++) {
            _frame[_fill++] = in[i].l;

            const float wet = _out[_outPos];
            if (++_outPos >= FRAME) { _outPos = 0; }
            const float y = _strength * wet + (1.0f - _strength) * in[i].l;
            out[i].l = y;
            out[i].r = y;

            if (_fill >= FRAME) {
                _fill = 0;
                rnnoise_process_frame(_st, _proc.data(), _frame.data());
                std::memcpy(_out.data(), _proc.data(), FRAME * sizeof(float));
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
    DenoiseState* _st = nullptr;
    std::vector<float> _frame;
    std::vector<float> _proc;
    std::vector<float> _out;
    int _fill = 0;

    int _outPos = 0;
    float _strength = 0.0f;
    double _rate = 0.0;
};

}
