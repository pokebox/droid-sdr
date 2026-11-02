/**
 * RSP1 源：MSi2500 + MSi001（含国内复刻版），走 libmirisdr。
 *
 * 为什么不用 SDRplay 官方 API：它带设备白名单，复刻版会被直接拒绝。
 * libmirisdr 只看 VID/PID（1df7:2500），复刻版与正品在这一层是同一颗芯片。
 *
 * 采样格式按速率选（见 applyFormat）：≤6.048 MS/s 用 AUTO→252_S16（14 bit，
 * 8 B/样本对），以上用 504_S8（8 bit，2 B/样本对）。硬钉 504_S8 会在 2 MS/s
 * 下写出非法寄存器组合（设备送 1 MB 后 FIFO 停住）；全用 S16 则 10 MS/s 要
 * 40 MB/s，超出 bulk 端点吞吐。回调按 outS16_ 分别解析，S16 时 >>8 降到 int8。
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
#include <vector>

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
        // 新的 fd 意味着这是一次全新的会话：把上一轮的故障标记清掉。
        faulted_.store(false);
        readerStuck_ = false;
        formatSet_ = false;
        if (mirisdr_open_fd(&dev_, fd) != 0 || !dev_) {
            LOGE("mirisdr_open_fd failed");
            dev_ = nullptr;
            return false;
        }
        // 格式必须与速率匹配，不能一刀切：
        //   ≤6.048 MS/s → AUTO（库选 252_S16，14 bit，8 B/样本对，2 MS/s 只占 8 MB/s）
        //   >6.048 MS/s → 504_S8（8 bit，2 B/样本对；10 MS/s 是 20 MB/s，
        //                 而 S16 在 10 MS/s 要 40 MB/s，超过 bulk 端点实测上限）
        // 之前全局钉死 504_S8，2 MS/s 下写出非法寄存器组合：设备送 1 MB 后 FIFO 停住
        // （实测 logcat: xfer status=2 → read_async returned）。
        applyFormat();
        applyAll();
        LOGI("rsp1 opened: %.0f Hz (%s), bw %d, gain bb=%d lna_red=%d mix_red=%d",
             rate_, outS16_ ? "S16" : "S8", bw_, gainBaseband_, lnaRed_, mixerRed_);
        return true;
    }

    void close() override {
        stop();
        if (dev_) {
            if (readerStuck_) {
                // 线程还在跑，close 会 free 掉它在用的结构 —— 只能丢弃指针。
                LOGE("读线程卡死，跳过 close（需拔插设备）");
                dev_ = nullptr;
                return;
            }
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
        if (!dev_ || faulted_) {
            LOGE("start: device not usable (dev=%p faulted=%d)", (void*) dev_, (int) faulted_);
            return false;
        }
        if (running_.exchange(true)) { return true; }

        // 起流前把参数重写一遍：上一轮可能是被 stop() 打断的，寄存器要归位。
        applyAll();

        // 起流重试：同一模式再试一次（上一次可能只是 URB 溢出）。
        // **失败后绝不再对设备做控制传输** —— 实测 read_async 走到 FAILED 之后再写
        // 寄存器会在 libusb_submit_transfer 里 SIGSEGV。失败就把设备标记为不可用，
        // 让上层丢掉句柄、下次重新 open，比在坏状态上继续操作安全。
        bool ok = tryStart(600, "bulk");
        if (!ok && !isoc_ && !faulted_) {
            ok = tryStart(600, "bulk(重试)");
        }
        if (!ok && !isoc_ && !faulted_) {
            LOGE("bulk 两次无数据，改用 isochronous 再试");
            useIsoc(true);
            ok = tryStart(900, "isoc");
        }
        if (!ok) {
            running_.store(false);
            faulted_.store(true);
            // 读线程卡死时**不能**释放 dev_：线程还拿着它的事件循环，释放即 UAF。
            // 这种情况只能泄漏一个句柄，让用户拔插设备；卡死比崩溃可接受。
            if (readerStuck_) {
                LOGE("RSP1 读线程未退出，句柄泄漏（需拔插设备）");
                dev_ = nullptr;
                return false;
            }
            LOGE("RSP1 起流失败，复位后丢弃句柄");
            // 走到这里说明设备已经不可用（EPROTO / babble 后被内核摘掉）。
            // 发一次端口复位让内核重新枚举，然后**丢弃句柄**——复位之后
            // libusb_close 会撞已销毁的 mutex（实测 abort），所以只 free 自己的结构。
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
        const bool was = running_.exchange(false);
        // 只有真起过读线程才去收它：reader_ 在 join / detach 之后 joinable() 为 false，
        // 用它判断既不会漏收，也不会在空闲时白等 1.2 秒。
        if (reader_.joinable()) { stopReader(); }
        if (was) { LOGI("rx stopped"); }
    }

    /**
     * 设备已被拔掉：不调用任何 USB 操作。
     *
     * 读线程卡死时连 dev_ 都不能释放（线程还在用它的事件循环），只能泄漏。
     */
    void abandon() override {
        stop();
        if (dev_) {
            if (readerStuck_) {
                LOGE("读线程仍卡死，句柄泄漏（需拔插设备）");
                dev_ = nullptr;
            } else {
                mirisdr_abandon(dev_);
                dev_ = nullptr;
            }
            LOGI("rsp1 abandoned (device unplugged)");
        }
        faulted_.store(true);
    }

    bool healthy() const override { return dev_ != nullptr && !faulted_.load(); }

    void setCenter(double hz) override {
        center_ = hz;
        if (!canTouch()) { return; }
        const uint32_t f = (uint32_t) (hz < 0 ? 0 : hz);
        mirisdr_set_center_freq(dev_, f);
    }

    bool setSampleRate(double hz) override {
        rate_ = hz < kMinRate ? kMinRate : (hz > kMaxRate ? kMaxRate : hz);
        if (!canTouch()) { return false; }
        // set_sample_rate 内部会停流重写 ADC 寄存器，但不会重启 libusb 事件循环——
        // 必须在没有异步读的时候做，否则回来的数据流没人收。
        const bool was = running_.exchange(false);
        if (was && !stopReader()) {
            // 读线程没退出来：设备已经失联，绝不能再碰它。
            running_.store(false);
            return false;
        }
        if (!canTouch()) { return false; }
        // 换速率可能跨过格式分界（6.048 MS/s），格式必须在改速率之前定下来：
        // set_hard 的寄存器值一半来自格式、一半来自速率，顺序反了会写出非法组合。
        applyFormat();
        if (!canTouch()) { return false; }
        mirisdr_set_sample_rate(dev_, (uint32_t) (rate_ + 0.5));
        if (was && !start()) { return false; }
        return true;
    }

    void setBasebandBw(int hz) override {
        bw_ = hz > 0 ? hz : 8'000'000;
        if (!canTouch()) { return; }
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
        if (!canTouch()) { return; }
        mirisdr_set_lna_gain(dev_, lnaRed_);
        mirisdr_set_mixer_gain(dev_, mixerRed_);
        mirisdr_set_baseband_gain(dev_, gainBaseband_);
        LOGI("rsp1 gain: bb=%d dB, lna_red=%d, mix_red=%d", gainBaseband_, lnaRed_, mixerRed_);
    }

