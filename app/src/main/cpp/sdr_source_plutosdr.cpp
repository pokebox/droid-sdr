/**
 * PlutoSDR 源：ADALM-PLUTO（AD9363 + Zynq），经 libusb 直连。
 *
 * Pluto 通过 USB 暴露一个厂商自定义接口（接口字符串 "IIO"），线上跑的是
 * ADI libiio 的 iiod 文本协议，与 libiio 的 usb 后端同构：
 *
 *   控制请求（bmRequestType = VENDOR | RECIPIENT_INTERFACE，无数据阶段）：
 *     bRequest 0 = RESET_PIPES
 *     bRequest 1 = OPEN_PIPE   （wValue = pipe 号）
 *     bRequest 2 = CLOSE_PIPE  （wValue = pipe 号）
 *
 *   pipe 0（第一对 bulk in/out）：全局命令
 *     "PRINT\r\n"                        → "<长度>\n" + 上下文 XML（+ "\n"）
 *     "READ <dev> [INPUT|OUTPUT <chan>] <attr>\r\n"
 *                                        → "<长度>\n" + 内容（+ "\n"）
 *     "WRITE <dev> [INPUT|OUTPUT <chan>] <attr> <长度>\r\n" + 内容 → "<返回值>\n"
 *   pipe 1（第二对 bulk in/out）：数据流
 *     "OPEN <dev> <每块样本数> <掩码>\r\n" → "<返回值>\n"（0 = 成功）
 *     "TIMEOUT <毫秒>\r\n"                → "<返回值>\n"
 *     "READBUF <dev> <字节数>\r\n"         → 每块："<字节数>\n" [+ "<掩码>\n"] + 数据；
 *                                            凑不满或超时以 "0\n" 收尾
 *
 * 不链接 libiio：它依赖 libxml2 / zstd 等一串库，仓库里没有可用的 arm64 产物。
 * 这里只实现接收所需的最小命令集，并在 open 时解析 PRINT 返回的 XML 上下文，
 * 定位 AD936x 的 PHY 属性（采样率 / 模拟带宽 / RX LO / 增益）与
 * cf-ad9361-lpc 的 DMA 通道。协议细节与上方命令格式对照 libiio 0.25/0.26 的
 * usb.c、iiod-client.c 与 iiod/parser.y。
 *
 * 样本格式：cf-ad9361-lpc 的 voltage0（I）/ voltage1（Q）每样本 4 字节、16 bit 存储，
 * 实际扫描格式随固件内核版本为 `le:S12/16>>0`（AD9361 12 bit 有符号，低 12 位有效）
 * 或 `le:S16/16>>0`。解析扫描格式后按有效位数做符号扩展并降为 int8 交错 IQ 喂给引擎
 * （S12 → 右移 4，S16 → 右移 8，幅值都映射到 int8 满度）。
 *   - TX 走第三条 USB pipe（pipe 2）：OPEN 后循环 WRITEBUF；RX 仍在 pipe 1 上跑
 *     READBUF，两条流并发，接收不中断。固件 iiod 默认 --nb-pipes 3（6 个 bulk 端点），
 *     接口只有 2 对端点时接收照常、TX 自动不可用。
 *   - 发射属性：TX_LO = altvoltage1 output frequency；衰减 = voltage0 output
 *     hardwaregain（0 最大输出，范围 0 ~ -89 dB，这里用衰减幅度 0..89 表示）；
 *     TX RF 带宽 = voltage0 output rf_bandwidth。采样率与 RX 共用同一时钟链，
 *     写一次 sampling_frequency 同时作用于收发，因此全双工要求收发同速率。
 */
#include <android/log.h>
#include <libusb.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <map>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "radio_engine.h"
#include "sdr_source.h"

#define TAG "sdrsrc_pluto"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace sdrsrc {
namespace {

/** AD9363 可配范围；USB 2.0 的实际吞吐上限由上层档位表收着（最高 8 MS/s）。 */
constexpr double kMinRate = 520'833.0;
constexpr double kMaxRate = 61'440'000.0;
constexpr int kMinBw = 200'000;
constexpr int kMaxBw = 56'000'000;
constexpr int kGainMinDb = -10;
constexpr int kGainMaxDb = 71;

/**
 * AD9361 时钟链（BBPLL 715–1430 MHz → HB3/HB2/HB1/FIR 抽取）能精确生成的采样率。
 * 61.44 MHz 的整数分频；ADC 时钟 25 MHz 下限对应最大 24 倍抽取（61.44/24 = 2.56 MS/s），
 * 写 2.0/2.4/3.2/1.92/1.28/0.96 MS/s 这类值都会被 `ad9361_calculate_rf_clock_chain`
 * 拒绝（-EINVAL）。上层档位表与这里保持一致。
 */
/*
 * AD9361 时钟链全部合法档位（61.44 MHz 整数分频，ADC 时钟 25 MHz 下限 → 最小 2.56 MS/s）。
 * 不按本机实测吞吐裁档：能否跑满取决于主机 USB 控制器与设备端 iiod 的吞吐
 * （本平板 65536 帧/块实测约 6.05 MS/s；换主机可能更高），UI 不设人为上限。
 */
constexpr int kAd9361Rates[] = {
    2560000, 3840000, 5120000, 7680000, 10240000,
    15360000, 20480000, 30720000, 61440000
};

int snapRate(int hz) {
    int best = kAd9361Rates[0];
    long bestDiff = LONG_MAX;
    for (int r : kAd9361Rates) {
        const long d = llabs((long) r - hz);
        if (d < bestDiff) { bestDiff = d; best = r; }
    }
    return best;
}

/**
 * 每块样本数：65536 帧 × 4 B = 256 KB（OPEN 时作为内核 IIO 缓冲长度）。
 * 实测 Pluto 的 READBUF 吞吐随块增大而提高（每块有命令+应答+掩码的固定往返）：
 *   8192 帧 → 4.07 MS/s；32768 帧 → 5.51 MS/s；65536 帧 → 6.05 MS/s
 * 设备端 iiod-over-USB 上限约 6 MS/s（约 24 MB/s），因此 UI 档位定为 2.56/3.84/5.12；
 * 7.68 MS/s 档实测供数不足（5.5–6.0 / 7.68），引擎按 7.68M 消费会让 AudioTrack 持续欠载。
 */
constexpr int kSamplesPerBlock = 65536;
constexpr int kBytesPerFrame = 4;

/** TX 每块 16384 帧（64 KB，2 MS/s 下 8 ms）：块太大 PTT 延迟高，太小 USB 命令开销高。 */
constexpr int kTxSamplesPerBlock = 16384;
constexpr int kTxMinBw = 200000;
constexpr int kTxMaxBw = 40000000;
constexpr int kMaxTxAtten = 89;

/** IIO 接口最多取 3 对 bulk 端点：pipe0 控制、pipe1 RX、pipe2 TX。 */
constexpr int kMaxPipes = 3;

/** 单次 bulk 传输的超时（毫秒）。读线程靠它周期性检查 running_，停流最多等这么久。 */
constexpr unsigned kBulkTimeoutMs = 200;

/** 控制命令（pipe 0）的整包超时预算。 */
constexpr int kCtrlBudgetMs = 1500;

std::string iioErrText(int code) {
    char buf[64];
    snprintf(buf, sizeof(buf), "%d (%s)", code, code < 0 ? strerror(-code) : "ok");
    return buf;
}

/**
 * IIO 扫描格式解析，例如 `le:S12/16>>0`（AD9361 实际输出：12 bit 有符号装在
 * 16 bit 容器里，低 12 位有效，右移 0）或 `le:S16/16>>0`。
 * 只接受小端、有符号、16 bit 存储；realBits 允许 8–16。
 */
struct SampleFmt {
    bool valid = false;
    int realBits = 0;
    int storageBits = 0;
    int shift = 0;
};

SampleFmt parseScanFormat(const std::string& s) {
    SampleFmt f;
    if (s.size() < 7 || s.compare(0, 3, "le:") != 0) { return f; }
    const char sign = s[3];
    if (sign != 'S' && sign != 's') { return f; }
    const size_t slash = s.find('/', 4);
    if (slash == std::string::npos || slash <= 4) { return f; }
    const int real = atoi(s.substr(4, slash - 4).c_str());
    const size_t gt = s.find('>', slash + 1);
    const size_t stLen = (gt == std::string::npos) ? std::string::npos : gt - slash - 1;
    const int storage = atoi(s.substr(slash + 1, stLen).c_str());
    int shift = 0;
    const size_t sh = s.find(">>", slash + 1);
    if (sh != std::string::npos) { shift = atoi(s.c_str() + sh + 2); }
    if (real < 8 || real > 16 || storage != 16 || shift < 0 || shift + real > storage) {
        return f;
    }
    f.valid = true;
    f.realBits = real;
    f.storageBits = storage;
    f.shift = shift;
    return f;
}

std::string xmlUnescape(const std::string& in) {
    std::string out;
    out.reserve(in.size());
    for (size_t i = 0; i < in.size(); ++i) {
        if (in[i] != '&') { out.push_back(in[i]); continue; }
        const size_t semi = in.find(';', i + 1);
        if (semi == std::string::npos || semi - i > 12) { out.push_back(in[i]); continue; }
        const std::string ent = in.substr(i + 1, semi - i - 1);
        if (ent == "amp") { out.push_back('&'); }
        else if (ent == "lt") { out.push_back('<'); }
        else if (ent == "gt") { out.push_back('>'); }
        else if (ent == "quot") { out.push_back('"'); }
        else if (ent == "apos") { out.push_back('\''); }
        else if (ent.size() > 1 && ent[0] == '#') {
            const long cp = (ent.size() > 2 && (ent[1] == 'x' || ent[1] == 'X'))
                            ? strtol(ent.c_str() + 2, nullptr, 16)
                            : strtol(ent.c_str() + 1, nullptr, 10);
            if (cp > 0 && cp < 0x80) {
                out.push_back((char) cp);
            } else if (cp >= 0x80 && cp < 0x800) {
                out.push_back((char) (0xC0 | (cp >> 6)));
                out.push_back((char) (0x80 | (cp & 0x3F)));
            } else if (cp >= 0x800 && cp < 0x10000) {
                out.push_back((char) (0xE0 | (cp >> 12)));
                out.push_back((char) (0x80 | ((cp >> 6) & 0x3F)));
                out.push_back((char) (0x80 | (cp & 0x3F)));
            } else {
                out.append(in, i, semi - i + 1);
            }
        } else {
            out.append(in, i, semi - i + 1);
        }
        i = semi;
    }
    return out;
}

/** 解析标签内的 key="value" 属性对（region 为标签名之后、'>' 之前，去掉尾部的 '/'）。 */
void parseTagAttrs(const std::string& s, size_t begin, size_t end,
                   std::map<std::string, std::string>& out) {
    size_t p = begin;
    while (p < end) {
        while (p < end && (isspace((unsigned char) s[p]) || s[p] == '/')) { p++; }
        if (p >= end) { break; }
        const size_t ks = p;
        while (p < end && s[p] != '=' && !isspace((unsigned char) s[p])) { p++; }
        const std::string key = s.substr(ks, p - ks);
        while (p < end && (isspace((unsigned char) s[p]) || s[p] == '=')) { p++; }
        if (p >= end || (s[p] != '"' && s[p] != '\'')) {
            // 没有值：跳到下一个空白
            while (p < end && !isspace((unsigned char) s[p])) { p++; }
            continue;
        }
        const char quote = s[p++];
        const size_t vs = p;
        while (p < end && s[p] != quote) { p++; }
        const std::string val = xmlUnescape(s.substr(vs, p - vs));
        if (p < end) { p++; }
        if (!key.empty()) { out[key] = val; }
    }
}

struct XmlAttr {
    std::string name;
    std::string filename;
    std::string value;
};

struct XmlChannel {
    std::string id;
    std::string name;
    std::string type;      // "input" / "output"
    bool scan = false;
    int scanIndex = -1;
    std::string scanFormat;
    std::vector<XmlAttr> attrs;
};

struct XmlDevice {
    std::string id;
    std::string name;
    std::vector<XmlChannel> channels;
    std::vector<XmlAttr> attrs;
};

/**
 * 极简 XML 解析：只认 iio 上下文里的 device / channel / attribute /
 * scan-element，其余（DOCTYPE 内部子集、注释、处理指令）整段跳过。
 */
std::vector<XmlDevice> parseContextXml(const std::string& xml) {
    std::vector<XmlDevice> devs;
    int curDev = -1;
    int curChan = -1;
    size_t i = 0;
    const size_t n = xml.size();

    while (i < n) {
        const size_t lt = xml.find('<', i);
        if (lt == std::string::npos) { break; }
        i = lt;

        if (xml.compare(i, 4, "<!--") == 0) {
            const size_t e = xml.find("-->", i + 4);
            i = (e == std::string::npos) ? n : e + 3;
            continue;
        }
        if (xml.compare(i, 2, "<?") == 0) {
            const size_t e = xml.find("?>", i + 2);
            i = (e == std::string::npos) ? n : e + 2;
            continue;
        }
        if (xml.compare(i, 9, "<![CDATA[") == 0) {
            const size_t e = xml.find("]]>", i + 9);
            i = (e == std::string::npos) ? n : e + 3;
            continue;
        }
        if (xml.compare(i, 2, "<!") == 0) {
            // DOCTYPE（可能带 [ ... ] 内部子集）：方括号内的 '>' 不算结束
            int brackets = 0;
            bool inQuote = false;
            char quote = 0;
            size_t p = i + 2;
            for (; p < n; ++p) {
                const char c = xml[p];
                if (inQuote) {
                    if (c == quote) { inQuote = false; }
                    continue;
                }
                if (c == '"' || c == '\'') { inQuote = true; quote = c; }
                else if (c == '[') { brackets++; }
                else if (c == ']') { if (brackets > 0) { brackets--; } }
                else if (c == '>' && brackets == 0) { break; }
            }
            i = (p < n) ? p + 1 : n;
            continue;
        }

        const size_t gt = xml.find('>', i + 1);
        if (gt == std::string::npos) { break; }
        const bool closing = (xml[i + 1] == '/');
        const bool selfClose = (gt > i + 1 && xml[gt - 1] == '/');
        const size_t nameStart = i + (closing ? 2 : 1);
        size_t nameEnd = nameStart;
        while (nameEnd < gt && !isspace((unsigned char) xml[nameEnd]) && xml[nameEnd] != '/') { nameEnd++; }
        const std::string tag = xml.substr(nameStart, nameEnd - nameStart);

        if (closing) {
            if (tag == "channel") {
                curChan = -1;
            } else if (tag == "device") {
                curDev = -1;
                curChan = -1;
            }
        } else {
            std::map<std::string, std::string> attrs;
            parseTagAttrs(xml, nameEnd, selfClose ? gt - 1 : gt, attrs);
            auto get = [&attrs](const char* k) -> std::string {
                auto it = attrs.find(k);
                return it == attrs.end() ? std::string() : it->second;
            };
            if (tag == "device") {
                XmlDevice d;
                d.id = get("id");
                d.name = get("name");
                devs.push_back(std::move(d));
                curDev = (int) devs.size() - 1;
                curChan = -1;
                if (selfClose) { curDev = -1; }
            } else if (tag == "channel" && curDev >= 0 && curChan < 0) {
                XmlChannel c;
                c.id = get("id");
                c.name = get("name");
                c.type = get("type");
                devs[(size_t) curDev].channels.push_back(std::move(c));
                curChan = (int) devs[(size_t) curDev].channels.size() - 1;
                if (selfClose) { curChan = -1; }
            } else if (tag == "attribute" && curDev >= 0) {
                XmlAttr a;
                a.name = get("name");
                a.filename = get("filename");
                a.value = get("value");
                if (a.filename.empty()) { a.filename = a.name; }
                if (curChan >= 0) {
                    devs[(size_t) curDev].channels[(size_t) curChan].attrs.push_back(std::move(a));
                } else {
                    devs[(size_t) curDev].attrs.push_back(std::move(a));
                }
            } else if (tag == "scan-element" && curDev >= 0 && curChan >= 0) {
                XmlChannel& c = devs[(size_t) curDev].channels[(size_t) curChan];
                c.scan = true;
                c.scanIndex = atoi(get("index").c_str());
                c.scanFormat = get("format");
            }
        }
        i = gt + 1;
    }
    return devs;
}

/** 某条 IIO 属性的定位：属于哪个设备、可选属于哪个通道（-1 = 设备级）。 */
struct AttrRef {
    int dev = -1;
    int chan = -1;
    bool output = false;
    std::string devId;
    std::string chanId;
    std::string name;

