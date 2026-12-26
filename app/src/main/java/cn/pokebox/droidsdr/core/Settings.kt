package cn.pokebox.droidsdr.core

import android.content.Context

/**
 * 设置持久化。
 *
 * 用 SharedPreferences 而不是自己写 JSON：这是 Android 原生组件的标准做法，
 * 原子写入、App 升级不丢、也不用处理文件损坏。
 *
 * 存的是"下次启动还要用"的东西：设备参数、上次听的频率、显示参数、书签。
 * **不存运行期状态**（连接与否、录制与否）——那属于用户每次的显式操作。
 */
class Settings(context: Context) {

    private val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var lastFreqHz: Long
        get() = sp.getLong("lastFreqHz", 100_000_000L)
        set(v) = sp.edit().putLong("lastFreqHz", v).apply()

    var sampleRate: Int
        get() = sp.getInt("sampleRate", 2_000_000)
        set(v) = sp.edit().putInt("sampleRate", v).apply()

    /**
     * 上次用的信号源。
     *
     * 存的是 id 而不是序号：枚举加成员时序号会变，存序号会让"上次用的 RSP1"
     * 变成别的源。连不上时也会照着它显示参数面板（用户可能只是还没插设备）。
     */
    var sourceKind: SourceKind
        get() = SourceKind.fromId(sp.getString("sourceKind", "").orEmpty()) ?: SourceKind.HACKRF
        set(v) = sp.edit().putString("sourceKind", v.id).apply()

    /** RSP1 基带增益（0–59 dB）。 */
    var rsp1BasebandGain: Int
        get() = sp.getInt("rsp1BbGain", 43).coerceIn(0, 59)
        set(v) = sp.edit().putInt("rsp1BbGain", v.coerceIn(0, 59)).apply()

    var rsp1LnaReduced: Boolean
        get() = sp.getBoolean("rsp1LnaRed", false)
        set(v) = sp.edit().putBoolean("rsp1LnaRed", v).apply()

    var rsp1MixerReduced: Boolean
        get() = sp.getBoolean("rsp1MixRed", false)
        set(v) = sp.edit().putBoolean("rsp1MixRed", v).apply()

    /** RTL-SDR tuner 增益（0.1 dB）。 */
    var rtlTunerGainTenthDb: Int
        get() = sp.getInt("rtlGain", 280)
        set(v) = sp.edit().putInt("rtlGain", v).apply()

    var rtlGainAuto: Boolean
        get() = sp.getBoolean("rtlGainAuto", true)
        set(v) = sp.edit().putBoolean("rtlGainAuto", v).apply()

    /** PlutoSDR 手动硬件增益（dB，-10–71）。 */
    var plutoGainDb: Int
        get() = sp.getInt("plutoGainDb", 40).coerceIn(-10, 71)
        set(v) = sp.edit().putInt("plutoGainDb", v.coerceIn(-10, 71)).apply()

    /** PlutoSDR 自动增益（slow_attack）。 */
    var plutoGainAuto: Boolean
        get() = sp.getBoolean("plutoGainAuto", true)
        set(v) = sp.edit().putBoolean("plutoGainAuto", v).apply()

    var lnaGain: Int
        get() = sp.getInt("lnaGain", 24)
        set(v) = sp.edit().putInt("lnaGain", v).apply()

    var vgaGain: Int
        get() = sp.getInt("vgaGain", 20)
        set(v) = sp.edit().putInt("vgaGain", v).apply()

    var ampEnabled: Boolean
        get() = sp.getBoolean("ampEnabled", false)
        set(v) = sp.edit().putBoolean("ampEnabled", v).apply()

    var biasTee: Boolean
        get() = sp.getBoolean("biasTee", false)
        set(v) = sp.edit().putBoolean("biasTee", v).apply()

    /** 模拟基带滤波器带宽（Hz），0 = Auto。 */
    var basebandBwHz: Int
        get() = sp.getInt("basebandBw", 0)
        set(v) = sp.edit().putInt("basebandBw", v).apply()

    /** 抽取比（1/2/4/8/16/32/64）。 */
    var decimation: Int
        get() = sp.getInt("decimation", 1)
        set(v) = sp.edit().putInt("decimation", v.coerceIn(1, 64)).apply()

    /** IQ 校正（直流抑制）。 */
    var iqCorrection: Boolean
        get() = sp.getBoolean("iqCorrection", false)
        set(v) = sp.edit().putBoolean("iqCorrection", v).apply()

