/**
 * SDR++ core 的 Android JNI 宿主。
 *
 * 设计约束（决定了本文件的写法）：
 *
 * 1. 不复用 core/backends/android —— 那是 NativeActivity + GL + ImGui 的渲染后端，
 *    与 Compose 界面冲突。这里走的是 server 模式那条无头路径：
 *    `SmGui::init(true)` 把 UI 原语切到"记录但不渲染"，GL 完全不初始化。
 *
 * 2. 不调用 core::sdrpp_main —— 它会在 `backend::init()` 处拉起 GL 并进入
 *    `renderLoop()` 死循环。这里手工复刻它的初始化序列，只保留 DSP 部分。
 *
 * 3. FFT 不自写 —— 复用 sigpath::iqFrontEnd，它内部已经做了窗函数、抽取和 dB 转换，
 *    通过 acquireFFTBuffer/releaseFFTBuffer 回调交出结果。我们只是换了个消费者。
 *
 * 4. 所有跨线程共享的只有一块 FFT 缓冲和一个原子就绪标志。调谐等控制命令
 *    直接写 core 的全局对象，不加锁（core 自身有保护），避免 JNI 往返开销。
 */
#include <jni.h>
#include <android/log.h>

#include <atomic>
#include <cstring>
#include <filesystem>
#include <mutex>
#include <string>
#include <vector>

#include <core.h>
#include <config.h>
#include <module.h>
#include <json.hpp>
#include <signal_path/signal_path.h>
#include <signal_path/iq_frontend.h>
#include <gui/smgui.h>
#include <gui/gui.h>
#include <utils/flog.h>

#define TAG "sdrhost"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

    // ---- FFT 通路 ----------------------------------------------------------
    // iqFrontEnd 每算完一帧就调用 acquire → 写入 → release。
    // buffer 必须是稳定的（不能每帧重新分配），因为 core 持有它的指针。
    std::mutex g_fftMutex;
    std::vector<float> g_fftBuffer;
    std::atomic<bool> g_fftReady{false};
    int g_fftSize = 1024;

    float* acquireFFT(void*) {
        return g_fftBuffer.data();
    }

    void releaseFFT(void*) {
        g_fftReady.store(true, std::memory_order_release);
    }

    // ---- 运行状态 ----------------------------------------------------------
    std::atomic<bool> g_initialized{false};
    std::atomic<bool> g_running{false};
    std::atomic<bool> g_started{false};

    std::string g_sourceName;
    std::string g_vfoName = "VFO-0";

    /**
     * 写模块自己的配置项。
     *
     * SDR++ 的模块参数不存在通用 setter——每个模块在自己的 config 里存状态，
     * 启动时读一次。所以改采样率/增益只能写 config，然后重新 selectSource 才生效。
     * 这与真实硬件"改采样率要重启数据流"的行为一致，不是缺陷。
     */
    void writeSourceConfig(const char* key, const json& value) {
        if (g_sourceName.empty()) { return; }
        core::configManager.acquire();
        core::configManager.conf["moduleInstances"][g_sourceName]["config"][key] = value;
        core::configManager.release(true);
    }

    // iqFrontEnd.init 要求一个输入流，但随后会被 sourceManager 的真实流替换。
    // 保留一个静态的哑流，避免传 nullptr 触发解引用。
    dsp::stream<dsp::complex_t> g_dummyStream;

    std::string jstringToStd(JNIEnv* env, jstring s) {
        if (s == nullptr) { return ""; }
        const char* c = env->GetStringUTFChars(s, nullptr);
        std::string out(c ? c : "");
        if (c) { env->ReleaseStringUTFChars(s, c); }
        return out;
    }

    /** 把 Android 私有目录下的模块全部加载进来。 */
    void loadModules(const std::string& modulesDir, bool sourcesOnly) {
        if (!std::filesystem::is_directory(modulesDir)) {
            LOGE("modules dir missing: %s", modulesDir.c_str());
            return;
        }
        for (const auto& entry : std::filesystem::directory_iterator(modulesDir)) {
            if (entry.path().extension() != SDRPP_MOD_EXTENTSION) { continue; }
            if (!entry.is_regular_file()) { continue; }
            std::string fn = entry.path().filename().string();
            if (sourcesOnly && fn.find("source") == std::string::npos) { continue; }
            std::string path = entry.path().string();
            LOGI("loading module %s", path.c_str());
            core::moduleManager.loadModule(path);
        }
    }
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_initialize(
        JNIEnv* env, jobject, jstring jroot, jstring jres) {

    if (g_initialized.load()) { return JNI_TRUE; }

    std::string root = jstringToStd(env, jroot);
    std::string res = jstringToStd(env, jres);
    LOGI("initialize root=%s res=%s", root.c_str(), res.c_str());

    // 最小配置。没有走 core::sdrpp_main 的 defConfig 流程，所以这里只填它后续
    // 真正会读的字段：目录、模块清单、当前 source。
    core::configManager.acquire();
    json& conf = core::configManager.conf;
    conf["root"] = root;
    conf["resourcesDirectory"] = res;
    conf["modulesDirectory"] = root + "/modules";
    conf["source"] = "";
    if (!conf.contains("modules")) { conf["modules"] = json::array(); }
    if (!conf.contains("moduleInstances")) { conf["moduleInstances"] = json::object(); }
    core::configManager.release(true);

    // 关键：server 模式，不创建 ImGui 上下文、不加载字体、不碰 GL
    SmGui::init(true);

    g_fftBuffer.assign(g_fftSize, -120.0f);
    g_initialized.store(true);
    LOGI("initialize done, fftSize=%d", g_fftSize);
    return JNI_TRUE;
}

