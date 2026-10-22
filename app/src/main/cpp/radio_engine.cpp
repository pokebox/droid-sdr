#include "radio_engine.h"

#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <thread>
#include <vector>

#include <dsp/channel/rx_vfo.h>
#include <dsp/demod/am.h>
#include <dsp/demod/broadcast_fm.h>
#include <dsp/demod/cw.h>
#include <dsp/demod/fm.h>
#include <dsp/demod/ssb.h>
#include <dsp/filter/deephasis.h>
#include <dsp/filter/fir.h>
#include <dsp/multirate/rational_resampler.h>
#include <dsp/sink/handler_sink.h>
#include <dsp/taps/high_pass.h>
#include <dsp/taps/low_pass.h>

#define TAG "sdr-engine"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace sdr {
namespace {

constexpr int MAX_FFT_SIZE = 16384;
// 不用 M_PI：MinGW 下要 _USE_MATH_DEFINES 才有，Android 有，统一自带一个更省事
constexpr double PI_D = 3.14159265358979323846;
constexpr int IQ_QUEUE_SAMPLES = 1 << 21;   // 2M 采样 ≈ 1 秒 @2MS/s
constexpr int FEED_BLOCK = 4096;            // 单次送入 VFO 链的样本上限（< stream 缓冲）
constexpr int AUDIO_RING_FRAMES = 96000;    // 2 秒 @48k

/** 迭代 radix-2 FFT。点数 1024–16384，20 fps 下开销可忽略，不引 fftw。 */
class Fft {
public:
    void configure(int n) {
        if (n == _n) { return; }
        _n = n;
        _win.resize(n);
        // Hann：与 SDR++ 默认窗一致
        for (int i = 0; i < n; i++) {
            _win[i] = 0.5f * (1.0f - cosf(2.0f * (float)PI_D * i / (float)(n - 1)));
        }
        _rev.resize(n);
        int bits = 0;
        while ((1 << bits) < n) { bits++; }
        for (int i = 0; i < n; i++) {
            int r = 0;
            for (int b = 0; b < bits; b++) {
                if (i & (1 << b)) { r |= 1 << (bits - 1 - b); }
            }
            _rev[i] = r;
        }
        _twRe.resize(n / 2);
        _twIm.resize(n / 2);
        for (int i = 0; i < n / 2; i++) {
            double a = -2.0 * PI_D * i / n;
            _twRe[i] = (float)cos(a);
            _twIm[i] = (float)sin(a);
        }
        _re.resize(n);
        _im.resize(n);
    }

    int size() const { return _n; }

    /**
     * in: n 个复数样本（按时间顺序）
     * outDb: n 个 dBFS，已做 fftshift（0 Hz 在中心）
     */
    void compute(const float* iq, float* outDb) {
        const int n = _n;
        for (int i = 0; i < n; i++) {
            int s = _rev[i];
            _re[i] = iq[2 * s] * _win[s];
            _im[i] = iq[2 * s + 1] * _win[s];
        }
        for (int len = 2; len <= n; len <<= 1) {
            int half = len >> 1;
            int step = n / len;
            for (int i = 0; i < n; i += len) {
                for (int k = 0; k < half; k++) {
                    float wr = _twRe[k * step];
                    float wi = _twIm[k * step];
                    int a = i + k;
                    int b = a + half;
                    float tr = _re[b] * wr - _im[b] * wi;
                    float ti = _re[b] * wi + _im[b] * wr;
                    _re[b] = _re[a] - tr;
                    _im[b] = _im[a] - ti;
                    _re[a] += tr;
                    _im[a] += ti;
                }
            }
        }
        const float norm = 2.0f / (float)n;
        for (int i = 0; i < n; i++) {
            int s = (i + n / 2) % n;
            float mag = sqrtf(_re[s] * _re[s] + _im[s] * _im[s]) * norm;
            float db = 20.0f * log10f(mag + 1e-9f);
            outDb[i] = db < -140.0f ? -140.0f : (db > 10.0f ? 10.0f : db);
        }
    }

private:
    int _n = 0;
    std::vector<float> _win, _twRe, _twIm, _re, _im;
    std::vector<int> _rev;
};

/** SDR++ 的 RAW 解调：把 IQ 直接当双声道放出来（I 左 / Q 右）。 */
class RawDemod : public dsp::Processor<dsp::complex_t, dsp::stereo_t> {
    using base_type = dsp::Processor<dsp::complex_t, dsp::stereo_t>;

public:
    void init(dsp::stream<dsp::complex_t>* in) override { base_type::init(in); }

