/**
 * HackRF 直连宿主（JNI）。
 *
 * 不链接 SDR++ core：那套依赖（fftw/volk/zstd/imgui/GLES）在交叉编译下代价过高。
 * 但**信号处理不自己写**——`sdrpp/dsp` 是 `src/core/src/dsp` 的原样拷贝，
 * 解调器、FIR、多相重采样、AGC、去加重全部走上游实现，只把 VOLK 换成标量桩。
 * 应用层负责：设备参数下发、VFO 管理、音频/录制搬运。
 *
 * 数据通路见 radio_engine.h。
 */
#include <jni.h>
#include <android/log.h>

#include <atomic>
#include <chrono>
#include <deque>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include <hackrf.h>

#include "radio_engine.h"

#define TAG "sdrhost"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

    hackrf_device* g_dev = nullptr;
    std::atomic<bool> g_rxRunning{false};
    std::atomic<bool> g_initialized{false};

    std::string jstr(JNIEnv* env, jstring s) {
        if (!s) { return ""; }
        const char* c = env->GetStringUTFChars(s, nullptr);
        std::string out(c ? c : "");
        if (c) { env->ReleaseStringUTFChars(s, c); }
        return out;
    }

    // ---------------------------------------------------------------- TX 回放
    struct TxState {
        std::vector<int8_t> data;   // 交错 I/Q，已转成 HackRF 原生 int8
        size_t pos = 0;
        std::atomic<bool> active{false};
        std::atomic<bool> cancel{false};
    };
    TxState g_tx;
    std::thread g_txThread;
    std::atomic<bool> g_txRunning{false};

    // ---------------------------------------------------------------- PTT（对讲）

    /**
     * 按住说话的发射流。
     *
     * 麦克风给的是 48 kHz 单声道 PCM，这里**在 2 MS/s 上直接调制**：
     * 线性插值把语音升到 2 M，再做 FM/AM。之所以不先调制到窄速率再插值，
     * 是为了避开插值镜像——那种做法镜像会落在 ±(2M-500k) 处一起发出去。
     *
     * 计算量：2M 样本/秒 × (插值 + sincos) ≈ 100 MFLOPS，现代手机单核能承受。
     */
    // ---------------- PTT 调制：按模式区分的参数与音频链 ----------------

    /**
     * 三种模式的调制参数。数值取自各自的标准：
     * NFM  —— 12.5k 信道，Δf 2.5k，语音 300~3000，6dB/oct 预加重
     * WFM  —— 广播，Δf 75k，音频到 15k，50µs 预加重，含 19k 导频/38k 差信号/57k RDS
     * AM   —— 语音 300~3000，调制深度 0.9
     */
    struct PttProfile {
        const char* name;
        bool fm;
        double deviation;
        double lpHz;
        double hpHz;
        double preemphUs;
        bool stereo;     // 19k 导频 + 38k DSB
        float amDepth;
    };

    const PttProfile kProfileNfm = { "NFM", true,  2500.0,  3000.0, 300.0, 0.0,   false, 0.0f };
    const PttProfile kProfileWfm = { "WFM", true, 75000.0, 15000.0,  30.0, 50.0,  true,  0.0f };
    const PttProfile kProfileAm  = { "AM",  false,      0.0,  3000.0, 300.0, 0.0,   false, 0.9f };

    /** 正弦查表：19k/38k/57k 共用一个相位累加器（57k = 19k×3），省掉 2/3 的三角函数。 */
    struct SinTable {
        static constexpr int N = 8192;
        float v[N];
        SinTable() {
            for (int i = 0; i < N; i++) {
                v[i] = (float)sin(2.0 * M_PI * (double)i / (double)N);
            }
        }
        inline float at(double phase01) const {
            int i = (int)(phase01 * N) & (N - 1);
            return v[i];
        }
    };
    const SinTable g_sin;

    /**
     * 一阶音频链：高通 → 低通 → 预加重 → 限幅。
     * 语音场景一阶足够，二阶的相位失真反而让声音发闷。
     */
    struct AudioChain {
        double hpA = 0.0, lpA = 0.0, pre = 0.0;
        double hpX1 = 0.0, hpY1 = 0.0, lpY1 = 0.0, preX1 = 0.0;

        void setup(const PttProfile& p, double sr) {
            hpA = 1.0 / (1.0 + 2.0 * M_PI * p.hpHz / sr);
            lpA = 1.0 - exp(-2.0 * M_PI * p.lpHz / sr);
            // 预加重：一阶高通，转角 f = 1/(2πτ)
            pre = p.preemphUs > 0.0 ? exp(-1.0 / (p.preemphUs * 1e-6 * sr)) : 0.0;
        }

        inline float run(float x0, const PttProfile& p) {
            // 高通（去直流和低频嗡声）
            const double y1 = hpA * (hpY1 + x0 - hpX1);
            hpX1 = x0; hpY1 = y1;
            double x = y1;
            // 低通
            lpY1 += lpA * (x - lpY1);
            x = lpY1;
            // 预加重：一阶差分 y = x - a·x[n-1]，a = e^(-1/(τ·sr))
            // 高频被抬起来，正好补偿接收端去加重的衰减；随后除以 (1+a) 让增益回到 1 附近
            if (p.preemphUs > 0.0) {
                const double px = preX1;
                preX1 = x;
                x = (x - pre * px) / (1.0 + pre);
            }
            // 限幅（FM/AM 都怕过调制）
            float v = (float)x;
            if (v > 1.0f) { v = 1.0f; }
            if (v < -1.0f) { v = -1.0f; }
            return v;
        }
    };

    struct PttState {
        std::atomic<bool> on{false};
        PttProfile profile = kProfileNfm;
        AudioChain chain;

        std::mutex mtx;
        std::deque<float> pcm;        // 48k 单声道，已采到的语音
        std::vector<int8_t> iq;       // 2M 交错 I/Q（int8），待发
        size_t iqR = 0;
        double phase = 0.0;           // 载波相位
        double ipos = 0.0;            // 插值位置（相对 pcm 头）
        double auxPhase = 0.0;        // 19k 导频相位（38k/57k 由它倍频得到）
        std::thread worker;
    };
    PttState g_ptt;

    /**
     * 语音队列 → 2 MS/s IQ。
     *
     * 流程：48k 语音 → 音频链（高通/低通/预加重/限幅）→ 插值到 2 M
     *       → [WFM: 加 19k 导频与 38k 差信号，构成复合基带] → FM/AM 调制。
     *
     * 19k/38k 共用一个相位累加器（38k = 19k×2），查表代替 sin/cos。
     */
    void pttWorker() {
        constexpr double kOut = 2000000.0;
        constexpr double kIn = 48000.0;
        const double step = kIn / kOut;
        const int block = 40000;          // 20ms
        const double wfm = 19000.0 / kOut; // 19k 每样本的相位增量（0..1 归一）

        while (g_ptt.on.load()) {
            std::vector<int8_t> chunk;
            {
                std::lock_guard<std::mutex> lk(g_ptt.mtx);
                if (g_ptt.pcm.size() < 2400) {          // 50ms 就够，别攒太多（延迟）
                    std::this_thread::sleep_for(std::chrono::milliseconds(4));
                    continue;
                }
                chunk.reserve((size_t)block * 2);
                const PttProfile& p = g_ptt.profile;
                const double k = p.fm ? (2.0 * M_PI * p.deviation / kOut) : 0.0;
                const double pilotAmp = p.stereo ? 0.09 : 0.0;   // 导频占 9%（标准 8~10%）

                for (int n = 0; n < block; n++) {
                    size_t i0 = (size_t)g_ptt.ipos;
                    float v = 0.0f;
                    if (i0 + 1 < g_ptt.pcm.size()) {
                        const float frac = (float)(g_ptt.ipos - (double)i0);
                        const float a = g_ptt.pcm[i0];
                        const float b = g_ptt.pcm[i0 + 1];
                        v = a + (b - a) * frac;
                        g_ptt.ipos += step;
                    }
                    float x;
                    if (p.stereo) {
                        // 手机只有一个麦克风，L == R，所以 38k 差信号为 0；
                        // 但导频照发，接收端才会切到立体声模式（两声道内容相同）
                        g_ptt.auxPhase += wfm;
                        if (g_ptt.auxPhase >= 1.0) { g_ptt.auxPhase -= 1.0; }
                        const float pilot = g_sin.at(g_ptt.auxPhase);
                        const float sub38 = g_sin.at(g_ptt.auxPhase * 2.0);   // 差信号（此处为空）
                        x = v * (1.0f - pilotAmp) + pilotAmp * pilot + 0.0f * sub38;
                    } else {
                        x = v;
                    }

                    float ii, qq;
                    if (p.fm) {
                        g_ptt.phase += k * x;
                        if (g_ptt.phase > 2.0 * M_PI) { g_ptt.phase -= 2.0 * M_PI; }
                        if (g_ptt.phase < 0.0) { g_ptt.phase += 2.0 * M_PI; }
                        const double ph = g_ptt.phase / (2.0 * M_PI);
                        ii = g_sin.at(ph + 0.25);      // cos = sin(θ+π/2)
                        qq = g_sin.at(ph);
                    } else {
                        ii = 1.0f + p.amDepth * x;
                        qq = 0.0f;
                    }
                    int vi = (int)(ii * 100.0f);
                    int vq = (int)(qq * 100.0f);
                    chunk.push_back((int8_t)(vi > 127 ? 127 : (vi < -127 ? -127 : vi)));
                    chunk.push_back((int8_t)(vq > 127 ? 127 : (vq < -127 ? -127 : vq)));
                }

                const size_t consumed = (size_t)g_ptt.ipos;
                if (consumed > 2400) {
                    g_ptt.pcm.erase(g_ptt.pcm.begin(), g_ptt.pcm.begin() + (long)consumed);
                    g_ptt.ipos -= (double)consumed;
                }

                const size_t capIq = 2000000 / 2 * 2;   // 400ms 上限
                if (g_ptt.iq.size() > capIq && g_ptt.iqR > 0) {
                    g_ptt.iq.erase(g_ptt.iq.begin(), g_ptt.iq.begin() + (long)g_ptt.iqR);
                    g_ptt.iqR = 0;
                }
                g_ptt.iq.insert(g_ptt.iq.end(), chunk.begin(), chunk.end());
            }
        }
    }

    int pttTxCallback(hackrf_transfer* t) {
        if (!g_ptt.on.load()) { return -1; }
        size_t need = (size_t)t->buffer_length;
        size_t avail = g_ptt.iq.size() > g_ptt.iqR ? g_ptt.iq.size() - g_ptt.iqR : 0;
        size_t n = need < avail ? need : avail;
        {
            std::lock_guard<std::mutex> lk(g_ptt.mtx);
            avail = g_ptt.iq.size() > g_ptt.iqR ? g_ptt.iq.size() - g_ptt.iqR : 0;
            n = need < avail ? need : avail;
            if (n > 0) { memcpy(t->buffer, g_ptt.iq.data() + g_ptt.iqR, n); }
            g_ptt.iqR += n;
        }
        if (n < need) { memset(t->buffer + n, 0, need - n); }
        return 0;
    }

    int txCallback(hackrf_transfer* t) {
        if (!g_tx.active.load() || g_tx.cancel.load()) { return -1; }
        size_t need = (size_t)t->buffer_length;
        size_t remain = g_tx.data.size() - g_tx.pos;
        size_t n = need < remain ? need : remain;
        if (n > 0) { memcpy(t->buffer, g_tx.data.data() + g_tx.pos, n); }
        if (n < need) { memset(t->buffer + n, 0, need - n); }
        g_tx.pos += n;
        // 发完就返回 -1 让 libhackrf 收尾；同时清 active——
        // 发送线程正是靠这个标志退出的，不在这里清就会永远等下去
        if (g_tx.pos >= g_tx.data.size()) {
            g_tx.active.store(false);
            return -1;
        }
        return 0;
    }

    int rxCallback(hackrf_transfer* transfer) {
        if (!g_rxRunning.load()) { return 0; }
        sdr::Engine::get().onIq((const int8_t*)transfer->buffer,
                                (int)transfer->valid_length / 2);
        return 0;
    }
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_initialize(
        JNIEnv* env, jobject, jstring root, jstring) {
    if (g_initialized.exchange(true)) { return JNI_TRUE; }

    sdr::Engine::get().init(jstr(env, root));

    int r = hackrf_init();
    if (r != HACKRF_SUCCESS) {
        LOGE("hackrf_init failed: %d (%s)", r, hackrf_error_name((hackrf_error)r));
        g_initialized.store(false);
        return JNI_FALSE;
    }
    LOGI("hackrf_init ok");
    return JNI_TRUE;
}

