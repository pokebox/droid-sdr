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
#include <cmath>
#include <cstdio>
#include <cstring>
#include <string>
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
