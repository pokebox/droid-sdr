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

    var fftSize: Int
        get() = sp.getInt("fftSize", 4096)
        set(v) = sp.edit().putInt("fftSize", v).apply()

    var fftRate: Int
        get() = sp.getInt("fftRate", 20)
        set(v) = sp.edit().putInt("fftRate", v).apply()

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
        get() = sp.getFloat("lastRfSquelchDb", -120f)
        set(v) = sp.edit().putFloat("lastRfSquelchDb", v).apply()

    // ---- 发射（IQ 回放 + 对讲）----
    // 增益是跟着天线/距离调的，每次重开都要重新找一遍太麻烦，存下来

    var txVgaGainDb: Int
        get() = sp.getInt("txVgaGain", 20)
        set(v) = sp.edit().putInt("txVgaGain", v.coerceIn(0, 47)).apply()

    var txAmp: Boolean
        get() = sp.getBoolean("txAmp", false)
        set(v) = sp.edit().putBoolean("txAmp", v).apply()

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

    var autoBandPlan: Boolean
        get() = sp.getBoolean("autoBandPlan", true)
        set(v) = sp.edit().putBoolean("autoBandPlan", v).apply()

    /** 录音保存目录（SAF 树 URI）。空串表示用 app 私有目录。 */
    var recordTreeUri: String
        get() = sp.getString("recordTreeUri", "").orEmpty()
        set(v) = sp.edit().putString("recordTreeUri", v).apply()

    var recordTreeLabel: String
        get() = sp.getString("recordTreeLabel", "").orEmpty()
        set(v) = sp.edit().putString("recordTreeLabel", v).apply()

    var colormap: String
        get() = sp.getString("colormap", "turbo") ?: "turbo"
        set(v) = sp.edit().putString("colormap", v).apply()

    var darkTheme: Boolean
        get() = sp.getBoolean("darkTheme", true)
        set(v) = sp.edit().putBoolean("darkTheme", v).apply()

    /** 书签用一行一条的文本存，避免为几个字段引 JSON 依赖。 */
    var bookmarks: List<Bookmark>
        get() = sp.getString("bookmarks", "")
            .orEmpty()
            .lineSequence()
            .mapNotNull { line ->
                val p = line.split('\u0001')
                if (p.size < 4) return@mapNotNull null
                val id = p[0].toLongOrNull() ?: return@mapNotNull null
                val hz = p[1].toLongOrNull() ?: return@mapNotNull null
                Bookmark(id, hz, p[2], DemodMode.fromId(p[3]))
            }
            .toList()
        set(v) = sp.edit().putString(
            "bookmarks",
            v.joinToString("\n") { "${it.id}\u0001${it.frequencyHz}\u0001${it.name}\u0001${it.mode.id}" }
        ).apply()

    /**
     * 上次开着的通道。启动时按这份快照重建，而不是"永远只开一个"。
     *
     * 编码：一行一个通道，字段用 \u0001 分隔（与 bookmarks 一致）。
     */
    var savedVfos: List<SavedVfo>
        get() = sp.getString("vfos", "")
            .orEmpty()
            .lineSequence()
            .mapNotNull { line ->
                val p = line.split('\u0001')
                if (p.size < 9) return@mapNotNull null
                SavedVfo(
                    freqHz = p[0].toLongOrNull() ?: return@mapNotNull null,
                    modeId = p[1],
                    bandwidthHz = p[2].toIntOrNull() ?: return@mapNotNull null,
                    volume = p[3].toFloatOrNull() ?: 0.7f,
                    squelchDb = p[4].toFloatOrNull() ?: -120f,
                    rfSquelchDb = p[5].toFloatOrNull() ?: -120f,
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
                    rds = p.getOrNull(14)?.let { it == "1" } ?: true
                )
            }
            .toList()
        set(v) = sp.edit().putString(
            "vfos",
            v.joinToString("\n") {
                "${it.freqHz}\u0001${it.modeId}\u0001${it.bandwidthHz}\u0001${it.volume}" +
                    "\u0001${it.squelchDb}\u0001${it.rfSquelchDb}" +
                    "\u0001${if (it.muted) 1 else 0}\u0001${if (it.deemp) 1 else 0}\u0001${it.stepHz}" +
                    "\u0001${it.delayMs}\u0001${it.deempMode}" +
                    "\u0001${if (it.stereo) 1 else 0}\u0001${if (it.lowPass) 1 else 0}" +
                    "\u0001${if (it.highPass) 1 else 0}\u0001${if (it.rds) 1 else 0}"
            }
        ).apply()

    /** 上次选中的通道在 [savedVfos] 里的下标。 */
    var savedVfoIndex: Int
        get() = sp.getInt("vfoSel", 0)
        set(v) = sp.edit().putInt("vfoSel", v).apply()

    /** 把当前状态整体写入。频率单独存，因为它更新最频繁、也最需要"上次听到哪"。 */
    fun save(state: SdrUiState) {
        val sp = this.sp.edit()
        sp.putLong("lastFreqHz", state.selectedVfo?.freqHz ?: state.hwCenterHz)
        // 调谐粒度也一起存：它属于通道，但启动时是新建通道，只能从这里恢复
        state.selectedVfo?.let { sp.putLong("lastStepHz", it.stepHz) }
        sp.putInt("sampleRate", state.source.sampleRateHz)
        sp.putInt("lnaGain", state.source.lnaGainDb)
        sp.putInt("vgaGain", state.source.vgaGainDb)
        sp.putBoolean("ampEnabled", state.source.ampEnabled)
        sp.putBoolean("biasTee", state.source.biasTee)
        sp.putInt("fftSize", state.display.fftSize)
        sp.putInt("fftRate", state.display.fftRateHz)
        sp.putBoolean("autoRange", state.display.autoRange)
        sp.putFloat("rangeDb", state.display.rangeDb)
        sp.putBoolean("autoBandPlan", state.autoBandPlan)
        sp.putString("recordTreeUri", state.recordTreeUri.orEmpty())
        sp.putString("recordTreeLabel", state.recordTreeLabel)
        // 发射参数：对讲音量与频率微调是"调到能用"之后不想再调一遍的东西
        sp.putInt("txVgaGain", state.tx.vgaGainDb)
        sp.putBoolean("txAmp", state.tx.amp)
        sp.putInt("txLevel", state.tx.levelPercent)
        sp.putInt("txFreqTrim", state.tx.freqTrimHz)
        sp.putInt("txNfmDev", state.tx.nfmDevHz)
        sp.putInt("txCtcss", state.tx.ctcssIdx)
        // 通道快照：断开时 state.vfos 会被清空，那种情况不能覆盖——
        // 否则用户拔一次设备，下次启动就"一个通道都没有"了
        if (state.vfos.isNotEmpty()) {
            sp.putString(
                "vfos",
                state.vfos.joinToString("\n") {
                    "${it.freqHz}\u0001${it.mode.id}\u0001${it.bandwidthHz}\u0001${it.volume}" +
                        "\u0001${it.squelchDb}\u0001${it.rfSquelchDb}" +
                        "\u0001${if (it.muted) 1 else 0}\u0001${if (it.deempMode != 0) 1 else 0}" +
                        "\u0001${it.stepHz}\u0001${it.delayMs}\u0001${it.deempMode}" +
                        "\u0001${if (it.stereo) 1 else 0}\u0001${if (it.lowPass) 1 else 0}" +
                        "\u0001${if (it.highPass) 1 else 0}\u0001${if (it.rds) 1 else 0}"
                }
            )
            sp.putInt("vfoSel", state.vfos.indexOfFirst { it.id == state.selectedVfoId }.coerceAtLeast(0))
        }
        sp.apply()
        this.bookmarks = state.bookmarks
    }

    /** 启动时把存下来的参数还原成初始状态。 */
    fun toInitialState(): SdrUiState {
        val freq = lastFreqHz
        return SdrUiState(
            source = SourceConfig(
                sampleRateHz = sampleRate,
                lnaGainDb = lnaGain,
                vgaGainDb = vgaGain,
                ampEnabled = ampEnabled,
                biasTee = biasTee
            ),
            hwCenterHz = freq,
            view = ViewState(centerHz = freq, spanHz = sampleRate.toLong()),
            display = DisplayConfig(
                fftSize = fftSize,
                fftRateHz = fftRate,
                autoRange = autoRange,
                rangeDb = rangeDb,
                floorDb = -100f,
                ceilDb = -100f + rangeDb
            ),
            autoBandPlan = autoBandPlan,
            bookmarks = bookmarks,
            recordTreeUri = recordTreeUri.ifEmpty { null },
            recordTreeLabel = recordTreeLabel,
            tx = TxState(
                vgaGainDb = txVgaGainDb,
                amp = txAmp,
                levelPercent = txLevelPercent,
                freqTrimHz = txFreqTrimHz,
                nfmDevHz = txNfmDevHz,
                ctcssIdx = txCtcssIdx
            )
        )
    }

    companion object {
        private const val FILE = "sdrpp_native"
    }
}