    /**
     * ADS-B 本振偏移（Hz）：0 = 居中，±[SourceKind.ADSB_LO_OFFSET_HZ] = 挪开 500 kHz。
     * 存储值只认这三档，其余一律回落居中。
     */
    var adsbLoOffsetHz: Int
        get() = sp.getInt("adsbLoOffsetHz", 0).let {
            if (it == SourceKind.ADSB_LO_OFFSET_HZ || it == -SourceKind.ADSB_LO_OFFSET_HZ) it else 0
        }
        set(v) = sp.edit().putInt("adsbLoOffsetHz", v).apply()

    var fftSize: Int
        // 默认 65536：4096 在 2 MS/s 下是 488 Hz/bin，窄带载波只有一两个像素宽。
        // 已保存过配置的用户保留自己的选择，不会被静默改掉。
        get() = sp.getInt("fftSize", 65536)
        set(v) = sp.edit().putInt("fftSize", v).apply()

    var fftRate: Int
        get() = sp.getInt("fftRate", 20)
        set(v) = sp.edit().putInt("fftRate", v).apply()

    /** FFT 窗（0=矩形 1=Blackman 2=Nuttall，默认 Nuttall）。 */
    var fftWindow: Int
        get() = sp.getInt("fftWindow", FftWindow.NUTTALL.id)
        set(v) = sp.edit().putInt("fftWindow", v).apply()

    var fftHold: Boolean
        get() = sp.getBoolean("fftHold", false)
        set(v) = sp.edit().putBoolean("fftHold", v).apply()

    var fftHoldSpeed: Int
        get() = sp.getInt("fftHoldSpeed", 60)
        set(v) = sp.edit().putInt("fftHoldSpeed", v.coerceIn(1, 1000)).apply()

    var fftSmoothing: Boolean
        get() = sp.getBoolean("fftSmoothing", false)
        set(v) = sp.edit().putBoolean("fftSmoothing", v).apply()

    var fftSmoothingSpeed: Int
        get() = sp.getInt("fftSmoothingSpeed", 100)
        set(v) = sp.edit().putInt("fftSmoothingSpeed", v.coerceIn(1, 1000)).apply()

    /** 手动量程上下限（dBFS）。 */
    var displayMaxDb: Float
        get() = sp.getFloat("displayMaxDb", 0f)
        set(v) = sp.edit().putFloat("displayMaxDb", v).apply()

    var displayMinDb: Float
        get() = sp.getFloat("displayMinDb", -120f)
        set(v) = sp.edit().putFloat("displayMinDb", v).apply()

    // ---- 扫描器 ----
    var scanStartHz: Long
        get() = sp.getLong("scanStart", 0L)
        set(v) = sp.edit().putLong("scanStart", v).apply()

    var scanEndHz: Long
        get() = sp.getLong("scanEnd", 0L)
        set(v) = sp.edit().putLong("scanEnd", v).apply()

    var scanStepHz: Long
        get() = sp.getLong("scanStep", 25_000L)
        set(v) = sp.edit().putLong("scanStep", v).apply()

    var scanPassband: Int
        get() = sp.getInt("scanPassband", 50)
        set(v) = sp.edit().putInt("scanPassband", v).apply()

    var scanTuningMs: Int
        get() = sp.getInt("scanTuning", 200)
        set(v) = sp.edit().putInt("scanTuning", v).apply()

    var scanLingerMs: Int
        get() = sp.getInt("scanLinger", 2_000)
        set(v) = sp.edit().putInt("scanLinger", v).apply()

    var scanLevelDb: Float
        get() = sp.getFloat("scanLevel", -30f)
        set(v) = sp.edit().putFloat("scanLevel", v).apply()

    /** 通道音频录制：单声道 / 忽略静音。 */
    var channelRecMono: Boolean
        get() = sp.getBoolean("chRecMono", false)
        set(v) = sp.edit().putBoolean("chRecMono", v).apply()

    var channelRecSkipSilence: Boolean
        get() = sp.getBoolean("chRecSkipSilence", false)
        set(v) = sp.edit().putBoolean("chRecSkipSilence", v).apply()

    /** 调谐偏移（Hz）：硬件实际频率 = 显示频率 + offset。 */
    var tuningOffsetHz: Long
        get() = sp.getLong("tuningOffset", 0L)
        set(v) = sp.edit().putLong("tuningOffset", v).apply()

    /** 瀑布时间刻度开关。 */
    var waterfallTimeAxis: Boolean
        get() = sp.getBoolean("wfTimeAxis", true)
        set(v) = sp.edit().putBoolean("wfTimeAxis", v).apply()

    /** 频率刻度单位：0=自动 1=Hz 2=kHz 3=MHz。 */
    var freqUnit: Int
        get() = sp.getInt("freqUnit", 0)
        set(v) = sp.edit().putInt("freqUnit", v).apply()

    /** 书签叠加位置：0=关 1=顶部 2=底部。 */
    var bookmarkMode: Int
        get() = sp.getInt("bookmarkMode", 1)
        set(v) = sp.edit().putInt("bookmarkMode", v).apply()

