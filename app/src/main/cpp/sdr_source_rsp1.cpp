/**
 * RSP1 源：MSi2500 + MSi001（含国内复刻版），走 libmirisdr。
 *
 * 为什么不用 SDRplay 官方 API：它带设备白名单，复刻版会被直接拒绝。
 * libmirisdr 只看 VID/PID（1df7:2500），复刻版与正品在这一层是同一颗芯片。
 *
 * 采样格式选 `504_S8`：每 1024 字节 USB 包里有 16 字节头 + 1008 个 8 bit 样本，
 * 与 HackRF 的 int8 交错 IQ 完全同构，引擎那边一行都不用改。
 * 代价是只有 8 bit 有效位（芯片本身是 12 bit ADC），动态范围与 RTL-SDR 同级；
 * 14 bit 的 252_S16 要另做一整套 int16→float 通路，收益与代价不成比例。
 *
 * 传输固定 BULK：Android 的 usbfs 对等时传输的支持视内核与主控而定，
 * 而 MSi2500 的 alt setting 3 就是 bulk（上限 24 MB/s，8 MS/s 只用到 16 MB/s）。
 */
#include <android/log.h>
#include <mirisdr.h>

#include <atomic>
#include <chrono>
#include <cstring>
#include <string>
#include <thread>

#include "radio_engine.h"
#include "sdr_source.h"

#define TAG "sdrsrc_rsp1"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace sdrsrc {
namespace {

/** 采样率上下限（libmirisdr 内部会夹到 1.3M–15M，这里再收窄到实测稳的区间）。 */
constexpr double kMinRate = 1'300'000.0;
constexpr double kMaxRate = 10'000'000.0;

class Rsp1Source final : public Source {
public:
    const char* id() const override { return "rsp1_source"; }
    bool canTx() const override { return false; }

    bool openFd(int fd, int vid, int pid) override {
        if (dev_) { return true; }
        LOGI("open fd=%d vid=%04x pid=%04x", fd, vid, pid);
        if (mirisdr_open_fd(&dev_, fd) != 0 || !dev_) {
            LOGE("mirisdr_open_fd failed");
            dev_ = nullptr;
            return false;
        }
        // 顺序有讲究：格式决定每包的数据排布，必须在改采样率之前定下来，
        // 否则 set_hard 会按自动格式（<=6.048M 时是 252_S16）写寄存器。
        char fmt[] = "504_S8";
        if (mirisdr_set_sample_format(dev_, fmt) != 0) {
            LOGE("set_sample_format(504_S8) failed");
        }
        applyAll();
        LOGI("rsp1 opened: %.0f Hz, bw %d, gain bb=%d lna_red=%d mix_red=%d",
             rate_, bw_, gainBaseband_, lnaRed_, mixerRed_);
        return true;
    }

    void close() override {
        stop();
        if (dev_) {
            // 用强制关闭：上游 close 在 async FAILED 时刻意不关句柄，
            // 会把设备一直 claim 着；这里必须无条件交还。
            mirisdr_close_forced(dev_);
            dev_ = nullptr;
            // 芯片停流之后还会把管道里的余量吐完，紧接着重开就是连续 babble
            // （实测：22 ms 后重开 → OVERFLOW 刷屏 → 内核摘掉设备）。
            // 这里给它 300 ms 安静下来；这段等待发生在断开的 IO 协程里，
            // connect() 会 join 这个 job，所以用户点"连接"时不会抢跑。
            std::this_thread::sleep_for(std::chrono::milliseconds(300));
            LOGI("rsp1 closed");
        }
    }