private:
    /**
     * 能否对设备做 USB 控制传输。
     *
     * dev_ 为空、或已判定失联（faulted_）时一律不碰：对失效句柄做控制传输会
     * 在 libusb_submit_transfer 里 SIGSEGV（实测，栈：mirisdr_set_hard → crash）。
     */
    bool canTouch() const { return dev_ != nullptr && !faulted_.load(); }

    /**
     * 起一个读线程。read_async 会一直阻塞到 cancel，内部自己跑 libusb 事件循环。
     */
    void launchReader() {
        samples_.store(0);
        readerDone_.store(false);
        stopRequested_.store(false);
        reader_ = std::thread([this] {
            mirisdr_read_async(dev_, &Rsp1Source::onSamples, this, 0, 0);
            readerDone_.store(true);
            // 不是我们叫停的（stopRequested_ 仍为 false）→ 设备自己断了流。
            // 这一步很关键：此时句柄已经不响应了，必须置 faulted_，
            // 否则下一次改采样率会对死句柄做控制传输 —— 实测 SIGSEGV 在
            // libusb_submit_transfer（栈：mirisdr_set_hard ← setSampleRate）。
            if (!stopRequested_.load()) {
                LOGE("read_async 自行返回：设备停流，句柄作废");
                running_.store(false);
                faulted_.store(true);
            }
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
        if (!canTouch()) { return; }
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
     * 线程就永远卡在事件循环里。这里每 2 ms 补一次，最多 1.2 秒。
     *
     * @return false = 线程没退出（设备已失联）。此时**只能 detach**，不能 join：
     *         join 会永久阻塞，而它持有 g_lifeMtx 时会把断开/连接全部堵死，
     *         表现就是"操作后界面卡住不动"。detach 之后这个句柄不能再释放
     *         （线程还在用 dev_），由 [start] 决定泄漏它并让用户拔插。
     */
    bool stopReader() {
        stopRequested_.store(true);
        for (int i = 0; i < 600 && !readerDone_.load(); i++) {
            if (dev_) { mirisdr_cancel_async(dev_); }
            std::this_thread::sleep_for(std::chrono::milliseconds(2));
        }
        if (!readerDone_.load()) {
            LOGE("读线程 1.2 s 内未退出，判定设备失联");
            if (reader_.joinable()) { reader_.detach(); }
            readerStuck_ = true;
            faulted_.store(true);
            return false;
        }
        if (reader_.joinable()) { reader_.join(); }
        readerDone_.store(false);
        readerStuck_ = false;
        return true;
    }

    static void onSamples(unsigned char* buf, uint32_t len, void* ctx) {
        auto* self = static_cast<Rsp1Source*>(ctx);
        if (!len) { return; }
        if (!self->outS16_) {
            // 504_S8：库里已经剥掉包头、给出 int8 交错 IQ，直接交给引擎
            self->samples_.fetch_add(len / 2, std::memory_order_relaxed);
            sdr::Engine::get().onIq(reinterpret_cast<const int8_t*>(buf), (int) (len / 2));
            return;
        }
        // S16：输出是 int16 交错 IQ（14 bit 样本左移 2 位），引擎只吃 int8，
        // >>8 取高 8 位，标度与 504_S8 那条路一致。
        const int pairs = (int) (len / 4);
        if (pairs <= 0) { return; }
        self->conv_.resize((size_t) pairs * 2);
        const int16_t* src = reinterpret_cast<const int16_t*>(buf);
        int8_t* dst = self->conv_.data();
        for (int i = 0; i < pairs * 2; i++) {
            dst[i] = (int8_t) (src[i] >> 8);
        }
        self->samples_.fetch_add(pairs, std::memory_order_relaxed);
        sdr::Engine::get().onIq(dst, pairs);
    }

    /** 把当前参数整体写进芯片（打开、起流、改档之后都要来一遍）。 */
    void applyAll() {
        if (!canTouch()) { return; }
        mirisdr_set_bandwidth(dev_, (uint32_t) bw_);
        mirisdr_set_sample_rate(dev_, (uint32_t) (rate_ + 0.5));
        mirisdr_set_center_freq(dev_, (uint32_t) (center_ < 0 ? 0 : center_));
        mirisdr_set_lna_gain(dev_, lnaRed_);
        mirisdr_set_mixer_gain(dev_, mixerRed_);
        mirisdr_set_baseband_gain(dev_, gainBaseband_);
    }

    /**
     * 按当前速率选采样格式，并记下回调该按几字节解析。
     *
     * 分界在 6.048 MS/s：以下是 14 bit（S16，质量更好），以上必须降到 8 bit，
     * 否则 10 MS/s 的 S16 要 40 MB/s，超出 bulk 端点的实际吞吐。
     */
    void applyFormat() {
        if (!canTouch()) { return; }
        const bool s16 = rate_ <= 6'048'000.0;
        if (s16 == outS16_ && formatSet_) { return; }
        char auto_[] = "AUTO";
        char s8[] = "504_S8";
        const int r = mirisdr_set_sample_format(dev_, s16 ? auto_ : s8);
        if (r != 0) {
            LOGE("set_sample_format(%s) failed", s16 ? "AUTO" : "504_S8");
        }
        outS16_ = s16;
        formatSet_ = true;
        LOGI("format -> %s (%.0f Hz)", s16 ? "S16(252)" : "S8(504)", rate_);
    }

    mirisdr_dev_t* dev_ = nullptr;
    std::thread reader_;
    std::atomic<bool> running_{false};
    std::atomic<bool> readerDone_{false};
    /**
     * true = 设备已失联，禁止再做任何 USB 控制传输。
     *
     * 置位时机：起流重试全失败、读线程 1.2 s 内没退出、被 abandon。
     * 清除时机：openFd 拿到新的 fd。
     */
    std::atomic<bool> faulted_{false};
    /** 读线程被 detach（没 join 成功），此时 dev_ 不能释放，只能泄漏。 */
    bool readerStuck_ = false;
    /** true = 这次退出是我们主动叫停的，不是设备自己断的。 */
    std::atomic<bool> stopRequested_{false};
    /** int16 → int8 的转换缓冲（只有读线程用，不需要锁）。 */
    std::vector<int8_t> conv_;
    /** true = 当前格式给的是 int16 输出（≤6.048 MS/s 的 252_S16）。 */
    bool outS16_ = true;
    /** 是否已经给设备设过格式（换速率时避免重复下发）。 */
    bool formatSet_ = false;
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
