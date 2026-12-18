package cn.pokebox.droidsdr.core.i18n

/**
 * 各语言译文表注册表。
 *
 * 每个语言一个独立 object（[LangJa]、[LangDe] …），只有切换/启动到该语言时才会被初始化，
 * 不会在启动时把所有语言表都读进内存。查找顺序与回落链见 [I18n.lookup]：
 * 当前语言 → English → 中文原文。
 */
internal object Translations {
    fun table(lang: String): Map<String, String>? = when (lang) {
        "en" -> EnglishStrings.en
        "ja" -> LangJa.map
        "de" -> LangDe.map
        "es" -> LangEs.map
        "pt" -> LangPt.map
        "ru" -> LangRu.map
        "fr" -> LangFr.map
        "ko" -> LangKo.map
        "it" -> LangIt.map
        "pl" -> LangPl.map
        "th" -> LangTh.map
        "tr" -> LangTr.map
        "id" -> LangId.map
        else -> null
    }
}