    bool valid() const { return dev >= 0 && !devId.empty() && !name.empty(); }
};

bool attrMatches(const XmlAttr& a, const char* filename, const char* name) {
    if (filename && !*filename) { filename = nullptr; }
    if (name && !*name) { name = nullptr; }
    if (filename && (a.filename == filename || a.name == filename)) { return true; }
    if (name && (a.name == name || a.filename == name)) { return true; }
    return false;
}

AttrRef makeRef(const XmlDevice& d, int di, int ci, const XmlAttr& a) {
    AttrRef r;
    r.dev = di;
    r.chan = ci;
    r.devId = d.id;
    if (ci >= 0) {
        const XmlChannel& c = d.channels[(size_t) ci];
        r.chanId = c.id;
        r.output = (c.type == "output");
    }
    r.name = a.name.empty() ? a.filename : a.name;
    return r;
}

/** 在指定设备的通道上找属性；chanId 为空表示任意通道，wantOutput = -1 表示不限输入输出。 */
AttrRef findChanAttr(const std::vector<XmlDevice>& devs, int di, const char* chanId,
                     int wantOutput, const char* filename, const char* name) {
    if (di < 0 || di >= (int) devs.size()) { return {}; }
    const XmlDevice& d = devs[(size_t) di];
    for (int ci = 0; ci < (int) d.channels.size(); ci++) {
        const XmlChannel& c = d.channels[(size_t) ci];
        if (chanId && c.id != chanId) { continue; }
        if (wantOutput >= 0 && (c.type == "output") != (wantOutput == 1)) { continue; }
        for (const XmlAttr& a : c.attrs) {
            if (attrMatches(a, filename, name)) { return makeRef(d, di, ci, a); }
        }
    }
    return {};
}

/** 在设备级属性里找。 */
AttrRef findDevAttr(const std::vector<XmlDevice>& devs, int di,
                    const char* filename, const char* name) {
    if (di < 0 || di >= (int) devs.size()) { return {}; }
    const XmlDevice& d = devs[(size_t) di];
    for (const XmlAttr& a : d.attrs) {
        if (attrMatches(a, filename, name)) { return makeRef(d, di, -1, a); }
    }
    return {};
}

int findDeviceByName(const std::vector<XmlDevice>& devs, const std::string& exact,
                     const char* mustContain, const char* mustNotContain) {
    for (int i = 0; i < (int) devs.size(); i++) {
        if (devs[(size_t) i].name == exact) { return i; }
    }
    for (int i = 0; i < (int) devs.size(); i++) {
        const std::string& nm = devs[(size_t) i].name;
        if (mustContain && nm.find(mustContain) != std::string::npos
            && (!mustNotContain || nm.find(mustNotContain) == std::string::npos)) {
            return i;
        }
    }
    return -1;
}

/** 一条 bulk in/out 端点对。 */
struct Pipe {
    uint8_t in = 0;
    uint8_t out = 0;
};

class PlutoSdrSource final : public Source {
public:
    const char* id() const override { return "plutosdr_source"; }
    bool canTx() const override { return txReady_.load(); }
    bool fullDuplexTx() const override { return true; }
    bool healthy() const override { return !faulted_.load(); }

    bool openFd(int fd, int vid, int pid) override {
        if (hdl_) { return true; }
        faulted_.store(false);
        LOGI("open fd=%d vid=%04x pid=%04x", fd, vid, pid);

        libusb_device_handle* h = nullptr;
        int r = libusb_wrap_sys_device(nullptr, (intptr_t) fd, &h);
        if (r != LIBUSB_SUCCESS || !h) {
            LOGE("libusb_wrap_sys_device failed: %d (%s)", r, libusb_error_name(r));
            return false;
        }
        if (!findAndClaimInterface(h)) {
            libusb_close(h);
            return false;
        }
        hdl_ = h;
        resetPipes();
        if (openPipe(0) != 0) {
            LOGE("open control pipe 0 failed");
            failOpen();
            return false;
        }

        std::string xml;
        if (!fetchXml(xml)) {
            LOGE("PRINT failed: 无法读取 IIO 上下文 XML");
            failOpen();
            return false;
        }
        if (!parseAndResolve(xml)) {
            LOGE("IIO 上下文解析失败（等待的是 ad9361-phy + cf-ad9361-lpc）");
            failOpen();
            return false;
        }
        LOGI("pluto opened: phy=%s rx=%s, rate=%.0f center=%.0f gain=%d auto=%d range=%lld–%lld Hz",
             devs_[phyIdx_].id.c_str(), devs_[rxIdx_].id.c_str(), rate_, center_,
             gainDb_, gainAuto_ ? 1 : 0, loMinHz_, loMaxHz_);
        return true;
    }

