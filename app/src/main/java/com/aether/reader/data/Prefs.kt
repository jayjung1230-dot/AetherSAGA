package com.aether.reader.data

import android.content.Context
import com.aether.reader.domain.display.DisplayKind
import com.aether.reader.domain.display.DisplaySettings
import com.aether.reader.domain.display.PageTransition
import com.aether.reader.platform.HardwareSpec
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

enum class ReaderAction { NONE, NEXT, PREV, FULL_REFRESH, BOOKMARK, MENU, TOGGLE_DARK }

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("aether", Context.MODE_PRIVATE)

    var ttsSpeed: Float
        get() = sp.getFloat("tts_speed", 1.0f)
        set(v) = sp.edit().putFloat("tts_speed", v).apply()

    var ttsPitch: Float
        get() = sp.getFloat("tts_pitch", 1.0f)
        set(v) = sp.edit().putFloat("tts_pitch", v).apply()

    var ttsVoiceName: String
        get() = sp.getString("tts_voice_name", "") ?: ""
        set(v) = sp.edit().putString("tts_voice_name", v).apply()

    var ttsMultiVoiceEnabled: Boolean
        get() = sp.getBoolean("tts_multi_voice_enabled", false)
        set(v) = sp.edit().putBoolean("tts_multi_voice_enabled", v).apply()

    var ttsDialoguePitch: Float
        get() = sp.getFloat("tts_dialogue_pitch", 1.15f)
        set(v) = sp.edit().putFloat("tts_dialogue_pitch", v).apply()

    var ttsNarratorPitch: Float
        get() = sp.getFloat("tts_narrator_pitch", 0.95f)
        set(v) = sp.edit().putFloat("tts_narrator_pitch", v).apply()

    private fun int(key: String, def: Int) = object : ReadWriteProperty<Any?, Int> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = sp.getInt(key, def)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Int) { sp.edit().putInt(key, value).apply() }
    }
    private fun long(key: String, def: Long) = object : ReadWriteProperty<Any?, Long> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = sp.getLong(key, def)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Long) { sp.edit().putLong(key, value).apply() }
    }
    private fun float(key: String, def: Float) = object : ReadWriteProperty<Any?, Float> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = sp.getFloat(key, def)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Float) { sp.edit().putFloat(key, value).apply() }
    }
    private fun str(key: String, def: String) = object : ReadWriteProperty<Any?, String> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = sp.getString(key, def) ?: def
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: String) { sp.edit().putString(key, value).apply() }
    }
    private fun bool(key: String, def: Boolean) = object : ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = sp.getBoolean(key, def)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) { sp.edit().putBoolean(key, value).apply() }
    }

    // Language: "AUTO" (defaults to Korean first, or matches supported system locale), or one of L10n.SUPPORTED_CODES
    var language by str("appLanguage", "AUTO")

    fun getEffectiveLanguage(context: Context): String {
        val saved = language
        if (saved in L10n.SUPPORTED_CODES) return saved
        val sysLocale = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            android.content.res.Resources.getSystem().configuration.locales[0]
        } else {
            @Suppress("DEPRECATION")
            android.content.res.Resources.getSystem().configuration.locale
        }
        val lang = sysLocale.language.lowercase(java.util.Locale.ROOT)
        val country = sysLocale.country.uppercase(java.util.Locale.ROOT)
        val initialLang = when {
            lang == "ko" -> "ko"
            lang == "de" -> "de"
            lang == "en" -> "en"
            lang == "es" -> "es"
            lang == "fr" -> "fr"
            lang == "it" -> "it"
            lang == "ja" -> "ja"
            lang == "pt" -> "pt"
            lang == "zh" -> if (country in setOf("TW", "HK", "MO") || sysLocale.script.equals("Hant", ignoreCase = true)) "zh-TW" else "zh-CN"
            else -> "ko" // Korean top-priority default
        }
        language = initialLang
        return initialLang
    }

    // Typography & Viewer Baseline Defaults (8pt, 2.0x line height, 2dp paragraph gap, 20dp margin, boldness 1)
    var useDocumentDefaults by bool("useDocumentDefaults", false)
    var isDefaultGuideInstalled by bool("default_guide_installed_v25", false)
    var fontSizePt by int("fontSizePt", 8)
    var lineHeight by float("lineHeight", 2.0f)
    var paraSpacingDp by int("paraSpacingDp", 2)
    var letterSpacingEm by float("letterSpacingEm", 0f)
    var marginDp by int("marginDp", 20)
    var fontPath by str("fontPath", "")
    var colorTag by int("colorTag", 0)
    var txtEncoding by str("txtEncoding", "AUTO") // AUTO, UTF-8, x-windows-949, EUC-KR, Shift_JIS

    // Comic & Manga Settings
    var comicDirection by str("comicDirectionV2", "LTR") // LTR (default, same as EPUB/PDF), RTL (Manga)
    var comicSplitMode by str("comicSplitMode", "AUTO_SPLIT") // AUTO_SPLIT, FIT_WIDTH, FIT_HEIGHT
    var comicDoublePageMode by str("comicDoublePageMode", "AUTO") // AUTO (2-page on wide LCD/OLED), DOUBLE, SINGLE
    var comicCoverSingle by bool("comicCoverSingle", true) // Keep page 1 solo so 2-3p pair cleanly
    var comicContrastBoost by bool("comicContrastBoost", true) // Gamma +2.0 and pencil line enhancement for E-Ink

    // PDF Layout, Manga Direction & E-Ink Contrast Settings
    var pdfLayoutMode by str("pdfLayoutMode", "AUTO_CROP") // FIT_PAGE, AUTO_CROP, TWO_COLUMN, HALF_SPLIT, DOUBLE_PAGE
    var pdfDirection by str("pdfDirection", "LTR") // LTR (default) or RTL (Japanese scanned manga PDF)
    var pdfCoverSingle by bool("pdfCoverSingle", true) // Keep page 1 solo in DOUBLE_PAGE mode
    var pdfContrastBoost by bool("pdfContrastBoost", false) // High-contrast boost for scanned E-Ink PDFs

    private fun bookSettingKey(path: String, suffix: String): String {
        val norm = path.removePrefix("file://")
        return "bk_${norm.hashCode().toUInt().toString(16)}_$suffix"
    }

    fun getBookDirection(path: String, fallback: String): String =
        sp.getString(bookSettingKey(path, "dir"), fallback) ?: fallback

    fun setBookDirection(path: String, dir: String) {
        sp.edit().putString(bookSettingKey(path, "dir"), dir).apply()
    }

    fun getBookDoublePageMode(path: String, fallback: String): String =
        sp.getString(bookSettingKey(path, "dbl"), fallback) ?: fallback

    fun setBookDoublePageMode(path: String, mode: String) {
        sp.edit().putString(bookSettingKey(path, "dbl"), mode).apply()
    }

    fun getBookCoverSingle(path: String, fallback: Boolean): Boolean =
        sp.getBoolean(bookSettingKey(path, "cov"), fallback)

    fun setBookCoverSingle(path: String, single: Boolean) {
        sp.edit().putBoolean(bookSettingKey(path, "cov"), single).apply()
    }

    fun getBookSpreadShift(path: String): Boolean =
        sp.getBoolean(bookSettingKey(path, "shift"), false)

    fun setBookSpreadShift(path: String, shift: Boolean) {
        sp.edit().putBoolean(bookSettingKey(path, "shift"), shift).apply()
    }

    fun getBookPdfLayoutMode(path: String, fallback: String): String =
        sp.getString(bookSettingKey(path, "pdfm"), fallback) ?: fallback

    fun setBookPdfLayoutMode(path: String, mode: String) {
        sp.edit().putString(bookSettingKey(path, "pdfm"), mode).apply()
    }

    /** Exports all per-book overrides (`bk_*`: comic/PDF, rating, review, vertical text) for lossless backup & Google Drive sync. */
    fun exportPerBookOverrides(): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        for ((k, v) in sp.all) {
            if (k.startsWith("bk_") && (v is String || v is Boolean || v is Int)) {
                out[k] = v
            }
        }
        return out
    }

    /** Imports per-book overrides (`bk_*`) from backup/sync without overwriting unrelated prefs. */
    fun importPerBookOverrides(entries: Map<String, Any>) {
        if (entries.isEmpty()) return
        val ed = sp.edit()
        for ((k, v) in entries) {
            if (!k.startsWith("bk_")) continue
            when (v) {
                is Boolean -> ed.putBoolean(k, v)
                is String -> ed.putString(k, v)
                is Number -> ed.putInt(k, v.toInt())
            }
        }
        ed.apply()
    }

    // Display
    var boldness by int("boldness", 1)
    var refreshEvery by int("refreshEvery", 6)
    var transition by str("transition", PageTransition.INSTANT.name)
    var forcedKind by str("forcedKind", "")
    var displayDevicePreset by str("displayDevicePreset", "AUTO") // AUTO, MONO_EINK, COLOR_EINK, LCD_OLED
    var einkSleepScreenMode by int("einkSleepScreenMode", 0) // 0: Off, 1: Cover Only, 2: Cover + Progress Info
    var ttsCurrentChapterOnly: Boolean
        get() = sp.getBoolean("tts_current_chapter_only", false)
        set(v) = sp.edit().putBoolean("tts_current_chapter_only", v).apply()
    var readingTheme by str("readingTheme", "WHITE") // WHITE, SEPIA, DARK, OLED_BLACK
    var dark by bool("dark", false)
    var ghostClearEnabled by bool("ghostClearEnabled", true) // LCD/OLED defaults to false (see applyHardwareDefaults)
    var orientationLocked by bool("orientationLocked", false)
    var lockedOrientation by int("lockedOrientation", -1) // ActivityInfo.SCREEN_ORIENTATION_* captured when locking
    var floatingPickerNavEnabled by bool("floatingPickerNavEnabled", true) // User-configurable floating back button on file picker

    // Advanced Feature Toggles & Hardware Overrides
    var dropCaps by bool("dropCaps", false)
    var readingRuler by bool("readingRuler", false)
    var pomodoroTimer by bool("pomodoroTimer", false)
    var autoTurnEnabled by bool("autoTurnEnabled", false)
    var autoTurnSeconds by int("autoTurnSeconds", 20)
    var turboPaging by bool("turboPaging", false)
    var experimentalOverride by bool("experimentalOverride", false)

    // Gemini AI Reading Assistant
    var geminiAiEnabled by bool("geminiAiEnabled", true) // Default ON
    var geminiApiKey by str("geminiApiKey", "")
    var geminiModel by str("geminiModel", "gemini-1.5-flash")

    // Daily Reading Stats
    var statsDate by str("statsDate", "")
    var todayMinutes by int("todayMinutes", 0)
    var todayPages by int("todayPages", 0)
    var todayMillis by long("todayMillis", 0L)

    fun recordReading(pagesDelta: Int, msDelta: Long) {
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        if (statsDate != today) {
            statsDate = today
            todayMinutes = 0
            todayPages = 0
            todayMillis = 0L
        }
        todayPages += pagesDelta
        todayMillis += msDelta.coerceAtLeast(0L)
        todayMinutes = (todayMillis / 60_000L).toInt()
    }

    // Hardware
    var followSystemBrightness by bool("followSystemBrightness", true)
    var brightness by float("brightness", 0.5f)
    var warmth by float("warmth", 0f)
    var ctmBroadcastAction by str("ctmAction", "")
    var ctmBroadcastExtra by str("ctmExtra", "value")
    var idleDimMinutes by int("idleDimMin", 3)

    // Library & Migration Flags
    var libraryMode by int("libMode", 0)
    var librarySort by int("libSort", 0)   // 0 recent, 1 title, 2 author
    var scanned by bool("scanned", false)
    var hwDefaultsApplied by bool("hwDefaultsApplied_v4", false)
    var manualShelfMigrated by bool("manualShelfMigrated_v1", false)

    // Sync & Share
    var shareEmail by str("shareEmail", "")
    var smtpUser by str("smtpUser", "")
    var smtpPass by str("smtpPass", "")
    var smtpHost by str("smtpHost", "")
    var smtpPort by int("smtpPort", 465)
    var webdavUrl by str("webdavUrl", "")
    var webdavUser by str("webdavUser", "")
    var webdavPass by str("webdavPass", "")

    /**
     * Applies baseline viewer defaults (Font 8pt, LineHeight 2.0x, ParaSpacing 2dp, Margin 20dp, Boldness 1)
     * alongside hardware-aware performance settings.
     */
    fun applyHardwareDefaults(spec: HardwareSpec) {
        useDocumentDefaults = false
        fontSizePt = 8
        lineHeight = 2.0f
        paraSpacingDp = 2
        marginDp = 20
        boldness = 1
        letterSpacingEm = 0f
        dropCaps = false
        readingRuler = false
        pomodoroTimer = false

        when {
            spec.isLowSpecEink -> {
                refreshEvery = 6
                transition = PageTransition.INSTANT.name
                dark = false
                idleDimMinutes = 3
                turboPaging = false
            }
            spec.isHighSpecEink -> {
                refreshEvery = if (spec.displayKind == DisplayKind.COLOR_EINK) 5 else 8
                transition = PageTransition.INSTANT.name
                dark = false
                idleDimMinutes = 5
                turboPaging = true
            }
            else -> { // LCD / OLED Tablets
                ghostClearEnabled = false // LCD/OLED has no ghosting: disabled by default
                refreshEvery = 30
                transition = PageTransition.SLIDE.name
                dark = false
                idleDimMinutes = 10
                turboPaging = true
            }
        }
        hwDefaultsApplied = true
    }

    /** Resets typography to the standard baseline (8pt, 2.0x, 2dp, 20dp, boldness 1). */
    fun resetToDefaultStyle() {
        useDocumentDefaults = false
        fontSizePt = 8
        lineHeight = 2.0f
        paraSpacingDp = 2
        marginDp = 20
        boldness = 1
        letterSpacingEm = 0f
        dropCaps = false
    }

    fun displaySettings() = DisplaySettings(
        fullRefreshEveryNPages = refreshEvery.coerceIn(1, 30),
        boldnessLevel = boldness.coerceIn(0, 10),
        preferredTransition = try { PageTransition.valueOf(transition) } catch (_: Exception) { PageTransition.INSTANT },
        forcedKind = try { if (forcedKind.isEmpty()) null else DisplayKind.valueOf(forcedKind) } catch (_: Exception) { null },
        devicePreset = displayDevicePreset,
        ghostClearEnabled = ghostClearEnabled
    )

    // Key remapping: short and long press per key code.
    private val defaultShort = mapOf(
        24 to ReaderAction.PREV, 25 to ReaderAction.NEXT, 92 to ReaderAction.PREV, 93 to ReaderAction.NEXT,
        19 to ReaderAction.PREV, 20 to ReaderAction.NEXT, 21 to ReaderAction.PREV, 22 to ReaderAction.NEXT,
        23 to ReaderAction.MENU, 66 to ReaderAction.MENU, 87 to ReaderAction.NEXT, 88 to ReaderAction.PREV,
        85 to ReaderAction.NEXT, 79 to ReaderAction.NEXT
    )
    private val defaultLong = mapOf(24 to ReaderAction.FULL_REFRESH, 25 to ReaderAction.BOOKMARK)

    fun keyAction(code: Int, long: Boolean): ReaderAction {
        val k = (if (long) "key_l_" else "key_s_") + code
        val s = sp.getString(k, null)
        if (s != null) return try { ReaderAction.valueOf(s) } catch (_: Exception) { ReaderAction.NONE }
        return (if (long) defaultLong else defaultShort)[code] ?: ReaderAction.NONE
    }
    fun setKeyAction(code: Int, long: Boolean, a: ReaderAction) {
        sp.edit().putString((if (long) "key_l_" else "key_s_") + code, a.name).apply()
    }

    // 3x3 touch zones (row-major). Defaults: left column prev, right column next, centre menu, bottom-centre full refresh.
    fun zoneAction(row: Int, col: Int): ReaderAction {
        val s = sp.getString("zone_${row}_$col", null)
        if (s != null) return try { ReaderAction.valueOf(s) } catch (_: Exception) { ReaderAction.NONE }
        return when {
            col == 0 -> ReaderAction.PREV
            col == 2 -> ReaderAction.NEXT
            row == 2 -> ReaderAction.FULL_REFRESH
            else -> ReaderAction.MENU
        }
    }
    fun setZoneAction(row: Int, col: Int, a: ReaderAction) { sp.edit().putString("zone_${row}_$col", a.name).apply() }

    // Custom Bookshelves & Book-to-Shelf Mapping
    var selectedShelf by str("selectedShelf_v1", "") // "" means "전체 도서"

    fun getShelves(): List<String> {
        val json = sp.getString("custom_shelves_v1", "[]") ?: "[]"
        return try {
            val arr = org.json.JSONArray(json)
            val list = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val s = arr.getString(i).trim()
                if (s.isNotEmpty() && !list.contains(s)) list.add(s)
            }
            list
        } catch (_: Throwable) { emptyList() }
    }

    fun addShelf(name: String): Boolean {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return false
        val current = getShelves().toMutableList()
        if (current.contains(trimmed)) return false
        current.add(trimmed)
        val arr = org.json.JSONArray()
        current.forEach { arr.put(it) }
        sp.edit().putString("custom_shelves_v1", arr.toString()).apply()
        return true
    }

    @Volatile private var cachedBookShelfMap: java.util.concurrent.ConcurrentHashMap<String, String>? = null

    fun getAllBookShelves(): Map<String, String> {
        val cached = cachedBookShelfMap
        if (cached != null) return cached
        val map = java.util.concurrent.ConcurrentHashMap<String, String>()
        val json = sp.getString("book_shelf_map_v1", "{}") ?: "{}"
        try {
            val obj = org.json.JSONObject(json)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                map[k] = obj.getString(k)
            }
        } catch (_: Throwable) {}
        cachedBookShelfMap = map
        return map
    }

    private fun getBookShelfMap(): Map<String, String> = getAllBookShelves()

    fun getBookShelf(bookPath: String): String {
        return getAllBookShelves()[bookPath] ?: ""
    }

    fun renameShelf(oldName: String, newName: String): Boolean {
        val trimmed = newName.trim()
        if (trimmed.isEmpty() || oldName == trimmed) return false
        val current = getShelves().toMutableList()
        if (current.contains(trimmed)) return false
        val idx = current.indexOf(oldName)
        if (idx < 0) return false
        current[idx] = trimmed
        val arr = org.json.JSONArray()
        current.forEach { arr.put(it) }

        val map = java.util.concurrent.ConcurrentHashMap(getAllBookShelves())
        for ((path, shelf) in map) {
            if (shelf == oldName) map[path] = trimmed
        }
        cachedBookShelfMap = map

        val mapJson = org.json.JSONObject()
        map.forEach { (k, v) -> mapJson.put(k, v) }

        sp.edit()
            .putString("custom_shelves_v1", arr.toString())
            .putString("book_shelf_map_v1", mapJson.toString())
            .apply()

        if (selectedShelf == oldName) selectedShelf = trimmed
        return true
    }

    fun deleteShelf(name: String): Boolean {
        val current = getShelves().toMutableList()
        if (!current.remove(name)) return false
        val arr = org.json.JSONArray()
        current.forEach { arr.put(it) }

        val map = java.util.concurrent.ConcurrentHashMap(getAllBookShelves())
        val it = map.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value == name) it.remove()
        }
        cachedBookShelfMap = map

        val mapJson = org.json.JSONObject()
        map.forEach { (k, v) -> mapJson.put(k, v) }

        sp.edit()
            .putString("custom_shelves_v1", arr.toString())
            .putString("book_shelf_map_v1", mapJson.toString())
            .apply()

        if (selectedShelf == name) selectedShelf = ""
        return true
    }

    fun setBookShelf(bookPath: String, shelfName: String) {
        val map = java.util.concurrent.ConcurrentHashMap(getAllBookShelves())
        if (shelfName.isBlank()) {
            map.remove(bookPath)
        } else {
            map[bookPath] = shelfName.trim()
        }
        cachedBookShelfMap = map

        val obj = org.json.JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        sp.edit().putString("book_shelf_map_v1", obj.toString()).apply()
    }

    fun setBooksShelf(bookPaths: Collection<String>, shelfName: String) {
        val map = java.util.concurrent.ConcurrentHashMap(getAllBookShelves())
        val s = shelfName.trim()
        for (path in bookPaths) {
            if (s.isBlank()) {
                map.remove(path)
            } else {
                map[path] = s
            }
        }
        cachedBookShelfMap = map

        val obj = org.json.JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        sp.edit().putString("book_shelf_map_v1", obj.toString()).apply()
    }

    // ── Ver. 2.8: Reading Goals (Daily Minutes & Yearly Completed Books) ──
    var dailyGoalMinutes by int("dailyGoalMinutes_v28", 30)
    var yearlyGoalBooks by int("yearlyGoalBooks_v28", 12)

    // ── Ver. 2.8: Book Tags & Tag Filter ──
    var selectedTag by str("selectedTag_v28", "")

    @Volatile private var cachedBookTagsMap: java.util.concurrent.ConcurrentHashMap<String, List<String>>? = null

    fun getAllBookTagsMap(): Map<String, List<String>> {
        val cached = cachedBookTagsMap
        if (cached != null) return cached
        val map = java.util.concurrent.ConcurrentHashMap<String, List<String>>()
        val json = sp.getString("book_tags_map_v1", "{}") ?: "{}"
        try {
            val obj = org.json.JSONObject(json)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val arr = obj.optJSONArray(k) ?: continue
                val list = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i).trim()
                    if (t.isNotEmpty() && !list.contains(t)) list.add(t)
                }
                if (list.isNotEmpty()) map[k] = list
            }
        } catch (_: Throwable) {}
        cachedBookTagsMap = map
        return map
    }

    fun getBookTags(bookPath: String): List<String> = getAllBookTagsMap()[bookPath] ?: emptyList()

    fun getAllUniqueTags(): List<String> = getAllBookTagsMap().values.flatten().distinct().sorted()

    private fun persistBookTagsMap(map: java.util.concurrent.ConcurrentHashMap<String, List<String>>) {
        cachedBookTagsMap = map
        val obj = org.json.JSONObject()
        for ((k, tags) in map) {
            if (tags.isEmpty()) continue
            val arr = org.json.JSONArray()
            tags.forEach { arr.put(it) }
            obj.put(k, arr)
        }
        sp.edit().putString("book_tags_map_v1", obj.toString()).apply()
    }

    fun setBookTags(bookPath: String, tags: List<String>) {
        val map = java.util.concurrent.ConcurrentHashMap(getAllBookTagsMap())
        val cleaned = tags.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleaned.isEmpty()) map.remove(bookPath) else map[bookPath] = cleaned
        persistBookTagsMap(map)
    }

    fun addTagsToBooks(bookPaths: Collection<String>, tagsToAdd: List<String>) {
        val cleaned = tagsToAdd.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (cleaned.isEmpty()) return
        val map = java.util.concurrent.ConcurrentHashMap(getAllBookTagsMap())
        for (path in bookPaths) {
            val merged = (map[path].orEmpty() + cleaned).distinct()
            map[path] = merged
        }
        persistBookTagsMap(map)
    }

    // ── Ver. 2.8: OPDS 1.2 Catalog Bookmarks ──
    fun getOpdsCatalogs(): List<com.aether.reader.features.opds.OpdsCatalogBookmark> {
        val raw = sp.getString("opds_catalogs_v1", null)
        if (raw.isNullOrBlank()) {
            return listOf(
                com.aether.reader.features.opds.OpdsCatalogBookmark(
                    name = "Standard Ebooks (Public Classics)",
                    url = "https://standardebooks.org/feeds/opds"
                )
            )
        }
        return try {
            val arr = org.json.JSONArray(raw)
            val list = mutableListOf<com.aether.reader.features.opds.OpdsCatalogBookmark>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val url = o.optString("url").trim()
                if (url.isEmpty()) continue
                list.add(
                    com.aether.reader.features.opds.OpdsCatalogBookmark(
                        name = o.optString("name", url),
                        url = url,
                        username = o.optString("user", ""),
                        password = o.optString("pass", "")
                    )
                )
            }
            list
        } catch (_: Throwable) { emptyList() }
    }

    private fun saveOpdsCatalogs(list: List<com.aether.reader.features.opds.OpdsCatalogBookmark>) {
        val arr = org.json.JSONArray()
        for (c in list) {
            val o = org.json.JSONObject()
            o.put("name", c.name)
            o.put("url", c.url)
            o.put("user", c.username)
            o.put("pass", c.password)
            arr.put(o)
        }
        sp.edit().putString("opds_catalogs_v1", arr.toString()).apply()
    }

    fun addOpdsCatalog(bookmark: com.aether.reader.features.opds.OpdsCatalogBookmark) {
        val list = getOpdsCatalogs().filterNot { it.url.equals(bookmark.url, ignoreCase = true) } + bookmark
        saveOpdsCatalogs(list)
    }

    fun removeOpdsCatalog(url: String) {
        val list = getOpdsCatalogs().filterNot { it.url.equals(url, ignoreCase = true) }
        saveOpdsCatalogs(list)
    }

    // ── Google Drive SAF Sync & Periodic Auto-Save (5 / 10 / 15 / 30 min) ──
    var gdriveSyncUri by str("gdriveSyncUri_v1", "")
    var gdriveSyncDisplayName by str("gdriveSyncDisplayName_v1", "")
    var gdriveAutoSaveMinutes by int("gdriveAutoSaveMinutes_v1", 0) // 0 = off, 5, 10, 15, 30
    var gdriveLastSavedAt by long("gdriveLastSavedAt_v1", 0L)

    // ── Watch Folder Auto-Scan ──
    var watchFolderPath by str("watchFolderPath_v1", "")

    // ── Per-Book Rating (1..5), One-Line Review & Vertical Text (Tategaki) ──
    private fun bookPrefHash(path: String): String =
        path.trim().removePrefix("file://").hashCode().toUInt().toString(16)

    fun getBookRating(path: String): Int = sp.getInt("bk_rating_${bookPrefHash(path)}", 0).coerceIn(0, 5)
    fun setBookRating(path: String, rating: Int) {
        sp.edit().putInt("bk_rating_${bookPrefHash(path)}", rating.coerceIn(0, 5)).apply()
    }

    fun getBookReview(path: String): String = sp.getString("bk_review_${bookPrefHash(path)}", "") ?: ""
    fun setBookReview(path: String, review: String) {
        sp.edit().putString("bk_review_${bookPrefHash(path)}", review.trim()).apply()
    }

    fun isBookVerticalText(path: String): Boolean = sp.getBoolean("bk_vert_${bookPrefHash(path)}", false)
    fun setBookVerticalText(path: String, enabled: Boolean) {
        sp.edit().putBoolean("bk_vert_${bookPrefHash(path)}", enabled).apply()
    }
}