    int run() override {
        int count = base_type::_in->read();
        if (count < 0) { return -1; }
        for (int i = 0; i < count; i++) {
            out.writeBuf[i].l = base_type::_in->readBuf[i].re;
            out.writeBuf[i].r = base_type::_in->readBuf[i].im;
        }
        base_type::_in->flush();
        if (!out.swap(count)) { return -1; }
        return count;
    }
};

size_t wavHeader(uint8_t* h, uint32_t sampleRate, uint32_t frames, uint16_t channels) {
    const uint32_t dataBytes = frames * channels * 2;
    memcpy(h + 0, "RIFF", 4);
    uint32_t riff = 36 + dataBytes;
    memcpy(h + 4, &riff, 4);
    memcpy(h + 8, "WAVEfmt ", 8);
    uint32_t fmtSize = 16;
    memcpy(h + 16, &fmtSize, 4);
    uint16_t audioFmt = 1;   // PCM
    memcpy(h + 20, &audioFmt, 2);
    uint16_t ch = channels;
    memcpy(h + 22, &ch, 2);
    memcpy(h + 24, &sampleRate, 4);
    uint32_t byteRate = sampleRate * channels * 2;
    memcpy(h + 28, &byteRate, 4);
    uint16_t blockAlign = channels * 2;
    memcpy(h + 32, &blockAlign, 2);
    uint16_t bits = 16;
    memcpy(h + 34, &bits, 2);
    memcpy(h + 36, "data", 4);
    memcpy(h + 40, &dataBytes, 4);
    return 44;
}

}  // namespace

/** 单条 VFO 链。成员顺序即创建顺序，析构自动逆序释放。 */
struct Engine::Vfo {
    int id = 0;
    VfoParams p;

    dsp::stream<dsp::complex_t> in;

    dsp::channel::RxVFO* rx = nullptr;
    dsp::Processor<dsp::complex_t, dsp::stereo_t>* demod = nullptr;
    dsp::multirate::RationalResampler<dsp::stereo_t>* afResamp = nullptr;
    dsp::filter::FIR<dsp::stereo_t, float>* hpf = nullptr;
    dsp::filter::Deemphasis<dsp::stereo_t>* deemp = nullptr;
    dsp::sink::Handler<dsp::stereo_t>* sink = nullptr;
    dsp::tap<float> hpfTaps;

    std::atomic<float> levelDb{-140.0f};
    float gate = 1.0f;

    void destroy() {
        if (sink) { sink->stop(); delete sink; sink = nullptr; }
        if (deemp) { deemp->stop(); delete deemp; deemp = nullptr; }
        if (hpf) { hpf->stop(); delete hpf; hpf = nullptr; }
        if (afResamp) { afResamp->stop(); delete afResamp; afResamp = nullptr; }
        if (demod) { demod->stop(); delete demod; demod = nullptr; }
        if (rx) { rx->stop(); delete rx; rx = nullptr; }
        dsp::taps::free(hpfTaps);
    }
};

struct Engine::Impl {
    Fft fft;
    std::vector<float> fftRing;      // 最近 fftSize 个复数，环形
    int fftWrite = 0;
    int sinceFft = 0;
    std::vector<float> snapshot;

    std::mutex qMtx;
    std::condition_variable qCv;
    std::vector<float> queue;        // 交错复数 float
    int qHead = 0;
    int qTail = 0;
    bool quit = false;
    std::thread worker;

    std::vector<int16_t> audioRing;  // 交错立体声
    int audioHead = 0;
    int audioFill = 0;

    FILE* rec = nullptr;
    uint64_t recBytes = 0;
    std::string recPath;

