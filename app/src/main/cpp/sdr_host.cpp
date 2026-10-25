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