    var autoRange: Boolean
        get() = sp.getBoolean("autoRange", true)
        set(v) = sp.edit().putBoolean("autoRange", v).apply()

    var rangeDb: Float
        get() = sp.getFloat("rangeDb", 80f)
        set(v) = sp.edit().putFloat("rangeDb", v).apply()

    /** 上次用过的调谐粒度，新开的 VFO 继承它。 */
    var lastStepHz: Long
        get() = sp.getLong("lastStepHz", 1_000L)
        set(v) = sp.edit().putLong("lastStepHz", v).apply()

    /** 上次用过的射频静噪门限，新开的 VFO 继承。 */
    var lastRfSquelchDb: Float
        get() = sp.getFloat("lastRfSquelchDb", -100f)
        set(v) = sp.edit().putFloat("lastRfSquelchDb", v).apply()

    // ---- 发射（IQ 回放 + 对讲）----
    // 增益是跟着天线/距离调的，每次重开都要重新找一遍太麻烦，存下来

    var txVgaGainDb: Int
        get() = sp.getInt("txVgaGain", 20)
        set(v) = sp.edit().putInt("txVgaGain", v.coerceIn(0, 47)).apply()

    var txAmp: Boolean
        get() = sp.getBoolean("txAmp", false)
        set(v) = sp.edit().putBoolean("txAmp", v).apply()

    /** PlutoSDR 发射衰减幅度（0–89 dB，0 为最大输出）。 */
    var txPlutoAttenDb: Int
        get() = sp.getInt("txPlutoAtten", 10).coerceIn(0, 89)
        set(v) = sp.edit().putInt("txPlutoAtten", v.coerceIn(0, 89)).apply()

    /** 发射音量（AGC 目标电平，0~100）。 */
    var txLevelPercent: Int
        get() = sp.getInt("txLevel", 85)
        set(v) = sp.edit().putInt("txLevel", v.coerceIn(5, 100)).apply()

    /** 对讲发射频率微调（Hz）。 */
    var txFreqTrimHz: Int
        get() = sp.getInt("txFreqTrim", 0)
        set(v) = sp.edit().putInt("txFreqTrim", v.coerceIn(-15_000, 15_000)).apply()

    /** NFM 频偏（Hz）：12.5k 信道 2500、20k 4000、25k 5000。 */
    var txNfmDevHz: Int
        get() = sp.getInt("txNfmDev", 2_500)
        set(v) = sp.edit().putInt("txNfmDev", v.coerceIn(1_000, 7_500)).apply()

    /** CTCSS 亚音下标（0 = 关闭）。对讲机开了亚音就必须发。 */
    var txCtcssIdx: Int
        get() = sp.getInt("txCtcss", 0)
        set(v) = sp.edit().putInt("txCtcss", v.coerceIn(0, 39)).apply()

    /**
     * 无线电发射总开关。**默认关**：没打开时所有发射入口都不出现在界面上。
     *
     * 打开必须先读一遍安全须知（见 TxConsentDialog）；关掉会立刻停掉正在进行的
     * PTT / SSTV 发射，而不是等它们自然结束。
     */
    var txEnabled: Boolean
        get() = sp.getBoolean("txEnabled", false)
        set(v) = sp.edit().putBoolean("txEnabled", v).apply()

    var autoBandPlan: Boolean
        get() = sp.getBoolean("autoBandPlan", true)
        set(v) = sp.edit().putBoolean("autoBandPlan", v).apply()

    /** 显示单位：false = 公制，true = 英制（见 [Units]）。国内默认公制。 */
    var imperialUnits: Boolean
        get() = sp.getBoolean("imperialUnits", false)
        set(v) = sp.edit().putBoolean("imperialUnits", v).apply()

    /** 调谐模式。默认 Normal。 */
    var tuningMode: TuningMode
        get() = if (sp.getString("tuningMode", "normal") == "center") TuningMode.CENTER else TuningMode.NORMAL
        set(v) = sp.edit().putString("tuningMode", if (v == TuningMode.CENTER) "center" else "normal").apply()

    /**
     * 网页控制开关。
     *
     * 与卫星联动不同，这一项**持久化**：把它当服务器用时，不希望每次开机都去点一次。
     * 端口固定 8090，未连接设备也能访问（服务本身不依赖 SDR 流）。
     */
    var webServerEnabled: Boolean
        get() = sp.getBoolean("webServerEnabled", false)
        set(v) = sp.edit().putBoolean("webServerEnabled", v).apply()

