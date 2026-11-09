/**
 * RTL-SDR 源：RTL2832U + R820T/R828D/E4000，走 librtlsdr。
 *
 * 样本是 **8 bit 无符号偏移二进制**（0x80 = 零），与 HackRF/RSP1 的有符号 int8
 * 差一个 XOR 0x80；在回调里原地翻一下就直接进引擎，不额外分配缓冲。
 *
 * tuner 增益是离散档（R820T 约 29 档，E4000 更多），这里按"最接近且不超过"
 * 吸附，并把实际生效值回给上层——界面照实显示，不假装连续可调。
 */
#include <android/log.h>
#include <rtl-sdr.h>

#include <atomic>
#include <cstring>
#include <thread>
#include <vector>

#include "radio_engine.h"
#include "sdr_source.h"

#define TAG "sdrsrc_rtl"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace sdrsrc {
namespace {

/** 驱动只给枚举值，日志里给个人能读的名字。 */
const char* tunerName(enum rtlsdr_tuner t) {
    switch (t) {
        case RTLSDR_TUNER_E4000:  return "E4000";
        case RTLSDR_TUNER_FC0012: return "FC0012";
        case RTLSDR_TUNER_FC0013: return "FC0013";
        case RTLSDR_TUNER_FC2580: return "FC2580";
        case RTLSDR_TUNER_R820T:  return "R820T";
        case RTLSDR_TUNER_R828D:  return "R828D";
        default:                  return "unknown";
    }
}

/** R820T 的实用上限是 3.2 MS/s（再高会丢样），下限按驱动允许的 0.9 MS/s。 */
constexpr double kMinRate = 900'000.0;
constexpr double kMaxRate = 3'200'000.0;

class RtlSdrSource final : public Source {
public:
    const char* id() const override { return "rtlsdr_source"; }
    bool canTx() const override { return false; }

    bool openFd(int fd, int vid, int pid) override {
        if (dev_) { return true; }
        LOGI("open fd=%d vid=%04x pid=%04x", fd, vid, pid);
        if (rtlsdr_open_fd(&dev_, fd) != 0 || !dev_) {
            LOGE("rtlsdr_open_fd failed");
            dev_ = nullptr;
            return false;
        }
        const char* name = tunerName(rtlsdr_get_tuner_type(dev_));
        LOGI("rtlsdr opened: tuner=%s", name);
        applyAll();
        return true;
    }

    void close() override {
        stop();
        if (dev_) {
            rtlsdr_close(dev_);
            dev_ = nullptr;
            LOGI("rtlsdr closed");
        }
    }

    /**
     * 设备已被拔掉：不调用 rtlsdr_close（它内部会 libusb_close 失效句柄）。
     * 只把读线程收掉、指针摘掉。
     */
    void abandon() override {
        running_.store(false);
        if (dev_) { rtlsdr_cancel_async(dev_); }   // 只置标志，不做 USB 操作
        if (reader_.joinable()) { reader_.join(); }
        dev_ = nullptr;
        LOGI("rtlsdr abandoned (device unplugged)");
    }

    bool start() override {
        if (!dev_) {
            LOGE("start: device not open");
            return false;
        }
        if (running_.exchange(true)) { return true; }

        rtlsdr_reset_buffer(dev_);
        reader_ = std::thread([this] {
            // 阻塞到 rtlsdr_cancel_async()，内部自己跑 libusb 事件循环
            rtlsdr_read_async(dev_, &RtlSdrSource::onSamples, this, 0, 0);
            readerDone_.store(true);
            LOGI("read_async returned");
        });
        LOGI("rx started");
        return true;
    }

    void stop() override {
        if (!running_.exchange(false)) {
            if (reader_.joinable()) { reader_.join(); }
            return;
        }
        stopReader();
        LOGI("rx stopped");
    }

    void setCenter(double hz) override {
        center_ = hz;
        if (!dev_) { return; }
        const uint32_t f = (uint32_t) (hz < 0 ? 0 : hz);
        if (rtlsdr_set_center_freq(dev_, f) != 0) {
            LOGE("set_center_freq(%u) failed", f);
        }
    }

    bool setSampleRate(double hz) override {
        rate_ = hz < kMinRate ? kMinRate : (hz > kMaxRate ? kMaxRate : hz);
        if (!dev_) { return false; }
        // 改采样率会重写 RTL2832U 的基带寄存器，必须先把异步读停干净
        const bool was = running_.exchange(false);
        if (was) { stopReader(); }
        const int r = rtlsdr_set_sample_rate(dev_, (uint32_t) (rate_ + 0.5));
        if (r != 0) {
            LOGE("set_sample_rate(%.0f) failed", rate_);
        }
        if (was) { start(); }
        return r == 0;
    }