    Impl() {
        fftRing.assign((size_t)MAX_FFT_SIZE * 2, 0.0f);
        snapshot.assign((size_t)MAX_FFT_SIZE * 2, 0.0f);
        queue.assign((size_t)IQ_QUEUE_SAMPLES * 2, 0.0f);
        audioRing.assign((size_t)AUDIO_RING_FRAMES * 2, 0);
    }
};

Engine::~Engine() { shutdown(); }

Engine& Engine::get() {
    static Engine e;
    return e;
}

bool Engine::init(const std::string&) {
    if (_inited.exchange(true)) { return true; }
    _impl = std::make_unique<Impl>();
    _impl->fft.configure(4096);
    _fftOut.assign(MAX_FFT_SIZE, -140.0f);
    LOGI("engine init");
    return true;
}

void Engine::shutdown() {
    if (!_inited.exchange(false)) { return; }
    stop();
    stopRecord();
    {
        std::lock_guard<std::mutex> lk(_vfoMtx);
        for (auto& v : _vfos) { v->destroy(); }
        _vfos.clear();
    }
    if (_impl) {
        {
            std::lock_guard<std::mutex> lk(_impl->qMtx);
            _impl->quit = true;
        }
        _impl->qCv.notify_all();
        if (_impl->worker.joinable()) { _impl->worker.join(); }
        _impl.reset();
    }
    LOGI("engine shutdown");
}

void Engine::setSampleRate(double sr) {
    _sampleRate.store(sr);
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->rx) {
            v->rx->setInSamplerate(sr);
            v->rx->setOffset(v->p.freqHz - _center.load());
        }
    }
}

void Engine::setCenter(double hz) {
    _center.store(hz);
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->rx) { v->rx->setOffset(v->p.freqHz - hz); }
    }
}

void Engine::setFftSize(int n) {
    n = std::max(256, std::min(MAX_FFT_SIZE, n));
    // 只接受 2 的幂
    int p = 256;
    while (p * 2 <= n) { p *= 2; }
    if (p == _fftSize.load()) { return; }
    _fftSize.store(p);
    if (_impl) { _impl->fft.configure(p); }
    std::lock_guard<std::mutex> lk(_fftMtx);
    _fftOut.assign(p, -140.0f);
    _fftSeq.fetch_add(1);
}

void Engine::setFftRate(int hz) {
    int v = std::max(2, std::min(60, hz));
    _fftRate.store(v);
}

void Engine::onIq(const int8_t* buf, int pairs) {
    if (!_impl) { return; }
    auto& q = *_impl;
    int written = 0;
    while (written < pairs) {
        int n;
        {
            std::lock_guard<std::mutex> lk(q.qMtx);
            int used = q.qHead - q.qTail;
            if (used >= IQ_QUEUE_SAMPLES) {
                // 队列满说明下游跟不上；丢最旧的，保证 UI 永远看到最新频谱
                q.qTail += used / 2;
                used = q.qHead - q.qTail;
            }
            n = std::min(pairs - written, IQ_QUEUE_SAMPLES - used);
            if (n <= 0) { break; }
            for (int i = 0; i < n; i++) {
                int idx = (q.qHead + i) % IQ_QUEUE_SAMPLES;
                q.queue[2 * idx] = buf[2 * (written + i)] / 128.0f;
                q.queue[2 * idx + 1] = buf[2 * (written + i) + 1] / 128.0f;
            }
            q.qHead += n;
        }
        written += n;
    }
    if (written) { _impl->qCv.notify_one(); }
}

void Engine::start() {
    if (!_impl) { return; }
    if (_running.exchange(true)) { return; }
    _impl->quit = false;
    _impl->worker = std::thread([this] { workerLoop(); });
    LOGI("engine started");
}

void Engine::stop() {
    if (!_running.exchange(false)) { return; }
    if (!_impl) { return; }
    {
        std::lock_guard<std::mutex> lk(_impl->qMtx);
        _impl->quit = true;
    }
    _impl->qCv.notify_all();
    if (_impl->worker.joinable()) { _impl->worker.join(); }
    LOGI("engine stopped");
}