    /**
     * 网页控制的登录凭据。用户名与密码**同时非空**才启用鉴权；任一为空则免认证。
     *
     * 明文存在 SharedPreferences 里：这是局域网内的接收机控制口令，不是账号体系，
     * 加密存储的收益（要做成 EncryptedSharedPreferences + 迁移）与它不匹配。
     */
    var webAuthUser: String
        get() = sp.getString("webAuthUser", "").orEmpty()
        set(v) = sp.edit().putString("webAuthUser", v).apply()

    var webAuthPass: String
        get() = sp.getString("webAuthPass", "").orEmpty()
        set(v) = sp.edit().putString("webAuthPass", v).apply()

    /**
     * 上次选中的设备（`vendorId:productId@节点名`）。
     *
     * 插着多台时用它把选择钉住：重启后设备枚举回来的顺序不一定稳定，
     * 不记住的话网页与 App 的下拉会指到"第一台"，而不是用户实际在用的那台。
     */
    var lastDeviceKey: String
        get() = sp.getString("lastDeviceKey", "").orEmpty()
        set(v) = sp.edit().putString("lastDeviceKey", v).apply()

    /**
     * 自定义网页前端所在的文件夹（SAF 树 URI）。
     *
     * 非空时网页服务优先从这个目录读 `index.html`，方便用户直接改页面；
     * 空串表示用内置页面。
     */
    var webUiTreeUri: String
        get() = sp.getString("webUiTreeUri", "").orEmpty()
        set(v) = sp.edit().putString("webUiTreeUri", v).apply()

    /** 自定义前端目录的显示名，仅用于界面提示。 */
    var webUiTreeLabel: String
        get() = sp.getString("webUiTreeLabel", "").orEmpty()
        set(v) = sp.edit().putString("webUiTreeLabel", v).apply()

    /** 录音保存目录（SAF 树 URI）。空串表示用 app 私有目录。 */
    var recordTreeUri: String
        get() = sp.getString("recordTreeUri", "").orEmpty()
        set(v) = sp.edit().putString("recordTreeUri", v).apply()

    var recordTreeLabel: String
        get() = sp.getString("recordTreeLabel", "").orEmpty()
        set(v) = sp.edit().putString("recordTreeLabel", v).apply()

    // ---- SSTV ----
    // 有没有 SDR 决定走哪条通路，属于"这台设备上怎么用"的设定，不是运行期状态

    /** 接收源：SDR 通道 / 手机麦克风。 */
    var sstvRxRoute: cn.pokebox.droidsdr.core.sstv.SstvRoute
        get() = if (sp.getBoolean("sstvRxSound", false)) {
            cn.pokebox.droidsdr.core.sstv.SstvRoute.SOUND
        } else {
            cn.pokebox.droidsdr.core.sstv.SstvRoute.SDR
        }
        set(v) = sp.edit().putBoolean(
            "sstvRxSound",
            v == cn.pokebox.droidsdr.core.sstv.SstvRoute.SOUND
        ).apply()

    /** 发射目标：SDR 电台 / 手机扬声器。 */
    var sstvTxRoute: cn.pokebox.droidsdr.core.sstv.SstvRoute
        get() = if (sp.getBoolean("sstvTxSound", false)) {
            cn.pokebox.droidsdr.core.sstv.SstvRoute.SOUND
        } else {
            cn.pokebox.droidsdr.core.sstv.SstvRoute.SDR
        }
        set(v) = sp.edit().putBoolean(
            "sstvTxSound",
            v == cn.pokebox.droidsdr.core.sstv.SstvRoute.SOUND
        ).apply()

    /** 麦克风走"原始音源"（UNPROCESSED，绕开系统降噪；增益通常更低）。 */
    var sstvRawMic: Boolean
        get() = sp.getBoolean("sstvRawMic", false)
        set(v) = sp.edit().putBoolean("sstvRawMic", v).apply()

    /** 声卡自环测试（扬声器发、麦克风收同时开）。 */
    var sstvLoopback: Boolean
        get() = sp.getBoolean("sstvLoopback", false)
        set(v) = sp.edit().putBoolean("sstvLoopback", v).apply()

    /** 扬声器发射音量（0.2~1.0）。对讲机 MIC 灵敏度差别很大，值得记住。 */
    var sstvSpkGain: Float
        get() = sp.getFloat("sstvSpkGain", 0.9f).coerceIn(0.2f, 1f)
        set(v) = sp.edit().putFloat("sstvSpkGain", v.coerceIn(0.2f, 1f)).apply()

    /**
     * 持续解码：不等 VIS，按当前模式一直解。
     *
     * 默认关（只在收到 VIS 时解码），因为这是最不容易出错的行为；
     * 半途开始听、或者前导码被噪声吃掉时才需要打开。
     */
    var sstvFreeRun: Boolean
        get() = sp.getBoolean("sstvFreeRun", false)
        set(v) = sp.edit().putBoolean("sstvFreeRun", v).apply()

