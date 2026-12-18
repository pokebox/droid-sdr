package cn.pokebox.droidsdr.core

import cn.pokebox.droidsdr.core.i18n.tr

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 一段频率范围的含义。 */
data class BandEntry(
    val startHz: Long,
    val endHz: Long,
    val name: String,
    /** 这段频率几乎确定的解调方式；不确定的留 null，不改用户的选择。 */
    val mode: DemodMode? = null
) {
    val valid: Boolean
        get() = endHz > startHz && name.isNotBlank()

    /** 界面显示名：内置频段名走翻译，用户自定义名称原样返回。 */
    val displayName: String get() = tr(name)
}

/**
 * 频率刻度条上的"这一段是干什么的"标注。
 *
 * 内置一份中国常用的**民用**频段（广播、航空、海事、业余、公众对讲、蜂窝、WiFi），
 * 不涉及任何非公开的业务划分；用户可以用 CSV 覆盖成自己的表。
 */
object BandChart {

    private const val TAG = "BandChart"
    private const val FILE = "bandplan.csv"

    /**
     * 内置表。只收日常真能听到、且公开可查的民用频段，按频率升序。
     *
     * 注意：中国公众对讲机是 409.75–410 MHz（20 个信道），不是美国的 FRS 462/467。
     */
    val builtin: List<BandEntry> = listOf(
        BandEntry(526_500L, 1_606_500L, "中波广播", DemodMode.AM),
        BandEntry(2_300_000L, 24_990_000L, "短波广播", DemodMode.AM),
        BandEntry(26_965_000L, 27_405_000L, "民用 CB", DemodMode.AM),
        BandEntry(87_500_000L, 108_000_000L, "FM 广播", DemodMode.WFM),
        BandEntry(108_000_000L, 137_000_000L, "航空 VHF", DemodMode.AM),
        BandEntry(137_000_000L, 138_000_000L, "气象卫星", DemodMode.AM),
        BandEntry(144_000_000L, 148_000_000L, "业余 2m", DemodMode.NFM),
        BandEntry(156_000_000L, 163_000_000L, "海事 VHF", DemodMode.NFM),
        BandEntry(223_000_000L, 235_000_000L, "业余 1.25m", DemodMode.NFM),
        BandEntry(409_750_000L, 410_000_000L, "公众对讲机", DemodMode.NFM),
        BandEntry(430_000_000L, 440_000_000L, "业余 70cm", DemodMode.NFM),
        BandEntry(462_000_000L, 467_000_000L, "FRS 对讲机", DemodMode.NFM),
        BandEntry(470_000_000L, 510_000_000L, "UHF", DemodMode.NFM),
        BandEntry(510_000_000L, 566_000_000L, "地面数字电视"),
        BandEntry(606_000_000L, 798_000_000L, "地面数字电视"),
        BandEntry(806_000_000L, 960_000_000L, "蜂窝 / 集群"),
        BandEntry(1_710_000_000L, 1_785_000_000L, "4G / 5G"),
        BandEntry(2_400_000_000L, 2_483_500_000L, "2.4G ISM"),
        BandEntry(5_150_000_000L, 5_350_000_000L, "5G WiFi")
    )

    /** 用户导入的表放在这里；不存在就用内置。 */
    private fun file(ctx: Context): File = File(ctx.filesDir, FILE)

    fun hasCustom(ctx: Context): Boolean = file(ctx).exists()

    /** 当前生效的频段表。 */
    fun load(ctx: Context): List<BandEntry> {
        val f = file(ctx)
        if (!f.exists()) return builtin
        val parsed = runCatching { parse(f.readText()) }.getOrElse {
            Log.w(TAG, "load failed: ${it.message}")
            emptyList()
        }
        return parsed.ifEmpty { builtin }
    }

    fun sourceLabel(ctx: Context): String =
        if (hasCustom(ctx)) tr("自定义（{n} 段）", "n" to load(ctx).size) else tr("内置（{n} 段）", "n" to builtin.size)

    /** 导入结果：成功条数 + 被跳过的行数。 */
    data class ImportResult(val ok: Int, val skipped: Int, val error: String? = null)

    /** 从 SAF 选中的文件导入，成功后替换当前表。 */
    fun importCsv(ctx: Context, uri: Uri): ImportResult {
        val text = runCatching {
            ctx.contentResolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
        }.getOrNull() ?: return ImportResult(0, 0, tr("读不到文件"))
        if (text.isBlank()) return ImportResult(0, 0, tr("文件是空的"))

        val entries = parse(text, skipped = { skippedRows = it })
        if (entries.isEmpty()) return ImportResult(0, skippedRows, tr("没有解析出有效行"))
        runCatching { file(ctx).writeText(toCsv(entries)) }
            .onFailure { return ImportResult(0, 0, tr("写入失败：{err}", "err" to it.message)) }
        Log.i(TAG, "imported ${entries.size} bands")
        return ImportResult(entries.size, skippedRows)
    }

    fun resetToBuiltin(ctx: Context) {
        runCatching { file(ctx).delete() }
    }

    private var skippedRows = 0

