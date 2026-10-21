/**
 * HackRF 直连宿主（JNI）。
 *
 * 与早期版本的区别：不再链接 SDR++ core。
 *
 * 原因不是 core 不好，而是它的依赖链在交叉编译下代价过高：
 * fftw3f 只支持 autotools、volk 需要 cpu_features 子模块、zstd/imgui/GLES 全都要，
 * 每条链都可能卡在构建环境上。为了先拿到"能真正接硬件出图"的 APK，
 * 这里直接调 libhackrf，FFT 自己算——依赖只剩 libusb + libhackrf。
 *
 * 代价（如实记录）：不支持 SDR++ 的 .so 插件。插件的价值要等 P3 把模块 UI
 * 收敛到 SmGui 之后才能真正体现（否则原生界面显示不了插件参数），
 * 届时把本文件的实现替换回 core 即可，JNI 接口不用动。
 *
 * 数据通路：
 *   libhackrf 回调线程 → 累积 1024 点 IQ → Hann 窗 → radix-2 FFT → dB
 *   → g_fftBuffer（mutex 保护）→ Kotlin readFft()
 *
 * FFT 在回调线程算，JNI 只做一次 memcpy，不把计算压在 UI 线程上。
 */
#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include <hackrf.h>

#define TAG "sdrhost"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

    constexpr int FFT_SIZE = 1024;

    hackrf_device* g_dev = nullptr;
    std::atomic<bool> g_running{false};
    std::atomic<bool> g_initialized{false};

    std::mutex g_fftMutex;
    std::vector<float> g_fftBuffer(FFT_SIZE, -120.0f);
    std::atomic<bool> g_fftReady{false};

    // IQ 累积缓冲，仅回调线程访问
    float g_iqRe[FFT_SIZE];
    float g_iqIm[FFT_SIZE];
    int g_iqFill = 0;

    float g_window[FFT_SIZE];
    float g_re[FFT_SIZE];
    float g_im[FFT_SIZE];

    void initWindow() {
        for (int i = 0; i < FFT_SIZE; i++) {
            g_window[i] = 0.5f * (1.0f - cosf(2.0f * (float)M_PI * i / (FFT_SIZE - 1)));
        }
    }

    /**
     * 原地 radix-2 FFT。
     *
     * 不引入 fftw/kissfft 是刻意的：1024 点、每秒约 60 次，运算量在百万次乘加量级，
     * 对手机 CPU 可忽略；而每多引一个库就多一条交叉编译链。
     */
    void fftRadix2(float* re, float* im, int n) {
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; j & bit; bit >>= 1) { j ^= bit; }
            j ^= bit;
            if (i < j) {
                std::swap(re[i], re[j]);
                std::swap(im[i], im[j]);
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2.0 * M_PI / len;
            float wRe = (float)cos(ang);
            float wIm = (float)sin(ang);
            for (int i = 0; i < n; i += len) {
                float curRe = 1.0f, curIm = 0.0f;
                for (int k = 0; k < len / 2; k++) {
                    int a = i + k;
                    int b = i + k + len / 2;
                    float tRe = re[b] * curRe - im[b] * curIm;
                    float tIm = re[b] * curIm + im[b] * curRe;
                    re[b] = re[a] - tRe;
                    im[b] = im[a] - tIm;
                    re[a] += tRe;
                    im[a] += tIm;
                    float nRe = curRe * wRe - curIm * wIm;
                    curIm = curRe * wIm + curIm * wRe;
                    curRe = nRe;
                }
            }
        }
    }

    /** 把累积的 1024 点算成 dB 并发布。 */
    void computeAndPublish() {
        for (int i = 0; i < FFT_SIZE; i++) {
            g_re[i] = g_iqRe[i] * g_window[i];
            g_im[i] = g_iqIm[i] * g_window[i];
        }
        fftRadix2(g_re, g_im, FFT_SIZE);

        static std::atomic<int> pubCount{0};
        std::lock_guard<std::mutex> lk(g_fftMutex);
        for (int i = 0; i < FFT_SIZE; i++) {
            // fftshift：0 Hz 挪到中心，界面上低频在中间才符合 SDR 阅读习惯
            int src = (i + FFT_SIZE / 2) % FFT_SIZE;
            float mag = sqrtf(g_re[src] * g_re[src] + g_im[src] * g_im[src]) / (FFT_SIZE * 0.5f);
            float db = 20.0f * log10f(mag + 1e-9f);
            g_fftBuffer[i] = db < -120.0f ? -120.0f : (db > 0.0f ? 0.0f : db);
        }
        // 诊断：如果这几个 bin 每帧都不变，说明 IQ 数据是死的（瀑布会显示成竖线）
        int c = pubCount.fetch_add(1);
        if ((c % 300) == 0) {
            LOGI("fft#%d b128=%.1f b512=%.1f b900=%.1f",
                 c, g_fftBuffer[128], g_fftBuffer[512], g_fftBuffer[900]);
        }
        g_fftReady.store(true, std::memory_order_release);
        g_iqFill = 0;
    }

    /** libhackrf 接收回调（独立线程）。buf 是 int8 交错 I/Q。 */
    int rxCallback(hackrf_transfer* transfer) {
        if (!g_running.load()) { return 0; }
        int8_t* buf = (int8_t*)transfer->buffer;
        int pairs = (int)transfer->valid_length / 2;

        for (int i = 0; i < pairs; i++) {
            g_iqRe[g_iqFill] = buf[i * 2] / 128.0f;
            g_iqIm[g_iqFill] = buf[i * 2 + 1] / 128.0f;
            if (++g_iqFill >= FFT_SIZE) {
                computeAndPublish();
            }
        }
        return 0;
    }

    std::string jstr(JNIEnv* env, jstring s) {
        if (!s) { return ""; }
        const char* c = env->GetStringUTFChars(s, nullptr);
        std::string out(c ? c : "");
        if (c) { env->ReleaseStringUTFChars(s, c); }
        return out;
    }
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_initialize(
        JNIEnv*, jobject, jstring, jstring) {
    if (g_initialized.exchange(true)) { return JNI_TRUE; }

    initWindow();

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
Java_org_sdrpp_nativeapp_core_SdrNative_availableSources(JNIEnv* env, jobject) {
    // 直连实现只有一个源。保持数组形式，将来接回 core 时前端不用改。
    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(1, strCls, nullptr);
    env->SetObjectArrayElement(arr, 0, env->NewStringUTF("hackrf_source"));
    return arr;
}

JNIEXPORT jboolean JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setUsbDevice(
        JNIEnv*, jobject, jint fd, jint vid, jint pid) {
    LOGI("setUsbDevice fd=%d vid=%04x pid=%04x", fd, vid, pid);
    if (g_dev) { return JNI_TRUE; }

    // Android 上必须走 open_by_fd：libusb 无法枚举 /dev/bus/usb。
    // fd 来自 Kotlin 侧 UsbManager.openDevice().getFileDescriptor()。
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
Java_org_sdrpp_nativeapp_core_SdrNative_selectSource(JNIEnv*, jobject, jstring) {
    return g_dev ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_start(JNIEnv*, jobject) {
    if (!g_dev) {
        LOGE("start: device not open");
        return JNI_FALSE;
    }
    if (g_running.exchange(true)) { return JNI_TRUE; }

    int r = hackrf_start_rx(g_dev, rxCallback, nullptr);
    if (r != HACKRF_SUCCESS) {
        LOGE("hackrf_start_rx failed: %d (%s)", r, hackrf_error_name((hackrf_error)r));
        g_running.store(false);
        return JNI_FALSE;
    }
    LOGI("rx started");
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_stop(JNIEnv*, jobject) {
    if (!g_running.exchange(false)) { return; }
    if (g_dev) { hackrf_stop_rx(g_dev); }
    LOGI("rx stopped");
}

/**
 * 停止并把设备还给系统。
 *
 * 只调 stop() 是不够的：hackrf_stop_rx 只停传输，device handle 仍被进程持有，
 * 于是"断开再连接"时 hackrf_open_by_fd 会失败，用户看到的就是"设备被占用"。
 */
JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_release(JNIEnv*, jobject) {
    if (g_running.exchange(false) && g_dev) {
        hackrf_stop_rx(g_dev);
    }
    if (g_dev) {
        int r = hackrf_close(g_dev);
        g_dev = nullptr;
        LOGI("device closed (r=%d)", r);
    }
}

JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setCenterFrequency(JNIEnv*, jobject, jlong hz) {
    if (!g_dev) { return; }
    hackrf_set_freq(g_dev, (uint64_t)hz);
}

JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setVfoOffset(JNIEnv*, jobject, jlong hz) {
    // 直连模式下中心频率即收听频率；双 VFO 要等 core 回来
    (void)hz;
}

JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setSampleRate(JNIEnv*, jobject, jint hz) {
    if (!g_dev) { return; }
    bool wasRunning = g_running.load();
    if (wasRunning) {
        g_running.store(false);
        hackrf_stop_rx(g_dev);
    }
    int r = hackrf_set_sample_rate(g_dev, (double)hz);
    if (r != HACKRF_SUCCESS) {
        LOGE("set_sample_rate(%d) failed: %d (%s)", hz, r, hackrf_error_name((hackrf_error)r));
    } else {
        // 打日志是为了能在真机上确认采样率真的生效，而不是只改了 UI
        LOGI("sample_rate=%d Hz ok", hz);
    }
    if (wasRunning) {
        g_running.store(true);
        hackrf_start_rx(g_dev, rxCallback, nullptr);
    }
}

/**
 * LNA / VGA / AMP / Bias Tee 四个独立控件，直接对应 HackRF 的四个硬件设置。
 *
 * 不做"总增益"合成：SDR++ 的模块本来就把它们分开暴露，
 * 应用层再合成一层会导致同一个硬件参数有两个入口，互相覆盖。
 */
JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setLnaGain(JNIEnv*, jobject, jint db) {
    if (!g_dev) { return; }
    hackrf_set_lna_gain(g_dev, (uint32_t)db);
    LOGI("lna_gain=%d", db);
}

JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setVgaGain(JNIEnv*, jobject, jint db) {
    if (!g_dev) { return; }
    hackrf_set_vga_gain(g_dev, (uint32_t)db);
    LOGI("vga_gain=%d", db);
}

JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setAmpEnable(JNIEnv*, jobject, jboolean on) {
    if (!g_dev) { return; }
    hackrf_set_amp_enable(g_dev, on ? 1 : 0);
    LOGI("amp=%d", on ? 1 : 0);
}

JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setBiasTee(JNIEnv*, jobject, jboolean on) {
    if (!g_dev) { return; }
    // HackRF 的 bias tee 就是「天线端口供电」，API 名是 set_antenna_enable
    hackrf_set_antenna_enable(g_dev, on ? 1 : 0);
    LOGI("bias_tee=%d", on ? 1 : 0);
}

JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setDemodulation(
        JNIEnv* env, jobject, jstring jmode, jint bw) {
    // 直连实现只做频谱，不解调音频
    LOGI("demod requested: %s @ %d Hz (audio not wired in direct mode)",
         jstr(env, jmode).c_str(), bw);
}

JNIEXPORT jint JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_readFft(
        JNIEnv* env, jobject, jfloatArray out) {
    if (!g_fftReady.load(std::memory_order_acquire)) { return 0; }
    jsize len = env->GetArrayLength(out);
    int n = (int)std::min<jsize>(len, FFT_SIZE);
    {
        std::lock_guard<std::mutex> lk(g_fftMutex);
        env->SetFloatArrayRegion(out, 0, n, g_fftBuffer.data());
        g_fftReady.store(false, std::memory_order_release);
    }
    return n;
}

JNIEXPORT jstring JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_statusJson(JNIEnv* env, jobject) {
    char buf[160];
    snprintf(buf, sizeof(buf),
             "{\"open\":%s,\"running\":%s,\"fftSize\":%d}",
             g_dev ? "true" : "false",
             g_running.load() ? "true" : "false",
             FFT_SIZE);
    return env->NewStringUTF(buf);
}

}  // extern "C"