    /**
     * 自动识别模式：按同步脉冲宽度分档 + 行间隔统计反推。
     *
     * 默认开。它和"持续解码"是两件事：这个负责认出是哪个模式，那个负责认不出也先解。
     */
    var sstvAutoDetect: Boolean
        get() = sp.getBoolean("sstvAutoDetect", true)
        set(v) = sp.edit().putBoolean("sstvAutoDetect", v).apply()

    /** 收完一幅自动存到 Music/droidSDR/SSTV。 */
    var sstvAutoSave: Boolean
        get() = sp.getBoolean("sstvAutoSave", false)
        set(v) = sp.edit().putBoolean("sstvAutoSave", v).apply()

    /**
     * 上次选用的 SSTV 模式（[SstvMode.id]，如 `martin_m1`）。空串 = 用默认模式。
     *
     * 收发共用同一个值：发送用它编码，接收在自动识别失败时用它兜底解码，
     * 所以只存一份即可，不必分 rx/tx。
     */
    var sstvModeId: String
        get() = sp.getString("sstvModeId", "").orEmpty()
        set(v) = sp.edit().putString("sstvModeId", v).apply()

    /**
     * 蓝牙媒体键的接管策略。
     *
     * `whenIdle`：只在没有其它播放器时接收按键，不打断音乐（默认）；
     * `force`：申请独占音频焦点，抢占按键（会让正在放的播放器暂停）。
     */
    /** 输入映射面板里"输入调试"区域的展开状态，跨会话保留。 */
    var inputDebugOpen: Boolean
        get() = sp.getBoolean("inputDebugOpen", false)
        set(v) = sp.edit().putBoolean("inputDebugOpen", v).apply()

    var inputFocusPolicy: String
        get() = sp.getString("inputFocusPolicy", "whenIdle") ?: "whenIdle"
        set(v) = sp.edit().putString("inputFocusPolicy", v).apply()

    var colormap: String
        get() = sp.getString("colormap", "turbo") ?: "turbo"
        set(v) = sp.edit().putString("colormap", v).apply()

    var darkTheme: Boolean
        get() = sp.getBoolean("darkTheme", true)
        set(v) = sp.edit().putBoolean("darkTheme", v).apply()

    /** 频谱区是否显示瀑布图（关掉后下方控件能拿到更多高度）。 */
    var showWaterfall: Boolean
        get() = sp.getBoolean("showWaterfall", true)
        set(v) = sp.edit().putBoolean("showWaterfall", v).apply()

    /**
     * 书签用一行一条的文本存，避免为几个字段引 JSON 依赖。
     *
     * 编解码在 [BookmarkCodec]（纯函数、可在 JVM 单测里断言）：7 个字段的往返、
     * 4/5/6 字段旧格式的解析、旧版自动频率名迁移成空标题，都在那边一起测。
     */
    var bookmarks: List<Bookmark>
        get() = BookmarkCodec.decode(sp.getString("bookmarks", "").orEmpty())
        set(v) = sp.edit().putString("bookmarks", BookmarkCodec.encode(v)).apply()

    /** 书签文件夹（一行一条 `id\1name`）。 */
    var bookmarkFolders: List<BookmarkFolder>
        get() = BookmarkCodec.decodeFolders(sp.getString("bookmarkFolders", "").orEmpty())
        set(v) = sp.edit().putString("bookmarkFolders", BookmarkCodec.encodeFolders(v)).apply()

    /**
     * 上次开着的通道。启动时按这份快照重建，而不是"永远只开一个"。
     *
     * 编码：一行一个通道，字段用 \u0001 分隔（与 bookmarks 一致）。
     */
    var savedVfos: List<SavedVfo>
        get() = decodeVfos(sp.getString("vfos", "").orEmpty())
        set(v) = sp.edit().putString("vfos", encodeVfos(v)).apply()

    /** 上次选中的通道在 [savedVfos] 里的下标。 */
    var savedVfoIndex: Int
        get() = sp.getInt("vfoSel", 0)
        set(v) = sp.edit().putInt("vfoSel", v).apply()

    /** 通道分组（编码见 [ChannelGroupsCodec]）。 */
    var channelGroups: String
        get() = sp.getString("channelGroups", "").orEmpty()
        set(v) = sp.edit().putString("channelGroups", v).apply()

    /** 当前生效的分组 id；null = 从没应用过分组。 */
    var activeChannelGroupId: String?
        get() = sp.getString("channelGroupActive", null)
        set(v) = sp.edit().putString("channelGroupActive", v).apply()