void Engine::workerLoop() {
    auto& q = *_impl;
    std::vector<float> block((size_t)FEED_BLOCK * 2, 0.0f);
    while (true) {
        int n = 0;
        {
            std::unique_lock<std::mutex> lk(q.qMtx);
            q.qCv.wait_for(lk, std::chrono::milliseconds(200),
                           [&] { return q.qHead > q.qTail || q.quit; });
            if (q.quit && q.qHead == q.qTail) { break; }
            n = std::min(FEED_BLOCK, q.qHead - q.qTail);
            if (n <= 0) { continue; }
            for (int i = 0; i < n; i++) {
                int idx = (q.qTail + i) % IQ_QUEUE_SAMPLES;
                block[2 * i] = q.queue[2 * idx];
                block[2 * i + 1] = q.queue[2 * idx + 1];
            }
            q.qTail += n;
        }
        const float(*iq)[2] = reinterpret_cast<const float(*)[2]>(block.data());
        feedVfos(iq, n);
        writeRecord(iq, n);
        publishFft(block.data(), n);
    }
}

void Engine::feedVfos(const float (*iq)[2], int count) {
    // _feedMtx 保证遍历期间没有 VFO 被删除或重建；结构快照用 _vfoMtx
    std::lock_guard<std::mutex> feedLock(_feedMtx);
    std::vector<Vfo*> list;
    {
        std::lock_guard<std::mutex> lk(_vfoMtx);
        list.reserve(_vfos.size());
        for (auto& v : _vfos) { list.push_back(v.get()); }
    }
    for (auto* v : list) {
        if (!v->sink || !v->rx) { continue; }
        int done = 0;
        while (done < count) {
            int n = std::min(FEED_BLOCK, count - done);
            auto* dst = reinterpret_cast<dsp::complex_t*>(v->in.writeBuf);
            for (int i = 0; i < n; i++) {
                dst[i].re = iq[done + i][0];
                dst[i].im = iq[done + i][1];
            }
            if (!v->in.swap(n)) { break; }
            done += n;
        }
    }
}

void Engine::publishFft(const float* iq, int count) {
    auto& q = *_impl;
    const int fftSize = _fftSize.load();
    // 环形写入
    for (int i = 0; i < count; i++) {
        int idx = q.fftWrite;
        q.fftRing[2 * idx] = iq[2 * i];
        q.fftRing[2 * idx + 1] = iq[2 * i + 1];
        q.fftWrite = (idx + 1) % MAX_FFT_SIZE;
    }
    q.sinceFft += count;

    const double sr = _sampleRate.load();
    // 刷新率决定瀑布的时间刻度（SDR++ 的 Display→FFT rate）。
    // 一帧至少要用满 fftSize 个新样本，否则相邻帧会重叠得太厉害。
    const int hop = (int)std::max<double>(fftSize, sr / (double)_fftRate.load());
    if (q.sinceFft < hop || q.sinceFft < fftSize) { return; }
    q.sinceFft = 0;

    // 取最近 fftSize 个样本，按时间顺序展开
    int start = (q.fftWrite - fftSize + MAX_FFT_SIZE) % MAX_FFT_SIZE;
    for (int i = 0; i < fftSize; i++) {
        int idx = (start + i) % MAX_FFT_SIZE;
        q.snapshot[2 * i] = q.fftRing[2 * idx];
        q.snapshot[2 * i + 1] = q.fftRing[2 * idx + 1];
    }
    if (q.fft.size() != fftSize) { q.fft.configure(fftSize); }

    std::lock_guard<std::mutex> lk(_fftMtx);
    if ((int)_fftOut.size() != fftSize) { _fftOut.assign(fftSize, -140.0f); }
    q.fft.compute(q.snapshot.data(), _fftOut.data());
    _fftSeq.fetch_add(1, std::memory_order_release);
}

int Engine::readFft(float* out, int maxLen) {
    if (!_impl) { return 0; }
    std::lock_guard<std::mutex> lk(_fftMtx);
    uint32_t seq = _fftSeq.load(std::memory_order_acquire);
    if (seq == _fftReadSeq) { return 0; }
    _fftReadSeq = seq;
    int n = std::min<int>(maxLen, (int)_fftOut.size());
    memcpy(out, _fftOut.data(), sizeof(float) * n);
    return n;
}

