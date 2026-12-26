package com.aether.reader.features.sync

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.aether.reader.App
import com.aether.reader.data.AppDatabase
import com.aether.reader.data.CompletedBookEntity
import com.aether.reader.data.DailyReadingStatsEntity
import com.aether.reader.data.HighlightEntity
import com.aether.reader.data.L10n
import com.aether.reader.data.Prefs
import com.aether.reader.data.ShareFileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Zero-dependency Google Drive Reading Info Sharing, SAF Auto-Save (5 / 10 / 15 / 30 min),
 * and Cross-Device 3-Way Merge Engine.
 *
 * Uses Android Storage Access Framework (ACTION_CREATE_DOCUMENT / ACTION_OPEN_DOCUMENT) with
 * persistable Read/Write URI permissions — requires zero Google Play Services SDK or OAuth keys,
 * and works identically on E-Ink readers (LunaX) and Android smartphones/tablets.
 */
object GoogleDriveSyncHelper {

    const val REQ_CREATE_DRIVE_FILE = 951
    const val REQ_OPEN_DRIVE_FILE = 952
    const val REQ_LINK_EXISTING_DRIVE_FILE = 953
    const val REQ_MANUAL_DRIVE_UPLOAD = 954
    private const val GDRIVE_PACKAGE = "com.google.android.apps.docs"