    void close() override {
        txStop();
        stop();
        {
            std::lock_guard<std::mutex> lk(cmdMtx_);
            if (hdl_) {
                resetPipes();
                libusb_release_interface(hdl_, ifnum_);
                libusb_close(hdl_);
                hdl_ = nullptr;
                LOGI("pluto closed");
            }
        }
        ifnum_ = -1;
        devs_.clear();
        resetRefs();
    }

    /** 设备已拔掉：只收线程、丢句柄，不做任何 USB 操作（对失效 fd 传输会让 libusb abort）。 */
    void abandon() override {
        txRunning_.store(false);
        if (txThread_.joinable()) { txThread_.join(); }
        txPipeOpen_.store(false);
        txPull_ = nullptr;
        txPullCtx_ = nullptr;
        running_.store(false);
        if (reader_.joinable()) { reader_.join(); }
        {
            std::lock_guard<std::mutex> lk(cmdMtx_);
            hdl_ = nullptr;
        }
        ifnum_ = -1;
        devs_.clear();
        resetRefs();
        LOGI("pluto abandoned (device unplugged)");
    }

    bool start() override {
        if (!hdl_ || faulted_.load()) {
            LOGE("start: device not usable (hdl=%p faulted=%d)", (void*) hdl_, (int) faulted_.load());
            return false;
        }
        bool expect = false;
        if (!running_.compare_exchange_strong(expect, true)) { return true; }
        if (!openStream()) {
            LOGE("start: 数据流打不开");
            running_.store(false);
            return false;
        }
        reader_ = std::thread([this] { readerLoop(); });
        LOGI("rx started: %.0f Hz, %d 帧/块", rate_, kSamplesPerBlock);
        return true;
    }

    void stop() override {
        const bool was = running_.exchange(false);
        if (reader_.joinable()) { reader_.join(); }
        if (was) {
            closePipe(1);
            LOGI("rx stopped");
        }
    }

    void setCenter(double hz) override {
        long long f = llround(hz);
        if (f <= 0) { return; }
        // AD9363（stock 固件）的 RX_LO 只有 325–3800 MHz，固件改成 AD9364 后是
        // 70–6000 MHz。超出范围时驱动直接返回 -22，这里按设备报告的范围夹紧，
        // 保证写入的是硬件真正能收的频率（上层同时按同一范围限制拖动）。
        if (loMaxHz_ > loMinHz_) {
            if (f < loMinHz_) {
                LOGI("RX_LO %lld Hz 超出设备下限，限制到 %lld Hz", f, loMinHz_);
                f = loMinHz_;
            } else if (f > loMaxHz_) {
                LOGI("RX_LO %lld Hz 超出设备上限，限制到 %lld Hz", f, loMaxHz_);
                f = loMaxHz_;
            }
        }
        center_ = (double) f;
        std::lock_guard<std::mutex> lk(cmdMtx_);
        if (!hdl_) { return; }
        if (f == lastLo_) { return; }
        if (!loFreq_.valid()) { LOGE("setCenter: 上下文里没有 RX_LO 属性"); return; }
        if (writeAttrLocked(loFreq_, std::to_string(f))) {
            lastLo_ = f;
            LOGI("RX_LO = %lld Hz", f);
        } else {
            LOGE("setCenter(%lld) 失败", f);
        }
    }

    /**
     * 采样率。AD936x 改速率要重写时钟链，这里停流 → 写 sampling_frequency →
     * 重下发模拟带宽 → 再起流；失败返回 false，由上层丢弃句柄。
     */
    bool setSampleRate(double hz) override {
        double r = hz;
        if (r < kMinRate) { r = kMinRate; }
        if (r > kMaxRate) { r = kMaxRate; }
        const int snapped = snapRate((int) llround(r));
        if (llround(r) != snapped) {
            LOGI("采样率 %.0f → 吸附到 %d Hz（AD9361 时钟链离散分频）", r, snapped);
            r = snapped;
        }
        rate_ = r;

        const bool wasRunning = running_.exchange(false);
        if (wasRunning) {
            if (reader_.joinable()) { reader_.join(); }
            closePipe(1);
        }
        bool ok = false;
        {
            std::lock_guard<std::mutex> lk(cmdMtx_);
            if (!hdl_) { return false; }
            if (!rxSampling_.valid()) {
                LOGE("setSampleRate: 上下文里没有 sampling_frequency 属性");
                ok = false;
            } else if (!writeSamplingLocked((int) llround(r))) {
                LOGE("setSampleRate(%.0f) 失败", r);
                ok = false;
            } else {
                lastBw_ = -1;
                applyBwLocked();
                ok = true;
            }
        }
        if (wasRunning) {
            if (!start()) { ok = false; }
        }
        if (ok) { LOGI("sample_rate = %.0f Hz", r); }
        return ok;
    }

    /** 模拟基带带宽：写 AD936x 的 RX RF 带宽；0 = Auto，跟随采样率。 */
    void setBasebandBw(int hz) override {
        bw_ = hz;
        std::lock_guard<std::mutex> lk(cmdMtx_);
        if (!hdl_) { return; }
        applyBwLocked();
    }

    /** 设备真实可调范围（来自 altvoltage0 frequency_available）。 */
    bool freqRange(double& lo, double& hi) const override {
        if (!hdl_ || loMaxHz_ <= loMinHz_) { return false; }
        lo = (double) loMinHz_;
        hi = (double) loMaxHz_;
        return true;
    }

    void setPlutoGain(int db, bool autoGain) override {
        int g = db;
        if (g < kGainMinDb) { g = kGainMinDb; }
        if (g > kGainMaxDb) { g = kGainMaxDb; }
        gainDb_ = g;
        gainAuto_ = autoGain;
        std::lock_guard<std::mutex> lk(cmdMtx_);
        if (!hdl_) { return; }
        applyGainLocked();
    }

    /**
     * 启动全双工发射流（TX 用 pipe 2，RX 的 pipe 1 继续跑，不中断接收）。
     *
     * @param txGainDb 衰减幅度 dB：0 = 最大输出，89 = 最大衰减（写硬件时取负）
     */
    bool txStart(double centerHz, int sampleRateHz, int txGainDb, bool /*amp*/,
                 TxPullFn pull, void* ctx) override {
        if (!hdl_ || faulted_.load()) {
            LOGE("txStart: device not usable (hdl=%p faulted=%d)", (void*) hdl_, (int) faulted_.load());
            return false;
        }
        if (!txReady_.load() || !pull) {
            LOGE("txStart: 无 TX 链路或回调为空（txReady=%d）", (int) txReady_.load());
            return false;
        }
        std::lock_guard<std::mutex> txl(txMtx_);
        bool expect = false;
        if (!txRunning_.compare_exchange_strong(expect, true)) { return true; }
        // 上一轮若因 USB 错误自行退出（未走 txStop）：先回收线程并关掉旧 pipe2
        if (txThread_.joinable()) { txThread_.join(); }
        if (txPipeOpen_.exchange(false)) { closePipe(2); }

        int atten = txGainDb;
        if (atten < 0) { atten = 0; }
        if (atten > kMaxTxAtten) { atten = kMaxTxAtten; }
        int txRate = sampleRateHz;
        if (txRate <= 0) { txRate = (int) llround(rate_); }

        bool loOk = true;
        {
            std::lock_guard<std::mutex> lk(cmdMtx_);
            if (!hdl_) { txRunning_.store(false); return false; }

            // 采样率与 RX 共用：调用方通常已经通过 setSampleRate 对齐；不一致时补写一次
            if (llround(rate_) != txRate && rxSampling_.valid()) {
                if (writeSamplingLocked(txRate)) {
                    rate_ = txRate;
                    lastBw_ = -1;
                    applyBwLocked();
                    LOGI("txStart: sampling_frequency = %d", txRate);
                } else {
                    LOGE("txStart: 写 sampling_frequency(%d) 失败", txRate);
                }
            }

            // TX LO：失败不能继续发（频率不对是严重问题）
            long long f = llround(centerHz);
            if (f > 0 && txLoMaxHz_ > txLoMinHz_) {
                if (f < txLoMinHz_) { f = txLoMinHz_; }
                if (f > txLoMaxHz_) { f = txLoMaxHz_; }
            }
            if (f <= 0 || !txLoFreq_.valid()) {
                LOGE("txStart: 上下文里没有 TX_LO 属性（f=%lld）", f);
                loOk = false;
            } else if (f != lastTxLo_) {
                if (writeAttrLocked(txLoFreq_, std::to_string(f))) {
                    lastTxLo_ = f;
                    LOGI("TX_LO = %lld Hz", f);
                } else {
                    LOGE("txStart: 写 TX_LO(%lld) 失败", f);
                    loOk = false;
                }
            }

            if (loOk) {
                // 发射衰减：hardwaregain 为负值（-89..0），0 为最大输出
                if (txAtten_.valid() && atten != lastTxAtten_) {
                    const std::string val = atten == 0 ? std::string("0")
                                                       : ("-" + std::to_string(atten));
                    if (writeAttrLocked(txAtten_, val)) {
                        lastTxAtten_ = atten;
                        LOGI("TX hardwaregain = %s dB", val.c_str());
                    } else {
                        LOGE("txStart: 写 TX hardwaregain('%s') 失败", val.c_str());
                    }
                }
                // TX RF 带宽：跟随发射采样率（200 kHz–40 MHz）
                int tbw = txRate;
                if (tbw < kTxMinBw) { tbw = kTxMinBw; }
                if (tbw > kTxMaxBw) { tbw = kTxMaxBw; }
                if (txBw_.valid() && tbw != lastTxBw_) {
                    if (writeAttrLocked(txBw_, std::to_string(tbw))) {
                        lastTxBw_ = tbw;
                        LOGI("TX rf_bandwidth = %d Hz", tbw);
                    }
                }
                // TX 端口：默认 A；写一次即可，失败不阻塞
                if (txPort_.valid() && !txPortSet_) {
                    if (writeAttrLocked(txPort_, "A")) { txPortSet_ = true; }
                }
            }
        }
        if (!loOk) {
            txRunning_.store(false);
            return false;
        }

        if (!openTxStream()) {
            txRunning_.store(false);
            return false;
        }
        txPull_ = pull;
        txPullCtx_ = ctx;
        txThread_ = std::thread([this] { txWriterLoop(); });
        LOGI("tx started: %.0f Hz, %d Hz, atten %d dB, 全双工", centerHz, txRate, atten);
        return true;
    }