    /** 把当前状态整体写入。频率单独存，因为它更新最频繁、也最需要"上次听到哪"。 */
    fun save(state: SdrUiState) {
        val sp = this.sp.edit()
        sp.putLong("lastFreqHz", state.selectedVfo?.freqHz ?: state.hwCenterHz)
        // 调谐粒度也一起存：它属于通道，但启动时是新建通道，只能从这里恢复
        state.selectedVfo?.let { sp.putLong("lastStepHz", it.stepHz) }
        sp.putInt("sampleRate", state.source.sampleRateHz)
        sp.putString("sourceKind", state.source.kind.id)
        sp.putInt("lnaGain", state.source.lnaGainDb)
        sp.putInt("vgaGain", state.source.vgaGainDb)
        sp.putBoolean("ampEnabled", state.source.ampEnabled)
        sp.putBoolean("biasTee", state.source.biasTee)
        sp.putInt("basebandBw", state.source.basebandBwHz)
        sp.putInt("rsp1BbGain", state.source.rsp1BasebandGainDb)
        sp.putBoolean("rsp1LnaRed", state.source.rsp1LnaReduced)
        sp.putBoolean("rsp1MixRed", state.source.rsp1MixerReduced)
        sp.putInt("rtlGain", state.source.rtlTunerGainTenthDb)
        sp.putBoolean("rtlGainAuto", state.source.rtlGainAuto)
        sp.putInt("plutoGainDb", state.source.plutoGainDb)
        sp.putBoolean("plutoGainAuto", state.source.plutoGainAuto)
        sp.putInt("decimation", state.source.decimation)
        sp.putBoolean("iqCorrection", state.source.iqCorrection)
        sp.putInt("adsbLoOffsetHz", state.adsbOffsetHz)
        sp.putInt("fftSize", state.display.fftSize)
        sp.putInt("fftRate", state.display.fftRateHz)
        sp.putInt("fftWindow", state.display.fftWindow)
        sp.putBoolean("fftHold", state.display.fftHold)
        sp.putInt("fftHoldSpeed", state.display.fftHoldSpeed)
        sp.putBoolean("fftSmoothing", state.display.fftSmoothing)
        sp.putInt("fftSmoothingSpeed", state.display.fftSmoothingSpeed)
        sp.putFloat("displayMaxDb", state.display.maxDb)
        sp.putFloat("displayMinDb", state.display.minDb)
        sp.putInt("bookmarkMode", state.display.bookmarkMode)
        sp.putInt("freqUnit", state.display.freqUnit)
        sp.putBoolean("wfTimeAxis", state.display.waterfallTimeAxis)
        sp.putLong("tuningOffset", state.source.tuningOffsetHz)
        sp.putBoolean("chRecMono", state.channelRec.mono)
        sp.putBoolean("chRecSkipSilence", state.channelRec.skipSilence)
        sp.putLong("scanStart", state.scanner.startHz)
        sp.putLong("scanEnd", state.scanner.endHz)
        sp.putLong("scanStep", state.scanner.stepHz)
        sp.putInt("scanPassband", state.scanner.passbandPercent)
        sp.putInt("scanTuning", state.scanner.tuningMs)
        sp.putInt("scanLinger", state.scanner.lingerMs)
        sp.putFloat("scanLevel", state.scanner.levelDb)
        sp.putBoolean("autoRange", state.display.autoRange)
        sp.putFloat("rangeDb", state.display.rangeDb)
        sp.putBoolean("autoBandPlan", state.autoBandPlan)
        sp.putBoolean("imperialUnits", state.imperialUnits)
        sp.putString("tuningMode", if (state.tuningMode == TuningMode.CENTER) "center" else "normal")
        sp.putString("recordTreeUri", state.recordTreeUri.orEmpty())
        sp.putString("recordTreeLabel", state.recordTreeLabel)
        // 发射参数：对讲音量与频率微调是"调到能用"之后不想再调一遍的东西
        sp.putInt("txVgaGain", state.tx.vgaGainDb)
        sp.putBoolean("txAmp", state.tx.amp)
        sp.putInt("txPlutoAtten", state.tx.plutoAttenDb)
        sp.putInt("txLevel", state.tx.levelPercent)
        sp.putInt("txFreqTrim", state.tx.freqTrimHz)
        sp.putInt("txNfmDev", state.tx.nfmDevHz)
        sp.putInt("txCtcss", state.tx.ctcssIdx)
        // 通道快照：断开时 state.vfos 会被清空，那种情况不能覆盖——
        // 否则用户拔一次设备，下次启动就"一个通道都没有"了
        if (state.vfos.isNotEmpty()) {
            sp.putString("vfos", encodeVfos(state.vfos.map { SavedVfo.from(it) }))
            sp.putInt("vfoSel", state.vfos.indexOfFirst { it.id == state.selectedVfoId }.coerceAtLeast(0))
        }
        sp.apply()
        this.bookmarks = state.bookmarks
        this.bookmarkFolders = state.bookmarkFolders
    }

