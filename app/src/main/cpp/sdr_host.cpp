/**
 * SDR 直连宿主（JNI）。
 *
 * 不链接桌面版 DSP 框架：它依赖 fftw/volk/zstd/imgui/GLES，交叉编译代价过高。
 * 信号处理不自己写——`sdrpp/dsp` 是同一套 DSP 源码的拷贝，
 * 解调器、FIR、多相重采样、AGC、去加重都直接复用，只把 VOLK 换成标量桩。
 * 应用层负责：设备参数下发、VFO 管理、音频/录制搬运。
 *
 * 设备侧有四套实现（见 sdr_source.h）：
 *   HackRF     收发半双工，发射/PTT 只在这一路存在
 *   RSP1 系列   MSi2500，只收（国内复刻版走 libmirisdr，绕开官方 API 的白名单）
 *   RTL-SDR     RTL2832U，只收
 *   PlutoSDR    ADALM-PLUTO（AD9363），libusb 直连 IIO-over-USB，只收
 * 四条路径都在各自回调里把样本转成 int8 交错 IQ，引擎与解调链完全不感知差异。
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
#include <libusb.h>

#include "ptt_mod.h"
#include "radio_engine.h"
#include "sdr_source.h"

#define TAG "sdrhost"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

    /** 当前打开的源。null = 没有设备。所有参数下发都经它分派。 */
    sdrsrc::Source* g_src = nullptr;

    /**
     * HackRF 的 device handle 缓存。
     *
     * 只有发射/PTT 那几条路径要用它（hackrf_start_tx / stop_tx / set_txvga_gain…），
     * 那些函数跟 Source 的参数面无关，没必要为了拿句柄去拆接口。
     * 生命周期与 [g_src] 同步：打开成功时赋值，关设备时置空。
     */
    hackrf_device* g_dev = nullptr;

    std::atomic<bool> g_initialized{false};

/**
 * 调谐偏移：硬件实际调到的频率 =
 * 界面上显示的频率 + offset。
 *
 * **只在这一层加**：引擎的 `_center` 仍是逻辑频率，所以 FFT 的 bin 映射、
 * VFO 偏移、静噪定位全都不用改。
 * 如果把 offset 混进 `_center`，所有相对频率都会整体偏掉一个 offset。
 */
static std::atomic<int64_t> g_tuneOffset{0};