    void txStop() override {
        std::lock_guard<std::mutex> txl(txMtx_);
        txRunning_.store(false);
        if (txThread_.joinable()) { txThread_.join(); }
        if (txPipeOpen_.exchange(false)) {
            closePipe(2);
            LOGI("tx stopped");
        }
        txPull_ = nullptr;
        txPullCtx_ = nullptr;
    }

    void txSetFreq(double hz) override {
        long long f = llround(hz);
        if (f <= 0) { return; }
        if (txLoMaxHz_ > txLoMinHz_) {
            if (f < txLoMinHz_) { f = txLoMinHz_; }
            if (f > txLoMaxHz_) { f = txLoMaxHz_; }
        }
        std::lock_guard<std::mutex> lk(cmdMtx_);
        if (!hdl_ || !txLoFreq_.valid() || f == lastTxLo_) { return; }
        if (writeAttrLocked(txLoFreq_, std::to_string(f))) {
            lastTxLo_ = f;
            LOGI("TX_LO = %lld Hz", f);
        } else {
            LOGE("txSetFreq(%lld) 失败", f);
        }
    }

private:
    // ---------------------------------------------------------------- USB 原语

    /** 找到接口字符串为 "IIO" 的接口（退路：厂商自定义类 + 成对 bulk 端点）并 claim。 */
    bool findAndClaimInterface(libusb_device_handle* h) {
        libusb_device* dev = libusb_get_device(h);
        libusb_config_descriptor* cfg = nullptr;
        int r = libusb_get_active_config_descriptor(dev, &cfg);
        if (r != LIBUSB_SUCCESS || !cfg) {
            LOGE("get_active_config_descriptor failed: %d (%s)", r, libusb_error_name(r));
            return false;
        }

        int chosenIf = -1;
        uint8_t eps[kMaxPipes * 2] = {0};
        int chosenPairs = 0;

        auto tryInterface = [&](const libusb_interface_descriptor& d, bool requireName) -> bool {
            if (d.bNumEndpoints < 4 || (d.bNumEndpoints % 2) != 0) { return false; }
            if (requireName) {
                if (!d.iInterface) { return false; }
                char nm[64] = {0};
                const int len = libusb_get_string_descriptor_ascii(
                        h, d.iInterface, (unsigned char*) nm, sizeof(nm));
                if (len < 0 || strcmp(nm, "IIO") != 0) { return false; }
            } else {
                if (d.bInterfaceClass != LIBUSB_CLASS_VENDOR_SPEC) { return false; }
            }
            const int pairs = std::min(d.bNumEndpoints / 2, kMaxPipes);
            for (int i = 0; i < d.bNumEndpoints; i++) {
                if ((d.endpoint[i].bmAttributes & LIBUSB_TRANSFER_TYPE_MASK) != LIBUSB_TRANSFER_TYPE_BULK) {
                    return false;
                }
            }
            for (int i = 0; i < pairs; i++) {
                const uint8_t in = d.endpoint[i * 2].bEndpointAddress;
                const uint8_t out = d.endpoint[i * 2 + 1].bEndpointAddress;
                if (!(in & LIBUSB_ENDPOINT_IN) || (out & LIBUSB_ENDPOINT_IN)) { return false; }
                eps[i * 2] = in;
                eps[i * 2 + 1] = out;
            }
            if (pairs < 2) { return false; }   // 至少两对：pipe0 控制、pipe1 数据
            chosenPairs = pairs;
            chosenIf = d.bInterfaceNumber;
            return true;
        };

        bool matched = false;
        for (int pass = 0; pass < 2 && !matched; pass++) {
            for (int i = 0; i < cfg->bNumInterfaces && !matched; i++) {
                const libusb_interface& intf = cfg->interface[i];
                for (int a = 0; a < intf.num_altsetting && !matched; a++) {
                    if (tryInterface(intf.altsetting[a], pass == 0)) { matched = true; }
                }
            }
        }
        libusb_free_config_descriptor(cfg);
        if (!matched) {
            LOGE("未找到 IIO 接口（需要含成对 bulk in/out 的接口，至少 2 对）");
            return false;
        }

        ifnum_ = chosenIf;
        nbPipes_ = chosenPairs;
        for (int i = 0; i < kMaxPipes; i++) {
            epIn_[i] = eps[i * 2];
            epOut_[i] = eps[i * 2 + 1];
        }

        if (libusb_kernel_driver_active(h, ifnum_) == 1) {
            (void) libusb_detach_kernel_driver(h, ifnum_);
        }
        (void) libusb_set_auto_detach_kernel_driver(h, 1);
        r = libusb_claim_interface(h, ifnum_);
        if (r != LIBUSB_SUCCESS) {
            LOGE("claim_interface(%d) failed: %d (%s)", ifnum_, r, libusb_error_name(r));
            return false;
        }
        LOGI("interface %d claimed: %d pipe(s) [p0 %02x/%02x p1 %02x/%02x p2 %02x/%02x]",
             ifnum_, chosenPairs, epIn_[0], epOut_[0], epIn_[1], epOut_[1], epIn_[2], epOut_[2]);
        if (chosenPairs < kMaxPipes) {
            LOGE("IIO 接口只有 %d 对 bulk 端点：接收可用，TX 不可用（固件 iiod 需要 --nb-pipes 3）",
                 chosenPairs);
        }
        return true;
    }

    /** 厂商控制请求：bRequest 0=RESET_PIPES / 1=OPEN_PIPE / 2=CLOSE_PIPE。 */
    int vendorCtrl(uint8_t req, uint16_t wValue) {
        std::lock_guard<std::mutex> lk(ctrlMtx_);
        if (!hdl_) { return LIBUSB_ERROR_NO_DEVICE; }
        const int r = libusb_control_transfer(
                hdl_, LIBUSB_REQUEST_TYPE_VENDOR | LIBUSB_RECIPIENT_INTERFACE,
                req, wValue, (uint16_t) ifnum_, nullptr, 0, 1000);
        if (r < 0) { return r; }
        return 0;
    }
    void resetPipes() { (void) vendorCtrl(0, 0); }
    int openPipe(int pipe) { return vendorCtrl(1, (uint16_t) pipe); }
    int closePipe(int pipe) { return vendorCtrl(2, (uint16_t) pipe); }

    void reportFatal(const char* what, int code) {
        if (!faulted_.exchange(true)) {
            LOGE("%s: USB 错误 %d (%s)，标记设备失联", what, code, libusb_error_name(code));
        }
    }

    /** 写一段数据到 bulk OUT 端点，带总超时预算。 */
    bool bulkOut(const Pipe& p, const void* data, size_t len, int budgetMs) {
        const uint8_t* ptr = (const uint8_t*) data;
        size_t sent = 0;
        const auto deadline = std::chrono::steady_clock::now()
                              + std::chrono::milliseconds(budgetMs);
        while (sent < len) {
            if (!hdl_) { return false; }
            int tr = 0;
            const int chunk = (int) std::min(len - sent, (size_t) (1 << 20));
            const int r = libusb_bulk_transfer(hdl_, p.out,
                                               (unsigned char*) (ptr + sent), chunk,
                                               &tr, kBulkTimeoutMs);
            if (r == LIBUSB_SUCCESS) {
                if (tr <= 0) { return false; }
                sent += (size_t) tr;
                continue;
            }
            if (r == LIBUSB_ERROR_TIMEOUT || r == LIBUSB_ERROR_INTERRUPTED) {
                if (std::chrono::steady_clock::now() > deadline) { return false; }
                continue;
            }
            reportFatal("bulkOut", r);
            return false;
        }
        return true;
    }

    /**
     * 读一段整数响应行（十进制，可带负号）。
     *
     * @param abort 非空时循环期间只要 *abort == false 就返回 false；
     *              空指针表示不因停流标志中止，只用 budgetMs 兜底。
     */
    bool readInt(const Pipe& p, int& out, const std::atomic<bool>* abort, int budgetMs) {
        const auto deadline = std::chrono::steady_clock::now()
                              + std::chrono::milliseconds(budgetMs);
        for (;;) {
            if (abort) {
                if (!abort->load()) { return false; }
            } else if (std::chrono::steady_clock::now() > deadline) {
                return false;
            }
            if (!hdl_) { return false; }
            uint8_t buf[1024];
            int tr = 0;
            const int r = libusb_bulk_transfer(hdl_, p.in, buf, (int) sizeof(buf),
                                               &tr, kBulkTimeoutMs);
            if (r == LIBUSB_SUCCESS && tr > 0) {
                int i = 0;
                while (i < tr && (buf[i] == '\n' || buf[i] == '\r' || buf[i] == ' ' || buf[i] == '\t')) { i++; }
                const int start = i;
                while (i < tr && buf[i] != '\n' && buf[i] != '\r') { i++; }
                if (i > start) {
                    const std::string tok((const char*) buf + start, (size_t) (i - start));
                    char* end = nullptr;
                    const long v = strtol(tok.c_str(), &end, 10);
                    if (end && end != tok.c_str()) {
                        out = (int) v;
                        return true;
                    }
                }
                continue;   // 空包 / 非数字：继续读
            }
            if (r == LIBUSB_ERROR_TIMEOUT || r == LIBUSB_ERROR_INTERRUPTED) {
                continue;
            }
            reportFatal("readInt", r);
            return false;
        }
    }

    /** 精确读 len 字节；超时但已有部分数据时累加后继续。abort 语义同 [readInt]。 */
    bool readExact(const Pipe& p, void* dst, size_t len, const std::atomic<bool>* abort, int budgetMs) {
        uint8_t* d = (uint8_t*) dst;
        size_t got = 0;
        const auto deadline = std::chrono::steady_clock::now()
                              + std::chrono::milliseconds(budgetMs);
        while (got < len) {
            if (abort) {
                if (!abort->load()) { return false; }
            } else if (std::chrono::steady_clock::now() > deadline) {
                return false;
            }
            if (!hdl_) { return false; }
            int tr = 0;
            const int chunk = (int) std::min(len - got, (size_t) (1 << 20));
            const int r = libusb_bulk_transfer(hdl_, p.in, d + got, chunk,
                                               &tr, kBulkTimeoutMs);
            if (r == LIBUSB_SUCCESS) {
                got += (size_t) tr;
                continue;
            }
            if (r == LIBUSB_ERROR_TIMEOUT || r == LIBUSB_ERROR_INTERRUPTED) {
                if (tr > 0) { got += (size_t) tr; }
                continue;
            }
            reportFatal("readExact", r);
            return false;
        }
        return true;
    }

