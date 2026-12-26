package com.aether.reader.data

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import org.json.JSONObject
import java.util.Locale

object L10n {
    data class LangOption(
        val code: String,
        val displayLabel: String,
        val guideAsset: String,
        val guideFileName: String
    )

    /**
     * Korean is pinned first as top-priority default; remaining 9 languages are strictly alphabetical.
     */
    val SUPPORTED_LANGUAGES: List<LangOption> = listOf(
        LangOption("ko", "한국어 (Korean)", "books/AetherSAGA_User_Guide.epub", "AetherSAGA_User_Guide.epub"),
        LangOption("de", "Deutsch (German)", "books/AetherSAGA_User_Guide_de.epub", "AetherSAGA_User_Guide_de.epub"),
        LangOption("en", "English", "books/AetherSAGA_User_Guide_en.epub", "AetherSAGA_User_Guide_en.epub"),
        LangOption("es", "Español (Spanish)", "books/AetherSAGA_User_Guide_es.epub", "AetherSAGA_User_Guide_es.epub"),
        LangOption("fr", "Français (French)", "books/AetherSAGA_User_Guide_fr.epub", "AetherSAGA_User_Guide_fr.epub"),
        LangOption("it", "Italiano (Italian)", "books/AetherSAGA_User_Guide_it.epub", "AetherSAGA_User_Guide_it.epub"),
        LangOption("ja", "日本語 (Japanese)", "books/AetherSAGA_User_Guide_ja.epub", "AetherSAGA_User_Guide_ja.epub"),
        LangOption("pt", "Português (Portuguese)", "books/AetherSAGA_User_Guide_pt.epub", "AetherSAGA_User_Guide_pt.epub"),
        LangOption("zh-CN", "简体中文 (Chinese Simplified)", "books/AetherSAGA_User_Guide_zh-CN.epub", "AetherSAGA_User_Guide_zh-CN.epub"),
        LangOption("zh-TW", "繁體中文 (Chinese Traditional)", "books/AetherSAGA_User_Guide_zh-TW.epub", "AetherSAGA_User_Guide_zh-TW.epub")
    )

    val SUPPORTED_CODES: Set<String> = SUPPORTED_LANGUAGES.map { it.code }.toSet()

    @Volatile
    private var activeLanguage: String = "ko"

    @Volatile
    private var activeDict: Map<String, String> = emptyMap()

    val language: String get() = activeLanguage
    val isKorean: Boolean get() = activeLanguage == "ko"

    fun currentOption(): LangOption =
        SUPPORTED_LANGUAGES.firstOrNull { it.code.equals(activeLanguage, ignoreCase = true) }
            ?: SUPPORTED_LANGUAGES.first()

    fun currentGuideAssetPath(): String = currentOption().guideAsset
    fun currentGuideFileName(): String = currentOption().guideFileName

    fun normalizeCode(raw: String?): String {
        val c = raw?.trim().orEmpty()
        return SUPPORTED_LANGUAGES.firstOrNull { it.code.equals(c, ignoreCase = true) }?.code ?: "ko"
    }

    fun init(context: Context, prefs: Prefs) {
        val lang = prefs.getEffectiveLanguage(context)
        activeLanguage = normalizeCode(lang)
        loadDictionary(context, activeLanguage)
        applyLocale(context, activeLanguage)
    }

    fun setLanguage(context: Context, lang: String, prefs: Prefs) {
        val validLang = normalizeCode(lang)
        activeLanguage = validLang
        prefs.language = validLang
        loadDictionary(context, validLang)
        applyLocale(context, validLang)
    }

    private fun loadDictionary(context: Context, langCode: String) {
        if (langCode == "ko" || langCode == "en") {
            activeDict = emptyMap()
            return
        }
        activeDict = try {
            val raw = context.assets.open("i18n/$langCode.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
            val obj = JSONObject(raw)
            val map = HashMap<String, String>(obj.length() * 2)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k, "")
                if (v.isNotEmpty()) map[k] = v
            }
            map
        } catch (_: Throwable) {
            emptyMap()
        }
    }

    /** Pure-JVM helper for unit testing dictionary loading without Android Context. */
    internal fun setDictionaryForTest(langCode: String, dict: Map<String, String>) {
        activeLanguage = normalizeCode(langCode)
        activeDict = dict
    }

    fun toLocale(langCode: String): Locale = when (langCode) {
        "ko" -> Locale.KOREAN
        "en" -> Locale.US
        "de" -> Locale.GERMANY
        "es" -> Locale("es", "ES")
        "fr" -> Locale.FRANCE
        "it" -> Locale.ITALY
        "ja" -> Locale.JAPAN
        "pt" -> Locale("pt", "BR")
        "zh-CN" -> Locale.SIMPLIFIED_CHINESE
        "zh-TW" -> Locale.TRADITIONAL_CHINESE
        else -> Locale.KOREAN
    }

    fun applyLocale(context: Context, lang: String): Context {
        val locale = toLocale(lang)
        Locale.setDefault(locale)
        val res = context.resources
        val config = Configuration(res.configuration)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            config.setLocale(locale)
            val localeList = LocaleList(locale)
            LocaleList.setDefault(localeList)
            config.setLocales(localeList)
            @Suppress("DEPRECATION")
            res.updateConfiguration(config, res.displayMetrics)
            return context.createConfigurationContext(config)
        } else {
            @Suppress("DEPRECATION")
            config.locale = locale
            @Suppress("DEPRECATION")
            res.updateConfiguration(config, res.displayMetrics)
            return context
        }
    }

    /**
     * Returns localized string for the active language:
     * - `ko` -> [ko]
     * - `en` -> [en]
     * - `de/es/fr/it/ja/zh-CN/zh-TW` -> lookup [en] in loaded JSON pack (with smart prefix fallback for dynamic `Label: Value` strings).
     */
    fun t(ko: String, en: String): String {
        val lang = activeLanguage
        if (lang == "ko") return ko
        if (lang == "en") return en
        val dict = activeDict
        if (dict.isEmpty()) return en
        dict[en]?.let { return it }
        if (en.indexOf('\n') >= 0) {
            dict[en.replace("\n", "\\n")]?.let { return it.replace("\\n", "\n") }
        }
        // Smart prefix translation for dynamic "Label: value" strings (normalizing \n -> \\n)
        val colonIdx = en.indexOf(": ")
        if (colonIdx in 2..96) {
            val prefix = en.substring(0, colonIdx)
            val rest = en.substring(colonIdx + 2)
            val trPrefix = dict[prefix] ?: if (prefix.indexOf('\n') >= 0) dict[prefix.replace("\n", "\\n")]?.replace("\\n", "\n") else null
            if (trPrefix != null) {
                val trRest = dict[rest] ?: rest
                return "$trPrefix: $trRest"
            }
        }
        return en
    }
}