    bool start() override {
        if (!dev_) {
            LOGE("start: device not open");
            return false;
        }
        if (running_.exchange(true)) { return true; }

        // 起流前把参数重写一遍：上一轮可能是被 stop() 打断的，寄存器要归位。
        applyAll();

        // 起流重试：同一模式再试一次（上一次可能只是 URB 溢出）。
        // **失败后绝不再对设备做控制传输** —— 实测 read_async 走到 FAILED 之后再写
        // 寄存器会在 libusb_submit_transfer 里 SIGSEGV。失败就把设备强制关掉、
        // 让上层报错，用户重连时重新 open 一次，比在坏状态上继续操作安全。
        bool ok = tryStart(600, "bulk");
        if (!ok && !isoc_) {
            ok = tryStart(600, "bulk(重试)");
        }
        if (!ok && !isoc_) {
            LOGE("bulk 两次无数据，改用 isochronous 再试");
            useIsoc(true);
            ok = tryStart(900, "isoc");
        }
        if (!ok) {
            LOGE("RSP1 起流失败，复位后丢弃句柄");
            running_.store(false);
            // 走到这里说明设备已经不可用（EPROTO / babble 后被内核摘掉）。
            // 发一次端口复位让内核重新枚举，然后**丢弃句柄**——复位之后
            // libusb_close 会撞已销毁的 mutex（实测 abort），所以只 free 自己的结构。
            // 下一次连接由 Kotlin 重新 open，拿到新 fd，设备即恢复。
            if (mirisdr_reset_and_abandon(dev_) != 0) {
                LOGE("USB 复位失败，需要拔插设备");
            } else {
                LOGI("USB 复位完成，重新连接即可恢复");
            }
            dev_ = nullptr;
            return false;
        }
        LOGI("rx started (%s)", isoc_ ? "isoc" : "bulk");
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

    void abandon() override {
        stop();
        if (dev_) {
            mirisdr_abandon(dev_);
            dev_ = nullptr;
            LOGI("rsp1 abandoned (device unplugged)");
        }
    }

    void setCenter(double hz) override {
        center_ = hz;
        if (!dev_) { return; }
        const uint32_t f = (uint32_t) (hz < 0 ? 0 : hz);
        mirisdr_set_center_freq(dev_, f);
    }

    void setSampleRate(double hz) override {
        rate_ = hz < kMinRate ? kMinRate : (hz > kMaxRate ? kMaxRate : hz);
        if (!dev_) { return; }
        // set_sample_rate 内部会停流重写 ADC 寄存器，但不会重启 libusb 事件循环——
        // 必须在没有异步读的时候做，否则回来的数据流没人收。
        const bool was = running_.exchange(false);
        if (was) { stopReader(); }
        mirisdr_set_sample_rate(dev_, (uint32_t) (rate_ + 0.5));
        if (was) { start(); }
    }

    void setBasebandBw(int hz) override {
        bw_ = hz > 0 ? hz : 8'000'000;
        if (!dev_) { return; }
        if (mirisdr_set_bandwidth(dev_, (uint32_t) bw_) != 0) {
            LOGE("set_bandwidth(%d) failed (只支持 200k/300k/600k/1536k/5M/6M/7M/8M)", bw_);
        } else {
            LOGI("bandwidth=%d Hz", bw_);
        }
    }

    void setRsp1Gain(int basebandDb, int lnaRed, int mixerRed) override {
        gainBaseband_ = basebandDb < 0 ? 0 : (basebandDb > 59 ? 59 : basebandDb);
        lnaRed_ = lnaRed ? 1 : 0;
        mixerRed_ = mixerRed ? 1 : 0;
        if (!dev_) { return; }
        mirisdr_set_lna_gain(dev_, lnaRed_);
        mirisdr_set_mixer_gain(dev_, mixerRed_);
        mirisdr_set_baseband_gain(dev_, gainBaseband_);
        LOGI("rsp1 gain: bb=%d dB, lna_red=%d, mix_red=%d", gainBaseband_, lnaRed_, mixerRed_);
    }

private:
    /**
     * 起一个读线程。read_async 会一直阻塞到 cancel，内部自己跑 libusb 事件循环。
     */
    void launchReader() {
        samples_.store(0);
        readerDone_.store(false);
        reader_ = std::thread([this] {
            mirisdr_read_async(dev_, &Rsp1Source::onSamples, this, 0, 0);
            readerDone_.store(true);
            LOGI("read_async returned");
        });
    }

    /** 等第一批样本到达，超时返回 false。 */
    bool waitForSamples(int ms) {
        const auto t0 = std::chrono::steady_clock::now();
        while (samples_.load() == 0) {
            if (std::chrono::steady_clock::now() - t0 > std::chrono::milliseconds(ms)) {
                return false;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
        }
        return true;
    }

    /** 起一次读线程并等样本；失败会把线程收干净。 */
    bool tryStart(int ms, const char* what) {
        launchReader();
        if (waitForSamples(ms)) { return true; }
        if (!running_.load()) { return false; }
        LOGE("%s: %d ms 内没有样本", what, ms);
        stopReader();
        return false;
    }

    /** 切换 USB 传输方式（bulk / isochronous）。 */
    void useIsoc(bool on) {
        if (!dev_) { return; }
        char bulk[] = "BULK";
        char isoc[] = "ISOC";
        mirisdr_set_transfer(dev_, on ? isoc : bulk);
        isoc_ = on;
    }

    /**
     * 叫停读线程并 join。
     *
     * 不能只 cancel 一次：read_async 里是"先提交传输、再把状态置 RUNNING"，
     * 如果 cancel 落在它置位之前，那一次会被后续的 RUNNING 覆盖掉，
     * 线程就永远卡在事件循环里（表现是 stop/改采样率时界面卡死）。
     * 这里每 2 ms 补一次，最多 1 秒，直到线程自己退出。
     */
    void stopReader() {
        for (int i = 0; i < 500 && !readerDone_.load(); i++) {
            if (dev_) { mirisdr_cancel_async(dev_); }
            std::this_thread::sleep_for(std::chrono::milliseconds(2));
        }
        if (reader_.joinable()) { reader_.join(); }
        readerDone_.store(false);
    }

    static void onSamples(unsigned char* buf, uint32_t len, void* ctx) {
        if (!len) { return; }
        auto* self = static_cast<Rsp1Source*>(ctx);
        self->samples_.fetch_add(len / 2, std::memory_order_relaxed);
        // 504_S8 出来就是 int8 交错 IQ，直接交给引擎
        sdr::Engine::get().onIq((const int8_t*) buf, (int) (len / 2));
    }

    /** 把当前参数整体写进芯片（打开、起流、改档之后都要来一遍）。 */
    void applyAll() {
        if (!dev_) { return; }
        mirisdr_set_bandwidth(dev_, (uint32_t) bw_);
        mirisdr_set_sample_rate(dev_, (uint32_t) (rate_ + 0.5));
        mirisdr_set_center_freq(dev_, (uint32_t) (center_ < 0 ? 0 : center_));
        mirisdr_set_lna_gain(dev_, lnaRed_);
        mirisdr_set_mixer_gain(dev_, mixerRed_);
        mirisdr_set_baseband_gain(dev_, gainBaseband_);
    }

    mirisdr_dev_t* dev_ = nullptr;
    std::thread reader_;
    std::atomic<bool> running_{false};
    std::atomic<bool> readerDone_{false};
    /** 已收到的样本数，只用来判断"这条路通不通"，不做流控。 */
    std::atomic<long long> samples_{0};
    /** true = 当前用等时传输（bulk 试过没数据才切）。 */
    bool isoc_ = false;

    double rate_ = 2'000'000.0;
    int bw_ = 8'000'000;
    double center_ = 100'000'000.0;
    int gainBaseband_ = 43;
    int lnaRed_ = 0;
    int mixerRed_ = 0;
};

Rsp1Source g_instance;

}  // namespace

Source* createRsp1() { return &g_instance; }

}  // namespace sdrsrc