    Pipe ctrlPipe() const { return Pipe{epIn_[0], epOut_[0]}; }
    Pipe dataPipe() const { return Pipe{epIn_[1], epOut_[1]}; }
    Pipe txDataPipe() const { return Pipe{epIn_[2], epOut_[2]}; }

    // ---------------------------------------------------------------- IIOD 命令

    /** 取上下文 XML：PRINT → "<长度>\n" + XML + "\n"。调用时未持有 cmdMtx_。 */
    bool fetchXml(std::string& xml) {
        std::lock_guard<std::mutex> lk(cmdMtx_);
        if (!hdl_) { return false; }
        const Pipe p = ctrlPipe();
        const char* cmd = "PRINT\r\n";
        if (!bulkOut(p, cmd, strlen(cmd), kCtrlBudgetMs)) { return false; }
        int len = 0;
        if (!readInt(p, len, nullptr, kCtrlBudgetMs)) { return false; }
        if (len <= 0) {
            LOGE("PRINT 返回长度异常: %d", len);
            return false;
        }
        xml.resize((size_t) len + 1);
        if (!readExact(p, &xml[0], (size_t) len + 1, nullptr, 6000)) { return false; }
        xml.resize((size_t) len);   // 去掉末尾 '\n'
        return true;
    }

    /**
     * 写 AD9361 采样率。驱动在 ENSM 状态机处于 sleep 时直接返回 -EINVAL
     * （ad9361_phy_write_raw: curr_ensm_state == ENSM_STATE_SLEEP → -EINVAL），
     * 因此失败时先把 ensm_mode 切回 fdd 再重试一次。
     */
    bool writeSamplingLocked(int hz) {
        const std::string v = std::to_string(hz);
        if (writeAttrLocked(rxSampling_, v)) { return true; }
        if (ensm_.valid() && writeAttrLocked(ensm_, "fdd")) {
            LOGI("ensm_mode = fdd（重试采样率写入）");
            if (writeAttrLocked(rxSampling_, v)) { return true; }
        }
        return false;
    }

    /**
     * 读取通道的 frequency_available（调用方持有 cmdMtx_）。
     *
     * 返回格式随驱动版本为 "[325000000 1 3800000000]" 或 "325000000 1 3800000000"，
     * 只取首尾两个数作为最小/最大频率（中间是步进）。
     */
    bool readFreqAvailLocked(const AttrRef& base, const char* attr, long long& lo, long long& hi) {
        AttrRef a = base;
        a.name = attr;
        std::string out;
        if (!readAttrLocked(a, out)) {
            LOGI("READ %s %s %s 失败", base.chanId.c_str(), base.name.c_str(), attr);
            return false;
        }
        std::vector<long long> nums;
        const char* p = out.c_str();
        while (*p) {
            while (*p && !(*p == '-' || isdigit((unsigned char) *p))) { p++; }
            if (!*p) { break; }
            char* end = nullptr;
            const long long v = strtoll(p, &end, 10);
            if (end == p) { p++; continue; }
            nums.push_back(v);
            p = end;
        }
        if (nums.size() < 2) { return false; }
        long long first = nums.front();
        long long last = nums.back();
        // 老格式可能是逗号分隔的多个区间；单区间取首尾，区间列表取整体边界
        if (first < 0) { first = -first; }
        if (last < 0) { last = -last; }
        if (last < first) { std::swap(first, last); }
        if (first <= 0 || last <= first) { return false; }
        lo = first;
        hi = last;
        LOGI("READ %s %s = '%s' → %lld–%lld Hz", base.chanId.c_str(), attr,
             out.c_str(), lo, hi);
        return true;
    }

    /** 写属性（调用方持有 cmdMtx_）。 */
    bool writeAttrLocked(const AttrRef& a, const std::string& val) {
        if (!a.valid() || !hdl_) { return false; }
        std::string cmd = "WRITE " + a.devId;
        if (a.chan >= 0) {
            cmd += a.output ? " OUTPUT " : " INPUT ";
            cmd += a.chanId;
        }
        cmd += " " + a.name + " " + std::to_string(val.size()) + "\r\n";
        const Pipe p = ctrlPipe();
        if (!bulkOut(p, cmd.data(), cmd.size(), kCtrlBudgetMs)) { return false; }
        if (!bulkOut(p, val.data(), val.size(), kCtrlBudgetMs)) { return false; }
        int resp = 0;
        if (!readInt(p, resp, nullptr, kCtrlBudgetMs)) { return false; }
        if (resp != (int) val.size()) {
            LOGE("WRITE %s %s %s = '%s' -> %s", a.devId.c_str(),
                 a.chanId.empty() ? "-" : a.chanId.c_str(), a.name.c_str(),
                 val.c_str(), iioErrText(resp).c_str());
            return false;
        }
        return true;
    }

    bool readAttrLocked(const AttrRef& a, std::string& out) {
        if (!a.valid() || !hdl_) { return false; }
        std::string cmd = "READ " + a.devId;
        if (a.chan >= 0) {
            cmd += a.output ? " OUTPUT " : " INPUT ";
            cmd += a.chanId;
        }
        cmd += " " + a.name + "\r\n";
        const Pipe p = ctrlPipe();
        if (!bulkOut(p, cmd.data(), cmd.size(), kCtrlBudgetMs)) { return false; }
        int len = 0;
        if (!readInt(p, len, nullptr, kCtrlBudgetMs)) { return false; }
        if (len < 0) { return false; }
        out.resize((size_t) len + 1);
        if (!readExact(p, &out[0], (size_t) len + 1, nullptr, kCtrlBudgetMs)) { return false; }
        out.resize((size_t) len);
        return true;
    }

    // ---------------------------------------------------------------- 配置下发

    void applyBwLocked() {
        if (!rxBw_.valid()) { return; }
        int b = bw_ > 0 ? bw_ : (int) llround(rate_);
        if (b < kMinBw) { b = kMinBw; }
        if (b > kMaxBw) { b = kMaxBw; }
        if (b == lastBw_) { return; }
        if (writeAttrLocked(rxBw_, std::to_string(b))) {
            lastBw_ = b;
            LOGI("rf_bandwidth = %d Hz%s", b, bw_ > 0 ? "" : " (auto)");
        }
    }

    void applyGainLocked() {
        if (!gainMode_.valid() && rxGain_.valid()) {
            // 没有 gain_control_mode 的固件：只能按手动增益写
            gainAuto_ = false;
        }
        if (gainMode_.valid()) {
            const char* mode = gainAuto_ ? "slow_attack" : "manual";
            if (writeAttrLocked(gainMode_, mode)) {
                LOGI("gain_control_mode = %s", mode);
            }
        }
        if (!gainAuto_ && rxGain_.valid()) {
            if (writeAttrLocked(rxGain_, std::to_string(gainDb_))) {
                LOGI("hardwaregain = %d dB (manual)", gainDb_);
            }
        }
    }

    // ---------------------------------------------------------------- 流打开/关闭

    bool openStream() {
        for (int attempt = 0; attempt < 20; attempt++) {
            if (openPipe(1) != 0) {
                LOGE("open data pipe 1 failed");
                return false;
            }
            const Pipe p = dataPipe();
            const std::string cmd = "OPEN " + rxId_ + " " + std::to_string(kSamplesPerBlock)
                                    + " " + maskHex_ + "\r\n";
            if (!bulkOut(p, cmd.data(), cmd.size(), kCtrlBudgetMs)) {
                closePipe(1);
                return false;
            }
            int resp = -1000;
            if (!readInt(p, resp, nullptr, kCtrlBudgetMs)) {
                closePipe(1);
                return false;
            }
            if (resp == 0) {
                // 设备侧读超时：没样本时 READBUF 不太久地返回 0，读线程好及时察觉停流
                const char* to = "TIMEOUT 1000\r\n";
                if (bulkOut(p, to, strlen(to), kCtrlBudgetMs)) {
                    int r2 = -1000;
                    if (readInt(p, r2, nullptr, kCtrlBudgetMs) && r2 != 0) {
                        LOGE("TIMEOUT 命令返回 %d", r2);
                    }
                }
                return true;
            }
            // -EBUSY：上一会话的缓冲还没释放，关管重开再试
            closePipe(1);
            if (attempt == 19) {
                LOGE("OPEN %s 失败: %s", rxId_.c_str(), iioErrText(resp).c_str());
                return false;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(25));
        }
        return false;
    }

    /** 发一条 READBUF 并收满 len 字节；返回实际字节数（0 = 设备侧超时无数据），<0 = 中断/错误。 */
    int readBuf(const Pipe& p, uint8_t* dst, int len) {
        const std::string cmd = "READBUF " + rxId_ + " " + std::to_string(len) + "\r\n";
        if (!bulkOut(p, cmd.data(), cmd.size(), kCtrlBudgetMs)) {
            return running_.load() ? -1 : -2;
        }
        int got = 0;
        bool gotMask = false;
        for (;;) {
            int n = 0;
            if (!readInt(p, n, &running_, 0)) {
                return running_.load() ? -1 : -2;
            }
            if (n < 0) {
                LOGE("READBUF 返回 %s", iioErrText(n).c_str());
                return -1;
            }
            if (n == 0) { break; }
            if (!gotMask) {
                // 首块前是掩码行："<words×8 位十六进制>\n"
                const size_t maskBytes = (size_t) maskWords_ * 8 + 1;
                char mbuf[80];
                if (maskBytes > sizeof(mbuf)) { return -1; }
                if (!readExact(p, mbuf, maskBytes, &running_, 0)) {
                    return running_.load() ? -1 : -2;
                }
                gotMask = true;
            }
            if (n > len - got) { n = len - got; }   // 防御：不应超过请求长度
            if (n <= 0) { break; }
            if (!readExact(p, dst + got, (size_t) n, &running_, 0)) {
                return running_.load() ? -1 : -2;
            }
            got += n;
            if (got >= len) { break; }
        }
        return got;
    }

