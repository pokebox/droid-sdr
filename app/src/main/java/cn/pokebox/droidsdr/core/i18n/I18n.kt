package cn.pokebox.droidsdr.core.i18n

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.Locale

/**
 * 界面语言选项。
 *
 * 默认 [SYSTEM] 跟随系统：中文系语言（普通话、粤语及港澳台等中文区域）用中文，
 * 系统语言在支持列表内时用对应语言，其余语言默认英文。显式选择写入 SharedPreferences，重启后保留。
 *
 * [label] 一律用母语写法：用户误切到看不懂的语言时，仍能凭母语名找回自己的语言。
 */
enum class AppLanguage(val id: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    ZH("zh", "简体中文"),
    EN("en", "English"),
    JA("ja", "日本語"),
    DE("de", "Deutsch"),
    ES("es", "Español"),
    PT("pt", "Português"),
    RU("ru", "Русский"),
    FR("fr", "Français"),
    KO("ko", "한국어"),
    IT("it", "Italiano"),
    PL("pl", "Polski"),
    TH("th", "ไทย"),
    TR("tr", "Türkçe"),
    ID("id", "Bahasa Indonesia");

    /** 选择器里显示的名字：跟随系统按当前语言翻译，其余语言始终显示母语名。 */
    val displayLabel: String
        get() = if (this == SYSTEM) I18n.t("跟随系统") else label

    companion object {
        fun fromId(id: String?): AppLanguage = entries.firstOrNull { it.id == id } ?: SYSTEM

        /** 有独立译文表的语言代码（不含跟随系统与中文原文）。 */
        val TRANSLATED_CODES: Set<String> = entries
            .filter { it != SYSTEM && it != ZH }
            .map { it.id }
            .toSet()
    }
}

/**
 * 运行时多语言。
 *
 * 文案以中文原文为 key，各语言译文表见 [Translations]（英文为 [EnglishStrings]）。
 * 查找顺序：当前语言 → 英文 → 中文原文；中文模式直接返回原文。
 * 当前语言保存在 Compose 的 [mutableStateOf] 中：切换语言只触发重组，不重建 Activity，
 * 不影响正在运行的 SDR 接收、录音等状态，切换即时生效。
 *
 * 动态文案使用 `{name}` 占位符：`t("已存 {where}", "where" to path)`。
 * 同一个中文词在不同语境下译文不同时，用 [tn] 指定变体 key（`"关闭#off"`）。
 */
object I18n {

    private const val PREFS = "sdrpp_native"
    private const val KEY = "language"

    /** 用户选择（SYSTEM / ZH / EN / JA / ...）。 */
    var mode: AppLanguage by mutableStateOf(AppLanguage.SYSTEM)
        private set

    /** 当前生效语言代码（"zh" / "en" / "ja" / ...）。读取它即建立 Compose 订阅。 */
    var lang: String by mutableStateOf("zh")
        private set

    /** 当前界面是否为中文（中文用中文文案与中文专有名称，其余语言优先英文官方名）。 */
    val isChinese: Boolean get() = lang == "zh"

    fun init(app: Application) {
        val saved = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, null)
        mode = AppLanguage.fromId(saved)
        lang = resolve(mode)
    }

    fun setLanguage(ctx: Context, value: AppLanguage) {
        mode = value
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, value.id).apply()
        lang = resolve(value)
    }

    /** 系统语言变化：仅在跟随系统模式下重新解析。 */
    fun onConfigurationChanged(@Suppress("UNUSED_PARAMETER") config: Configuration) {
        if (mode == AppLanguage.SYSTEM) lang = resolve(mode)
    }

    /**
     * 设备系统语言。用 [Resources.getSystem] 而不是 app 的 resources：
     * 后者在 Android 13+ 可被 per-app locale 覆盖，不是"手机用的语言"。
     */
    private fun systemLanguage(): String {
        val locales = Resources.getSystem().configuration.locales
        return if (!locales.isEmpty) locales[0].language else Locale.getDefault().language
    }

    private fun resolve(m: AppLanguage): String = when (m) {
        AppLanguage.SYSTEM -> {
            val sys = systemLanguage().lowercase(Locale.ROOT)
            when {
                // 中文系：普通话/繁体（zh-*，含港澳台）、粤语（yue）及其它汉语方言代码
                sys in CHINESE_FAMILY -> "zh"
                sys in AppLanguage.TRANSLATED_CODES -> sys
                // 非中文系且未支持的语言默认英文
                else -> "en"
            }
        }
        AppLanguage.ZH -> "zh"
        else -> m.id
    }

    /** 当前语言的模板；找不到时回落到英文，再回落到中文原文。 */
    private fun lookup(key: String): String {
        val cur = lang
        if (cur == "zh") return key
        Translations.table(cur)?.get(key)?.let { return it }
        return EnglishStrings.en[key] ?: key
    }

    /** 翻译中文原文；当前语言为中文时直接返回原文。 */
    fun t(zh: String, vararg args: Pair<String, Any?>): String {
        val template = lookup(zh)
        return if (args.isEmpty()) template else format(template, args)
    }

    /**
     * 带语境变体的翻译：各表按 `"原文#variant"` 查找，中文仍显示原文。
     * 变体缺失时回退到不带变体的原文翻译，绝不把 `#variant` 后缀暴露到界面上。
     */
    fun tn(zh: String, variant: String, vararg args: Pair<String, Any?>): String {
        val key = "$zh#$variant"
        val template = if (lang == "zh") zh else {
            val v = lookup(key)
            if (v == key) lookup(zh) else v
        }
        return if (args.isEmpty()) template else format(template, args)
    }

    private fun format(template: String, args: Array<out Pair<String, Any?>>): String {
        var s = template
        for ((k, v) in args) s = s.replace("{$k}", v?.toString() ?: "")
        return s
    }

    private val CHINESE_FAMILY = setOf("zh", "yue", "cmn", "wuu", "hak", "nan")
}

/**
 * 顶层便捷函数：任意代码（Composable、控制器、服务）直接调用 `tr("连接")`。
 * 命名避开 Compose 里常见的局部变量 `t`（Typography）。
 */
fun tr(zh: String, vararg args: Pair<String, Any?>): String = I18n.t(zh, *args)

fun trn(zh: String, variant: String, vararg args: Pair<String, Any?>): String = I18n.tn(zh, variant, *args)