    fun formatLastSavedLabel(lastSavedAtMs: Long): String {
        if (lastSavedAtMs <= 0L) return L10n.t("기록 없음", "Never")
        return try {
            java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(lastSavedAtMs))
        } catch (_: Throwable) {
            L10n.t("저장됨", "Saved")
        }
    }

    /** Returns true only when [uriStr] actually points to Google Drive's cloud DocumentsProvider. */
    fun isGoogleDriveUri(uriStr: String): Boolean {
        if (uriStr.isBlank()) return false
        return try {
            val auth = Uri.parse(uriStr).authority.orEmpty().lowercase()
            auth.contains("com.google.android.apps.docs") || auth.contains("google") && auth.contains("drive")
        } catch (_: Throwable) {
            false
        }
    }

    /** Human-readable storage badge so users immediately see Cloud Drive vs accidental Local storage. */
    fun describeStorageLocation(uriStr: String): String = when {
        uriStr.isBlank() -> L10n.t("미지정", "Not linked")
        isGoogleDriveUri(uriStr) -> L10n.t("☁ 구글 드라이브 (클라우드)", "☁ Google Drive (Cloud)")
        else -> L10n.t("⚠ 기기 로컬 폴더 (드라이브 아님!)", "⚠ Device Local Storage (Not Drive!)")
    }

    fun isGoogleDriveAppInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(GDRIVE_PACKAGE, 0)
        true
    } catch (_: Throwable) {
        false
    }

    val AUTO_SAVE_INTERVAL_OPTIONS = intArrayOf(0, 5, 10, 15, 30)

    data class MergeSummary(
        val booksUpdated: Int,
        val highlightsAdded: Int,
        val completedAdded: Int,
        val statsDaysMerged: Int
    )

    private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ioMutex = Mutex()
    @Volatile private var autoSaveJob: Job? = null

    /** Starts or updates the periodic auto-save loop based on Prefs.gdriveAutoSaveMinutes. */
    fun refreshAutoSaveSchedule(app: App) {
        autoSaveJob?.cancel()
        autoSaveJob = null
        val intervalMin = app.prefs.gdriveAutoSaveMinutes
        val uriStr = app.prefs.gdriveSyncUri
        if (intervalMin <= 0 || uriStr.isBlank()) return

        val intervalMs = intervalMin.coerceIn(5, 60) * 60_000L
        autoSaveJob = syncScope.launch {
            while (isActive) {
                delay(intervalMs)
                if (app.prefs.gdriveAutoSaveMinutes <= 0 || app.prefs.gdriveSyncUri.isBlank()) break
                saveToPersistedUri(app)
            }
        }
    }

    /** Triggered opportunistically on ReaderActivity.onPause if the configured interval has elapsed. */
    fun triggerAutoSaveIfDue(app: App) {
        val intervalMin = app.prefs.gdriveAutoSaveMinutes
        val uriStr = app.prefs.gdriveSyncUri
        if (intervalMin <= 0 || uriStr.isBlank()) return
        val elapsed = System.currentTimeMillis() - app.prefs.gdriveLastSavedAt
        if (elapsed >= intervalMin * 60_000L) {
            syncScope.launch { saveToPersistedUri(app) }
        }
    }

    /** Launches SAF document creator wrapped in DocumentPickerActivity so E-Ink devices keep the floating Back/Close bar. */
    fun launchCreateDriveSyncFile(activity: Activity) {
        val intent = Intent(activity, com.aether.reader.app.DocumentPickerActivity::class.java).apply {
            putExtra("EXTRA_MODE", "DRIVE_CREATE")
        }
        try {
            activity.startActivityForResult(intent, REQ_CREATE_DRIVE_FILE)
        } catch (_: Throwable) {
            android.widget.Toast.makeText(
                activity,
                L10n.t("시스템 파일 선택기를 열 수 없습니다. '지금 저장/공유'를 이용해 주세요.", "Document creator unavailable. Please use 'Save / Share Now'."),
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    /** Launches SAF document picker wrapped in DocumentPickerActivity so E-Ink devices keep the floating Back/Close bar. */
    fun launchOpenDriveSyncFile(activity: Activity) {
        val intent = Intent(activity, com.aether.reader.app.DocumentPickerActivity::class.java).apply {
            putExtra("EXTRA_MODE", "DRIVE_OPEN")
        }
        try {
            activity.startActivityForResult(intent, REQ_OPEN_DRIVE_FILE)
        } catch (_: Throwable) {
            android.widget.Toast.makeText(
                activity,
                L10n.t("시스템 파일 선택기를 열 수 없습니다.", "Document picker unavailable on this device."),
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    /** Launches SAF document picker to link an existing Google Drive JSON file (more reliable on some Android 11 E-Ink ROMs). */
    fun launchLinkExistingDriveSyncFile(activity: Activity) {
        val intent = Intent(activity, com.aether.reader.app.DocumentPickerActivity::class.java).apply {
            putExtra("EXTRA_MODE", "DRIVE_OPEN")
        }
        try {
            activity.startActivityForResult(intent, REQ_LINK_EXISTING_DRIVE_FILE)
        } catch (_: Throwable) {
            android.widget.Toast.makeText(
                activity,
                L10n.t("시스템 파일 선택기를 열 수 없습니다.", "Document picker unavailable on this device."),
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    /** Persists URI permissions and stores display name in Prefs. */
    fun persistUri(ctx: Context, prefs: Prefs, uri: Uri): String {
        try {
            ctx.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: Throwable) {
            try {
                ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {}
        }
        var displayName = "AetherSAGA_ReadingSync.json"
        try {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (c.moveToFirst() && idx >= 0) {
                    displayName = c.getString(idx)?.takeIf { it.isNotBlank() } ?: displayName
                }
            }
        } catch (_: Throwable) {}
        prefs.gdriveSyncUri = uri.toString()
        prefs.gdriveSyncDisplayName = displayName
        return displayName
    }

    /** Writes full reading info JSON into the persisted Google Drive / SAF URI. */
    suspend fun saveToPersistedUri(app: App): Boolean = ioMutex.withLock {
        val uriStr = app.prefs.gdriveSyncUri
        if (uriStr.isBlank()) return@withLock false
        withContext(Dispatchers.IO) {
            try {
                val uri = Uri.parse(uriStr)
                val payload = buildSyncJson(app.db, app.prefs)
                val bytes = payload.toByteArray(Charsets.UTF_8)
                val out = try {
                    app.contentResolver.openOutputStream(uri, "wt")
                } catch (_: Throwable) {
                    null
                } ?: try {
                    app.contentResolver.openOutputStream(uri, "w")
                } catch (_: Throwable) {
                    null
                } ?: app.contentResolver.openOutputStream(uri)
                    ?: return@withContext false
                out.use {
                    it.write(bytes)
                    it.flush()
                }
                app.prefs.gdriveLastSavedAt = System.currentTimeMillis()
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    private const val MAX_SYNC_JSON_BYTES = 15 * 1024 * 1024 // 15 MB OOM guard for accidental huge file selection

    /** Reads JSON from a picked Google Drive / SAF URI (15MB cap) and performs a lossless 3-way merge. */
    suspend fun importAndMergeFromUri(app: App, uri: Uri): MergeSummary? = ioMutex.withLock {
        withContext(Dispatchers.IO) {
            try {
                val raw = app.contentResolver.openInputStream(uri)?.use { inp ->
                    val bos = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    while (true) {
                        val n = inp.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_SYNC_JSON_BYTES) return@withContext null
                        bos.write(buf, 0, n)
                    }
                    bos.toString("UTF-8")
                } ?: return@withContext null
                mergeSyncJson(raw, app.db, app.prefs)
            } catch (_: Throwable) {
                null
            }
        }
    }

    /** Directly shares/uploads the reading info JSON to the Google Drive app (with chooser fallback). */
    suspend fun shareSyncJsonToGoogleDriveApp(activity: Activity, app: App): Boolean {
        return try {
            val file = withContext(Dispatchers.IO) {
                val payload = buildSyncJson(app.db, app.prefs)
                val dir = ShareFileProvider.shareDir(activity)
                File(dir, "AetherSAGA_ReadingSync.json").also { it.writeText(payload, Charsets.UTF_8) }
            }
            val uri = ShareFileProvider.uriForFile(activity, file)
            val baseIntent = Intent(Intent.ACTION_SEND).apply {
                type = "*/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "AetherSAGA_ReadingSync.json")
                putExtra(Intent.EXTRA_TITLE, "AetherSAGA_ReadingSync.json")
                clipData = ClipData.newRawUri("AetherSAGA_ReadingSync.json", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val driveInstalled = isGoogleDriveAppInstalled(activity)
            if (driveInstalled) {
                try {
                    val direct = Intent(baseIntent).apply {
                        setPackage(GDRIVE_PACKAGE)
                    }
                    activity.grantUriPermission(GDRIVE_PACKAGE, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    activity.startActivityForResult(direct, REQ_MANUAL_DRIVE_UPLOAD)
                    app.prefs.gdriveLastSavedAt = System.currentTimeMillis()
                    return true
                } catch (_: Throwable) {
                    // Fallback to system chooser if direct package intent is rejected by ROM/Drive version
                }
            }
            activity.startActivityForResult(
                Intent.createChooser(baseIntent, L10n.t("구글 드라이브로 수동 업로드", "Upload to Google Drive")),
                REQ_MANUAL_DRIVE_UPLOAD
            )
            app.prefs.gdriveLastSavedAt = System.currentTimeMillis()
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Unified lossless JSON builder: preferences, books, highlights, completed books, stats, goals, shelves & tags. */
    suspend fun buildSyncJson(db: AppDatabase, prefs: Prefs): String {
        val root = JSONObject()
        root.put("schema", "aether_saga_backup_v2")
        root.put("version", 2)
        root.put("appName", "AetherSAGA")
        root.put("updatedAt", System.currentTimeMillis())

        root.put("preferences", JSONObject().apply {
            put("fontSizePt", prefs.fontSizePt)
            put("lineHeight", prefs.lineHeight.toDouble())
            put("paraSpacingDp", prefs.paraSpacingDp)
            put("marginDp", prefs.marginDp)
            put("boldness", prefs.boldness)
            put("refreshEvery", prefs.refreshEvery)
            put("dropCaps", prefs.dropCaps)
            put("readingRuler", prefs.readingRuler)
            put("followSystemBrightness", prefs.followSystemBrightness)
            put("displayDevicePreset", prefs.displayDevicePreset)
            put("readingTheme", prefs.readingTheme)
            put("dark", prefs.dark)
            put("pdfLayoutMode", prefs.pdfLayoutMode)
            put("pdfDirection", prefs.pdfDirection)
            put("pdfContrastBoost", prefs.pdfContrastBoost)
            put("comicDirection", prefs.comicDirection)
            put("comicDoublePageMode", prefs.comicDoublePageMode)
            put("comicSplitMode", prefs.comicSplitMode)
            put("comicContrastBoost", prefs.comicContrastBoost)
            val bookOverrides = JSONObject()
            for ((k, v) in prefs.exportPerBookOverrides()) {
                bookOverrides.put(k, v)
            }
            put("bookOverrides", bookOverrides)
        })

        val booksArr = JSONArray()
        for (b in db.books().all()) {
            booksArr.put(JSONObject().apply {
                put("path", b.path)
                put("title", b.title)
                put("author", b.author)
                put("format", b.format)
                put("chapter", b.chapter)
                put("charOffset", b.charOffset)
                put("progress", b.progress.toDouble())
                put("lastRead", b.lastRead)
            })
        }
        root.put("books", booksArr)

        val hlArr = JSONArray()
        for (h in db.highlights().all()) {
            hlArr.put(JSONObject().apply {
                put("bookPath", h.bookPath)
                put("bookTitle", h.bookTitle)
                put("bookAuthor", h.bookAuthor)
                put("kind", h.kind)
                put("chapter", h.chapter)
                put("startChar", h.startChar)
                put("endChar", h.endChar)
                put("quote", h.quote)
                put("note", h.note)
                put("style", h.style)
                put("colorTag", h.colorTag)
                put("progress", h.progress.toDouble())
                put("chapterTitle", h.chapterTitle)
                put("createdAt", h.createdAt)
            })
        }
        root.put("highlights", hlArr)

        val compArr = JSONArray()
        for (c in db.completedBooks().all()) {
            compArr.put(JSONObject().apply {
                put("bookPath", c.bookPath)
                put("title", c.title)
                put("author", c.author)
                put("completedAt", c.completedAt)
                put("completedDate", c.completedDate)
            })
        }
        root.put("completedBooks", compArr)

        val statsArr = JSONArray()
        for (s in db.stats().all()) {
            statsArr.put(JSONObject().apply {
                put("date", s.date)
                put("minutes", s.minutes)
                put("pages", s.pages)
            })
        }
        root.put("dailyStats", statsArr)

        root.put("goals", JSONObject().apply {
            put("dailyGoalMinutes", prefs.dailyGoalMinutes)
            put("yearlyGoalBooks", prefs.yearlyGoalBooks)
        })

        val shelvesArr = JSONArray()
        prefs.getShelves().forEach { shelvesArr.put(it) }
        root.put("shelves", shelvesArr)

        val shelfMapObj = JSONObject()
        prefs.getAllBookShelves().forEach { (k, v) -> shelfMapObj.put(k, v) }
        root.put("bookShelfMap", shelfMapObj)

        val tagsObj = JSONObject()
        prefs.getAllBookTagsMap().forEach { (k, tags) ->
            val arr = JSONArray()
            tags.forEach { arr.put(it) }
            tagsObj.put(k, arr)
        }
        root.put("bookTagsMap", tagsObj)

        return root.toString(2)
    }

    /** Lossless 3-Way Merge: keeps newest progress, unions highlights, unions completed books, max-merges daily stats, shelves & tags. */
    suspend fun mergeSyncJson(
        rawJson: String,
        db: AppDatabase,
        prefs: Prefs,
        restorePreferences: Boolean = false
    ): MergeSummary {
        val root = JSONObject(rawJson.trimStart('\uFEFF'))
        val isAetherBackup = root.optString("appName").equals("AetherSAGA", ignoreCase = true) ||
            root.optString("schema").startsWith("aether_saga", ignoreCase = true) ||
            root.has("books") || root.has("highlights") || root.has("preferences")
        if (!isAetherBackup) {
            throw IllegalArgumentException("Not a valid Aether SAGA backup file")
        }
        if (restorePreferences && root.has("preferences")) {
            val p = root.optJSONObject("preferences")
            if (p != null) {
                prefs.fontSizePt = p.optInt("fontSizePt", prefs.fontSizePt)
                prefs.lineHeight = p.optDouble("lineHeight", prefs.lineHeight.toDouble()).toFloat()
                prefs.paraSpacingDp = p.optInt("paraSpacingDp", prefs.paraSpacingDp)
                prefs.marginDp = p.optInt("marginDp", prefs.marginDp)
                prefs.boldness = p.optInt("boldness", prefs.boldness)
                prefs.refreshEvery = p.optInt("refreshEvery", prefs.refreshEvery)
                prefs.dropCaps = p.optBoolean("dropCaps", prefs.dropCaps)
                prefs.readingRuler = p.optBoolean("readingRuler", prefs.readingRuler)
                prefs.followSystemBrightness = p.optBoolean("followSystemBrightness", prefs.followSystemBrightness)
                prefs.displayDevicePreset = p.optString("displayDevicePreset", prefs.displayDevicePreset)
                if (p.has("readingTheme")) prefs.readingTheme = p.optString("readingTheme", prefs.readingTheme)
                prefs.dark = p.optBoolean("dark", prefs.dark)
                if (p.has("pdfLayoutMode")) prefs.pdfLayoutMode = p.optString("pdfLayoutMode", prefs.pdfLayoutMode)
                if (p.has("pdfDirection")) prefs.pdfDirection = p.optString("pdfDirection", prefs.pdfDirection)
                if (p.has("pdfContrastBoost")) prefs.pdfContrastBoost = p.optBoolean("pdfContrastBoost", prefs.pdfContrastBoost)
                if (p.has("comicDirection")) prefs.comicDirection = p.optString("comicDirection", prefs.comicDirection)
                if (p.has("comicDoublePageMode")) prefs.comicDoublePageMode = p.optString("comicDoublePageMode", prefs.comicDoublePageMode)
                if (p.has("comicSplitMode")) prefs.comicSplitMode = p.optString("comicSplitMode", prefs.comicSplitMode)
                if (p.has("comicContrastBoost")) prefs.comicContrastBoost = p.optBoolean("comicContrastBoost", prefs.comicContrastBoost)
            }
        }
        // Always merge per-book overrides (ratings, reviews, vertical text, manga/PDF settings) even when device display prefs are preserved
        root.optJSONObject("preferences")?.optJSONObject("bookOverrides")?.let { bo ->
            val map = LinkedHashMap<String, Any>()
            val keys = bo.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = bo.opt(k)
                if (v is Boolean || v is String || v is Number) map[k] = v
            }
            prefs.importPerBookOverrides(map)
        }
        var booksUpdated = 0
        var highlightsAdded = 0
        var completedAdded = 0
        var statsDaysMerged = 0

        // 1. Merge Books Reading Progress (match by path OR normalized title)
        val localBooks = db.books().all()
        val byPath = localBooks.associateBy { it.path }
        val byTitle = localBooks.associateBy { it.title.trim().lowercase() }
        val remoteToLocalPath = HashMap<String, String>()
        val booksArr = root.optJSONArray("books")
        if (booksArr != null) {
            for (i in 0 until booksArr.length()) {
                val o = booksArr.optJSONObject(i) ?: continue
                val rPath = o.optString("path", "")
                val rTitle = o.optString("title", "").trim().lowercase()
                val local = byPath[rPath] ?: (if (rTitle.isNotEmpty()) byTitle[rTitle] else null) ?: continue
                if (rPath.isNotEmpty()) remoteToLocalPath[rPath] = local.path
                val rLastRead = o.optLong("lastRead", 0L)
                val rProgress = o.optDouble("progress", 0.0).toFloat()
                val shouldUpdate = rLastRead > local.lastRead || (local.lastRead == 0L && rProgress > local.progress)
                if (shouldUpdate) {
                    db.books().updateProgress(
                        local.path,
                        if (rLastRead > 0L) rLastRead else System.currentTimeMillis(),
                        o.optInt("chapter", local.chapter),
                        o.optLong("charOffset", local.charOffset),
                        rProgress.coerceIn(0f, 1f)
                    )
                    booksUpdated++
                }
            }
        }

        // 2. Union Highlights & Notes (deduplicate by title/path + chapter + offsets + quote)
        val existingHl = db.highlights().all()
        val seenKeys = existingHl.map { hlDedupKey(it.bookTitle, it.bookPath, it.chapter, it.startChar, it.endChar, it.quote) }.toHashSet()
        val hlArr = root.optJSONArray("highlights")
        if (hlArr != null) {
            for (i in 0 until hlArr.length()) {
                val o = hlArr.optJSONObject(i) ?: continue
                val bPath = o.optString("bookPath", "")
                val bTitle = o.optString("bookTitle", "")
                val ch = o.optInt("chapter", 0)
                val st = o.optLong("startChar", 0L)
                val en = o.optLong("endChar", 0L)
                val quote = o.optString("quote", "")
                val key = hlDedupKey(bTitle, bPath, ch, st, en, quote)
                if (!seenKeys.add(key)) continue
                val mappedPath = byPath[bPath]?.path
                    ?: (if (bTitle.isNotBlank()) byTitle[bTitle.trim().lowercase()]?.path else null)
                    ?: bPath
                db.highlights().insert(
                    HighlightEntity(
                        bookPath = mappedPath,
                        kind = o.optInt("kind", 0),
                        chapter = ch,
                        startChar = st,
                        endChar = en,
                        quote = quote,
                        note = o.optString("note", ""),
                        style = o.optInt("style", 0),
                        colorTag = o.optInt("colorTag", 0),
                        progress = o.optDouble("progress", 0.0).toFloat(),
                        chapterTitle = o.optString("chapterTitle", ""),
                        createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                        bookTitle = bTitle,
                        bookAuthor = o.optString("bookAuthor", "")
                    )
                )
                highlightsAdded++
            }
        }

        // 3. Union Completed Books
        val compArr = root.optJSONArray("completedBooks")
        if (compArr != null) {
            for (i in 0 until compArr.length()) {
                val o = compArr.optJSONObject(i) ?: continue
                val title = o.optString("title", "").trim()
                if (title.isEmpty()) continue
                if (db.completedBooks().findByTitle(title) == null) {
                    db.completedBooks().insert(
                        CompletedBookEntity(
                            bookPath = o.optString("bookPath", ""),
                            title = title,
                            author = o.optString("author", ""),
                            completedAt = o.optLong("completedAt", System.currentTimeMillis()),
                            completedDate = o.optString("completedDate", "")
                        )
                    )
                    completedAdded++
                }
            }
        }

        // 4. Max-Merge Daily Reading Stats (also sync today's Prefs counters so next page turn won't clobber)
        val todayStr = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val statsArr = root.optJSONArray("dailyStats")
        if (statsArr != null) {
            for (i in 0 until statsArr.length()) {
                val o = statsArr.optJSONObject(i) ?: continue
                val date = o.optString("date", "").trim()
                if (date.isEmpty()) continue
                val rMin = o.optInt("minutes", 0).coerceAtLeast(0)
                val rPages = o.optInt("pages", 0).coerceAtLeast(0)
                val local = db.stats().getForDate(date)
                val newMin = maxOf(local?.minutes ?: 0, rMin)
                val newPages = maxOf(local?.pages ?: 0, rPages)
                if (local == null || newMin > local.minutes || newPages > local.pages) {
                    db.stats().upsert(DailyReadingStatsEntity(date, newMin, newPages))
                    statsDaysMerged++
                }
                if (date == todayStr) {
                    if (prefs.statsDate != todayStr) {
                        prefs.statsDate = todayStr
                        prefs.todayMinutes = newMin
                        prefs.todayPages = newPages
                        prefs.todayMillis = newMin * 60_000L
                    } else {
                        if (newMin > prefs.todayMinutes) {
                            prefs.todayMinutes = newMin
                            prefs.todayMillis = maxOf(prefs.todayMillis, newMin * 60_000L)
                        }
                        if (newPages > prefs.todayPages) {
                            prefs.todayPages = newPages
                        }
                    }
                }
            }
        }

        // 5. Merge Reading Goals, Shelves & Book Tags if present (remap remote paths to local paths)
        root.optJSONObject("goals")?.let { g ->
            if (g.has("dailyGoalMinutes")) prefs.dailyGoalMinutes = g.optInt("dailyGoalMinutes", prefs.dailyGoalMinutes).coerceIn(0, 1440)
            if (g.has("yearlyGoalBooks")) prefs.yearlyGoalBooks = g.optInt("yearlyGoalBooks", prefs.yearlyGoalBooks).coerceIn(0, 999)
        }
        root.optJSONArray("shelves")?.let { arr ->
            for (i in 0 until arr.length()) {
                val name = arr.optString(i).trim()
                if (name.isNotEmpty()) prefs.addShelf(name)
            }
        }
        root.optJSONObject("bookShelfMap")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val rawPath = keys.next()
                val mappedPath = remoteToLocalPath[rawPath] ?: byPath[rawPath]?.path ?: rawPath
                val shelf = obj.optString(rawPath).trim()
                if (shelf.isNotEmpty() && prefs.getBookShelf(mappedPath).isBlank()) {
                    prefs.addShelf(shelf)
                    prefs.setBookShelf(mappedPath, shelf)
                }
            }
        }
        root.optJSONObject("bookTagsMap")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val rawPath = keys.next()
                val mappedPath = remoteToLocalPath[rawPath] ?: byPath[rawPath]?.path ?: rawPath
                val arr = obj.optJSONArray(rawPath) ?: continue
                val tags = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i).trim()
                    if (t.isNotEmpty()) tags.add(t)
                }
                if (tags.isNotEmpty()) prefs.addTagsToBooks(listOf(mappedPath), tags)
            }
        }

        return MergeSummary(booksUpdated, highlightsAdded, completedAdded, statsDaysMerged)
    }

    private fun hlDedupKey(title: String, path: String, ch: Int, st: Long, en: Long, quote: String): String {
        val bookId = title.trim().lowercase().ifBlank { path.substringAfterLast('/').lowercase() }
        return "$bookId|$ch|$st|$en|${quote.trim()}"
    }

    fun formatIntervalLabel(minutes: Int): String = when (minutes) {
        5 -> L10n.t("5분마다 자동 저장", "Auto-save every 5 min")
        10 -> L10n.t("10분마다 자동 저장", "Auto-save every 10 min")
        15 -> L10n.t("15분마다 자동 저장", "Auto-save every 15 min")
        30 -> L10n.t("30분마다 자동 저장", "Auto-save every 30 min")
        else -> L10n.t("자동 저장 끄기 (수동)", "Auto-save Off (Manual)")
    }
}