    void readerLoop() {
        const Pipe p = dataPipe();
        std::vector<uint8_t> raw((size_t) kSamplesPerBlock * kBytesPerFrame);
        std::vector<int8_t> iq((size_t) kSamplesPerBlock * 2);
        int emptyStreak = 0;
        auto statT0 = std::chrono::steady_clock::now();
        uint64_t statFrames = 0;
        int statBlocks = 0;
        while (running_.load()) {
            const int n = readBuf(p, raw.data(), (int) raw.size());
            if (!running_.load()) { break; }
            if (n < 0) {
                if (faulted_.load()) { break; }
                std::this_thread::sleep_for(std::chrono::milliseconds(5));
                continue;
            }
            if (n == 0) {
                // 设备侧超时：无样本，稍等再要一块
                if (++emptyStreak == 50) {
                    LOGE("连续 50 次 READBUF 无数据（设备仍在，采样链可能停住）");
                }
                std::this_thread::sleep_for(std::chrono::milliseconds(2));
                continue;
            }
            emptyStreak = 0;
            const int frames = n / kBytesPerFrame;
            if (frames <= 0) { continue; }
            // 16 bit 小端（S12/16 或 S16/16）→ 按有效位数符号扩展后映射为 int8 交错 IQ。
            const int real = rxFmt_.valid ? rxFmt_.realBits : 16;
            const int shift = rxFmt_.shift;
            const int rshift = real - 8;              // 16 → 8，12 → 4
            const uint32_t mask = (real >= 16) ? 0xFFFFu : ((1u << real) - 1u);
            const int32_t signBit = 1 << (real - 1);
            const int32_t full = 1 << real;
            const uint8_t* s = raw.data();
            int8_t* o = iq.data();
            for (int k = 0; k < frames; k++, s += 4) {
                const uint32_t ui = (uint32_t) s[0] | ((uint32_t) s[1] << 8);
                const uint32_t uq = (uint32_t) s[2] | ((uint32_t) s[3] << 8);
                int32_t iv = (int32_t) ((ui >> shift) & mask);
                int32_t qv = (int32_t) ((uq >> shift) & mask);
                if (iv & signBit) { iv -= full; }
                if (qv & signBit) { qv -= full; }
                o[k * 2] = (int8_t) (iv >> rshift);
                o[k * 2 + 1] = (int8_t) (qv >> rshift);
            }
            sdr::Engine::get().onIq(iq.data(), frames);
            statFrames += (uint64_t) frames;
            statBlocks++;
            const auto now = std::chrono::steady_clock::now();
            const double el = std::chrono::duration<double>(now - statT0).count();
            if (el >= 2.0) {
                LOGI("rx stats: %.2f MS/s, %d blocks in %.1fs (%.1f frames/block)",
                     statFrames / el / 1e6, statBlocks, el,
                     statBlocks > 0 ? (double) statFrames / statBlocks : 0.0);
                statT0 = now; statFrames = 0; statBlocks = 0;
            }
        }
        LOGI("reader thread exit (faulted=%d)", (int) faulted_.load());
    }

    /** 打开 TX 流（pipe 2）：OPEN txDev samples mask；-EBUSY 时关管重试。 */
    bool openTxStream() {
        if (nbPipes_ < kMaxPipes) {
            LOGE("openTxStream: 接口只有 %d 对端点，无空闲 pipe 给 TX", nbPipes_);
            return false;
        }
        for (int attempt = 0; attempt < 20; attempt++) {
            if (openPipe(2) != 0) {
                LOGE("open tx pipe 2 failed");
                return false;
            }
            const Pipe p = txDataPipe();
            const std::string cmd = "OPEN " + txId_ + " " + std::to_string(kTxSamplesPerBlock)
                                    + " " + txMaskHex_ + "\r\n";
            if (!bulkOut(p, cmd.data(), cmd.size(), kCtrlBudgetMs)) {
                closePipe(2);
                return false;
            }
            int resp = -1000;
            if (!readInt(p, resp, nullptr, kCtrlBudgetMs)) {
                closePipe(2);
                return false;
            }
            if (resp == 0) {
                const char* to = "TIMEOUT 1000\r\n";
                if (bulkOut(p, to, strlen(to), kCtrlBudgetMs)) {
                    int r2 = -1000;
                    if (readInt(p, r2, nullptr, kCtrlBudgetMs) && r2 != 0) {
                        LOGE("TX TIMEOUT 命令返回 %d", r2);
                    }
                }
                txPipeOpen_.store(true);
                return true;
            }
            closePipe(2);
            if (attempt == 19) {
                LOGE("TX OPEN %s 失败: %s", txId_.c_str(), iioErrText(resp).c_str());
                return false;
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(25));
        }
        return false;
    }

    /**
     * TX 线程：拉取 int8 IQ → 升成 int16（×128，对应 AD9361 ±2^14 标称满度）
     * → 每块一条 WRITEBUF。块内读写在途用预算兜底（不随停流标志中止），
     * 保证最后一整块能发完；循环条件在块与块之间检查 txRunning_。
     */
    void txWriterLoop() {
        const Pipe p = txDataPipe();
        const int frames = kTxSamplesPerBlock;
        const size_t rawBytes = (size_t) frames * 4;
        std::vector<int8_t> iq((size_t) frames * 2);
        std::vector<uint8_t> raw(rawBytes);
        const std::string writeCmd = "WRITEBUF " + txId_ + " " + std::to_string(rawBytes) + "\r\n";
        int blocks = 0;
        while (txRunning_.load()) {
            TxPullFn pull = txPull_;
            void* pctx = txPullCtx_;
            if (!pull) { break; }
            int got = pull(pctx, iq.data(), frames);
            if (got < 0) { break; }
            if (got > frames) { got = frames; }
            if (got < frames) {
                memset(iq.data() + (size_t) got * 2, 0, (size_t) (frames - got) * 2);
            }
            // int8 → 有效位对齐的 int16（小端）。
            // S12/16：int8 << 4（±2032 落在 12 bit 满度 ±2048 内）；S16/16：保持 ×128（±2^14）。
            const int txShift = (txFmt_.valid && txFmt_.realBits <= 12) ? (txFmt_.realBits - 8) : 7;
            const int8_t* s = iq.data();
            uint8_t* d = raw.data();
            for (int k = 0; k < frames; k++) {
                const int32_t vi = ((int32_t) s[k * 2]) << txShift;
                const int32_t vq = ((int32_t) s[k * 2 + 1]) << txShift;
                d[k * 4 + 0] = (uint8_t) (vi & 0xFF);
                d[k * 4 + 1] = (uint8_t) ((vi >> 8) & 0xFF);
                d[k * 4 + 2] = (uint8_t) (vq & 0xFF);
                d[k * 4 + 3] = (uint8_t) ((vq >> 8) & 0xFF);
            }
            if (!bulkOut(p, writeCmd.data(), writeCmd.size(), kCtrlBudgetMs)) {
                LOGE("txWriter: WRITEBUF 命令发送失败");
                break;
            }
            int ack = 0;
            if (!readInt(p, ack, nullptr, kCtrlBudgetMs)) {
                LOGE("txWriter: WRITEBUF 应答超时");
                break;
            }
            if (ack < 0) {
                LOGE("txWriter: WRITEBUF ack %s", iioErrText(ack).c_str());
                break;
            }
            if (!bulkOut(p, raw.data(), raw.size(), kCtrlBudgetMs)) {
                LOGE("txWriter: 发送数据块失败");
                break;
            }
            int done = 0;
            // 服务端 push 到 DMA 完成才回值；低采样率下一块 64 KB 最多几十毫秒，给 3 s 兜底
            if (!readInt(p, done, nullptr, 3000)) {
                LOGE("txWriter: WRITEBUF 完成应答超时");
                break;
            }
            if (done < 0) {
                LOGE("txWriter: WRITEBUF 完成返回 %s", iioErrText(done).c_str());
                break;
            }
            blocks++;
        }
        txRunning_.store(false);
        LOGI("tx writer exit (blocks=%d, faulted=%d)", blocks, (int) faulted_.load());
    }

    // ---------------------------------------------------------------- 上下文解析

    void resetRefs() {
        loFreq_ = {}; rxSampling_ = {}; rxBw_ = {}; rxGain_ = {}; gainMode_ = {}; rfPort_ = {}; ensm_ = {};
        rxLoPower_ = {};
        txLoFreq_ = {}; txBw_ = {}; txAtten_ = {}; txPort_ = {};
        loMinHz_ = 325'000'000LL; loMaxHz_ = 3'800'000'000LL;
        txLoMinHz_ = 325'000'000LL; txLoMaxHz_ = 3'800'000'000LL;
        phyIdx_ = -1; rxIdx_ = -1; rxId_.clear();
        rxW0Ord_ = -1; rxW1Ord_ = -1;
        maskWords_ = 0; maskHex_.clear();
        rxFmt_ = {};
        txIdx_ = -1; txId_.clear();
        txW0Ord_ = -1; txW1Ord_ = -1;
        txMaskWords_ = 0; txMaskHex_.clear();
        txFmt_ = {};
        txReady_.store(false);
        lastLo_ = -1; lastBw_ = -1;
        lastTxLo_ = -1; lastTxAtten_ = -1; lastTxBw_ = -1;
        txPortSet_ = false;
    }

    void failOpen() {
        if (hdl_) {
            resetPipes();
            libusb_release_interface(hdl_, ifnum_);
            libusb_close(hdl_);
            hdl_ = nullptr;
        }
        ifnum_ = -1;
        devs_.clear();
        resetRefs();
    }