JNIEXPORT jobjectArray JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_availableSources(JNIEnv* env, jobject) {
    // 直连实现只有一个源。保持数组形式，将来接回 core 时前端不用改。
    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(1, strCls, nullptr);
    env->SetObjectArrayElement(arr, 0, env->NewStringUTF("hackrf_source"));
    return arr;
}

JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setUsbDevice(
        JNIEnv*, jobject, jint fd, jint vid, jint pid) {
    LOGI("setUsbDevice fd=%d vid=%04x pid=%04x", fd, vid, pid);
    if (g_dev) { return JNI_TRUE; }

    // Android 上必须走 open_by_fd：libusb 无法枚举 /dev/bus/usb。
    // 注意参数顺序：fork 的签名是 (int fd, hackrf_device** device)，fd 在前
    int r = hackrf_open_by_fd(fd, &g_dev);
    if (r != HACKRF_SUCCESS) {
        LOGE("hackrf_open_by_fd failed: %d (%s)", r, hackrf_error_name((hackrf_error)r));
        g_dev = nullptr;
        return JNI_FALSE;
    }
    LOGI("hackrf opened by fd");
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_selectSource(JNIEnv*, jobject, jstring) {
    return g_dev ? JNI_TRUE : JNI_FALSE;
}

// ---------------------------------------------------------------- IQ 发射

/** 读 WAV（2ch/16bit）→ int8 交错 IQ。返回帧数，0 表示失败。 */
static uint64_t loadWavToIq(const std::string& path, std::vector<int8_t>& out, uint32_t& sampleRate) {
    FILE* f = fopen(path.c_str(), "rb");
    if (!f) { return 0; }
    uint8_t h[44];
    if (fread(h, 1, 44, f) != 44 || memcmp(h, "RIFF", 4) != 0 || memcmp(h + 8, "WAVE", 4) != 0) {
        fclose(f);
        LOGE("tx: 不是合法 WAV");
        return 0;
    }
    sampleRate = (uint32_t)h[24] | ((uint32_t)h[25] << 8) |
                 ((uint32_t)h[26] << 16) | ((uint32_t)h[27] << 24);
    const uint32_t dataBytes = (uint32_t)h[40] | ((uint32_t)h[41] << 8) |
                               ((uint32_t)h[42] << 16) | ((uint32_t)h[43] << 24);
    const uint64_t frames = dataBytes / 4;
    out.resize((size_t)frames * 2);
    std::vector<int16_t> tmp((size_t)frames * 2);
    const size_t got = fread(tmp.data(), 2, (size_t)frames * 2, f);
    fclose(f);
    if (got == 0) { return 0; }
    for (size_t i = 0; i < got; i++) { out[i] = (int8_t)(tmp[i] >> 8); }
    return got / 2;
}

JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_txPlay(
        JNIEnv* env, jobject, jstring path, jlong centerHz, jint vgaGain, jboolean amp) {
    if (!g_dev) { LOGE("txPlay: 设备未打开"); return JNI_FALSE; }
    if (g_txRunning.load()) { LOGE("txPlay: 正在发射"); return JNI_FALSE; }
    const std::string p = jstr(env, path);
    std::vector<int8_t> iq;
    uint32_t sr = 0;
    const uint64_t frames = loadWavToIq(p, iq, sr);
    if (frames == 0) { return JNI_FALSE; }

    g_txRunning.store(true);
    if (g_txThread.joinable()) { g_txThread.join(); }
    // TX 会改采样率和中心频率，发完必须还原，否则接收侧频谱整个错位
    const double savedSr = sdr::Engine::get().sampleRate();
    const uint64_t savedFreq = (uint64_t)sdr::Engine::get().center();

    g_txThread = std::thread([iq = std::move(iq), centerHz, vgaGain, amp, sr,
                              savedSr, savedFreq]() mutable {
        // 半双工：先停接收，发完再恢复
        const bool wasRx = g_rxRunning.exchange(false);
        if (wasRx) {
            hackrf_stop_rx(g_dev);
            sdr::Engine::get().stop();
        }

        g_tx.data = std::move(iq);
        g_tx.pos = 0;
        g_tx.cancel.store(false);

        // 采样率必须跟着录音走：原样发回去才对得上
        if (sr >= 2000000u) {
            hackrf_set_sample_rate(g_dev, (double)sr);
        } else {
            LOGE("tx: %u Hz 低于 HackRF 的 2 MS/s 下限，波形会被拉伸", sr);
        }
        hackrf_set_freq(g_dev, (uint64_t)centerHz);
        hackrf_set_txvga_gain(g_dev, (uint32_t)vgaGain);
        hackrf_set_amp_enable(g_dev, amp ? 1 : 0);
        g_tx.active.store(true);

        const int r = hackrf_start_tx(g_dev, txCallback, nullptr);
        if (r == HACKRF_SUCCESS) {
            LOGI("tx start: %lld Hz, %.0f Hz, %zu 样本", (long long)centerHz, (double)sr, g_tx.data.size() / 2);
            // 等到发完或取消；超时兜底（时长 + 3 秒），避免回调不再被调用时挂死
            const auto maxWait = std::chrono::milliseconds(
                (long long)(g_tx.data.size() * 500 / (sr ? sr : 2000000)) + 3000);
            const auto started = std::chrono::steady_clock::now();
            while (g_tx.active.load() && !g_tx.cancel.load()) {
                if (std::chrono::steady_clock::now() - started > maxWait) {
                    LOGE("tx: 等待超时，强制收尾");
                    break;
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(20));
            }
            hackrf_stop_tx(g_dev);
        } else {
            LOGE("hackrf_start_tx failed: %d (%s)", r, hackrf_error_name((hackrf_error)r));
        }
        g_tx.active.store(false);
        g_tx.data.clear();
        g_tx.data.shrink_to_fit();

        hackrf_set_amp_enable(g_dev, 0);
        if (wasRx) {
            // 还原接收时的射频参数
            hackrf_set_sample_rate(g_dev, savedSr);
            hackrf_set_freq(g_dev, savedFreq);
            sdr::Engine::get().start();
            if (hackrf_start_rx(g_dev, rxCallback, nullptr) == HACKRF_SUCCESS) {
                g_rxRunning.store(true);
            }
        }
        g_txRunning.store(false);
        LOGI("tx done");
    });
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_txStop(JNIEnv*, jobject) {
    g_tx.cancel.store(true);
    g_tx.active.store(false);
}

// ---------------------------------------------------------------- PTT（按住说话）

/**
 * 开始对讲发射。
 *
 * @param fm        true 走 FM（WFM/NFM），false 走 AM
 * @param devHz     频偏，取带宽的 40% 左右，剩下留给语音本身
 * @param centerHz  发射中心频率（= 当前通道频率）
 */
JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_pttStart(
        JNIEnv*, jobject, jint mode, jlong centerHz, jint vgaGain, jboolean amp) {
    if (!g_dev) { LOGE("pttStart: 设备未打开"); return JNI_FALSE; }
    if (g_ptt.on.load()) { return JNI_TRUE; }

    // 半双工：先停接收
    const bool wasRx = g_rxRunning.exchange(false);
    if (wasRx) {
        hackrf_stop_rx(g_dev);
        sdr::Engine::get().stop();
    }

    const double savedSr = sdr::Engine::get().sampleRate();
    const uint64_t savedFreq = (uint64_t)sdr::Engine::get().center();

    {
        std::lock_guard<std::mutex> lk(g_ptt.mtx);
        g_ptt.pcm.clear();
        g_ptt.iq.clear();
        g_ptt.iqR = 0;
        g_ptt.phase = 0.0;
        g_ptt.ipos = 0.0;
    }
    // 0=NFM 1=WFM 2=AM
    const PttProfile& prof = mode == 1 ? kProfileWfm : (mode == 2 ? kProfileAm : kProfileNfm);
    g_ptt.profile = prof;
    g_ptt.chain = AudioChain();
    g_ptt.chain.setup(prof, 48000.0);
    g_ptt.on.store(true);

    if (g_ptt.worker.joinable()) { g_ptt.worker.join(); }
    g_ptt.worker = std::thread(pttWorker);

    hackrf_set_sample_rate(g_dev, 2000000.0);
    hackrf_set_freq(g_dev, (uint64_t)centerHz);
    hackrf_set_txvga_gain(g_dev, (uint32_t)vgaGain);
    hackrf_set_amp_enable(g_dev, amp ? 1 : 0);

    const int r = hackrf_start_tx(g_dev, pttTxCallback, nullptr);
    if (r != HACKRF_SUCCESS) {
        LOGE("ptt start failed: %d (%s)", r, hackrf_error_name((hackrf_error)r));
        g_ptt.on.store(false);
        if (g_ptt.worker.joinable()) { g_ptt.worker.join(); }
        hackrf_set_amp_enable(g_dev, 0);
        if (wasRx) {
            hackrf_set_sample_rate(g_dev, savedSr);
            hackrf_set_freq(g_dev, savedFreq);
            sdr::Engine::get().start();
            if (hackrf_start_rx(g_dev, rxCallback, nullptr) == HACKRF_SUCCESS) {
                g_rxRunning.store(true);
            }
        }
        return JNI_FALSE;
    }
    LOGI("ptt start: %lld Hz, %s, dev %.0f Hz, 音频 %.0f~%.0f Hz%s",
         (long long)centerHz, prof.name, prof.deviation, prof.hpHz, prof.lpHz,
         prof.stereo ? "（含 19k 导频）" : "");
    return JNI_TRUE;
}

/** 麦克风数据入队（48k 单声道 float，已归一化到 -1..1）。 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_pttPush(
        JNIEnv* env, jobject, jfloatArray samples, jint count) {
    if (!g_ptt.on.load() || count <= 0) { return; }
    jfloat tmp[512];
    int done = 0;
    std::lock_guard<std::mutex> lk(g_ptt.mtx);
    while (done < count) {
        const int n = std::min((int)(sizeof(tmp) / sizeof(tmp[0])), count - done);
        env->GetFloatArrayRegion(samples, done, n, tmp);
        // 音频链必须在 48k 域跑：系数是按 48k 算的，放到 2M 域会让截止频率偏 41 倍
        for (int i = 0; i < n; i++) {
            g_ptt.pcm.push_back(g_ptt.chain.run(tmp[i], g_ptt.profile));
        }
        done += n;
    }
    // 语音缓冲封顶 1 秒，防止采集端跑飞把内存撑大
    while (g_ptt.pcm.size() > 48000) { g_ptt.pcm.pop_front(); }
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_pttStop(JNIEnv*, jobject) {
    if (!g_ptt.on.exchange(false)) { return; }
    hackrf_stop_tx(g_dev);
    if (g_ptt.worker.joinable()) { g_ptt.worker.join(); }
    hackrf_set_amp_enable(g_dev, 0);
    {
        std::lock_guard<std::mutex> lk(g_ptt.mtx);
        g_ptt.pcm.clear();
        g_ptt.iq.clear();
        g_ptt.iqR = 0;
    }
    // 恢复接收：频率和采样率都还原成通话前的值
    hackrf_set_sample_rate(g_dev, sdr::Engine::get().sampleRate());
    hackrf_set_freq(g_dev, (uint64_t)sdr::Engine::get().center());
    sdr::Engine::get().start();
    if (hackrf_start_rx(g_dev, rxCallback, nullptr) == HACKRF_SUCCESS) {
        g_rxRunning.store(true);
    }
    LOGI("ptt stop");
}

JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_pttActive(JNIEnv*, jobject) {
    return g_ptt.on.load() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jfloat JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_txProgress(JNIEnv*, jobject) {
    if (g_tx.data.empty()) { return 0.0f; }
    return (jfloat)((double)g_tx.pos / (double)g_tx.data.size());
}

JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_txRunning(JNIEnv*, jobject) {
    return g_txRunning.load() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_start(JNIEnv*, jobject) {
    if (!g_dev) {
        LOGE("start: device not open");
        return JNI_FALSE;
    }
    if (g_rxRunning.exchange(true)) { return JNI_TRUE; }

    // 先起引擎再起接收：引擎的分发线程就是 IQ 的消费者
    sdr::Engine::get().start();
    int r = hackrf_start_rx(g_dev, rxCallback, nullptr);
    if (r != HACKRF_SUCCESS) {
        LOGE("hackrf_start_rx failed: %d (%s)", r, hackrf_error_name((hackrf_error)r));
        g_rxRunning.store(false);
        sdr::Engine::get().stop();
        return JNI_FALSE;
    }
    LOGI("rx started");
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_stop(JNIEnv*, jobject) {
    if (!g_rxRunning.exchange(false)) { return; }
    if (g_dev) { hackrf_stop_rx(g_dev); }
    sdr::Engine::get().stop();
    LOGI("rx stopped");
}

/**
 * 停止并把设备还给系统。
 *
 * 只调 stop() 是不够的：hackrf_stop_rx 只停传输，device handle 仍被进程持有，
 * 于是"断开再连接"时 hackrf_open_by_fd 会失败，用户看到的就是"设备被占用"。
 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_release(JNIEnv*, jobject) {
    if (g_rxRunning.exchange(false) && g_dev) {
        hackrf_stop_rx(g_dev);
    }
    sdr::Engine::get().stop();
    if (g_dev) {
        int r = hackrf_close(g_dev);
        g_dev = nullptr;
        LOGI("device closed (r=%d)", r);
    }
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setCenterFrequency(JNIEnv*, jobject, jlong hz) {
    sdr::Engine::get().setCenter((double)hz);
    if (!g_dev) { return; }
    hackrf_set_freq(g_dev, (uint64_t)hz);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setSampleRate(JNIEnv*, jobject, jint hz) {
    if (!g_dev) { return; }
    bool wasRunning = g_rxRunning.load();
    if (wasRunning) {
        g_rxRunning.store(false);
        hackrf_stop_rx(g_dev);
    }
    int r = hackrf_set_sample_rate(g_dev, (double)hz);
    if (r != HACKRF_SUCCESS) {
        LOGE("set_sample_rate(%d) failed: %d (%s)", hz, r, hackrf_error_name((hackrf_error)r));
    } else {
        LOGI("sample_rate=%d Hz ok", hz);
    }
    sdr::Engine::get().setSampleRate((double)hz);
    if (wasRunning) {
        g_rxRunning.store(true);
        hackrf_start_rx(g_dev, rxCallback, nullptr);
    }
}

/**
 * LNA / VGA / AMP / Bias Tee 四个独立控件，直接对应 HackRF 的四个硬件设置。
 * 不做"总增益"合成：模块本来就把它们分开暴露，应用层再合成会导致
 * 同一个硬件参数有两个入口，互相覆盖。
 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setLnaGain(JNIEnv*, jobject, jint db) {
    if (!g_dev) { return; }
    hackrf_set_lna_gain(g_dev, (uint32_t)db);
    LOGI("lna_gain=%d", db);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setVgaGain(JNIEnv*, jobject, jint db) {
    if (!g_dev) { return; }
    hackrf_set_vga_gain(g_dev, (uint32_t)db);
    LOGI("vga_gain=%d", db);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setAmpEnable(JNIEnv*, jobject, jboolean on) {
    if (!g_dev) { return; }
    hackrf_set_amp_enable(g_dev, on ? 1 : 0);
    LOGI("amp=%d", on ? 1 : 0);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setBiasTee(JNIEnv*, jobject, jboolean on) {
    if (!g_dev) { return; }
    // HackRF 的 bias tee 就是「天线端口供电」，API 名是 set_antenna_enable
    hackrf_set_antenna_enable(g_dev, on ? 1 : 0);
    LOGI("bias_tee=%d", on ? 1 : 0);
}

// ---------------------------------------------------------------- FFT

JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setFftSize(JNIEnv*, jobject, jint n) {
    sdr::Engine::get().setFftSize(n);
    return sdr::Engine::get().fftSize();
}

JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setFftRate(JNIEnv*, jobject, jint hz) {
    sdr::Engine::get().setFftRate(hz);
    return sdr::Engine::get().fftRate();
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setViewWindow(JNIEnv*, jobject, jlong startHz, jlong endHz) {
    sdr::Engine::get().setViewWindow((int64_t)startHz, (int64_t)endHz);
}

JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_readFft(
        JNIEnv* env, jobject, jfloatArray out) {
    jsize len = env->GetArrayLength(out);
    std::vector<float> tmp((size_t)len, -140.0f);
    int n = sdr::Engine::get().readFft(tmp.data(), (int)len);
    if (n <= 0) { return 0; }
    env->SetFloatArrayRegion(out, 0, n, tmp.data());
    return n;
}

// ---------------------------------------------------------------- VFO

JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoAdd(
        JNIEnv*, jobject, jdouble freqHz, jint mode, jdouble bandwidthHz) {
    sdr::VfoParams p;
    p.freqHz = freqHz;
    p.mode = mode;
    p.bandwidthHz = bandwidthHz;
    return sdr::Engine::get().addVfo(p);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoRemove(JNIEnv*, jobject, jint id) {
    sdr::Engine::get().removeVfo(id);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetFreq(JNIEnv*, jobject, jint id, jdouble hz) {
    sdr::Engine::get().setVfoFreq(id, hz);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetMode(JNIEnv*, jobject, jint id, jint mode) {
    sdr::Engine::get().setVfoMode(id, mode);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetBandwidth(JNIEnv*, jobject, jint id, jdouble hz) {
    sdr::Engine::get().setVfoBandwidth(id, hz);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetVolume(JNIEnv*, jobject, jint id, jfloat v) {
    sdr::Engine::get().setVfoVolume(id, v);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetSquelch(JNIEnv*, jobject, jint id, jfloat db) {
    sdr::Engine::get().setVfoSquelch(id, db);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetMuted(JNIEnv*, jobject, jint id, jboolean muted) {
    sdr::Engine::get().setVfoMuted(id, muted == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetRecord(JNIEnv*, jobject, jint id, jboolean on, jint rate) {
    sdr::Engine::get().setVfoRecord(id, on == JNI_TRUE, rate);
}

JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoRecordPull(JNIEnv* env, jobject, jint id, jshortArray out) {
    jsize len = env->GetArrayLength(out);
    int frames = (int)len / 2;
    if (frames <= 0) { return 0; }
    std::vector<int16_t> tmp((size_t)len, 0);
    int n = sdr::Engine::get().vfoRecordPull(id, tmp.data(), frames);
    if (n <= 0) { return 0; }
    env->SetShortArrayRegion(out, 0, n * 2, (const jshort*)tmp.data());
    return n;
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetRfSquelch(JNIEnv*, jobject, jint id, jfloat db) {
    sdr::Engine::get().setVfoRfSquelch(id, db);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetDelay(JNIEnv*, jobject, jint id, jint ms) {
    sdr::Engine::get().setVfoDelay(id, ms);
}

JNIEXPORT jfloat JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoRawLevel(JNIEnv*, jobject, jint id) {
    return (jfloat)sdr::Engine::get().vfoRawLevel(id);
}

JNIEXPORT jfloat JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoRfLevel(JNIEnv*, jobject, jint id) {
    return sdr::Engine::get().vfoRfLevel(id);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetDeemp(JNIEnv*, jobject, jint id, jboolean on) {
    sdr::Engine::get().setVfoDeemp(id, on);
}

JNIEXPORT jfloat JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoLevel(JNIEnv*, jobject, jint id) {
    return sdr::Engine::get().vfoLevel(id);
}

// ---------------------------------------------------------------- 音频

JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_audioSampleRate(JNIEnv*, jobject) {
    return sdr::Engine::AUDIO_SAMPLE_RATE;
}

JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_readAudio(
        JNIEnv* env, jobject, jshortArray out) {
    jsize len = env->GetArrayLength(out);
    int frames = (int)len / 2;
    if (frames <= 0) { return 0; }
    std::vector<int16_t> tmp((size_t)len, 0);
    int got = sdr::Engine::get().readAudio(tmp.data(), frames);
    if (got <= 0) { return 0; }
    env->SetShortArrayRegion(out, 0, got * 2, (const jshort*)tmp.data());
    return got;
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_flushAudio(JNIEnv*, jobject) {
    sdr::Engine::get().flushAudio();
}

// ---------------------------------------------------------------- 录制

JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_recordStart(JNIEnv* env, jobject, jstring path) {
    return sdr::Engine::get().startRecord(jstr(env, path)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_recordStop(JNIEnv*, jobject) {
    sdr::Engine::get().stopRecord();
}

JNIEXPORT jlong JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_recordedFrames(JNIEnv*, jobject) {
    return (jlong)sdr::Engine::get().recordedFrames();
}

JNIEXPORT jstring JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_statusJson(JNIEnv* env, jobject) {
    auto& e = sdr::Engine::get();
    char buf[320];
    snprintf(buf, sizeof(buf),
             "{\"open\":%s,\"running\":%s,\"fftSize\":%d,\"fftRate\":%d,\"center\":%.0f,"
             "\"sampleRate\":%.0f,\"vfos\":%d,\"underruns\":%d,"
             "\"recording\":%s,\"recFrames\":%lld}",
             g_dev ? "true" : "false",
             g_rxRunning.load() ? "true" : "false",
             e.fftSize(),
             e.fftRate(),
             e.center(),
             e.sampleRate(),
             e.vfoCount(),
             e.audioUnderruns(),
             e.recording() ? "true" : "false",
             (long long)e.recordedFrames());
    return env->NewStringUTF(buf);
}

}  // extern "C"