    /** 启动时把存下来的参数还原成初始状态。 */
    fun toInitialState(): SdrUiState {
        val freq = lastFreqHz
        // 档位表是按源变化的：上次在 HackRF 上选的 20 MS/s，换到 RSP1 上根本不存在，
        // 这里按源夹一次，避免启动后立刻显示一个硬件不支持的采样率。
        val kind = sourceKind
        val sr = if (sampleRate in kind.sampleRates) sampleRate else kind.defaultSampleRate
        val bw = when {
            kind.basebandBws.isEmpty() -> 0
            basebandBwHz in kind.basebandBws -> basebandBwHz
            // 换过源之后旧档位可能不存在：取最宽那档，别一启动就落在最窄的滤波器上
            else -> kind.basebandBws.last()
        }
        return SdrUiState(
            source = SourceConfig(
                kind = kind,
                sampleRateHz = sr,
                lnaGainDb = lnaGain,
                vgaGainDb = vgaGain,
                ampEnabled = ampEnabled,
                biasTee = biasTee,
                basebandBwHz = bw,
                rsp1BasebandGainDb = rsp1BasebandGain,
                rsp1LnaReduced = rsp1LnaReduced,
                rsp1MixerReduced = rsp1MixerReduced,
                rtlTunerGainTenthDb = rtlTunerGainTenthDb,
                rtlGainAuto = rtlGainAuto,
                plutoGainDb = plutoGainDb,
                plutoGainAuto = plutoGainAuto,
                tuningOffsetHz = tuningOffsetHz,
                decimation = decimation,
                iqCorrection = iqCorrection
            ),
            adsbOffsetHz = adsbLoOffsetHz,
            hwCenterHz = freq,
            view = ViewState(centerHz = freq, spanHz = sr.toLong()),
            display = DisplayConfig(
                fftSize = fftSize,
                fftRateHz = fftRate,
                fftWindow = fftWindow,
                fftHold = fftHold,
                fftHoldSpeed = fftHoldSpeed,
                fftSmoothing = fftSmoothing,
                fftSmoothingSpeed = fftSmoothingSpeed,
                autoRange = autoRange,
                rangeDb = rangeDb,
                floorDb = -100f,
                ceilDb = -100f + rangeDb,
                maxDb = displayMaxDb,
                minDb = displayMinDb,
                bookmarkMode = bookmarkMode,
                freqUnit = freqUnit,
                waterfallTimeAxis = waterfallTimeAxis
            ),
            scanner = ScannerConfig(
                startHz = scanStartHz,
                endHz = scanEndHz,
                stepHz = scanStepHz,
                passbandPercent = scanPassband,
                tuningMs = scanTuningMs,
                lingerMs = scanLingerMs,
                levelDb = scanLevelDb
            ),
            autoBandPlan = autoBandPlan,
            imperialUnits = imperialUnits,
            tuningMode = tuningMode,
            txEnabled = txEnabled,
            webUiTreeName = webUiTreeLabel,
            bookmarks = bookmarks,
            bookmarkFolders = bookmarkFolders,
            recordTreeUri = recordTreeUri.ifEmpty { null },
            recordTreeLabel = recordTreeLabel,
            channelRec = ChannelRecording(
                mono = channelRecMono,
                skipSilence = channelRecSkipSilence
            ),
            tx = TxState(
                vgaGainDb = txVgaGainDb,
                amp = txAmp,
                plutoAttenDb = txPlutoAttenDb,
                levelPercent = txLevelPercent,
                freqTrimHz = txFreqTrimHz,
                nfmDevHz = txNfmDevHz,
                ctcssIdx = txCtcssIdx
            )
        )
    }

    /**
     * 通道快照的编码。
     *
     * 只留一份：以前 getter 的 setter 与 [save] 各写一遍 joinToString，
     * 结果两边第 8 列的内容都不一样（一边写 `deemp`、一边写 `deempMode != 0`）。
     * 列号是持久化契约，改这里就要同步改上面的解析与 `SavedVfo` 的字段顺序。
     */

    companion object {
        private const val FILE = "sdrpp_native"
    }
}

/**
 * 通道快照的编码：一行一个通道，列用 \u0001 分隔。
 *
 * 只留一份：以前 getter、setter 与 [Settings.save] 各写一遍，第 8 列内容都不一样。
 * 列号是持久化契约，改这里就要同步改 [decodeVfos] 与 [SavedVfo] 的字段顺序。
 */