    bool parseAndResolve(const std::string& xml) {
        devs_ = parseContextXml(xml);
        resetRefs();
        if (devs_.empty()) {
            LOGE("上下文 XML 里没有任何 device 节点（%zu 字节）", xml.size());
            return false;
        }
        for (const auto& d : devs_) {
            LOGI("  iio device: id=%s name=%s channels=%zu attrs=%zu",
                 d.id.c_str(), d.name.c_str(), d.channels.size(), d.attrs.size());
        }

        // PHY：ad9361-phy（AD9363 由 ad9361 驱动），兜底找名字带 ad936 且不是 cf- 的设备
        phyIdx_ = findDeviceByName(devs_, "ad9361-phy", "ad936", "cf-");
        rxIdx_ = findDeviceByName(devs_, "cf-ad9361-lpc", "cf-ad936", "dds");
        if (rxIdx_ < 0) {
            // 再兜一层：带扫描通道 voltage0/voltage1 的输入设备
            for (int i = 0; i < (int) devs_.size(); i++) {
                bool has0 = false, has1 = false;
                for (const auto& c : devs_[(size_t) i].channels) {
                    if (c.type == "input" && c.scan) {
                        if (c.id == "voltage0") { has0 = true; }
                        if (c.id == "voltage1") { has1 = true; }
                    }
                }
                if (has0 && has1) { rxIdx_ = i; break; }
            }
        }
        if (phyIdx_ < 0 || rxIdx_ < 0) {
            LOGE("没有找到 ad9361-phy(%d) 或 cf-ad9361-lpc(%d)", phyIdx_, rxIdx_);
            return false;
        }

        // RX LO：altvoltage0（output）→ frequency
        loFreq_ = findChanAttr(devs_, phyIdx_, "altvoltage0", 1,
                               "out_altvoltage0_RX_LO_frequency", "frequency");
        if (!loFreq_.valid()) {
            loFreq_ = findChanAttr(devs_, phyIdx_, nullptr, 1,
                                   "out_altvoltage0_RX_LO_frequency", nullptr);
        }

        // 采样率：新版 XML 是 PHY voltage0(input) 的通道属性（共享属性文件名
        // in_voltage_sampling_frequency，通道上短名 sampling_frequency）；
        // 老固件挂在设备级（out_voltage_sampling_frequency / sampling_frequency）。
        rxSampling_ = findChanAttr(devs_, phyIdx_, "voltage0", 0,
                                   "in_voltage0_sampling_frequency", nullptr);
        if (!rxSampling_.valid()) {
            rxSampling_ = findChanAttr(devs_, phyIdx_, "voltage0", 0,
                                       "in_voltage_sampling_frequency", "sampling_frequency");
        }
        if (!rxSampling_.valid()) {
            rxSampling_ = findChanAttr(devs_, phyIdx_, nullptr, 0,
                                       "in_voltage_sampling_frequency", "sampling_frequency");
        }
        if (!rxSampling_.valid()) {
            rxSampling_ = findChanAttr(devs_, phyIdx_, "voltage0", 1,
                                       "out_voltage0_sampling_frequency", nullptr);
        }
        if (!rxSampling_.valid()) {
            rxSampling_ = findDevAttr(devs_, phyIdx_, "out_voltage_sampling_frequency", "sampling_frequency");
        }
        if (!rxSampling_.valid()) {
            rxSampling_ = findDevAttr(devs_, phyIdx_, "in_voltage_sampling_frequency", "sampling_frequency");
        }
        if (!rxSampling_.valid()) {
            rxSampling_ = findDevAttr(devs_, phyIdx_, "in_voltage0_sampling_frequency", nullptr);
        }

        // 模拟带宽：in_voltage0_rf_bandwidth / in_voltage_rf_bandwidth（短名 rf_bandwidth）
        rxBw_ = findChanAttr(devs_, phyIdx_, "voltage0", 0, "in_voltage0_rf_bandwidth", nullptr);
        if (!rxBw_.valid()) {
            rxBw_ = findChanAttr(devs_, phyIdx_, "voltage0", 0, "in_voltage_rf_bandwidth", "rf_bandwidth");
        }
        if (!rxBw_.valid()) {
            rxBw_ = findChanAttr(devs_, phyIdx_, nullptr, 0, "in_voltage_rf_bandwidth", "rf_bandwidth");
        }
        if (!rxBw_.valid()) {
            rxBw_ = findChanAttr(devs_, phyIdx_, nullptr, 0, nullptr, "rf_bandwidth");
        }
        if (!rxBw_.valid()) {
            rxBw_ = findDevAttr(devs_, phyIdx_, "out_voltage_rf_bandwidth", "rf_bandwidth");
        }
        if (!rxBw_.valid()) {
            rxBw_ = findDevAttr(devs_, phyIdx_, "in_voltage_rf_bandwidth", "rf_bandwidth");
        }
        if (!rxBw_.valid()) {
            rxBw_ = findDevAttr(devs_, phyIdx_, "in_voltage0_rf_bandwidth", nullptr);
        }

        // 增益与 AGC 模式
        rxGain_ = findChanAttr(devs_, phyIdx_, "voltage0", 0, "in_voltage0_hardwaregain", "hardwaregain");
        if (!rxGain_.valid()) {
            rxGain_ = findChanAttr(devs_, phyIdx_, nullptr, -1, "in_voltage0_hardwaregain", "hardwaregain");
        }
        if (!rxGain_.valid()) {
            rxGain_ = findDevAttr(devs_, phyIdx_, "in_voltage0_hardwaregain", "hardwaregain");
        }
        gainMode_ = findChanAttr(devs_, phyIdx_, "voltage0", 0,
                                 "in_voltage0_gain_control_mode", "gain_control_mode");
        if (!gainMode_.valid()) {
            gainMode_ = findChanAttr(devs_, phyIdx_, nullptr, -1,
                                     "in_voltage0_gain_control_mode", "gain_control_mode");
        }
        if (!gainMode_.valid()) {
            gainMode_ = findDevAttr(devs_, phyIdx_, "in_voltage0_gain_control_mode", "gain_control_mode");
        }
        rfPort_ = findChanAttr(devs_, phyIdx_, "voltage0", 0,
                               "in_voltage0_rf_port_select", "rf_port_select");
        // SDR++ plutosdr_source 同款初始化：确保 RX LO 上电（其 filter_fir_en 写入
        // 在本固件内核上是只读通道属性，返回 -22；采样率走 61.44 MHz 整数分频，
        // 不依赖重配 FIR，故不写该项）
        rxLoPower_ = findChanAttr(devs_, phyIdx_, "altvoltage0", 1,
                                  "out_altvoltage0_powerdown", "powerdown");
        // 状态机：sleep 时驱动拒绝写采样率，失败路径会把它切回 fdd 重试
        ensm_ = findDevAttr(devs_, phyIdx_, "ensm_mode", "ensm_mode");

        // 数据流设备：voltage0 / voltage1 两个扫描通道（16 bit 小端有符号）
        const XmlDevice& rx = devs_[(size_t) rxIdx_];
        rxId_ = rx.id;
        for (int ci = 0; ci < (int) rx.channels.size(); ci++) {
            const XmlChannel& c = rx.channels[(size_t) ci];
            if (!c.scan || c.type != "input") { continue; }
            if (c.id == "voltage0" && rxW0Ord_ < 0) { rxW0Ord_ = ci; }
            if (c.id == "voltage1" && rxW1Ord_ < 0) { rxW1Ord_ = ci; }
        }
        if (rxW0Ord_ < 0 || rxW1Ord_ < 0) {
            LOGE("数据设备 %s 缺少 voltage0/voltage1 扫描通道", rxId_.c_str());
            return false;
        }
        const XmlChannel& c0 = rx.channels[(size_t) rxW0Ord_];
        const XmlChannel& c1 = rx.channels[(size_t) rxW1Ord_];
        const SampleFmt rf0 = parseScanFormat(c0.scanFormat);
        const SampleFmt rf1 = parseScanFormat(c1.scanFormat);
        if (!rf0.valid || !rf1.valid || rf0.realBits != rf1.realBits || rf0.shift != rf1.shift) {
            LOGE("不支持的样本格式: I='%s' Q='%s'（需要 le:S12/16>>0 或 le:S16/16>>0）",
                 c0.scanFormat.c_str(), c1.scanFormat.c_str());
            return false;
        }
        rxFmt_ = rf0;
        LOGI("RX 样本格式: I='%s' Q='%s'（%d bit → int8，右移 %d）",
             c0.scanFormat.c_str(), c1.scanFormat.c_str(), rxFmt_.realBits, rxFmt_.realBits - 8);

        // 掩码按通道在设备里的序号（与 iiod 的 get_channel_number 一致），不是 scan index
        const int nbCh = (int) rx.channels.size();
        maskWords_ = (nbCh + 31) / 32;
        if (maskWords_ <= 0 || maskWords_ > 8) {
            LOGE("异常通道数: %d", nbCh);
            return false;
        }
        std::vector<uint32_t> mask((size_t) maskWords_, 0);
        mask[(size_t) (rxW0Ord_ / 32)] |= (1u << (rxW0Ord_ % 32));
        mask[(size_t) (rxW1Ord_ / 32)] |= (1u << (rxW1Ord_ % 32));
        char word[16];
        maskHex_.clear();
        for (int w = maskWords_ - 1; w >= 0; w--) {
            snprintf(word, sizeof(word), "%08x", mask[(size_t) w]);
            maskHex_ += word;
        }

        LOGI("resolved: lo=%s/%s/%s sampling=%s/%s/%s bw=%s/%s/%s gain=%s/%s/%s mode=%s/%s/%s mask=%s (%d ch, scan %d/%d)",
             loFreq_.chanId.c_str(), loFreq_.name.c_str(), loFreq_.valid() ? "ok" : "MISSING",
             rxSampling_.chanId.empty() ? "-" : rxSampling_.chanId.c_str(), rxSampling_.name.c_str(),
             rxSampling_.valid() ? "ok" : "MISSING",
             rxBw_.chanId.empty() ? "-" : rxBw_.chanId.c_str(), rxBw_.name.c_str(),
             rxBw_.valid() ? "ok" : "MISSING",
             rxGain_.chanId.c_str(), rxGain_.name.c_str(), rxGain_.valid() ? "ok" : "MISSING",
             gainMode_.chanId.c_str(), gainMode_.name.c_str(), gainMode_.valid() ? "ok" : "MISSING",
             maskHex_.c_str(), nbCh, c0.scanIndex, c1.scanIndex);

        // ---------------------------------------------------------------- TX 设备与属性
        // TX 数据设备：cf-ad9361-dds-core-lpc（output voltage0/voltage1 扫描通道）
        txIdx_ = findDeviceByName(devs_, "cf-ad9361-dds-core-lpc", nullptr, nullptr);
        if (txIdx_ < 0) {
            for (int i = 0; i < (int) devs_.size(); i++) {
                bool has0 = false, has1 = false;
                for (const auto& c : devs_[(size_t) i].channels) {
                    if (c.type == "output" && c.scan) {
                        if (c.id == "voltage0") { has0 = true; }
                        if (c.id == "voltage1") { has1 = true; }
                    }
                }
                if (has0 && has1) { txIdx_ = i; break; }
            }
        }

        // TX_LO：altvoltage1 output frequency（out_altvoltage1_TX_LO_frequency）
        txLoFreq_ = findChanAttr(devs_, phyIdx_, "altvoltage1", 1,
                                 "out_altvoltage1_TX_LO_frequency", "frequency");
        if (!txLoFreq_.valid()) {
            txLoFreq_ = findChanAttr(devs_, phyIdx_, nullptr, 1,
                                     "out_altvoltage1_TX_LO_frequency", nullptr);
        }
        // TX 衰减：voltage0 output hardwaregain（0 最大输出，负值为衰减）
        txAtten_ = findChanAttr(devs_, phyIdx_, "voltage0", 1,
                                "out_voltage0_hardwaregain", "hardwaregain");
        if (!txAtten_.valid()) {
            txAtten_ = findChanAttr(devs_, phyIdx_, nullptr, 1,
                                    "out_voltage0_hardwaregain", "hardwaregain");
        }
        if (!txAtten_.valid()) {
            txAtten_ = findDevAttr(devs_, phyIdx_, "out_voltage0_hardwaregain", "hardwaregain");
        }
        // TX RF 带宽（out_voltage_rf_bandwidth，通道上短名 rf_bandwidth）
        txBw_ = findChanAttr(devs_, phyIdx_, "voltage0", 1, "out_voltage0_rf_bandwidth", "rf_bandwidth");
        if (!txBw_.valid()) {
            txBw_ = findChanAttr(devs_, phyIdx_, "voltage0", 1, "out_voltage_rf_bandwidth", "rf_bandwidth");
        }
        if (!txBw_.valid()) {
            txBw_ = findChanAttr(devs_, phyIdx_, nullptr, 1, "out_voltage_rf_bandwidth", "rf_bandwidth");
        }
        if (!txBw_.valid()) {
            txBw_ = findDevAttr(devs_, phyIdx_, "out_voltage_rf_bandwidth", "rf_bandwidth");
        }
        txPort_ = findChanAttr(devs_, phyIdx_, "voltage0", 1,
                               "out_voltage0_rf_port_select", "rf_port_select");
        if (!txPort_.valid()) {
            txPort_ = findChanAttr(devs_, phyIdx_, nullptr, 1,
                                   "out_voltage0_rf_port_select", "rf_port_select");
        }

        bool txStreamOk = false;
        if (txIdx_ >= 0) {
            const XmlDevice& tx = devs_[(size_t) txIdx_];
            txId_ = tx.id;
            for (int ci = 0; ci < (int) tx.channels.size(); ci++) {
                const XmlChannel& c = tx.channels[(size_t) ci];
                if (!c.scan || c.type != "output") { continue; }
                if (c.id == "voltage0" && txW0Ord_ < 0) { txW0Ord_ = ci; }
                if (c.id == "voltage1" && txW1Ord_ < 0) { txW1Ord_ = ci; }
            }
            if (txW0Ord_ >= 0 && txW1Ord_ >= 0) {
                const XmlChannel& t0 = tx.channels[(size_t) txW0Ord_];
                const XmlChannel& t1 = tx.channels[(size_t) txW1Ord_];
                const SampleFmt tf0 = parseScanFormat(t0.scanFormat);
                const SampleFmt tf1 = parseScanFormat(t1.scanFormat);
                const bool fmtOkTx = tf0.valid && tf1.valid
                                     && tf0.realBits == tf1.realBits && tf0.shift == tf1.shift;
                const int nbChTx = (int) tx.channels.size();
                txMaskWords_ = (nbChTx + 31) / 32;
                if (fmtOkTx && txMaskWords_ > 0 && txMaskWords_ <= 8) {
                    txFmt_ = tf0;
                    std::vector<uint32_t> tmask((size_t) txMaskWords_, 0);
                    tmask[(size_t) (txW0Ord_ / 32)] |= (1u << (txW0Ord_ % 32));
                    tmask[(size_t) (txW1Ord_ / 32)] |= (1u << (txW1Ord_ % 32));
                    char tword[16];
                    txMaskHex_.clear();
                    for (int w = txMaskWords_ - 1; w >= 0; w--) {
                        snprintf(tword, sizeof(tword), "%08x", tmask[(size_t) w]);
                        txMaskHex_ += tword;
                    }
                    txStreamOk = true;
                } else {
                    LOGE("TX 设备 %s 样本格式/通道数不支持（I='%s' Q='%s' ch=%d）",
                         txId_.c_str(), t0.scanFormat.c_str(), t1.scanFormat.c_str(), nbChTx);
                }
            } else {
                LOGE("TX 设备 %s 缺少 output voltage0/voltage1 扫描通道", txId_.c_str());
            }
        } else {
            LOGE("上下文里没有 TX 数据设备（cf-ad9361-dds-core-lpc）");
        }
        txReady_.store(txStreamOk && txLoFreq_.valid() && nbPipes_ >= kMaxPipes);
        LOGI("tx resolved: dev=%s(%d) lo=%s/%s/%s atten=%s/%s/%s bw=%s/%s/%s port=%s mask=%s ready=%d pipes=%d",
             txIdx_ >= 0 ? txId_.c_str() : "-", txIdx_,
             txLoFreq_.chanId.c_str(), txLoFreq_.name.c_str(), txLoFreq_.valid() ? "ok" : "MISSING",
             txAtten_.chanId.empty() ? "-" : txAtten_.chanId.c_str(), txAtten_.name.c_str(),
             txAtten_.valid() ? "ok" : "MISSING",
             txBw_.chanId.empty() ? "-" : txBw_.chanId.c_str(), txBw_.name.c_str(),
             txBw_.valid() ? "ok" : "MISSING",
             txPort_.name.empty() ? "-" : txPort_.name.c_str(),
             txMaskHex_.empty() ? "-" : txMaskHex_.c_str(),
             (int) txReady_.load(), nbPipes_);

        if (!loFreq_.valid() || !rxSampling_.valid()) {
            LOGE("缺少必要属性（RX_LO 或 sampling_frequency）");
            return false;
        }
        // 端口选择 / FIR / LO 使能与真实频率范围：SDR++ 写法 + libiio 客户端的
        // frequency_available 查询（stock AD9363 为 325–3800 MHz；改成 AD9364 才能
        // 覆盖 70–6000 MHz）。查询失败时按 AD9363 默认范围兜底，避免越界写入静默失败。
        loMinHz_ = 325'000'000LL;
        loMaxHz_ = 3'800'000'000LL;
        txLoMinHz_ = loMinHz_;
        txLoMaxHz_ = loMaxHz_;
        {
            std::lock_guard<std::mutex> lk(cmdMtx_);
            if (rfPort_.valid() && !writeAttrLocked(rfPort_, "A_BALANCED")) {
                LOGI("rf_port_select 写入失败（沿用设备当前端口）");
            }
            if (rxLoPower_.valid() && !writeAttrLocked(rxLoPower_, "0")) {
                LOGI("RX LO powerdown=0 写入失败（沿用设备当前状态）");
            }
            long long a = 0, b = 0;
            if (readFreqAvailLocked(loFreq_, "frequency_available", a, b) && b > a) {
                loMinHz_ = a;
                loMaxHz_ = b;
            } else {
                LOGI("frequency_available 读取失败，按 AD9363 默认范围 325–3800 MHz 兜底");
            }
            long long ta = 0, tb = 0;
            if (txLoFreq_.valid()
                && readFreqAvailLocked(txLoFreq_, "frequency_available", ta, tb)
                && tb > ta) {
                txLoMinHz_ = ta;
                txLoMaxHz_ = tb;
            } else {
                txLoMinHz_ = loMinHz_;
                txLoMaxHz_ = loMaxHz_;
            }
            LOGI("设备调谐范围: RX %lld–%lld Hz, TX %lld–%lld Hz",
                 loMinHz_, loMaxHz_, txLoMinHz_, txLoMaxHz_);
        }
        return true;
    }