// ---------------------------------------------------------------- VFO

static void sinkHandler(dsp::stereo_t* data, int count, void* ctx);

int Engine::addVfo(const VfoParams& p) {
    if (!_impl) { return -1; }
    std::lock_guard<std::mutex> feedLock(_feedMtx);
    std::lock_guard<std::mutex> lk(_vfoMtx);
    auto v = std::make_unique<Vfo>();
    v->id = ++_nextVfoId;
    v->p = p;
    v->in.setBufferSize(FEED_BLOCK * 4);
    Vfo* raw = v.get();
    _vfos.push_back(std::move(v));
    rebuildVfo(raw);
    LOGI("vfo %d added: %.0f Hz mode %d bw %.0f", raw->id, p.freqHz, p.mode, p.bandwidthHz);
    return raw->id;
}

void Engine::removeVfo(int id) {
    std::unique_ptr<Vfo> dead;
    {
        std::lock_guard<std::mutex> feedLock(_feedMtx);
        std::lock_guard<std::mutex> lk(_vfoMtx);
        for (auto it = _vfos.begin(); it != _vfos.end(); ++it) {
            if ((*it)->id == id) {
                (*it)->destroy();
                dead = std::move(*it);
                _vfos.erase(it);
                break;
            }
        }
    }
    LOGI("vfo %d removed", id);
}

void Engine::rebuildVfo(Vfo* v) {
    // 关闭旧链
    v->destroy();

    const double sr = _sampleRate.load();
    const double offset = v->p.freqHz - _center.load();

    double ifRate = 50000.0;
    switch (v->p.mode) {
        case DEMOD_WFM: ifRate = 250000.0; break;
        case DEMOD_AM: ifRate = 15000.0; break;
        case DEMOD_DSB:
        case DEMOD_USB:
        case DEMOD_LSB: ifRate = 24000.0; break;
        case DEMOD_CW: ifRate = 3000.0; break;
        case DEMOD_RAW: ifRate = AUDIO_SAMPLE_RATE; break;
        default: ifRate = 50000.0; break;
    }
    double bw = std::min(v->p.bandwidthHz, ifRate);
    if (v->p.mode == DEMOD_RAW) { bw = ifRate; }

    v->rx = new dsp::channel::RxVFO();
    v->rx->init(&v->in, sr, ifRate, bw, offset);

    switch (v->p.mode) {
        case DEMOD_WFM:
            v->demod = new dsp::demod::BroadcastFM(nullptr, bw / 2.0, ifRate, true, true);
            break;
        case DEMOD_AM:
            // SDR++ 的 AM 模块默认 carrierAgc = false，即 AUDIO AGC，这里保持一致
            v->demod = new dsp::demod::AM<dsp::stereo_t>(
                    nullptr, dsp::demod::AM<dsp::stereo_t>::AGCMode::AUDIO,
                    bw, 50.0 / ifRate, 5.0 / ifRate, 100.0 / ifRate, ifRate);
            break;
        case DEMOD_USB:
            v->demod = new dsp::demod::SSB<dsp::stereo_t>(
                    nullptr, dsp::demod::SSB<dsp::stereo_t>::Mode::USB, bw, ifRate,
                    50.0 / ifRate, 5.0 / ifRate);
            break;
        case DEMOD_LSB:
            v->demod = new dsp::demod::SSB<dsp::stereo_t>(
                    nullptr, dsp::demod::SSB<dsp::stereo_t>::Mode::LSB, bw, ifRate,
                    50.0 / ifRate, 5.0 / ifRate);
            break;
        case DEMOD_DSB:
            v->demod = new dsp::demod::SSB<dsp::stereo_t>(
                    nullptr, dsp::demod::SSB<dsp::stereo_t>::Mode::DSB, bw, ifRate,
                    50.0 / ifRate, 5.0 / ifRate);
            break;
        case DEMOD_CW:
            v->demod = new dsp::demod::CW<dsp::stereo_t>(
                    nullptr, 800.0, 100.0 / ifRate, 5.0 / ifRate, ifRate);
            break;
        case DEMOD_RAW: {
            auto* raw = new RawDemod();
            raw->init(nullptr);
            v->demod = raw;
            break;
        }
        default:
            v->demod = new dsp::demod::FM<dsp::stereo_t>(nullptr, ifRate, bw, true);
            break;
    }
    v->demod->setInput(&v->rx->out);

    v->afResamp = new dsp::multirate::RationalResampler<dsp::stereo_t>();
    v->afResamp->init(nullptr, ifRate, AUDIO_SAMPLE_RATE);
    v->afResamp->setInput(&v->demod->out);

    v->hpfTaps = dsp::taps::highPass(300.0, 100.0, (double)AUDIO_SAMPLE_RATE);
    v->hpf = new dsp::filter::FIR<dsp::stereo_t, float>();
    v->hpf->init(nullptr, v->hpfTaps);
    v->hpf->setInput(&v->afResamp->out);

    v->deemp = new dsp::filter::Deemphasis<dsp::stereo_t>();
    // FM 用 50us 标准去加重；非 FM 模式把它旁路（tau 极小 ≈ 直通）
    v->deemp->init(nullptr, v->p.deemp ? 50e-6 : 1e-9, (double)AUDIO_SAMPLE_RATE);
    v->deemp->setInput(&v->hpf->out);

    v->sink = new dsp::sink::Handler<dsp::stereo_t>();
    v->sink->init(&v->deemp->out, sinkHandler, v);
    v->sink->setInput(&v->deemp->out);

    v->rx->start();
    v->demod->start();
    v->afResamp->start();
    v->hpf->start();
    v->deemp->start();
    v->sink->start();
}