    void setBasebandBw(int) override {
        // RTL2832U 没有可编程模拟滤波器：中频带宽由 tuner 与采样率共同决定，
        // 芯片本身没有这个旋钮。保持空实现，界面上不显示这一项。
    }

    int setRtlTunerGain(int tenthDb) override {
        if (!dev_) { return 0; }
        gainTenth_ = tenthDb;
        if (autoGain_) {
            // 自动增益下手动值不生效，但仍然记下来，切回手动时用
            return appliedGainTenth_.load();
        }
        const int applied = snapGain(tenthDb);
        if (rtlsdr_set_tuner_gain_mode(dev_, 1) != 0) {
            LOGE("set_tuner_gain_mode(manual) failed");
        }
        if (rtlsdr_set_tuner_gain(dev_, applied) != 0) {
            LOGE("set_tuner_gain(%d) failed", applied);
        }
        appliedGainTenth_.store(applied);
        LOGI("tuner gain: want %d, applied %d (0.1 dB)", tenthDb, applied);
        return applied;
    }

    void setRtlGainAuto(bool on) override {
        autoGain_ = on;
        if (!dev_) { return; }
        if (rtlsdr_set_tuner_gain_mode(dev_, on ? 0 : 1) != 0) {
            LOGE("set_tuner_gain_mode(%d) failed", on ? 0 : 1);
        }
        if (!on) {
            const int applied = snapGain(gainTenth_);
            rtlsdr_set_tuner_gain(dev_, applied);
            appliedGainTenth_.store(applied);
        }
        LOGI("tuner gain mode: %s", on ? "auto" : "manual");
    }

    void setBiasTee(bool on) override {
        if (!dev_) { return; }
        biasTee_ = on;
        if (rtlsdr_set_bias_tee(dev_, on ? 1 : 0) != 0) {
            LOGE("set_bias_tee(%d) failed（非 RTL-SDR Blog 版可能不支持）", on ? 1 : 0);
        }
        LOGI("bias_tee=%d", on ? 1 : 0);
    }

private:
    /**
     * 叫停读线程并 join。
     *
     * cancel 可能落在 read_async 置 RUNNING 之前而被覆盖（同 RSP1 的坑），
     * 所以补发几次直到线程自己退出，最多等 1 秒。
     */
    void stopReader() {
        for (int i = 0; i < 500 && !readerDone_.load(); i++) {
            if (dev_) { rtlsdr_cancel_async(dev_); }
            std::this_thread::sleep_for(std::chrono::milliseconds(2));
        }
        if (reader_.joinable()) { reader_.join(); }
        readerDone_.store(false);
    }

    static void onSamples(unsigned char* buf, uint32_t len, void* ctx) {
        (void) ctx;
        if (!len) { return; }
        // 偏移二进制 → 二补码：翻转最高位即可，等价于 (int8_t)(b - 128)
        for (uint32_t i = 0; i < len; i++) { buf[i] ^= 0x80; }
        sdr::Engine::get().onIq((const int8_t*) buf, (int) (len / 2));
    }

    /** 取最接近且不超过 requested 的硬件档位。 */
    int snapGain(int requested) {
        if (!dev_) { return requested; }
        const int n = rtlsdr_get_tuner_gains(dev_, nullptr);
        if (n <= 0) { return requested; }
        std::vector<int> gains((size_t) n);
        rtlsdr_get_tuner_gains(dev_, gains.data());
        int best = gains.front();
        for (int g : gains) {
            if (g <= requested) { best = g; } else { break; }
        }
        return best;
    }

    void applyAll() {
        if (!dev_) { return; }
        rtlsdr_set_sample_rate(dev_, (uint32_t) (rate_ + 0.5));
        rtlsdr_set_center_freq(dev_, (uint32_t) (center_ < 0 ? 0 : center_));
        rtlsdr_set_tuner_gain_mode(dev_, autoGain_ ? 0 : 1);
        if (!autoGain_) {
            const int applied = snapGain(gainTenth_);
            rtlsdr_set_tuner_gain(dev_, applied);
            appliedGainTenth_.store(applied);
        }
        rtlsdr_set_bias_tee(dev_, biasTee_ ? 1 : 0);
    }

    rtlsdr_dev_t* dev_ = nullptr;
    std::thread reader_;
    std::atomic<bool> running_{false};
    std::atomic<bool> readerDone_{false};

    double rate_ = 2'400'000.0;
    double center_ = 100'000'000.0;
    int gainTenth_ = 280;          // 28.0 dB，R820T 中段
    std::atomic<int> appliedGainTenth_{280};
    bool autoGain_ = false;
    bool biasTee_ = false;
};

RtlSdrSource g_instance;

}  // namespace

Source* createRtlSdr() { return &g_instance; }

}  // namespace sdrsrc