    // ---------------------------------------------------------------- 状态

    libusb_device_handle* hdl_ = nullptr;
    int ifnum_ = -1;
    int nbPipes_ = 0;
    uint8_t epIn_[kMaxPipes] = {0, 0, 0};
    uint8_t epOut_[kMaxPipes] = {0, 0, 0};

    std::mutex ctrlMtx_;                // 串行化 vendor 控制请求（open/close pipe）
    std::mutex cmdMtx_;                 // 串行化 pipe 0 的「命令 + 响应」
    std::thread reader_;
    std::atomic<bool> running_{false};
    std::atomic<bool> faulted_{false};

    // ---- 发射（pipe 2，与 RX 的 pipe 1 并发）----
    std::mutex txMtx_;                  // 串行化 txStart/txStop
    std::thread txThread_;
    std::atomic<bool> txRunning_{false};
    std::atomic<bool> txPipeOpen_{false};
    TxPullFn txPull_ = nullptr;
    void* txPullCtx_ = nullptr;

    std::vector<XmlDevice> devs_;
    int phyIdx_ = -1;
    int rxIdx_ = -1;
    std::string rxId_;
    int rxW0Ord_ = -1;
    int rxW1Ord_ = -1;
    int maskWords_ = 0;
    std::string maskHex_;
    SampleFmt rxFmt_;

    int txIdx_ = -1;
    std::string txId_;
    int txW0Ord_ = -1;
    int txW1Ord_ = -1;
    int txMaskWords_ = 0;
    std::string txMaskHex_;
    SampleFmt txFmt_;
    std::atomic<bool> txReady_{false};

    AttrRef loFreq_, rxSampling_, rxBw_, rxGain_, gainMode_, rfPort_, ensm_;
    AttrRef rxLoPower_;
    AttrRef txLoFreq_, txAtten_, txBw_, txPort_;
    long long loMinHz_ = 325'000'000LL;
    long long loMaxHz_ = 3'800'000'000LL;
    long long txLoMinHz_ = 325'000'000LL;
    long long txLoMaxHz_ = 3'800'000'000LL;

    double rate_ = 2'000'000.0;
    double center_ = 100'000'000.0;
    int bw_ = 0;
    int gainDb_ = 40;
    bool gainAuto_ = true;
    long long lastLo_ = -1;
    int lastBw_ = -1;
    long long lastTxLo_ = -1;
    int lastTxAtten_ = -1;
    int lastTxBw_ = -1;
    bool txPortSet_ = false;
};

PlutoSdrSource g_instance;

}  // namespace

Source* createPlutoSdr() { return &g_instance; }

}  // namespace sdrsrc