void Engine::setVfoFreq(int id, double hz) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        v->p.freqHz = hz;
        if (v->rx) { v->rx->setOffset(hz - _center.load()); }
        return;
    }
}

void Engine::setVfoMode(int id, int mode) {
    std::lock_guard<std::mutex> feedLock(_feedMtx);
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        if (v->p.mode == mode) { return; }
        v->p.mode = mode;
        // 换解调类型必须重建链（SDR++ 的 selectDemod 也是重建）
        rebuildVfo(v.get());
        return;
    }
}

void Engine::setVfoBandwidth(int id, double hz) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        v->p.bandwidthHz = hz;
        // RxVFO 的通带与 demod 的带宽必须同步，否则滤波器通带和检波器对不上
        if (v->rx) { v->rx->setBandwidth(hz); }
        switch (v->p.mode) {
            case DEMOD_NFM: if (auto* d = dynamic_cast<dsp::demod::FM<dsp::stereo_t>*>(v->demod)) { d->setBandwidth(hz); } break;
            case DEMOD_WFM: if (auto* d = dynamic_cast<dsp::demod::BroadcastFM*>(v->demod)) { d->setDeviation(hz / 2.0); } break;
            case DEMOD_AM: if (auto* d = dynamic_cast<dsp::demod::AM<dsp::stereo_t>*>(v->demod)) { d->setBandwidth(hz); } break;
            case DEMOD_USB: if (auto* d = dynamic_cast<dsp::demod::SSB<dsp::stereo_t>*>(v->demod)) { d->setBandwidth(hz); } break;
            case DEMOD_LSB: if (auto* d = dynamic_cast<dsp::demod::SSB<dsp::stereo_t>*>(v->demod)) { d->setBandwidth(hz); } break;
            case DEMOD_DSB: if (auto* d = dynamic_cast<dsp::demod::SSB<dsp::stereo_t>*>(v->demod)) { d->setBandwidth(hz); } break;
            default: break;
        }
        return;
    }
}

void Engine::setVfoVolume(int id, float vol) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id == id) { v->p.volume = std::max(0.0f, std::min(1.0f, vol)); }
    }
}

void Engine::setVfoSquelch(int id, float db) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id == id) { v->p.squelchDb = db; }
    }
}

void Engine::setVfoDeemp(int id, bool on) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id != id) { continue; }
        v->p.deemp = on;
        if (v->deemp) { v->deemp->setTau(on ? 50e-6 : 1e-9); }
        return;
    }
}

