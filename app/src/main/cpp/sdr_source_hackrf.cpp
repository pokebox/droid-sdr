/**
 * HackRF 源：libhackrf 直连，收发半双工。
 *
 * 只负责"接收"这一半；发射（IQ 回放、按住说话）在 sdr_host.cpp 里，
 * 因为那套逻辑要自己算调制、控 PTT，跟 Source 的参数面无关。
 * 两边通过 hackrfHandle() 共用同一个 device handle。
 */
#include <android/log.h>
#include <hackrf.h>

#include <atomic>
#include <cmath>
#include <cstring>

#include "radio_engine.h"
#include "sdr_source.h"

#define TAG "sdrsrc_hackrf"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace sdrsrc {
namespace {

hackrf_device* g_dev = nullptr;

/**
 * 当前选择的模拟基带滤波器带宽（Hz）。`0` = Auto。
 *
 * 单独存一份是因为 hackrf_set_sample_rate 会把滤波器重设成 0.75×sr：
 * Auto 档必须在新采样率下重算，否则改完采样率就悄悄退化成固定档。
 */
std::atomic<int> g_basebandBw{0};

int rxCallback(hackrf_transfer* transfer) {
    sdr::Engine::get().onIq((const int8_t*)transfer->buffer,
                            (int)transfer->valid_length / 2);
    return 0;
}

void applyBasebandFilter(int hz) {
    if (!g_dev) { return; }
    g_basebandBw.store(hz);
    uint32_t bw;
    if (hz <= 0) {
        const double sr = sdr::Engine::get().sampleRate();
        bw = hackrf_compute_baseband_filter_bw((uint32_t)(sr + 0.5));
    } else {
        bw = (uint32_t)hz;
    }
    const int r = hackrf_set_baseband_filter_bandwidth(g_dev, bw);
    if (r != HACKRF_SUCCESS) {
        LOGE("set_baseband_filter(%u) failed: %d (%s)", bw, r, hackrf_error_name((hackrf_error)r));
    } else {
        LOGI("baseband_filter=%u Hz%s", bw, hz <= 0 ? " (auto)" : "");
    }
}

class HackRfSource final : public Source {
public:
    const char* id() const override { return "hackrf_source"; }
    bool canTx() const override { return true; }

    bool openFd(int fd, int vid, int pid) override {
        if (g_dev) { return true; }
        LOGI("open fd=%d vid=%04x pid=%04x", fd, vid, pid);
        // Android 上必须走 open_by_fd：libusb 无法枚举 /dev/bus/usb。
        // 注意参数顺序：fork 的签名是 (int fd, hackrf_device** device)，fd 在前
        const int r = hackrf_open_by_fd(fd, &g_dev);
        if (r != HACKRF_SUCCESS) {
            LOGE("hackrf_open_by_fd failed: %d (%s)", r, hackrf_error_name((hackrf_error)r));
            g_dev = nullptr;
            return false;
        }
        LOGI("hackrf opened by fd");
        return true;
    }

    void close() override {
        if (running_.exchange(false) && g_dev) {
            hackrf_stop_rx(g_dev);
        }
        if (g_dev) {
            const int r = hackrf_close(g_dev);
            g_dev = nullptr;
            LOGI("device closed (r=%d)", r);
        }
    }

    /**
     * 设备已被拔掉：**不调用任何 libusb API**。
     *
     * hackrf_close 内部会 libusb_close，对已失效的句柄可能撞到已销毁的 mutex
     * （RSP1 上实测过 abort）。这里只把指针摘掉，句柄随进程退出回收。
     */
    void abandon() override {
        running_.store(false);
        g_dev = nullptr;
        LOGI("hackrf abandoned (device unplugged)");
    }

    bool start() override {
        if (!g_dev) {
            LOGE("start: device not open");
            return false;
        }
        if (running_.exchange(true)) { return true; }

        const int r = hackrf_start_rx(g_dev, rxCallback, nullptr);
        if (r != HACKRF_SUCCESS) {
            LOGE("hackrf_start_rx failed: %d (%s)", r, hackrf_error_name((hackrf_error)r));
            running_.store(false);
            return false;
        }
        LOGI("rx started");
        return true;
    }

    void stop() override {
        if (!running_.exchange(false)) { return; }
        if (g_dev) { hackrf_stop_rx(g_dev); }
        LOGI("rx stopped");
    }

    void setCenter(double hz) override {
        if (!g_dev) { return; }
        hackrf_set_freq(g_dev, (uint64_t)llround(hz));
    }

    bool setSampleRate(double hz) override {
        if (!g_dev) { return false; }
        const bool was = running_.exchange(false);
        if (was) { hackrf_stop_rx(g_dev); }

        const int r = hackrf_set_sample_rate(g_dev, hz);
        if (r != HACKRF_SUCCESS) {
            LOGE("set_sample_rate(%.0f) failed: %d (%s)", hz, r, hackrf_error_name((hackrf_error)r));
        } else {
            LOGI("sample_rate=%.0f Hz ok", hz);
        }
        // set_sample_rate 内部会把滤波器改成 0.75×sr；Auto 档必须按新采样率重算一遍，
        // 固定档也要重下发（libhackrf 改采样率时不保留原来的滤波器设置）。
        applyBasebandFilter(g_basebandBw.load());

        if (was) {
            running_.store(true);
            hackrf_start_rx(g_dev, rxCallback, nullptr);
        }
        return r == HACKRF_SUCCESS;
    }

    void setBasebandBw(int hz) override { applyBasebandFilter(hz); }

    void setLnaGain(int db) override {
        if (!g_dev) { return; }
        hackrf_set_lna_gain(g_dev, (uint32_t)db);
        LOGI("lna_gain=%d", db);
    }

    void setVgaGain(int db) override {
        if (!g_dev) { return; }
        hackrf_set_vga_gain(g_dev, (uint32_t)db);
        LOGI("vga_gain=%d", db);
    }

    void setAmp(bool on) override {
        if (!g_dev) { return; }
        hackrf_set_amp_enable(g_dev, on ? 1 : 0);
        LOGI("amp=%d", on ? 1 : 0);
    }

    void setBiasTee(bool on) override {
        if (!g_dev) { return; }
        // HackRF 的 bias tee 就是「天线端口供电」，API 名是 set_antenna_enable
        hackrf_set_antenna_enable(g_dev, on ? 1 : 0);
        LOGI("bias_tee=%d", on ? 1 : 0);
    }

    bool running() const { return running_.load(); }
    void setRunning(bool v) { running_.store(v); }

private:
    std::atomic<bool> running_{false};
};

HackRfSource g_instance;

}  // namespace

Source* createHackRf() { return &g_instance; }

/** 发射路径要的 device handle（只有 HackRF 有）。 */
hackrf_device* hackrfHandle() { return g_dev; }

/** HackRF 源当前是否在收（发射前要判断"发完是否恢复接收"）。 */
bool hackrfRxRunning() { return g_instance.running(); }
void hackrfSetRxRunning(bool v) { g_instance.setRunning(v); }

}  // namespace sdrsrc