JNIEXPORT jobjectArray JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_availableSources(JNIEnv* env, jobject) {
    std::vector<std::string> names;
    for (const auto& [name, mod] : core::moduleManager.modules) {
        names.push_back(name);
    }
    jclass strCls = env->FindClass("java/lang/String");
    jobjectArray arr = env->NewObjectArray((jsize)names.size(), strCls, nullptr);
    for (size_t i = 0; i < names.size(); i++) {
        env->SetObjectArrayElement(arr, (jsize)i, env->NewStringUTF(names[i].c_str()));
    }
    return arr;
}

JNIEXPORT jboolean JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setUsbDevice(
        JNIEnv*, jobject, jint fd, jint vid, jint pid) {
    // libusb_wrap_sys_device 需要的 fd 由 Kotlin 侧 UsbManager 拿到。
    // 具体注入点在 android_backend::getDeviceFD，见 docs/DEVICE_INTEGRATION.md
    // 的「USB 句柄传递」一节——这一步还没接完，所以先如实返回失败，
    // 避免上层误以为设备已就绪。
    LOGI("setUsbDevice fd=%d vid=%04x pid=%04x (not wired yet)", fd, vid, pid);
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_selectSource(
        JNIEnv* env, jobject, jstring jmodule) {
    std::string mod = jstringToStd(env, jmodule);
    if (core::moduleManager.modules.find(mod) == core::moduleManager.modules.end()) {
        LOGE("module not loaded: %s", mod.c_str());
        return JNI_FALSE;
    }
    // 一个模块只允许一个实例，实例名直接用模块名，避免与配置里的实例冲突
    if (core::moduleManager.instances.find(mod) == core::moduleManager.instances.end()) {
        if (core::moduleManager.createInstance(mod, mod) != 0) {
            LOGE("createInstance failed: %s", mod.c_str());
            return JNI_FALSE;
        }
        core::moduleManager.doPostInitAll();
    }
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_start(JNIEnv*, jobject) {
    if (!g_initialized.load()) { return JNI_FALSE; }
    if (g_started.exchange(true)) { return JNI_TRUE; }   // 幂等

    // 1. 拉起 FFT 前端（headless 消费者）
    sigpath::iqFrontEnd.init(
            &g_dummyStream, 2'400'000.0, true, 1, false,
            g_fftSize, 20.0, IQFrontEnd::FFTWindow::NUTTALL,
            acquireFFT, releaseFFT, nullptr);
    sigpath::iqFrontEnd.start();

    // 2. 启动当前 source。selectSource 内部会回调 core::setInputSampleRate，
    //    该函数在 SDRPP_HEADLESS 构建下已跳过全部 GUI 调用。
    auto names = sigpath::sourceManager.getSourceNames();
    if (names.empty()) {
        LOGE("no source installed");
        g_started.store(false);
        return JNI_FALSE;
    }
    g_sourceName = names[0];
    sigpath::sourceManager.selectSource(g_sourceName);

    // 3. 建一个 VFO。没有 VFO 时 iqFrontEnd 只出频谱不出音频，
    //    解调的后续接线见 docs/DEVICE_INTEGRATION.md（需要 P3 的 SmGui 收敛）。
    sigpath::vfoManager.createVFO(
            g_vfoName, 0, 0.0, 12'500.0, 2'400'000.0, 100.0, 500'000.0, false);

    g_running.store(true);
    LOGI("stream started, source=%s", g_sourceName.c_str());
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_stop(JNIEnv*, jobject) {
    if (!g_running.exchange(false)) { return; }
    sigpath::iqFrontEnd.stop();
    g_started.store(false);
    LOGI("stream stopped");
}

JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setCenterFrequency(JNIEnv*, jobject, jlong hz) {
    // tune() 是 SourceManager 上真正存在的接口，直接下发到模块的 tuneHandler
    sigpath::sourceManager.tune((double)hz);
}

JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setVfoOffset(JNIEnv*, jobject, jlong hz) {
    // 注意：setOffset 的第一个参数是 VFO 名字（std::string），不是索引。
    // 名字写错不会崩溃，只会静默不动——所以这里先判空。
    if (g_vfoName.empty()) { return; }
    sigpath::vfoManager.setOffset(g_vfoName, (double)hz);
}

JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setSampleRate(JNIEnv*, jobject, jint hz) {
    writeSourceConfig("sampleRate", (int)hz);
    // 立即重启数据流让新采样率生效，否则要等下次手动重连
    if (g_running.load() && !g_sourceName.empty()) {
        sigpath::sourceManager.stop();
        sigpath::sourceManager.selectSource(g_sourceName);
    }
}

JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setGain(JNIEnv*, jobject, jint db) {
    // 增益名各模块不同（"LNA"/"VGA"/"RF"），通用写法是写 config 里的 gain
    writeSourceConfig("gain", (double)db);
}

JNIEXPORT void JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_setDemodulation(
        JNIEnv* env, jobject, jstring jmode, jint bw) {
    // VFOManager 没有 setDemodulator：解调链是 VFO 内部由 GUI 面板装配的。
    // headless 下只能设置带宽（这个接口存在），模式切换要等 P3 把模块 UI 收敛到
    // SmGui 之后，通过参数 diff 下发给模块。
    std::string mode = jstringToStd(env, jmode);
    if (!g_vfoName.empty()) {
        sigpath::vfoManager.setBandwidth(g_vfoName, (double)bw, false);
    }
    LOGI("demod requested: %s @ %d Hz (mode switch pending P3)", mode.c_str(), bw);
}

JNIEXPORT jint JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_readFft(
        JNIEnv* env, jobject, jfloatArray out) {
    if (!g_fftReady.load(std::memory_order_acquire)) { return 0; }
    jsize len = env->GetArrayLength(out);
    int n = (int)std::min<jsize>(len, (jsize)g_fftBuffer.size());
    {
        std::lock_guard<std::mutex> lk(g_fftMutex);
        env->SetFloatArrayRegion(out, 0, n, g_fftBuffer.data());
        g_fftReady.store(false, std::memory_order_release);
    }
    return n;
}

JNIEXPORT jstring JNICALL
Java_org_sdrpp_nativeapp_core_SdrNative_statusJson(JNIEnv* env, jobject) {
    json st;
    st["running"] = g_running.load();
    st["fftSize"] = g_fftSize;
    st["sources"] = core::moduleManager.modules.size();
    st["instances"] = core::moduleManager.instances.size();
    std::string s = st.dump();
    return env->NewStringUTF(s.c_str());
}

}  // extern "C"