int Engine::vfoCount() {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    return (int)_vfos.size();
}

float Engine::vfoLevel(int id) {
    std::lock_guard<std::mutex> lk(_vfoMtx);
    for (auto& v : _vfos) {
        if (v->id == id) { return v->levelDb.load(); }
    }
    return -140.0f;
}

// ---------------------------------------------------------------- 音频

static void sinkHandler(dsp::stereo_t* data, int count, void* ctx) {
    auto* v = static_cast<Engine::Vfo*>(ctx);
    if (count <= 0) { return; }

    double acc = 0.0;
    for (int i = 0; i < count; i++) {
        const double l = data[i].l;
        const double r = data[i].r;
        acc += l * l + r * r;
    }
    float rms = (float)sqrt(acc / (2.0 * count));
    float db = 20.0f * log10f(rms + 1e-9f);
    // 平滑，避免电平条抖动
    float prev = v->levelDb.load();
    v->levelDb.store(prev + (db - prev) * 0.35f);

    // 静噪：门限以下把音频压掉，用增益渐变代替硬切（硬切会有"啪"声）
    bool open = v->p.squelchDb <= -119.0f || db > v->p.squelchDb;
    float target = open ? 1.0f : 0.0f;
    float gate = v->gate + (target - v->gate) * 0.15f;
    if (gate < 0.0005f) { gate = 0.0f; }
    v->gate = gate;

    const float g = gate * v->p.volume;
    if (g <= 0.0f) {
        // 仍然要消耗数据，否则上游会阻塞
        Engine::get().pushSilence(count);
        return;
    }
    static thread_local std::vector<float> tmp;
    tmp.resize((size_t)count * 2);
    for (int i = 0; i < count; i++) {
        tmp[2 * i] = data[i].l * g;
        tmp[2 * i + 1] = data[i].r * g;
    }
    Engine::get().pushAudio(tmp.data(), count);
}

void Engine::pushSilence(int frames) {
    if (!_impl || frames <= 0) { return; }
    auto& q = *_impl;
    std::lock_guard<std::mutex> lk(_audioMtx);
    for (int i = 0; i < frames; i++) {
        int idx = (q.audioHead + i) % AUDIO_RING_FRAMES;
        q.audioRing[2 * idx] = 0;
        q.audioRing[2 * idx + 1] = 0;
    }
    q.audioHead = (q.audioHead + frames) % AUDIO_RING_FRAMES;
    q.audioFill = std::min(AUDIO_RING_FRAMES, q.audioFill + frames);
}

void Engine::pushAudio(const float* interleaved, int frames) {
    if (!_impl || frames <= 0) { return; }
    auto& q = *_impl;
    std::lock_guard<std::mutex> lk(_audioMtx);
    for (int i = 0; i < frames; i++) {
        // 混音：多个 VFO 直接相加，软限幅避免削顶爆音
        int idx = (q.audioHead + i) % AUDIO_RING_FRAMES;
        float l = q.audioRing[2 * idx] / 32768.0f + interleaved[2 * i];
        float r = q.audioRing[2 * idx + 1] / 32768.0f + interleaved[2 * i + 1];
        l = std::max(-1.0f, std::min(1.0f, l));
        r = std::max(-1.0f, std::min(1.0f, r));
        q.audioRing[2 * idx] = (int16_t)lrintf(l * 32767.0f);
        q.audioRing[2 * idx + 1] = (int16_t)lrintf(r * 32767.0f);
    }
    q.audioHead = (q.audioHead + frames) % AUDIO_RING_FRAMES;
    q.audioFill = std::min(AUDIO_RING_FRAMES, q.audioFill + frames);
}

/**
 * 取音频。
 *
 * **不补零**：补零等于在两次真实数据之间插一段静音，听感是持续的"沙沙"断续。
 * 返回真正有多少就给多少，Kotlin 侧按 got 写 AudioTrack（部分写是允许的），
 * 节奏由 AudioTrack 的缓冲自然反压。
 */
