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
 * 样本格式：cf-ad9361-lpc 的 voltage0（I）/ voltage1（Q）是 16 bit 小端有符号
 * （le:S16/16>>0），每样本 4 字节；取高 8 位降成 int8 交错 IQ 喂给引擎。
 *
 * 仅接收：Pluto 的发射链路（cf-ad9361-dds-core-lpc、TX LO 与衰减）未接入，
 * canTx() 恒为 false，界面隐藏一切发射入口。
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

/** 每块样本数：32768 帧 × 4 B = 128 KB，与内核 IIO 缓冲长度一致。 */
constexpr int kSamplesPerBlock = 32768;
constexpr int kBytesPerFrame = 4;

/** 单次 bulk 传输的超时（毫秒）。读线程靠它周期性检查 running_，停流最多等这么久。 */
constexpr unsigned kBulkTimeoutMs = 200;

/** 控制命令（pipe 0）的整包超时预算。 */
constexpr int kCtrlBudgetMs = 1500;

std::string iioErrText(int code) {
    char buf[64];
    snprintf(buf, sizeof(buf), "%d (%s)", code, code < 0 ? strerror(-code) : "ok");
    return buf;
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
    bool canTx() const override { return false; }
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
        LOGI("pluto opened: phy=%s rx=%s, rate=%.0f center=%.0f gain=%d auto=%d",
             devs_[phyIdx_].id.c_str(), devs_[rxIdx_].id.c_str(), rate_, center_,
             gainDb_, gainAuto_ ? 1 : 0);
        return true;
    }

    void close() override {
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
        center_ = hz;
        const long long f = llround(hz);
        if (f <= 0) { return; }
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
            } else if (!writeAttrLocked(rxSampling_, std::to_string(llround(r)))) {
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
        uint8_t eps[4] = {0, 0, 0, 0};
        int epCount = 0;

        auto tryInterface = [&](const libusb_interface_descriptor& d, bool requireName) -> bool {
            if (d.bNumEndpoints < 2 || (d.bNumEndpoints % 2) != 0) { return false; }
            if (requireName) {
                if (!d.iInterface) { return false; }
                char nm[64] = {0};
                const int len = libusb_get_string_descriptor_ascii(
                        h, d.iInterface, (unsigned char*) nm, sizeof(nm));
                if (len < 0 || strcmp(nm, "IIO") != 0) { return false; }
            } else {
                if (d.bInterfaceClass != LIBUSB_CLASS_VENDOR_SPEC) { return false; }
            }
            const int pairs = std::min(d.bNumEndpoints / 2, 2);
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
            epCount = 4;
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
            LOGE("未找到 IIO 接口（需要含两对 bulk in/out 的厂商自定义接口）");
            return false;
        }

        ifnum_ = chosenIf;
        epIn0_ = eps[0];
        epOut0_ = eps[1];
        epIn1_ = eps[2];
        epOut1_ = eps[3];
        (void) epCount;

        if (libusb_kernel_driver_active(h, ifnum_) == 1) {
            (void) libusb_detach_kernel_driver(h, ifnum_);
        }
        (void) libusb_set_auto_detach_kernel_driver(h, 1);
        r = libusb_claim_interface(h, ifnum_);
        if (r != LIBUSB_SUCCESS) {
            LOGE("claim_interface(%d) failed: %d (%s)", ifnum_, r, libusb_error_name(r));
            return false;
        }
        LOGI("interface %d claimed: pipe0 in=0x%02x out=0x%02x, pipe1 in=0x%02x out=0x%02x",
             ifnum_, epIn0_, epOut0_, epIn1_, epOut1_);
        return true;
    }

    /** 厂商控制请求：bRequest 0=RESET_PIPES / 1=OPEN_PIPE / 2=CLOSE_PIPE。 */
    int vendorCtrl(uint8_t req, uint16_t wValue) {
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

    /** 读一段整数响应行（十进制，可带负号）。abortable=true 时随 running_ 退出。 */
    bool readInt(const Pipe& p, int& out, bool abortable, int budgetMs) {
        const auto deadline = std::chrono::steady_clock::now()
                              + std::chrono::milliseconds(budgetMs);
        for (;;) {
            if (abortable) {
                if (!running_.load()) { return false; }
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

    /** 精确读 len 字节；超时但已有部分数据时累加后继续。 */
    bool readExact(const Pipe& p, void* dst, size_t len, bool abortable, int budgetMs) {
        uint8_t* d = (uint8_t*) dst;
        size_t got = 0;
        const auto deadline = std::chrono::steady_clock::now()
                              + std::chrono::milliseconds(budgetMs);
        while (got < len) {
            if (abortable) {
                if (!running_.load()) { return false; }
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

    Pipe ctrlPipe() const { return Pipe{epIn0_, epOut0_}; }
    Pipe dataPipe() const { return Pipe{epIn1_, epOut1_}; }

    // ---------------------------------------------------------------- IIOD 命令

    /** 取上下文 XML：PRINT → "<长度>\n" + XML + "\n"。调用时未持有 cmdMtx_。 */
    bool fetchXml(std::string& xml) {
        std::lock_guard<std::mutex> lk(cmdMtx_);
        if (!hdl_) { return false; }
        const Pipe p = ctrlPipe();
        const char* cmd = "PRINT\r\n";
        if (!bulkOut(p, cmd, strlen(cmd), kCtrlBudgetMs)) { return false; }
        int len = 0;
        if (!readInt(p, len, false, kCtrlBudgetMs)) { return false; }
        if (len <= 0) {
            LOGE("PRINT 返回长度异常: %d", len);
            return false;
        }
        xml.resize((size_t) len + 1);
        if (!readExact(p, &xml[0], (size_t) len + 1, false, 6000)) { return false; }
        xml.resize((size_t) len);   // 去掉末尾 '\n'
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
        if (!readInt(p, resp, false, kCtrlBudgetMs)) { return false; }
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
        if (!readInt(p, len, false, kCtrlBudgetMs)) { return false; }
        if (len < 0) { return false; }
        out.resize((size_t) len + 1);
        if (!readExact(p, &out[0], (size_t) len + 1, false, kCtrlBudgetMs)) { return false; }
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
            if (!readInt(p, resp, false, kCtrlBudgetMs)) {
                closePipe(1);
                return false;
            }
            if (resp == 0) {
                // 设备侧读超时：没样本时 READBUF 不太久地返回 0，读线程好及时察觉停流
                const char* to = "TIMEOUT 1000\r\n";
                if (bulkOut(p, to, strlen(to), kCtrlBudgetMs)) {
                    int r2 = -1000;
                    if (readInt(p, r2, false, kCtrlBudgetMs) && r2 != 0) {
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
            if (!readInt(p, n, /*abortable=*/true, 0)) {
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
                if (!readExact(p, mbuf, maskBytes, true, 0)) {
                    return running_.load() ? -1 : -2;
                }
                gotMask = true;
            }
            if (n > len - got) { n = len - got; }   // 防御：不应超过请求长度
            if (n <= 0) { break; }
            if (!readExact(p, dst + got, (size_t) n, true, 0)) {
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
            // 16 bit 小端有符号 I,Q → 取高 8 位成 int8 交错 IQ
            const uint8_t* s = raw.data();
            int8_t* o = iq.data();
            for (int k = 0; k < frames; k++, s += 4) {
                const int16_t iv = (int16_t) (uint16_t) (s[0] | ((uint16_t) s[1] << 8));
                const int16_t qv = (int16_t) (uint16_t) (s[2] | ((uint16_t) s[3] << 8));
                o[k * 2] = (int8_t) (iv >> 8);
                o[k * 2 + 1] = (int8_t) (qv >> 8);
            }
            sdr::Engine::get().onIq(iq.data(), frames);
        }
        LOGI("reader thread exit (faulted=%d)", (int) faulted_.load());
    }

    // ---------------------------------------------------------------- 上下文解析

    void resetRefs() {
        loFreq_ = {}; rxSampling_ = {}; rxBw_ = {}; rxGain_ = {}; gainMode_ = {}; rfPort_ = {};
        phyIdx_ = -1; rxIdx_ = -1; rxId_.clear();
        rxW0Ord_ = -1; rxW1Ord_ = -1;
        maskWords_ = 0; maskHex_.clear();
        lastLo_ = -1; lastBw_ = -1;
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
        const bool fmtOk = (c0.scanFormat.find("S16") != std::string::npos
                            || c0.scanFormat.find("s16") != std::string::npos)
                           && (c1.scanFormat.find("S16") != std::string::npos
                               || c1.scanFormat.find("s16") != std::string::npos);
        if (!fmtOk) {
            LOGE("不支持的样本格式: I='%s' Q='%s'（需要 16 bit 有符号小端）",
                 c0.scanFormat.c_str(), c1.scanFormat.c_str());
            return false;
        }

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

        if (!loFreq_.valid() || !rxSampling_.valid()) {
            LOGE("缺少必要属性（RX_LO 或 sampling_frequency）");
            return false;
        }
        // 端口选择：默认已是 A_BALANCED；显式写一次，失败不影响接收
        if (rfPort_.valid()) {
            std::lock_guard<std::mutex> lk(cmdMtx_);
            if (!writeAttrLocked(rfPort_, "A_BALANCED")) {
                LOGI("rf_port_select 写入失败（沿用设备当前端口）");
            }
        }
        return true;
    }

    // ---------------------------------------------------------------- 状态

    libusb_device_handle* hdl_ = nullptr;
    int ifnum_ = -1;
    uint8_t epIn0_ = 0, epOut0_ = 0, epIn1_ = 0, epOut1_ = 0;

    std::mutex cmdMtx_;                 // 串行化 pipe 0 的「命令 + 响应」
    std::thread reader_;
    std::atomic<bool> running_{false};
    std::atomic<bool> faulted_{false};

    std::vector<XmlDevice> devs_;
    int phyIdx_ = -1;
    int rxIdx_ = -1;
    std::string rxId_;
    int rxW0Ord_ = -1;
    int rxW1Ord_ = -1;
    int maskWords_ = 0;
    std::string maskHex_;

    AttrRef loFreq_, rxSampling_, rxBw_, rxGain_, gainMode_, rfPort_;

    double rate_ = 2'000'000.0;
    double center_ = 100'000'000.0;
    int bw_ = 0;
    int gainDb_ = 40;
    bool gainAuto_ = true;
    long long lastLo_ = -1;
    int lastBw_ = -1;
};

PlutoSdrSource g_instance;

}  // namespace

Source* createPlutoSdr() { return &g_instance; }

}  // namespace sdrsrc
