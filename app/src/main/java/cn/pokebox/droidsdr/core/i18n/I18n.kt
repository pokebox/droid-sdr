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
 * 其余所有语言一律用英文。显式选择写入 SharedPreferences，重启后保留。
 */
enum class AppLanguage(val id: String, val label: String) {
    SYSTEM("system", "跟随系统"),
    ZH("zh", "简体中文"),
    EN("en", "English");

    companion object {
        fun fromId(id: String?): AppLanguage = entries.firstOrNull { it.id == id } ?: SYSTEM
    }
}

/**
 * 运行时多语言。
 *
 * 文案以中文原文为 key（默认语言即中文，缺翻译时自动回落中文），英文表见 [EnglishStrings]。
 * 当前语言保存在 Compose 的 [mutableStateOf] 中：切换语言只触发重组，不重建 Activity，
 * 不影响正在运行的 SDR 接收、录音等状态，切换即时生效。
 *
 * 动态文案使用 `{name}` 占位符：`t("已存 {where}", "where" to path)`。
 * 同一个中文词在不同语境下英文不同时，用 [tn] 指定变体 key（`"关闭#off"`）。
 */
object I18n {

    private const val PREFS = "sdrpp_native"
    private const val KEY = "language"

    /** 用户选择（SYSTEM / ZH / EN）。 */
    var mode: AppLanguage by mutableStateOf(AppLanguage.SYSTEM)
        private set

    /** 当前生效语言："zh" 或 "en"。读取它即建立 Compose 订阅。 */
    var lang: String by mutableStateOf("zh")
        private set

    val isEnglish: Boolean get() = lang == "en"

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
        AppLanguage.ZH -> "zh"
        AppLanguage.EN -> "en"
        AppLanguage.SYSTEM -> {
            // 中文系：普通话/繁体（zh-*，含港澳台）、粤语（yue）及其它汉语方言代码
            when (systemLanguage().lowercase(Locale.ROOT)) {
                "zh", "yue", "cmn", "wuu", "hak", "nan" -> "zh"
                // 非中文系语言一律默认英文
                else -> "en"
            }
        }
    }

    /** 翻译中文原文；当前语言为中文时直接返回原文。 */
    fun t(zh: String, vararg args: Pair<String, Any?>): String {
        val cur = lang
        val template = if (cur == "en") EnglishStrings.en[zh] ?: zh else zh
        return if (args.isEmpty()) template else format(template, args)
    }

    /** 带语境变体的翻译：英文表按 `"原文#variant"` 查找，中文仍显示原文。 */
    fun tn(zh: String, variant: String, vararg args: Pair<String, Any?>): String {
        val cur = lang
        val template = if (cur == "en") EnglishStrings.en["$zh#$variant"] ?: EnglishStrings.en[zh] ?: zh else zh
        return if (args.isEmpty()) template else format(template, args)
    }

    private fun format(template: String, args: Array<out Pair<String, Any?>>): String {
        var s = template
        for ((k, v) in args) s = s.replace("{$k}", v?.toString() ?: "")
        return s
    }
}

/**
 * 顶层便捷函数：任意代码（Composable、控制器、服务）直接调用 `tr("连接")`。
 * 命名避开 Compose 里常见的局部变量 `t`（Typography）。
 */
fun tr(zh: String, vararg args: Pair<String, Any?>): String = I18n.t(zh, *args)

fun trn(zh: String, variant: String, vararg args: Pair<String, Any?>): String = I18n.tn(zh, variant, *args)