int Engine::readAudio(int16_t* out, int maxFrames) {
    if (!_impl || maxFrames <= 0) { return 0; }
    auto& q = *_impl;
    int got = 0;
    {
        std::lock_guard<std::mutex> lk(_audioMtx);
        got = std::min(maxFrames, q.audioFill);
        int start = (q.audioHead - q.audioFill + AUDIO_RING_FRAMES) % AUDIO_RING_FRAMES;
        for (int i = 0; i < got; i++) {
            int idx = (start + i) % AUDIO_RING_FRAMES;
            out[2 * i] = q.audioRing[2 * idx];
            out[2 * i + 1] = q.audioRing[2 * idx + 1];
        }
        q.audioFill -= got;
        if (got < maxFrames) { _audioUnderruns.fetch_add(1); }

        // 积压超过 0.5s 说明生产快于消费（重采样不可能完全精确），丢掉最旧的，
        // 否则延迟会一直涨，最后变成"按一下过两秒才听到"。
        if (q.audioFill > AUDIO_SAMPLE_RATE / 2) {
            q.audioFill = AUDIO_SAMPLE_RATE / 2;
        }
    }
    return got;
}

void Engine::flushAudio() {
    if (!_impl) { return; }
    std::lock_guard<std::mutex> lk(_audioMtx);
    _impl->audioFill = 0;
    _impl->audioHead = 0;
}

// ---------------------------------------------------------------- 录制

bool Engine::startRecord(const std::string& path) {
    if (!_impl) { return false; }
    stopRecord();
    FILE* f = fopen(path.c_str(), "wb");
    if (!f) {
        LOGE("record: cannot open %s", path.c_str());
        return false;
    }
    // 先写占位头，停止时回填真实长度（录制中途崩溃最多丢一帧长度信息，数据仍在）
    uint8_t hdr[44];
    wavHeader(hdr, (uint32_t)_sampleRate.load(), 0, 2);
    fwrite(hdr, 1, 44, f);
    {
        std::lock_guard<std::mutex> lk(_recMtx);
        _impl->rec = f;
        _impl->recBytes = 0;
        _impl->recPath = path;
    }
    _recFrames.store(0);
    _recActive.store(true);
    LOGI("record start: %s @ %.0f Hz", path.c_str(), _sampleRate.load());
    return true;
}

void Engine::stopRecord() {
    if (!_recActive.exchange(false)) { return; }
    if (!_impl) { return; }
    FILE* f = nullptr;
    uint64_t frames = 0;
    {
        std::lock_guard<std::mutex> lk(_recMtx);
        f = _impl->rec;
        _impl->rec = nullptr;
        frames = _impl->recBytes / 4;
    }
    if (f) {
        uint8_t hdr[44];
        wavHeader(hdr, (uint32_t)_sampleRate.load(), (uint32_t)frames, 2);
        fseek(f, 0, SEEK_SET);
        fwrite(hdr, 1, 44, f);
        fclose(f);
        LOGI("record stop: %llu frames", (unsigned long long)frames);
    }
}

void Engine::writeRecord(const float (*iq)[2], int count) {
    if (!_recActive.load() || !_impl) { return; }
    std::lock_guard<std::mutex> lk(_recMtx);
    if (!_impl->rec) { return; }
    static thread_local std::vector<int16_t> tmp;
    tmp.resize((size_t)count * 2);
    for (int i = 0; i < count; i++) {
        float l = iq[i][0] * 32767.0f;
        float r = iq[i][1] * 32767.0f;
        l = std::max(-32768.0f, std::min(32767.0f, l));
        r = std::max(-32768.0f, std::min(32767.0f, r));
        tmp[2 * i] = (int16_t)lrintf(l);
        tmp[2 * i + 1] = (int16_t)lrintf(r);
    }
    fwrite(tmp.data(), sizeof(int16_t), (size_t)count * 2, _impl->rec);
    _impl->recBytes += (uint64_t)count * 4;
    _recFrames.fetch_add(count);
}

std::string Engine::recordPath() {
    std::lock_guard<std::mutex> lk(_recMtx);
    return _impl ? _impl->recPath : std::string();
}

}  // namespace sdr