static void applyRxFreq(int64_t logicalHz) {
    if (!g_src) { return; }
    g_src->setCenter((double)(logicalHz + g_tuneOffset.load()));
}

    /** Kotlin 侧显式指定的源（空 = 按 VID/PID 自动判断）。 */
    std::string g_wantSource;

    /**
     * 设备生命周期互斥。
     *
     * setUsbDevice / start / stop / release 全部串行：Kotlin 侧的"断开"与"连接"
     * 是两条协程，用户连点两下就会重叠。重叠时一边 libusb_close、另一边还在
     * submit_transfer，libusb 会直接 abort（实测：
     * `FORTIFY: pthread_mutex_lock called on a destroyed mutex`，栈在
     * mirisdr_close_forced → libusb_close）。
     *
     * 这些入口都只在协程线程上调用，不会从 USB 回调线程进来，所以持有锁期间
     * 不会被自己阻塞。
     */
    std::mutex g_lifeMtx;

    /** libusb 的日志回调：把它的诊断信息转到 logcat，否则应用进程里全是静默失败。 */
    void LIBUSB_CALL usbLogCallback(libusb_context*, enum libusb_log_level level, const char* msg) {
        int prio = ANDROID_LOG_INFO;
        switch (level) {
            case LIBUSB_LOG_LEVEL_ERROR: prio = ANDROID_LOG_ERROR; break;
            case LIBUSB_LOG_LEVEL_WARNING: prio = ANDROID_LOG_WARN; break;
            case LIBUSB_LOG_LEVEL_DEBUG: prio = ANDROID_LOG_DEBUG; break;
            default: break;
        }
        __android_log_write(prio, "libusb", msg);
    }

    /**
     * 当前选择的模拟基带滤波器带宽（Hz）。`0` = Auto。
     *
     * 单独存一份是因为改采样率时要重下发：HackRF 的 set_sample_rate 会把滤波器
     * 重设成 0.75×sr，Auto 档必须在新速率下重算，否则悄悄退化成固定档。
     */
    std::atomic<int> g_basebandBw{0};

    /** 按 id 造源；不认识返回 nullptr。 */
    sdrsrc::Source* makeSource(const std::string& id) {
        if (id == "hackrf_source") { return sdrsrc::createHackRf(); }
        if (id == "rsp1_source") { return sdrsrc::createRsp1(); }
        if (id == "rtlsdr_source") { return sdrsrc::createRtlSdr(); }
        if (id == "plutosdr_source") { return sdrsrc::createPlutoSdr(); }
        return nullptr;
    }

    /**
     * 按 VID/PID 推断源。
     *
     * 复刻版 RSP1 与正品共用 1df7:2500（MSi2500 这颗芯片的 ID），
     * 所以这里按厂商 ID 整段认领，不逐个 PID 列举——SDRplay 家族
     * 还有 3000/3010/3020…，用同一套 MSi2500 驱动都能打开。
     */
    sdrsrc::Source* sourceByVid(int vid) {
        switch (vid) {
            case 0x1d50: return sdrsrc::createHackRf();   // HackRF / rad1o
            case 0x1df7: return sdrsrc::createRsp1();     // SDRplay RSP1 及复刻
            case 0x0bda: return sdrsrc::createRtlSdr();   // Realtek RTL2832U
            case 0x0456: return sdrsrc::createPlutoSdr(); // ADALM-PLUTO（AD9363）
            default: return nullptr;
        }
    }

    /** 显式指定的源 id 是否与这台设备的 VID 相符。 */
    bool sourceMatchesVid(const std::string& id, int vid) {
        if (id == "hackrf_source") { return vid == 0x1d50; }
        if (id == "rsp1_source") { return vid == 0x1df7; }
        if (id == "rtlsdr_source") { return vid == 0x0bda; }
        if (id == "plutosdr_source") { return vid == 0x0456; }
        return false;
    }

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
    // 语音调理链（限带/预加重/AGC/限幅）与三套模式参数都在 ptt_mod.h 里，
    // 单独抽出来的原因是它能脱离设备跑（见 tools/ptt_sim.cpp）。
    using namespace pttmod;

    struct PttState {
        std::atomic<bool> on{false};
        Profile profile = kProfileNfm;
        VoiceChain voice;
        TxAgc agc;

        std::mutex mtx;
        std::deque<float> pcm;        // 48k 单声道，已调理（预加重+AGC+限幅）的语音
        std::vector<int8_t> iq;       // 2M 交错 I/Q（int8），待发
        size_t iqR = 0;
        /** 因为 IQ 队列空而被补零的样本数（诊断欠载用）。 */
        std::atomic<long long> zeroFilled{0};
        double phase = 0.0;           // 载波相位
        double ipos = 0.0;            // 插值位置（相对 pcm 头）
        double auxPhase = 0.0;        // 19k 导频相位（38k/57k 由它倍频得到）
        // CTCSS 亚音：对讲机开了亚音接收，没有亚音就一直是静音（灯照亮）
        double tonePhase = 0.0;
        double toneInc = 0.0;         // 每样本相位增量，0 = 不发亚音
        float toneAmp = 0.0f;         // 亚音占的调制幅度（标准 15%）
        // 1kHz 测试音：绕开麦克风，用来分清"链路不通"还是"参数不对"
        bool testTone = false;
        double testPhase = 0.0;
        /** 本次发射的标称中心频率（不含微调）。pttSetTrim 用它重算 LO。 */
        int64_t baseHz = 0;
        /** 当前实际设给 LO 的频率，避免滑块重复触发时白写寄存器。 */
        int64_t curHz = 0;
        /**
         * 调制输出采样率：HackRF 固定 2 MS/s；PlutoSDR 全双工与 RX 共用采样时钟，
         * 跟随当前引擎速率（2/4/8 MS/s 等），避免为了发射去改整机速率而干扰接收。
         * 只在 pttStart 设置、pttWorker 启动前写定，会话期间不变。
         */
        double outRate = 2000000.0;
        std::thread worker;
    };
    PttState g_ptt;

    /**
     * 拉流式发射源（PlutoSDR）的数据源 1：WAV IQ 回放。
     *
     * 返回帧数；数据发完时把 active 置 false 并返回最后一帧数（下一轮由调用方停流），
     * 取消时返回 -1。
     */
    int txPlayPull(void* ctx, int8_t* dst, int frames) {
        TxState* t = (TxState*) ctx;
        if (!t || t->cancel.load() || !t->active.load()) { return -1; }
        const size_t need = (size_t) frames * 2;
        const size_t remain = t->pos < t->data.size() ? t->data.size() - t->pos : 0;
        if (remain == 0) { t->active.store(false); return -1; }
        const size_t n = std::min(need, remain);
        memcpy(dst, t->data.data() + t->pos, n);
        t->pos += n;
        if (t->pos >= t->data.size()) {
            // 尾部已全部拷入本块；源层会补齐零并发出，调用方看到 active=false 后停流
            t->active.store(false);
        }
        return (int) (n / 2);
    }

    /**
     * 拉流式发射源的数据源 2：PTT / SSTV 的调制 IQ 队列。
     *
     * 与 HackRF 的 pttTxCallback 等价：队列不足时补零并累计 zeroFilled；
     * g_ptt.on 变 false 时返回 -1 让源层停流。
     */
    int pttPull(void*, int8_t* dst, int frames) {
        if (!g_ptt.on.load()) { return -1; }
        const size_t need = (size_t) frames * 2;
        size_t n = 0;
        {
            std::lock_guard<std::mutex> lk(g_ptt.mtx);
            const size_t avail = g_ptt.iq.size() > g_ptt.iqR ? g_ptt.iq.size() - g_ptt.iqR : 0;
            n = std::min(need, avail);
            if (n > 0) { memcpy(dst, g_ptt.iq.data() + g_ptt.iqR, n); }
            g_ptt.iqR += n;
        }
        if (n < need) {
            memset(dst + n, 0, need - n);
            g_ptt.zeroFilled.fetch_add((long long) (need - n), std::memory_order_relaxed);
        }
        return frames;
    }

    /**
     * 语音队列 → 2 MS/s IQ。
     *
     * 流程：48k 语音（入队前已经过 band→预加重→AGC→限幅）
     *       → 插值到 2 M → [WFM: 加 19k 导频与 38k 差信号，构成复合基带] → FM/AM 调制。
     *
     * 19k/38k 共用一个相位累加器（38k = 19k×2），查表代替 sin/cos。
     */
    void pttWorker() {
        // HackRF 固定 2 MS/s；Pluto 全双工跟随 RX 采样率（由 pttStart 写定）
        const double kOut = g_ptt.outRate > 1e5 ? g_ptt.outRate : 2000000.0;
        constexpr double kIn = 48000.0;
        const double step = kIn / kOut;
        const int block = std::max(256, (int) llround(kOut * 0.02)); // 20ms
        const double wfm = 19000.0 / kOut; // 19k 每样本的相位增量（0..1 归一）

        // 本地输入缓冲：一"块"最多吃掉 960 个 48k 样本，留一点余量给插值的分数位。
        // 关键点是它**在锁外**使用：生成 20 ms IQ 要跑数万次 sin 查表，
        // 一直握着锁的话，Java 的 pttPushRaw 和 TX 拉流线程都得排队等它，
        // 队列一空就补零——空中就是断续。锁里只留 memcpy 和几个下标。
        float inBuf[1024];
        std::vector<int8_t> chunk;
        chunk.reserve((size_t) block * 2);

        while (g_ptt.on.load()) {
            int inN = 0;
            int nOut = 0;
            double frac = 0.0;
            bool starved = false;
            // 先看未播 IQ 有多深：worker 的产能远高于输出速率，不卡住它就会把
            // 整个 36 秒一次转完，pcm 队列永远是空的——上层拿 pcm.size 做流控就没意义了，
            // 而且 native 那个 1 秒上限会把中段的音频直接丢掉（听感就是"跳了一段"）。
            // 卡在 240 ms：既给 USB 消费留足余量，又让 pcm 成为真正的积压信号。
            bool tooDeep = false;
            {
                std::lock_guard<std::mutex> lk(g_ptt.mtx);
                const size_t unplayed = g_ptt.iq.size() > g_ptt.iqR
                                        ? g_ptt.iq.size() - g_ptt.iqR : 0;
                const size_t depth = (size_t) (kOut * 0.24) * 2;   // 240 ms int8 交错字节数
                tooDeep = unplayed > depth;
            }
            if (tooDeep) {
                // 睡在锁**外面**：握着锁睡等于把生产者和 USB 回调一起饿死，
                // 那比不节流还糟（实测补零反而变多）。
                std::this_thread::sleep_for(std::chrono::milliseconds(2));
                continue;
            }
            {
                std::lock_guard<std::mutex> lk(g_ptt.mtx);
                // 测试音不看麦克风：它的意义就是"链路能不能通"，麦克风坏了也得发得出去
                //
                // 门槛 480(=10ms)：定得高（原来 2400=50ms）会在"其实还有 20ms 余量"时
                // 干脆一个块都不做，那段时间 IQ 队列只出不进，只能补零。
                if (g_ptt.testTone) {
                    nOut = block;
                } else if (g_ptt.pcm.size() < 480) {
                    starved = true;
                } else {
                    const size_t base = (size_t)g_ptt.ipos;
                    const size_t avail = g_ptt.pcm.size() - base;
                    inN = (int)std::min((size_t)1024, avail);
                    frac = g_ptt.ipos - (double)base;
                    // 这段输入最多能产出多少个输出样本
                    nOut = (int)(((double)(inN - 1) - frac) / step) + 1;
                    if (nOut > block) { nOut = block; }
                    if (nOut <= 0) {
                        starved = true;
                    } else {
                        for (int i = 0; i < inN; i++) { inBuf[i] = g_ptt.pcm[base + i]; }
                        // 下标和队头清理都在锁内定死，锁外只读 inBuf
                        g_ptt.ipos += (double)nOut * step;
                        const size_t consumed = (size_t)g_ptt.ipos;
                        if (consumed > 2400) {
                            g_ptt.pcm.erase(g_ptt.pcm.begin(),
                                            g_ptt.pcm.begin() + (long)consumed);
                            g_ptt.ipos -= (double)consumed;
                        }
                    }
                }
            }
            if (starved) {
                std::this_thread::sleep_for(std::chrono::milliseconds(2));
                continue;
            }

            chunk.clear();
            const Profile& p = g_ptt.profile;
            const double k = p.fm ? (2.0 * M_PI * p.deviation / kOut) : 0.0;
            const double pilotAmp = p.stereo ? 0.09 : 0.0;   // 导频占 9%（标准 8~10%）
            const double toneInc = g_ptt.toneInc;
            const float toneAmp = g_ptt.toneAmp;
            const bool testTone = g_ptt.testTone;
            const double testInc = 1000.0 / kOut;            // 1 kHz
            double ip = frac;

            for (int n = 0; n < nOut; n++) {
                float v = 0.0f;
                if (!testTone && inN >= 2) {
                    const int i0 = (int)ip;
                    if (i0 >= 0 && i0 + 1 < inN) {
                        const float a = inBuf[i0];
                        const float b = inBuf[i0 + 1];
                        v = a + (b - a) * (float)(ip - (double)i0);
                    }
                }
                ip += step;

                float x;
                if (testTone) {
                    // 调试用：不经过麦克风，直接发 1kHz 单音（70% 频偏）。
                    // 对讲机听不到"嘟——"就是链路问题（频率/亚音/模式），
                    // 听得见就说明链路通，问题在麦克风或语音调理。
                    g_ptt.testPhase += testInc;
                    if (g_ptt.testPhase >= 1.0) { g_ptt.testPhase -= 1.0; }
                    x = 0.7f * g_sin.at(g_ptt.testPhase);
                } else if (p.stereo) {
                    // 手机只有一个麦克风，L == R，所以 38k 差信号为 0；
                    // 但导频照发，接收端才会切到立体声模式（两声道内容相同）
                    g_ptt.auxPhase += wfm;
                    if (g_ptt.auxPhase >= 1.0) { g_ptt.auxPhase -= 1.0; }
                    const float pilot = g_sin.at(g_ptt.auxPhase);
                    x = v * (1.0f - pilotAmp) + pilotAmp * pilot;
                } else {
                    x = v;
                }
                // 亚音单独叠在最后：测试音也**必须**带亚音，否则对讲机照样静音，
                // 这个诊断就白做了（它是 67~250Hz，在语音带通 300Hz 之外，互不干扰）。
                if (toneAmp > 0.0f) {
                    g_ptt.tonePhase += toneInc;
                    if (g_ptt.tonePhase >= 1.0) { g_ptt.tonePhase -= 1.0; }
                    x = x * (1.0f - toneAmp) + toneAmp * g_sin.at(g_ptt.tonePhase);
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

            {
                std::lock_guard<std::mutex> lk(g_ptt.mtx);
                const size_t capIq = (size_t) (kOut * 0.4) * 2;   // 400ms 上限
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
        const size_t need = (size_t)t->buffer_length;
        size_t n = 0;
        {
            std::lock_guard<std::mutex> lk(g_ptt.mtx);
            const size_t avail = g_ptt.iq.size() > g_ptt.iqR ? g_ptt.iq.size() - g_ptt.iqR : 0;
            n = need < avail ? need : avail;
            if (n > 0) { memcpy(t->buffer, g_ptt.iq.data() + g_ptt.iqR, n); }
            g_ptt.iqR += n;
        }
        if (n < need) {
            // 队列空了：只能补零，但这是**可听的断续**，必须记下来
            memset(t->buffer + n, 0, need - n);
            g_ptt.zeroFilled.fetch_add((long long)(need - n), std::memory_order_relaxed);
        }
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

    /** 接收是否在跑。发射（半双工）前后要据此决定是否恢复。 */
    std::atomic<bool> g_rxRunning{false};

    /** 起接收。引擎必须先起——它的分发线程才是 IQ 的消费者。 */
    bool startRx() {
        if (!g_src) { return false; }
        if (g_rxRunning.exchange(true)) { return true; }
        sdr::Engine::get().start();
        if (!g_src->start()) {
            g_rxRunning.store(false);
            sdr::Engine::get().stop();
            return false;
        }
        return true;
    }

    /** 只停数据流，设备句柄留着（改采样率、发射前都用它）。 */
    void stopRx() {
        if (!g_rxRunning.exchange(false)) { return; }
        if (g_src) { g_src->stop(); }
        sdr::Engine::get().stop();
    }
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_initialize(
        JNIEnv* env, jobject, jstring root, jstring) {
    if (g_initialized.exchange(true)) { return JNI_TRUE; }

    sdr::Engine::get().init(jstr(env, root));

    // libusb 自己的诊断输出默认走 stderr，在应用进程里是 /dev/null。
    // 设备层出问题（alt setting 失败、claim 冲突）时，只有它知道 errno，
    // 所以挂一个全局回调把日志转到 logcat（tag `libusb`）。
    libusb_set_log_cb(nullptr, &usbLogCallback, LIBUSB_LOG_CB_GLOBAL);
    libusb_set_option(nullptr, LIBUSB_OPTION_LOG_LEVEL, LIBUSB_LOG_LEVEL_INFO);

    // hackrf_init 只是把 libusb 拉起来并分配上下文，没插设备也是成功的。
    // RSP1/RTL-SDR 各自在 open 时初始化自己的库，互不干扰。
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
    // 四套实现都编在同一个 .so 里。数组形式保持不变，前端按 id 匹配。
    static const char* kIds[] = {"hackrf_source", "rsp1_source", "rtlsdr_source", "plutosdr_source"};
    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray(4, strCls, nullptr);
    for (int i = 0; i < 4; i++) {
        env->SetObjectArrayElement(arr, i, env->NewStringUTF(kIds[i]));
    }
    return arr;
}

/** Kotlin 侧选定信号源（在 [setUsbDevice] 之前调用）。 */
JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_selectSource(JNIEnv* env, jobject, jstring name) {
    const std::string id = jstr(env, name);
    if (!makeSource(id)) {
        LOGE("selectSource: unknown source '%s'", id.c_str());
        return JNI_FALSE;
    }
    g_wantSource = id;
    LOGI("selectSource: %s", id.c_str());
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setUsbDevice(
        JNIEnv*, jobject, jint fd, jint vid, jint pid) {
    std::lock_guard<std::mutex> life(g_lifeMtx);
    LOGI("setUsbDevice fd=%d vid=%04x pid=%04x", fd, vid, pid);

    if (g_src) {
        // 换设备：旧句柄必须先还给系统，否则同一条 USB 线上两个 claim 会打架
        stopRx();
        g_src->close();
        g_src = nullptr;
        g_dev = nullptr;
    }

    sdrsrc::Source* s = makeSource(g_wantSource);
    // 显式指定的源只在这台设备的 VID 与它相符时才用：否则"上次选的是 RSP1、
    // 这次插的是 HackRF"会用错驱动去 open，报一个毫无信息量的失败。
    if (s && !sourceMatchesVid(g_wantSource, vid)) { s = nullptr; }
    if (!s) { s = sourceByVid(vid); }
    if (!s) {
        LOGE("没有匹配 %04x:%04x 的驱动", vid, pid);
        return JNI_FALSE;
    }

    if (!s->openFd(fd, vid, pid)) {
        LOGE("%s 打开失败", s->id());
        return JNI_FALSE;
    }
    g_src = s;
    g_dev = (std::string(s->id()) == "hackrf_source") ? sdrsrc::hackrfHandle() : nullptr;
    LOGI("source=%s opened (canTx=%d)", s->id(), s->canTx() ? 1 : 0);
    return JNI_TRUE;
}

/** 当前源的标识（空串 = 没有设备）。 */
JNIEXPORT jstring JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_currentSource(JNIEnv* env, jobject) {
    return env->NewStringUTF(g_src ? g_src->id() : "");
}

/** 当前源能不能发射。Kotlin 侧据此禁用发射入口，native 侧同样会拒绝调用。 */
JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_canTransmit(JNIEnv*, jobject) {
    return (g_src && g_src->canTx()) ? JNI_TRUE : JNI_FALSE;
}

/**
 * 当前设备的真实调谐范围 [minHz, maxHz]；源不提供时返回 null。
 * PlutoSDR 由 altvoltage0 的 frequency_available 决定（AD9363 为 325–3800 MHz）。
 */
JNIEXPORT jlongArray JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_sourceFreqRange(JNIEnv* env, jobject) {
    double lo = 0.0, hi = 0.0;
    if (!g_src || !g_src->freqRange(lo, hi) || hi <= lo) { return nullptr; }
    jlongArray arr = env->NewLongArray(2);
    if (!arr) { return nullptr; }
    const jlong v[2] = {(jlong) llround(lo), (jlong) llround(hi)};
    env->SetLongArrayRegion(arr, 0, 2, v);
    return arr;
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

/**
 * txPlay 的 PlutoSDR 全双工分支：不停止接收，经 Source::txStart 拉流式发送。
 *
 * 采样率与 RX 共用（AD9361 单一时钟链）：若 WAV 采样率与当前接收速率不一致，
 * 先把整机与引擎切到文件速率、RX 流在 Pluto 源内部重启到同一速率，收发并行；
 * 发完再整套恢复。当文件速率就是当前速率时，接收流完全不重启。
 */
static void runPlutoTxPlay(std::vector<int8_t> iq, long long centerHz, int attenDb,
                           bool /*ampUnused*/, uint32_t sr) {
    sdrsrc::Source* src = g_src;
    const double savedSr = sdr::Engine::get().sampleRate();
    const uint64_t savedFreq = (uint64_t) sdr::Engine::get().center();
    const int savedBw = g_basebandBw.load();

    // AD9361 时钟链范围约 0.52–61.44 MS/s；超出范围的 WAV 夹到边界（速率不再等于录音时音调会偏）
    uint32_t playSr = sr;
    if (playSr < 520833u) { playSr = 520833u; }
    if (playSr > 61440000u) { playSr = 61440000u; }
    if (playSr != sr) {
        LOGW("tx(pluto): 文件采样率 %u 超出 AD9361 范围，按 %u 发射", sr, playSr);
    }
    sr = playSr;

    g_tx.data = std::move(iq);
    g_tx.pos = 0;
    g_tx.cancel.store(false);
    g_tx.active.store(true);

    // 文件采样率与当前接收速率不一致时切到文件速率（RX 流会被源内部重起到同速率）
    bool rateChanged = std::fabs(savedSr - (double) sr) > 1.0;
    if (rateChanged) {
        sdr::Engine::get().setSampleRate((double) sr);
        if (src && src->setSampleRate((double) sr)) {
            src->setBasebandBw(savedBw);
            LOGI("tx(pluto): 采样率切到 %u（收发同速率）", sr);
        } else {
            LOGE("tx(pluto): 切换采样率 %u 失败，恢复原速率", sr);
            sdr::Engine::get().setSampleRate(savedSr);
            rateChanged = false;
        }
    }

    bool started = false;
    if (src && src->canTx()) {
        started = src->txStart((double) centerHz, (int) sr, attenDb, false, &txPlayPull, &g_tx);
    }
    if (started) {
        LOGI("tx(pluto) start: %lld Hz, %u Hz, 衰减 %d dB, 全双工（RX 继续）",
             centerHz, sr, attenDb);
        const auto maxWait = std::chrono::milliseconds(
            (long long) (g_tx.data.size() * 500 / (sr ? (double) sr : 2000000.0)) + 3000);
        const auto startedAt = std::chrono::steady_clock::now();
        while (g_tx.active.load() && !g_tx.cancel.load()) {
            if (std::chrono::steady_clock::now() - startedAt > maxWait) {
                LOGE("tx(pluto): 等待超时，强制收尾");
                break;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(5));
        }
        if (src) { src->txStop(); }
    } else {
        LOGE("tx(pluto): txStart 失败");
    }
    g_tx.active.store(false);
    g_tx.data.clear();
    g_tx.data.shrink_to_fit();

    if (rateChanged && src) {
        sdr::Engine::get().setSampleRate(savedSr);
        if (src->setSampleRate(savedSr)) {
            src->setBasebandBw(savedBw);
        }
        // 恢复接收频率时要带偏移（savedFreq 是逻辑频率，不是硬件频率）
        applyRxFreq((int64_t) savedFreq);
    }
    g_txRunning.store(false);
    LOGI("tx(pluto) done");
}

JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_txPlay(
        JNIEnv* env, jobject, jstring path, jlong centerHz, jint vgaGain, jboolean amp) {
    // RSP1 / RTL-SDR 是纯接收设备，界面已经把入口禁掉了，这里再挡一层。
    if (!g_src || !g_src->canTx()) { LOGE("txPlay: 当前信号源不支持发射"); return JNI_FALSE; }
    if (!g_dev && !g_src->fullDuplexTx()) { LOGE("txPlay: 设备未打开"); return JNI_FALSE; }
    if (g_txRunning.load()) { LOGE("txPlay: 正在发射"); return JNI_FALSE; }
    const std::string p = jstr(env, path);
    std::vector<int8_t> iq;
    uint32_t sr = 0;
    const uint64_t frames = loadWavToIq(p, iq, sr);
    if (frames == 0) { return JNI_FALSE; }

    g_txRunning.store(true);
    if (g_txThread.joinable()) { g_txThread.join(); }

    // PlutoSDR：全双工，走 Source::txStart（第三条 pipe + WRITEBUF）
    if (!g_dev) {
        g_txThread = std::thread([iq = std::move(iq), centerHz, vgaGain, sr]() mutable {
            runPlutoTxPlay(std::move(iq), (long long) centerHz, (int) vgaGain, false, sr);
        });
        return JNI_TRUE;
    }

    // TX 会改采样率和中心频率，发完必须还原，否则接收侧频谱整个错位
    const double savedSr = sdr::Engine::get().sampleRate();
    const uint64_t savedFreq = (uint64_t)sdr::Engine::get().center();

    g_txThread = std::thread([iq = std::move(iq), centerHz, vgaGain, amp, sr,
                              savedSr, savedFreq]() mutable {
        // 半双工：先停接收，发完再恢复
        const bool wasRx = g_rxRunning.exchange(false);
        if (wasRx) {
            if (g_src) { g_src->stop(); }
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
            if (g_src) { g_src->setSampleRate(savedSr); }
            // 恢复接收频率时要带偏移（savedFreq 是逻辑频率，不是硬件频率）
            applyRxFreq((int64_t)savedFreq);
            sdr::Engine::get().start();
            if (g_src && g_src->start()) {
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
 * @param mode       0=NFM 1=WFM 2=AM
 * @param centerHz   发射中心频率（= 当前通道频率 + 用户微调）
 * @param level      发射音量 0~100：AGC 把语音拉到这个电平（100 ≈ 满频偏）
 * @param devHz      频偏覆盖（0 = 用 profile 默认值）。对讲机 12.5k/20k/25k
 *                   信道对应的频偏是 2.5k/4k/5k，选错了要么听不见要么占邻道。
 * @param ctcssIdx   亚音下标（kCtcssHz 的下标，0 = 不发亚音）
 * @param testTone   发 1kHz 单音（诊断用，忽略麦克风）
 * @param trimHz     频率微调（Hz），补 HackRF 晶振误差。发射中还能用 pttSetTrim 改。
 */
JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_pttStart(
        JNIEnv*, jobject, jint mode, jlong centerHz, jint vgaGain, jboolean amp,
        jint level, jint devHz, jint ctcssIdx, jboolean testTone, jint trimHz) {
    if (!g_src || !g_src->canTx()) { LOGE("pttStart: 当前信号源不支持发射"); return JNI_FALSE; }
    // g_dev 非空 = HackRF（半双工）；否则 = 拉流式全双工源（PlutoSDR）
    const bool soft = (g_dev == nullptr);
    if (soft && !g_src->fullDuplexTx()) { LOGE("pttStart: 设备未打开"); return JNI_FALSE; }
    if (g_ptt.on.load()) { return JNI_TRUE; }

    bool wasRx = false;
    double savedSr = 0.0;
    uint64_t savedFreq = 0;
    if (!soft) {
        // HackRF 半双工：先停接收
        wasRx = g_rxRunning.exchange(false);
        if (wasRx) {
            if (g_src) { g_src->stop(); }
            sdr::Engine::get().stop();
        }
        savedSr = sdr::Engine::get().sampleRate();
        savedFreq = (uint64_t)sdr::Engine::get().center();
    }

    // 调制输出采样率：HackRF 固定 2 MS/s；Pluto 全双工跟随当前 RX 速率（收发共用时钟）
    double outRate = 2000000.0;
    if (soft) {
        const double er = sdr::Engine::get().sampleRate();
        if (er >= 520000.0 && er <= 61440000.0) { outRate = er; }
    }

    {
        std::lock_guard<std::mutex> lk(g_ptt.mtx);
        g_ptt.pcm.clear();
        g_ptt.iq.clear();
        // 一次性留够：IQ 队列 400ms 上限 + 两个 20ms 块，避免持锁扩容 memcpy 卡住拉流线程
        g_ptt.iq.reserve((size_t) (outRate * 0.5) * 2 + 2 * 4096);
        g_ptt.iqR = 0;
        g_ptt.phase = 0.0;
        g_ptt.ipos = 0.0;
        g_ptt.auxPhase = 0.0;
        g_ptt.tonePhase = 0.0;
        g_ptt.testPhase = 0.0;
    }
    // 0=NFM 1=WFM 2=AM
    Profile prof = mode == 1 ? kProfileWfm : (mode == 2 ? kProfileAm : kProfileNfm);
    // 频偏允许被 UI 覆盖：不同信道宽度要不同的频偏，写死在 profile 里不够用
    if (prof.fm && devHz > 0) { prof.deviation = (double)devHz; }
    g_ptt.profile = prof;
    g_ptt.voice = VoiceChain();
    g_ptt.voice.setup(prof, 48000.0);
    g_ptt.agc = TxAgc();
    g_ptt.agc.targetRms = levelToTargetRms(level);   // 100% ≈ 满频偏

    // 亚音只加在 NFM 上（mode 0）：AM 没有频偏可用，WFM 是广播制式更不该带。
    // 用户可能刚从 NFM 切到 WFM，ctcssIdx 还留着上次的值，所以这里必须按模式卡住。
    const float ctcss = (mode == 0 && ctcssIdx > 0 && ctcssIdx < kCtcssCount)
                        ? kCtcssHz[ctcssIdx] : 0.0f;
    g_ptt.outRate = outRate;
    g_ptt.toneInc = ctcss > 0.0f ? (double) ctcss / outRate : 0.0;
    g_ptt.toneAmp = ctcss > 0.0f ? kCtcssAmp : 0.0f;
    g_ptt.testTone = (testTone == JNI_TRUE);
    g_ptt.baseHz = (int64_t)centerHz;
    g_ptt.curHz = (int64_t)centerHz + (int64_t)trimHz;
    g_ptt.on.store(true);

    if (g_ptt.worker.joinable()) { g_ptt.worker.join(); }
    g_ptt.worker = std::thread(pttWorker);

    bool started = false;
    if (soft) {
        // PlutoSDR 全双工：RX 继续在 pipe 1 跑，TX 走 pipe 2；vgaGain 槽位传的是衰减 dB
        started = g_src->txStart((double) ((int64_t) centerHz + (int64_t) trimHz),
                                 (int) llround(outRate), (int) vgaGain, false,
                                 &pttPull, nullptr);
        if (!started) { LOGE("ptt(pluto): txStart 失败（衰减 %d dB, %.0f Hz）", (int) vgaGain, outRate); }
    } else {
        hackrf_set_sample_rate(g_dev, 2000000.0);
        hackrf_set_freq(g_dev, (uint64_t) ((int64_t) centerHz + (int64_t) trimHz));
        hackrf_set_txvga_gain(g_dev, (uint32_t) vgaGain);
        hackrf_set_amp_enable(g_dev, amp ? 1 : 0);
        const int r = hackrf_start_tx(g_dev, pttTxCallback, nullptr);
        started = (r == HACKRF_SUCCESS);
        if (!started) { LOGE("ptt start failed: %d (%s)", r, hackrf_error_name((hackrf_error) r)); }
    }

    if (!started) {
        g_ptt.on.store(false);
        if (g_ptt.worker.joinable()) { g_ptt.worker.join(); }
        if (!soft) {
            hackrf_set_amp_enable(g_dev, 0);
            if (wasRx) {
                if (g_src) { g_src->setSampleRate(savedSr); }
                // 恢复接收频率时要带偏移（savedFreq 是逻辑频率，不是硬件频率）
                applyRxFreq((int64_t) savedFreq);
                sdr::Engine::get().start();
                if (g_src && g_src->start()) {
                    g_rxRunning.store(true);
                }
            }
        }
        return JNI_FALSE;
    }
    LOGI("ptt start: %lld Hz (微调 %+d), %s, %.0f Hz, %s, dev %.0f Hz, 音频 %.0f~%.0f Hz, 预加重 %.0fµs/+%.1fdB, 音量 %d%%, 亚音 %.1f Hz%s%s",
         (long long) ((int64_t) centerHz + (int64_t) trimHz), (int) trimHz,
         soft ? "全双工(RX 继续)" : "半双工", outRate,
         prof.name, prof.deviation, prof.hpHz, prof.lpHz,
         prof.preemphUs, prof.preemphDb, (int) level, ctcss,
         prof.stereo ? "（含 19k 导频）" : "",
         g_ptt.testTone ? "（测试音 1kHz）" : "");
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
        // 全部在 48k 域跑：系数是按 48k 算的，放到 2M 域会让截止频率偏 41 倍。
        // 顺序是 限带 → 预加重 → AGC → 软限幅：
        // AGC 放在预加重之后，它测到的才是真正送进调制器的信号，频偏才可预测。
        for (int i = 0; i < n; i++) { tmp[i] = g_ptt.voice.band(tmp[i]); }
        for (int i = 0; i < n; i++) { tmp[i] = g_ptt.voice.emphasis(tmp[i]); }
        g_ptt.agc.process(tmp, n, 48000.0);
        for (int i = 0; i < n; i++) { g_ptt.pcm.push_back(softLimit(tmp[i])); }
        done += n;
    }
    // 语音缓冲封顶 1 秒，防止采集端跑飞把内存撑大
    while (g_ptt.pcm.size() > 48000) { g_ptt.pcm.pop_front(); }
}

/**
 * 数据模式（SSTV）用的直通入队：只做软限幅，不经过语音调理链。
 *
 * 语音链里的限带、预加重、AGC 都是"让人声好听"的处理，对 SSTV 是纯破坏：
 * AGC 会在几十毫秒里改幅度，软限幅在过载时削出谐波——解调端看到的是
 * 频率之外还多出 3k/4.5k 的成分，行同步就直接乱了。
 * 这里振幅由调用方自己控制（SstvEncoder 输出 0.85），频偏可预期。
 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_pttPushRaw(
        JNIEnv* env, jobject, jfloatArray samples, jint count) {
    if (!g_ptt.on.load() || count <= 0) { return; }
    jfloat tmp[512];
    int done = 0;
    std::lock_guard<std::mutex> lk(g_ptt.mtx);
    while (done < count) {
        const int n = std::min((int)(sizeof(tmp) / sizeof(tmp[0])), count - done);
        env->GetFloatArrayRegion(samples, done, n, tmp);
        for (int i = 0; i < n; i++) { g_ptt.pcm.push_back(softLimit(tmp[i])); }
        done += n;
    }
    // 超上限时宁可不要**新来的**：丢队头等于把时间轴剪掉一段，SSTV 的行同步立刻错乱
    // （接收端看到的是"图像突然跳过几行"）；丢尾部只是最后几行没发出去。
    while (g_ptt.pcm.size() > 48000) { g_ptt.pcm.pop_back(); }
}

/** 因 IQ 队列空而补零的样本数（只增不减，调用方算差值）。 */
JNIEXPORT jlong JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_pttZeroFilled(JNIEnv*, jobject) {
    return (jlong)g_ptt.zeroFilled.load(std::memory_order_relaxed);
}

/** 发射队列里还没播出去的样本数（SSTV 收尾时要等它放完再停）。 */
JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_pttQueued(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lk(g_ptt.mtx);
    return (jint)g_ptt.pcm.size();
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_pttStop(JNIEnv*, jobject) {
    if (!g_ptt.on.exchange(false)) { return; }
    if (g_dev) {
        // HackRF 半双工：停发射并恢复接收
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
        if (g_src) {
            g_src->setSampleRate(sdr::Engine::get().sampleRate());
            applyRxFreq((int64_t) llround(sdr::Engine::get().center()));
        }
        sdr::Engine::get().start();
        if (g_src && g_src->start()) {
            g_rxRunning.store(true);
        }
    } else {
        // PlutoSDR 全双工：只停 TX 流（pipe 2），RX 流与频率/采样率原样保持
        if (g_src) { g_src->txStop(); }
        if (g_ptt.worker.joinable()) { g_ptt.worker.join(); }
        {
            std::lock_guard<std::mutex> lk(g_ptt.mtx);
            g_ptt.pcm.clear();
            g_ptt.iq.clear();
            g_ptt.iqR = 0;
        }
        // 模块 400ms 上限的队列容量恢复成小预留即可（下一次 pttStart 会按 outRate 重算）
        {
            std::lock_guard<std::mutex> lk(g_ptt.mtx);
            g_ptt.iq.shrink_to_fit();
        }
    }
    LOGI("ptt stop");
}

JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_pttActive(JNIEnv*, jobject) {
    return g_ptt.on.load() ? JNI_TRUE : JNI_FALSE;
}

/**
 * 发射音量（0~100）：AGC 的目标电平。
 *
 * 具体是"拉到满频偏的百分之多少"：NFM 满频偏 2.5kHz，75% 就是语音峰值约 1.9kHz，
 * 留一点余量给齿音和爆破音。发射过程中也能改，AGC 会在 20~250ms 内跟上。
 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_pttSetLevel(JNIEnv*, jobject, jint level) {
    std::lock_guard<std::mutex> lk(g_ptt.mtx);
    g_ptt.agc.targetRms = levelToTargetRms(level);
}

/**
 * 发射中实时改频率（Hz，相对标称中心频率）。
 *
 * 为什么需要：HackRF 用 25MHz 晶振，20ppm 在 430MHz 就是 ±8.6kHz ——
 * 比 12.5k 信道的一半还宽。找正确频点时如果只能"松手→改→再按"，
 * 扫一遍要按十几次；这里直接重设 LO，按住不放滑滑块就能听对讲机
 * 什么时候出声。（代价是每次改频有 PLL 重锁的轻微瞬态，扫频够用。）
 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_pttSetTrim(JNIEnv*, jobject, jint hz) {
    if (!g_ptt.on.load()) { return; }
    const int64_t want = g_ptt.baseHz + (int64_t) hz;
    if (want == g_ptt.curHz) { return; }     // 滑块会连续触发，频率没变就别写
    g_ptt.curHz = want;
    if (g_dev) {
        hackrf_set_freq(g_dev, (uint64_t) want);
    } else if (g_src) {
        g_src->txSetFreq((double) want);     // PlutoSDR：写 TX_LO（不影响 RX_LO）
    }
}

/** AGC 状态：[0] 输入电平 dBFS [1] AGC 之后 dBFS [2] 当前增益 dB。 */
JNIEXPORT jfloatArray JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_pttStats(JNIEnv* env, jobject) {
    jfloat v[3];
    {
        std::lock_guard<std::mutex> lk(g_ptt.mtx);
        v[0] = g_ptt.agc.inRmsDb;
        v[1] = g_ptt.agc.outRmsDb;
        v[2] = g_ptt.agc.gainDb;
    }
    jfloatArray arr = env->NewFloatArray(3);
    if (arr) { env->SetFloatArrayRegion(arr, 0, 3, v); }
    return arr;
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
    std::lock_guard<std::mutex> life(g_lifeMtx);
    if (!g_src) {
        LOGE("start: device not open");
        return JNI_FALSE;
    }
    if (!startRx()) {
        LOGE("start: 数据流起不来（源 %s）", g_src->id());
        return JNI_FALSE;
    }
    LOGI("rx started (%s)", g_src->id());
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_stop(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> life(g_lifeMtx);
    stopRx();
    LOGI("rx stopped");
}

/**
 * 停止并把设备还给系统。
 *
 * 只调 stop() 是不够的：驱动的 stop_rx 只停传输，device handle 仍被进程持有，
 * 于是"断开再连接"时 open_by_fd 会失败，用户看到的就是"设备被占用"。
 */
/**
 * 结束本次会话，但**不释放设备**。
 *
 * 与 [release] 的区别只在最后一步：这里保留 g_src（USB 句柄仍然开着）。
 * 用于"断开设备"——RSP1 复刻版在关闭句柄后重新打开时，设备会停在未配置状态
 * （SET_INTERFACE 报 EPROTO）或直接 babble，实测只有拔插能恢复；
 * 保留句柄后重连只是"重新起流"，与改采样率走同一条已验证的路径。
 *
 * 真正释放设备由 [release] 负责（退出应用、切换设备时）。
 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_stopSession(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> life(g_lifeMtx);
    stopRx();
    sdr::Engine::get().stop();
    sdr::Engine::get().removeAllVfos();
    sdr::Engine::get().stopRecord();
    LOGI("session stopped (device kept open)");
}

/** 设备已被拔掉：丢弃句柄，不做任何 USB 操作（libusb_close 会撞已销毁的 mutex）。 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_abandonDevice(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> life(g_lifeMtx);
    stopRx();
    sdr::Engine::get().stop();
    sdr::Engine::get().removeAllVfos();
    sdr::Engine::get().stopRecord();
    if (g_src) {
        g_src->abandon();
        g_src = nullptr;
    }
    g_dev = nullptr;
    LOGI("device abandoned");
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_release(JNIEnv*, jobject) {
    // 与 start/setUsbDevice 互斥：用户"断开 → 立刻连接"时，这两条协程会重叠，
    // 不加锁就是一边在 close 句柄、另一边在 submit 传输（libusb 直接 abort）。
    std::lock_guard<std::mutex> life(g_lifeMtx);
    // 三件事，缺一不可：
    //   1. stopRx         停喂数据线程
    //   2. removeAllVfos  拆掉各通道的解调链 —— 它们是独立线程，不拆就会一直活着，
    //                     下次 initialize 再建一套链就变成"同频两条链同时出声"
    //                     （听感：切换模式后两种解调叠在一起）
    //   3. stopRecord     收掉 IQ 录制，不然文件句柄一直开着
    // 但**不能**用 shutdown()：它会把引擎实例整个释放掉，而 initialize() 有
    // `g_initialized` 守卫，第二次不会重新 init —— 之后 start() 拿不到 _impl，
    // 表现为"连着但没声音、也没有 status 日志"。
    stopRx();
    sdr::Engine::get().stop();
    sdr::Engine::get().removeAllVfos();
    sdr::Engine::get().stopRecord();
    if (g_src) {
        g_src->close();
        g_src = nullptr;
    }
    g_dev = nullptr;
    LOGI("device released");
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setCenterFrequency(JNIEnv*, jobject, jlong hz) {
    sdr::Engine::get().setCenter((double)hz);
    applyRxFreq((int64_t)hz);
}

/** 设置调谐偏移（Hz）。改完立刻按当前逻辑频率重调一次。 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setTuningOffset(JNIEnv*, jobject, jlong hz) {
    g_tuneOffset.store((int64_t)hz);
    applyRxFreq((int64_t)llround(sdr::Engine::get().center()));
}

/**
 * 采样率。返回 false 表示设备在改速率的过程中失联（起流失败 / 读线程卡死）。
 *
 * 这时**不要**再下发带宽等参数：RSP1 的实现已经把句柄丢掉，后续任何控制传输
 * 都会打进失效的 libusb 句柄（实测 SIGSEGV 在 libusb_submit_transfer）。
 * 上层收到 false 必须放弃当前 USB 句柄，下次连接重新 openDevice。
 */
JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setSampleRate(JNIEnv*, jobject, jint hz) {
    if (!g_src) { return JNI_FALSE; }
    // 引擎先拿到新速率：HackRF 的 Auto 带宽要按它算，RSP1/RTL 的驱动重启数据流时
    // 引擎已经在按新速率消费，不会出现"驱动改了、解调链还按旧速率算"的错位。
    const int bw = g_basebandBw.load();
    sdr::Engine::get().setSampleRate((double)hz);
    if (!g_src->setSampleRate((double)hz)) {
        LOGE("set_sample_rate(%d) 失败：设备已失联（%s）", hz, g_src->id());
        return JNI_FALSE;
    }
    // 新速率下重下发一次模拟带宽（Auto 要重算，固定档要重写寄存器）
    g_src->setBasebandBw(bw);
    LOGI("sample_rate=%d Hz (%s)", hz, g_src->id());
    return JNI_TRUE;
}

/**
 * LNA / VGA / AMP / Bias Tee 四个独立控件，直接对应 HackRF 的四个硬件设置。
 * 不做"总增益"合成：模块本来就把它们分开暴露，应用层再合成会导致
 * 同一个硬件参数有两个入口，互相覆盖。
 *
 * 非 HackRF 源上这几个是空操作——界面按源隐藏，不会走到这里。
 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setLnaGain(JNIEnv*, jobject, jint db) {
    if (g_src) { g_src->setLnaGain((int)db); }
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setVgaGain(JNIEnv*, jobject, jint db) {
    if (g_src) { g_src->setVgaGain((int)db); }
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setAmpEnable(JNIEnv*, jobject, jboolean on) {
    if (g_src) { g_src->setAmp(on == JNI_TRUE); }
}

/**
 * 抽取比。`<=1` 表示不抽取。返回实际生效值（只接受 2 的幂）。
 *
 * 降的是 IQ 前端之后的处理速率，
 * 硬件采样率不变，所以录制文件名里的采样率仍然是硬件那个。
 */
JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setDecimation(JNIEnv*, jobject, jint ratio) {
    sdr::Engine::get().setDecimation((int)ratio);
    return sdr::Engine::get().decimation();
}

/** IQ 校正（直流抑制）。 */
JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setIqCorrection(JNIEnv*, jobject, jboolean on) {
    sdr::Engine::get().setIqCorrection(on == JNI_TRUE);
    return sdr::Engine::get().iqCorrection() ? JNI_TRUE : JNI_FALSE;
}

/** 抽取后的有效采样率，界面用它算跨度和缩放。 */
JNIEXPORT jdouble JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_effectiveSampleRate(JNIEnv*, jobject) {
    return (jdouble)sdr::Engine::get().effectiveSampleRate();
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setBiasTee(JNIEnv*, jobject, jboolean on) {
    if (g_src) { g_src->setBiasTee(on == JNI_TRUE); }
}

/**
 * 模拟基带滤波器带宽。
 *
 * `hz <= 0` 表示 Auto：HackRF 交给 libhackrf 按当前采样率算
 * （`hackrf_compute_baseband_filter_bw`），默认就是 Auto。
 * RSP1 走 MSi001 的 8 档带通；RTL-SDR 没有这个旋钮，实现为空操作。
 *
 * 运行中调用是安全的——HackRF 只写 MAX2837 寄存器，不重启数据流。
 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setBasebandFilter(JNIEnv*, jobject, jint hz) {
    g_basebandBw.store((int)hz);
    if (g_src) { g_src->setBasebandBw((int)hz); }
}

// ---------------------------------------------------------------- 分源增益

/**
 * RSP1（MSi2500 + MSi001）的三段增益。
 *
 * @param basebandDb 基带增益 0–59 dB
 * @param lnaRed     0 / 1，1 = LNA 衰减 24 dB（射频端，影响灵敏度）
 * @param mixerRed   0 / 1，1 = 混频器衰减 19 dB
 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setRsp1Gain(
        JNIEnv*, jobject, jint basebandDb, jint lnaRed, jint mixerRed) {
    if (g_src) { g_src->setRsp1Gain((int)basebandDb, (int)lnaRed, (int)mixerRed); }
}

/** RTL-SDR：手动 tuner 增益（0.1 dB），返回驱动实际吸附到的档位。 */
JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setRtlTunerGain(JNIEnv*, jobject, jint tenthDb) {
    return g_src ? (jint)g_src->setRtlTunerGain((int)tenthDb) : 0;
}

/** RTL-SDR：tuner 自动增益（R820T 内部 AGC）。 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setRtlGainAuto(JNIEnv*, jobject, jboolean on) {
    if (g_src) { g_src->setRtlGainAuto(on == JNI_TRUE); }
}

/**
 * PlutoSDR（AD9363）：RX 增益。
 *
 * @param db       manual 模式硬件增益，-10–71 dB
 * @param autoGain true = slow_attack（片内 AGC），false = manual
 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setPlutoGain(JNIEnv*, jobject, jint db, jboolean autoGain) {
    if (g_src) { g_src->setPlutoGain((int) db, autoGain == JNI_TRUE); }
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

JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_setFftWindow(JNIEnv*, jobject, jint w) {
    sdr::Engine::get().setFftWindow(w);
    return std::max(0, std::min(2, (int)w));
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
Java_cn_pokebox_droidsdr_core_SdrNative_setMixRecord(JNIEnv*, jobject, jboolean on) {
    sdr::Engine::get().setMixRecord(on == JNI_TRUE);
}

JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_mixRecordPull(JNIEnv* env, jobject, jshortArray out) {
    jsize len = env->GetArrayLength(out);
    int frames = (int)len / 2;
    if (frames <= 0) { return 0; }
    std::vector<int16_t> tmp((size_t)len, 0);
    int n = sdr::Engine::get().mixRecordPull(tmp.data(), frames);
    if (n <= 0) { return 0; }
    env->SetShortArrayRegion(out, 0, n * 2, (const jshort*)tmp.data());
    return n;
}

JNIEXPORT jfloat JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_mixLevel(JNIEnv*, jobject, jint ch) {
    return sdr::Engine::get().mixLevel((int)ch);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_sstvTapOn(JNIEnv*, jobject, jint id, jint tapId, jboolean on) {
    sdr::Engine::get().setVfoTap(id, (int)tapId, on == JNI_TRUE);
}

JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_tapPull(JNIEnv* env, jobject, jint id, jint tapId, jshortArray out) {
    jsize len = env->GetArrayLength(out);
    int frames = (int)len / 2;
    if (frames <= 0) { return 0; }
    std::vector<int16_t> tmp((size_t)len, 0);
    int n = sdr::Engine::get().tapPull(id, (int)tapId, tmp.data(), frames);
    if (n <= 0) { return 0; }
    env->SetShortArrayRegion(out, 0, n * 2, (const jshort*)tmp.data());
    return n;
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_sstvTap(JNIEnv*, jobject, jint id, jboolean on) {
    sdr::Engine::get().setVfoSstvTap(id, on == JNI_TRUE);
}

/** 取 SSTV 抽头的 PCM（交错立体声 int16，左右相同），返回帧数。 */
JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_sstvPull(JNIEnv* env, jobject, jint id, jshortArray out) {
    jsize len = env->GetArrayLength(out);
    int frames = (int)len / 2;
    if (frames <= 0) { return 0; }
    std::vector<int16_t> tmp((size_t)len, 0);
    int n = sdr::Engine::get().sstvPull(id, tmp.data(), frames);
    if (n <= 0) { return 0; }
    env->SetShortArrayRegion(out, 0, n * 2, (const jshort*)tmp.data());
    return n;
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetRfSquelch(JNIEnv*, jobject, jint id, jfloat db) {
    sdr::Engine::get().setVfoRfSquelch(id, db);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetIfNr(JNIEnv*, jobject, jint id, jboolean on, jint preset) {
    sdr::Engine::get().setVfoIfNr(id, on == JNI_TRUE, preset);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetSquelchMode(JNIEnv*, jobject, jint id, jint mode, jint tone) {
    sdr::Engine::get().setVfoSquelchMode(id, mode, tone);
}

JNIEXPORT jint JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoCtcssTone(JNIEnv*, jobject, jint id) {
    return (jint)sdr::Engine::get().vfoCtcssTone(id);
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

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetDeempMode(JNIEnv*, jobject, jint id, jint mode) {
    sdr::Engine::get().setVfoDeempMode(id, mode);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetStereo(JNIEnv*, jobject, jint id, jboolean on) {
    sdr::Engine::get().setVfoStereo(id, on == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetLowPass(JNIEnv*, jobject, jint id, jboolean on) {
    sdr::Engine::get().setVfoLowPass(id, on == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetHighPass(JNIEnv*, jobject, jint id, jboolean on) {
    sdr::Engine::get().setVfoHighPass(id, on == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetRds(JNIEnv*, jobject, jint id, jboolean on) {
    sdr::Engine::get().setVfoRds(id, on == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetNfmLowPass(JNIEnv*, jobject, jint id, jboolean on) {
    sdr::Engine::get().setVfoNfmLowPass(id, on == JNI_TRUE);
}

/** 噪声抑制开关 + 强度（1.5–8）。开关变化会重建该通道的 IF 段。 */
JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetNoiseBlanker(
        JNIEnv*, jobject, jint id, jboolean on, jfloat level) {
    sdr::Engine::get().setVfoNoiseBlanker(id, on == JNI_TRUE, level);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetAgc(
        JNIEnv*, jobject, jint id, jfloat attackMs, jfloat decayMs, jboolean carrierAgc) {
    sdr::Engine::get().setVfoAgc(id, attackMs, decayMs, carrierAgc == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoSetCwTone(JNIEnv*, jobject, jint id, jfloat hz) {
    sdr::Engine::get().setVfoCwTone(id, hz);
}

JNIEXPORT jstring JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoRdsInfo(JNIEnv* env, jobject, jint id) {
    std::string info = sdr::Engine::get().vfoRdsInfo(id);
    // 没有内容时返回 null，Kotlin 侧用 ?: 处理，省一次空串分配
    if (info.empty()) { return nullptr; }
    return env->NewStringUTF(info.c_str());
}

JNIEXPORT jfloat JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoLevel(JNIEnv*, jobject, jint id) {
    return sdr::Engine::get().vfoLevel(id);
}

/** 分声道电平：ch 0=左 1=右，raw=true 取音量之前的通道电平。 */
JNIEXPORT jfloat JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_vfoChannelLevel(JNIEnv*, jobject, jint id, jint ch, jboolean raw) {
    return sdr::Engine::get().vfoChannelLevel(id, (int)ch, raw != JNI_FALSE);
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

// ---------------------------------------------------------------- ADS-B

JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_adsbStart(JNIEnv*, jobject) {
    sdr::Engine::get().setAdsbEnabled(true);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_adsbStop(JNIEnv*, jobject) {
    sdr::Engine::get().setAdsbEnabled(false);
}

JNIEXPORT jboolean JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_adsbActive(JNIEnv*, jobject) {
    return sdr::Engine::get().adsbEnabled() ? JNI_TRUE : JNI_FALSE;
}

/** 取走这一批解出的报文，每行 `<hex>,<rssi×10>,<是否纠错>`；没有则返回空串。 */
JNIEXPORT jstring JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_adsbDrain(JNIEnv* env, jobject) {
    std::string out;
    sdr::Engine::get().adsbDrain(out);
    return env->NewStringUTF(out.c_str());
}

JNIEXPORT jstring JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_adsbStats(JNIEnv* env, jobject) {
    return env->NewStringUTF(sdr::Engine::get().adsbStatsJson().c_str());
}

JNIEXPORT jstring JNICALL
Java_cn_pokebox_droidsdr_core_SdrNative_statusJson(JNIEnv* env, jobject) {
    auto& e = sdr::Engine::get();
    char buf[400];
    snprintf(buf, sizeof(buf),
             "{\"open\":%s,\"running\":%s,\"source\":\"%s\",\"canTx\":%s,"
             "\"fftSize\":%d,\"fftRate\":%d,\"center\":%.0f,"
             "\"sampleRate\":%.0f,\"vfos\":%d,\"underruns\":%d,"
             "\"recording\":%s,\"recFrames\":%lld}",
             g_src ? "true" : "false",
             g_rxRunning.load() ? "true" : "false",
             g_src ? g_src->id() : "",
             (g_src && g_src->canTx()) ? "true" : "false",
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