    /**
     * 解析 CSV：`起始,结束,名称`，逗号/制表符/分号都认，`#` 开头是注释。
     *
     * 单位：`87.5M` / `108m` / `530k` / `409750k` 都行；纯数字小于 100000 当 MHz，
     * 否则当 Hz（这样 `87.5,108` 和 `87500000,108000000` 都能写）。
     */
    fun parse(text: String, skipped: (Int) -> Unit = {}): List<BandEntry> {
        val out = ArrayList<BandEntry>()
        var bad = 0
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) continue
            val parts = line.split(',', '\t', ';').map { it.trim() }
            if (parts.size < 3) { bad++; continue }
            val a = parseHz(parts[0])
            val b = parseHz(parts[1])
            val name = parts[2].trim().trim('"')
            if (a == null || b == null || name.isEmpty() || b <= a) { bad++; continue }
            out += BandEntry(minOf(a, b), maxOf(a, b), name, parseMode(parts.getOrNull(3)))
        }
        skipped(bad)
        return out.sortedBy { it.startHz }
    }

    /** 第 4 列（可选）：wfm / nfm / am / usb / lsb / cw / dsb / raw。 */
    private fun parseMode(s: String?): DemodMode? {
        val t = s?.trim()?.trim('"')?.lowercase().orEmpty()
        if (t.isEmpty()) return null
        return DemodMode.entries.firstOrNull { it.name.lowercase() == t }
    }

    private fun parseHz(s: String): Long? {
        val t = s.trim().replace(" ", "").trim('"')
        if (t.isEmpty()) return null
        val lower = t.lowercase()
        val (numStr, mult) = when {
            lower.endsWith("ghz") -> t.dropLast(3) to 1e9
            lower.endsWith("mhz") -> t.dropLast(3) to 1e6
            lower.endsWith("khz") -> t.dropLast(3) to 1e3
            lower.endsWith("hz") -> t.dropLast(2) to 1.0
            lower.endsWith("g") -> t.dropLast(1) to 1e9
            lower.endsWith("m") -> t.dropLast(1) to 1e6
            lower.endsWith("k") -> t.dropLast(1) to 1e3
            else -> t to 0.0
        }
        val v = numStr.toDoubleOrNull() ?: return null
        val hz = if (mult != 0.0) v * mult
        else if (v < 100_000.0) v * 1_000_000.0   // 纯数字：小的是 MHz，大的是 Hz
        else v
        if (hz <= 0.0 || hz > 1e12) return null
        return hz.toLong()
    }

    private fun toCsv(entries: List<BandEntry>): String = buildString {
        appendLine("# start,end,name — 单位 MHz 或加 k/M 后缀")
        entries.forEach { appendLine("${it.startHz / 1e6},${it.endHz / 1e6},${it.name}") }
    }

    /**
     * 把当前生效的表导出成 CSV（内置或自定义）。
     *
     * 列定义写在文件头的 `#` 注释里，而不是留在界面上：需要查格式的人一定是正在
     * 编辑这个文件的人，说明跟文件走才有用。`#` 开头在 [parse] 里被忽略，
     * 所以导出的文件可以原样再导入回来。
     */
    fun exportCsv(ctx: Context, uri: Uri): Boolean = runCatching {
        val entries = load(ctx)
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val text = buildString {
            appendLine("# droidSDR 频率刻度表")
            appendLine("# 导出时间：$stamp")
            appendLine("# 来源：${if (hasCustom(ctx)) "自定义" else "内置"}，共 ${entries.size} 段")
            appendLine("#")
            appendLine("# 列定义：起始,结束,名称[,模式]")
            appendLine("#   起始/结束  单位 MHz；也接受 87500000（Hz）或 87.5M / 530k")
            appendLine("#   名称       显示在频谱标尺下方，不要留空")
            appendLine("#   模式       可选，wfm nfm am usb lsb cw dsb raw；留空表示不改当前模式")
            appendLine("#")
            appendLine("# 以 # 开头的行是注释，导入时忽略；列分隔符可用逗号、制表符或分号。")
            appendLine("#")
            entries.forEach { e ->
                append(fmtMhz(e.startHz)).append(',').append(fmtMhz(e.endHz)).append(',').append(e.name)
                e.mode?.let { append(',').append(it.name.lowercase()) }
                appendLine()
            }
        }
        val out = ctx.contentResolver.openOutputStream(uri) ?: return false
        out.use { it.write(text.toByteArray(Charsets.UTF_8)) }
        Log.i(TAG, "exported ${entries.size} bands")
        true
    }.getOrDefault(false)

    /** MHz 数值：去掉多余的小数零，`108.000000` → `108`，`0.526500` → `0.5265`。 */
    private fun fmtMhz(hz: Long): String =
        String.format(Locale.US, "%.6f", hz / 1e6).trimEnd('0').trimEnd('.')

    /** 给界面显示用：把一段频率压成 "87.5–108 MHz" 这种。 */
    fun rangeLabel(e: BandEntry): String {
        fun fmt(hz: Long): String = when {
            hz >= 1_000_000_000L -> String.format(java.util.Locale.US, "%.3f", hz / 1e9)
            hz >= 1_000_000L -> String.format(java.util.Locale.US, "%.3f", hz / 1e6)
            else -> String.format(java.util.Locale.US, "%.0f", hz / 1e3)
        }
        val unit = if (e.startHz >= 1_000_000_000L) "GHz" else if (e.startHz >= 1_000_000L) "MHz" else "kHz"
        return "${fmt(e.startHz)}–${fmt(e.endHz)} $unit"
    }
}