internal fun encodeVfos(vfos: List<SavedVfo>): String = vfos.joinToString("\n") {
        "${it.freqHz}\u0001${it.modeId}\u0001${it.bandwidthHz}\u0001${it.volume}" +
            "\u0001${it.squelchDb}\u0001${it.rfSquelchDb}" +
            "\u0001${if (it.muted) 1 else 0}\u0001${if (it.deemp) 1 else 0}\u0001${it.stepHz}" +
            "\u0001${it.delayMs}\u0001${it.deempMode}" +
            "\u0001${if (it.stereo) 1 else 0}\u0001${if (it.lowPass) 1 else 0}" +
            "\u0001${if (it.highPass) 1 else 0}\u0001${if (it.rds) 1 else 0}" +
            "\u0001${if (it.nfmLowPass) 1 else 0}\u0001${it.agcAttackMs}" +
            "\u0001${it.agcDecayMs}\u0001${if (it.carrierAgc) 1 else 0}\u0001${it.cwToneHz}" +
            "\u0001${if (it.noiseBlanker) 1 else 0}\u0001${it.noiseBlankerLevel}\u0001${it.colorIndex}" +
            "\u0001${if (it.ifNrOn) 1 else 0}\u0001${it.ifNrPreset}" +
            "\u0001${it.squelchMode}\u0001${it.ctcssTone}"
    }

/**
 * 把"一行一个通道"的快照文本解成通道列表。
 *
 * 启动恢复与通道分组共用这一份：列序只维护一处，不会两边分叉。
 */
internal fun decodeVfos(text: String): List<SavedVfo> =
    text.lineSequence()
        .mapNotNull { line ->
            val p = line.split('\u0001')
            if (p.size < 9) return@mapNotNull null
            SavedVfo(
                freqHz = p[0].toLongOrNull() ?: return@mapNotNull null,
                modeId = p[1],
                bandwidthHz = p[2].toIntOrNull() ?: return@mapNotNull null,
                volume = p[3].toFloatOrNull() ?: 0.7f,
                squelchDb = p[4].toFloatOrNull() ?: -120f,
                // 旧包门限口径是 dBFS（-120 表示关），现口径是 -100..0；
                // 旧值一律夹到 -100，即"不静音"。
                rfSquelchDb = (p[5].toFloatOrNull() ?: -100f).coerceIn(-100f, 0f),
                muted = p[6] == "1",
                deemp = p[7] == "1",
                stepHz = p[8].toLongOrNull() ?: 1_000L,
                // 第 10 列是后加的，旧快照没有这一列，缺省 10ms
                delayMs = p.getOrNull(9)?.toIntOrNull() ?: 0,
                // 第 11 列起是 WFM 解码选项。旧快照只有布尔 deemp（第 8 列），
                // 用它兜底成 50 µs / 关闭，不至于"升级一次去加重被悄悄打开"。
                deempMode = p.getOrNull(10)?.toIntOrNull() ?: if (p[7] == "1") 2 else 0,
                stereo = p.getOrNull(11)?.let { it == "1" } ?: true,
                lowPass = p.getOrNull(12)?.let { it == "1" } ?: true,
                highPass = p.getOrNull(13)?.let { it == "1" } ?: false,
                rds = p.getOrNull(14)?.let { it == "1" } ?: true,
                // 第 16 列起是 NFM/AM/SSB/CW 的解调器参数。旧快照没有这几列，
                // 按默认值补：低通开、AGC 50/5、载波 AGC 关、CW 800Hz。
                nfmLowPass = p.getOrNull(15)?.let { it == "1" } ?: true,
                agcAttackMs = p.getOrNull(16)?.toFloatOrNull() ?: 50f,
                agcDecayMs = p.getOrNull(17)?.toFloatOrNull() ?: 5f,
                carrierAgc = p.getOrNull(18)?.let { it == "1" } ?: false,
                cwToneHz = p.getOrNull(19)?.toIntOrNull() ?: 800,
                // 第 21 列起是噪声抑制与配色。旧快照没有这几列。
                noiseBlanker = p.getOrNull(20)?.let { it == "1" } ?: false,
                noiseBlankerLevel = p.getOrNull(21)?.toFloatOrNull() ?: 3f,
                colorIndex = p.getOrNull(22)?.toIntOrNull() ?: -1,
                // 第 24 列起是 FM IF 降噪。旧快照没有这两列：关、预设 Voice。
                ifNrOn = p.getOrNull(23)?.let { it == "1" } ?: false,
                ifNrPreset = p.getOrNull(24)?.toIntOrNull()?.coerceIn(0, 2) ?: 1,
                // 第 26 列起是静噪模式与 CTCSS 音调。旧快照：Off + 67.0 Hz。
                squelchMode = p.getOrNull(25)?.toIntOrNull()?.coerceIn(0, 3) ?: 0,
                ctcssTone = p.getOrNull(26)?.toIntOrNull() ?: 0
            )
        }
        .toList()
