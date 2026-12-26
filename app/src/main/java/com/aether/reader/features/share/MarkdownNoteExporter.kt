package com.aether.reader.features.share

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.aether.reader.App
import com.aether.reader.app.ReaderTheme
import com.aether.reader.app.cardDrawable
import com.aether.reader.app.dp
import com.aether.reader.app.enableVisibleScrollbar
import com.aether.reader.app.setPtSize
import com.aether.reader.app.showWithOptimalWidth
import com.aether.reader.data.BookEntity
import com.aether.reader.data.HighlightEntity
import com.aether.reader.data.L10n
import com.aether.reader.data.ShareFileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Ver. 2.8 standalone Markdown (Obsidian / Notion YAML frontmatter) & Plain Text (.txt)
 * direct exporter for highlights and reading notes.
 * Does not alter HighlightsZipExporter or existing email/SNS share flows.
 */
object MarkdownNoteExporter {

    enum class ExportFormat(val ext: String, val mime: String) {
        MARKDOWN("md", "text/markdown"),
        PLAIN_TEXT("txt", "text/plain")
    }

    private fun escapeYaml(value: String): String {
        val cleaned = value.replace("\r", " ").replace("\n", " ").trim()
        return "\"" + cleaned.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    fun sanitizeFileName(raw: String, fallback: String = "AetherSAGA_Notes"): String {
        val cleaned = raw.replace(Regex("[^\\p{L}\\p{N}_-]+"), "_")
            .trim('_')
            .take(40)
        return cleaned.ifBlank { fallback }
    }

    /**
     * Pure-Kotlin Markdown generator with Obsidian / Notion compatible YAML frontmatter.
     */
    fun buildMarkdown(
        highlights: List<HighlightEntity>,
        fallbackTitle: String = "",
        fallbackAuthor: String = "",
        exportedAtMs: Long = System.currentTimeMillis(),
        bookRating: Int = 0,
        bookReview: String = ""
    ): String {
        val isoDate = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date(exportedAtMs))
        val displayDate = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(exportedAtMs))
        val itemFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

        val grouped = highlights.groupBy { h ->
            (h.bookTitle.ifBlank { fallbackTitle }.ifBlank { "Untitled" }).trim()
        }
        val singleBook = grouped.size == 1
        val docTitle = if (singleBook) grouped.keys.first() else "Aether SAGA Reading Notes (${grouped.size} Books)"
        val docAuthor = if (singleBook) {
            highlights.firstOrNull()?.bookAuthor?.ifBlank { fallbackAuthor }.orEmpty().trim()
        } else ""

        val hlCount = highlights.count { it.kind == 0 }
        val bmCount = highlights.count { it.kind == 1 }
        val memoCount = highlights.count { it.note.isNotBlank() }

        return buildString {
            // Obsidian / Notion YAML frontmatter
            appendLine("---")
            appendLine("title: ${escapeYaml(docTitle)}")
            if (docAuthor.isNotBlank()) appendLine("author: ${escapeYaml(docAuthor)}")
            if (singleBook && bookRating in 1..5) appendLine("rating: \"$bookRating/5\"")
            if (singleBook && bookReview.isNotBlank()) appendLine("review: ${escapeYaml(bookReview)}")
            appendLine("source: \"Aether SAGA\"")
            appendLine("exported: \"$isoDate\"")
            appendLine("highlights: $hlCount")
            appendLine("bookmarks: $bmCount")
            appendLine("memos: $memoCount")
            appendLine("tags:")
            appendLine("  - aether-saga")
            appendLine("  - reading-notes")
            appendLine("---")
            appendLine()
            appendLine("# $docTitle")
            if (docAuthor.isNotBlank()) {
                appendLine("*$docAuthor*")
            }
            appendLine()
            appendLine("- **Exported:** $displayDate")
            appendLine("- **Summary:** Highlights $hlCount · Bookmarks $bmCount · Memos $memoCount (Total ${highlights.size})")
            appendLine()

            for ((bookTitle, items) in grouped) {
                if (!singleBook) {
                    val bAuthor = items.firstOrNull()?.bookAuthor?.trim().orEmpty()
                    val authorPart = if (bAuthor.isNotBlank()) " — *$bAuthor*" else ""
                    appendLine("## $bookTitle$authorPart")
                    appendLine()
                }
                val byChapter = items.sortedWith(compareBy<HighlightEntity> { it.chapter }.thenBy { it.startChar })
                    .groupBy { it.chapterTitle.ifBlank { "Chapter ${it.chapter + 1}" } }

                for ((chapterName, chItems) in byChapter) {
                    val headingPrefix = if (singleBook) "##" else "###"
                    appendLine("$headingPrefix $chapterName")
                    appendLine()
                    for (h in chItems) {
                        val badge = if (h.kind == 1) "Bookmark" else "Highlight"
                        val ts = itemFmt.format(Date(h.createdAt))
                        val pct = (h.progress * 100f).toInt().coerceIn(0, 100)
                        val quoteLines = h.quote.trim().lines().joinToString("\n> ")
                        if (quoteLines.isNotBlank()) {
                            appendLine("> $quoteLines")
                        }
                        if (h.note.isNotBlank()) {
                            appendLine()
                            appendLine("**Note:** ${h.note.trim()}")
                        }
                        appendLine()
                        appendLine("<sub>$badge · $pct% · $ts</sub>")
                        appendLine()
                    }
                }
                appendLine("---")
                appendLine()
            }
        }.trimEnd() + "\n"
    }

    /**
     * Pure-Kotlin Plain Text (.txt) generator.
     */
    fun buildPlainText(
        highlights: List<HighlightEntity>,
        fallbackTitle: String = "",
        fallbackAuthor: String = "",
        exportedAtMs: Long = System.currentTimeMillis()
    ): String {
        val displayDate = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(exportedAtMs))
        val itemFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val grouped = highlights.groupBy { h ->
            (h.bookTitle.ifBlank { fallbackTitle }.ifBlank { "Untitled" }).trim()
        }

        return buildString {
            appendLine("==================================================")
            appendLine("Aether SAGA Reading Highlights & Notes")
            appendLine("Exported: $displayDate | Total: ${highlights.size}")
            appendLine("==================================================")
            appendLine()
            for ((bookTitle, items) in grouped) {
                val bAuthor = items.firstOrNull()?.bookAuthor?.ifBlank { fallbackAuthor }.orEmpty().trim()
                val auth = if (bAuthor.isNotBlank()) " ($bAuthor)" else ""
                appendLine("[BOOK] $bookTitle$auth")
                appendLine("--------------------------------------------------")
                val sorted = items.sortedWith(compareBy<HighlightEntity> { it.chapter }.thenBy { it.startChar })
                sorted.forEachIndexed { idx, h ->
                    val kind = if (h.kind == 1) "Bookmark" else "Highlight"
                    val ch = h.chapterTitle.ifBlank { "Chapter ${h.chapter + 1}" }
                    val ts = itemFmt.format(Date(h.createdAt))
                    appendLine("${idx + 1}. [$kind] $ch ($ts)")
                    if (h.quote.isNotBlank()) {
                        appendLine("   \"${h.quote.trim()}\"")
                    }
                    if (h.note.isNotBlank()) {
                        appendLine("   Note: ${h.note.trim()}")
                    }
                    appendLine()
                }
            }
        }.trimEnd() + "\n"
    }

    /**
     * Saves the formatted content directly to Documents/AetherSAGA_Notes/ (or app external Documents fallback).
     * Returns the human-readable saved path/display location, or null on failure.
     */
    fun saveToDocuments(
        ctx: Context,
        fileBaseName: String,
        format: ExportFormat,
        content: String
    ): String? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
        val fileName = "${sanitizeFileName(fileBaseName)}_${stamp}.${format.ext}"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val cv = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, format.mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + "/AetherSAGA_Notes")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = ctx.contentResolver.insert(MediaStore.Files.getContentUri("external"), cv)
                if (uri != null) {
                    try {
                        val outStream = ctx.contentResolver.openOutputStream(uri)
                        if (outStream == null) {
                            ctx.contentResolver.delete(uri, null, null)
                        } else {
                            outStream.use { out ->
                                out.write(content.toByteArray(Charsets.UTF_8))
                                out.flush()
                            }
                            cv.clear()
                            cv.put(MediaStore.MediaColumns.IS_PENDING, 0)
                            ctx.contentResolver.update(uri, cv, null, null)
                            return "Documents/AetherSAGA_Notes/$fileName"
                        }
                    } catch (_: Throwable) {
                        try { ctx.contentResolver.delete(uri, null, null) } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {}
        }

        // Fallback: Direct public Documents or app-external Documents directory
        return try {
            val baseDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
                ?.takeIf { it.exists() || it.mkdirs() }
                ?.let { File(it, "AetherSAGA_Notes") }
                ?.takeIf { it.exists() || it.mkdirs() }
                ?: File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: ctx.filesDir, "AetherSAGA_Notes").apply { mkdirs() }
            val outFile = File(baseDir, fileName)
            outFile.writeText(content, Charsets.UTF_8)
            outFile.absolutePath
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Shares a standalone .md or .txt file via the Android system share sheet (Obsidian, Notion, Drive, etc.).
     */
    fun shareStandaloneFile(
        ctx: Context,
        fileBaseName: String,
        format: ExportFormat,
        content: String
    ): Boolean = try {
        val dir = ShareFileProvider.shareDir(ctx)
        val file = File(dir, "${sanitizeFileName(fileBaseName)}.${format.ext}")
        file.writeText(content, Charsets.UTF_8)
        val uri = ShareFileProvider.uriForFile(ctx, file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = format.mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, fileBaseName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooser = Intent.createChooser(
            intent,
            L10n.t("독서 노트 내보내기 (.${format.ext})", "Export Reading Notes (.${format.ext})")
        ).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        ctx.startActivity(chooser)
        true
    } catch (_: Throwable) {
        false
    }

    /**
     * Shows an E-Ink / LCD adaptive dialog to export all highlights or a chosen book's highlights
     * directly to Markdown (Obsidian/Notion) or Plain Text (.txt).
     */
    fun showDirectExportDialog(
        activity: Activity,
        app: App,
        books: List<BookEntity>,
        isDark: Boolean,
        isLcd: Boolean,
        scope: CoroutineScope,
        onBack: (() -> Unit)? = null
    ) {
        scope.launch {
            val allHl = withContext(Dispatchers.IO) { app.db.highlights().all() }
            if (allHl.isEmpty()) {
                Toast.makeText(
                    activity,
                    L10n.t("내보낼 하이라이트 또는 메모가 없습니다.", "No highlights or notes to export."),
                    Toast.LENGTH_SHORT
                ).show()
                return@launch
            }

            val inkCol = if (isDark) ReaderTheme.DARK_TEXT else ReaderTheme.EINK_INK
            val mutedCol = if (isDark) ReaderTheme.DARK_MUTED else ReaderTheme.EINK_MUTED
            val cardBg = if (isDark) ReaderTheme.DARK_CARD else (if (isLcd) Color.WHITE else ReaderTheme.EINK_CARD_BG)
            val cardBorder = if (isDark) ReaderTheme.DARK_BORDER else (if (isLcd) 0xFFDADADA.toInt() else ReaderTheme.EINK_BORDER_CONTRAST)
            val strokePx = ReaderTheme.einkStrokePx(activity, isLcd)

            val byBook = allHl.groupBy { h ->
                val normPath = h.bookPath.removePrefix("file://")
                val matched = books.firstOrNull { it.path.removePrefix("file://") == normPath }
                Triple(
                    matched?.title ?: h.bookTitle.ifBlank { L10n.t("제목 없음", "Untitled") },
                    matched?.author ?: h.bookAuthor,
                    normPath
                )
            }

            val scroll = ScrollView(activity).apply {
                isFillViewport = true
                enableVisibleScrollbar(isDark = isDark, widthDp = 6)
            }
            val root = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(activity.dp(14), activity.dp(10), activity.dp(14), activity.dp(10))
            }
            scroll.addView(root)

            lateinit var dlg: AlertDialog

            fun actionBtn(label: String, primary: Boolean, onClick: () -> Unit): TextView = TextView(activity).apply {
                text = label
                setPtSize(8.2f)
                typeface = ReaderTheme.uiFontBold
                gravity = Gravity.CENTER
                val bg = if (primary) (if (isDark) Color.WHITE else ReaderTheme.ACCENT_CHARCOAL) else Color.TRANSPARENT
                val fg = if (primary) (if (isDark) Color.BLACK else Color.WHITE) else inkCol
                setTextColor(fg)
                background = GradientDrawable().apply {
                    setColor(bg)
                    cornerRadius = activity.dp(6).toFloat()
                    if (!primary) setStroke(strokePx, cardBorder)
                }
                setPadding(activity.dp(10), activity.dp(7), activity.dp(10), activity.dp(7))
                setOnClickListener { onClick() }
            }

            fun runExport(
                title: String,
                author: String,
                items: List<HighlightEntity>,
                format: ExportFormat,
                shareDirectly: Boolean
            ) {
                dlg.dismiss()
                scope.launch {
                    val text = withContext(Dispatchers.Default) {
                        if (format == ExportFormat.MARKDOWN) {
                            val bPath = items.firstOrNull()?.bookPath.orEmpty()
                            val rating = if (bPath.isNotBlank()) app.prefs.getBookRating(bPath) else 0
                            val review = if (bPath.isNotBlank()) app.prefs.getBookReview(bPath) else ""
                            buildMarkdown(items, title, author, bookRating = rating, bookReview = review)
                        } else {
                            buildPlainText(items, title, author)
                        }
                    }
                    if (shareDirectly) {
                        val ok = shareStandaloneFile(activity, title, format, text)
                        if (!ok) {
                            Toast.makeText(activity, L10n.t("공유 앱을 열 수 없습니다.", "Could not open share sheet."), Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        val saved = withContext(Dispatchers.IO) { saveToDocuments(activity, title, format, text) }
                        val msg = if (saved != null) {
                            L10n.t("저장 완료: $saved", "Saved: $saved")
                        } else {
                            L10n.t("파일 저장에 실패했습니다.", "Failed to save file.")
                        }
                        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                    }
                }
            }

            fun addExportCard(title: String, subtitle: String, author: String, items: List<HighlightEntity>) {
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = cardDrawable(cardBg, 8, cardBorder, strokePx)
                    setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
                }
                card.addView(TextView(activity).apply {
                    text = title
                    setPtSize(9f)
                    typeface = ReaderTheme.uiFontBold
                    setTextColor(inkCol)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                card.addView(TextView(activity).apply {
                    text = subtitle
                    setPtSize(7.5f)
                    setTextColor(mutedCol)
                    setPadding(0, activity.dp(2), 0, activity.dp(8))
                })

                val row1 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                row1.addView(
                    actionBtn(L10n.t("💾 .md 저장", "💾 Save .md"), true) {
                        runExport(title, author, items, ExportFormat.MARKDOWN, shareDirectly = false)
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = activity.dp(6) }
                )
                row1.addView(
                    actionBtn(L10n.t("↗ .md 공유 (Obsidian/Notion)", "↗ Share .md"), false) {
                        runExport(title, author, items, ExportFormat.MARKDOWN, shareDirectly = true)
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f)
                )
                card.addView(row1)

                val row2 = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, activity.dp(6), 0, 0)
                }
                row2.addView(
                    actionBtn(L10n.t("💾 .txt 저장", "💾 Save .txt"), false) {
                        runExport(title, author, items, ExportFormat.PLAIN_TEXT, shareDirectly = false)
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = activity.dp(6) }
                )
                row2.addView(
                    actionBtn(L10n.t("↗ .txt 공유", "↗ Share .txt"), false) {
                        runExport(title, author, items, ExportFormat.PLAIN_TEXT, shareDirectly = true)
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.25f)
                )
                card.addView(row2)

                root.addView(card, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = activity.dp(8)
                })
            }

            // Summary header
            root.addView(TextView(activity).apply {
                text = L10n.t(
                    "Obsidian·Notion 호환 YAML Frontmatter가 포함된 .md 또는 일반 .txt 파일로 즉시 저장·공유합니다.",
                    "Export directly to Obsidian/Notion-ready .md (with YAML frontmatter) or plain .txt."
                )
                setPtSize(8f)
                setTextColor(mutedCol)
                setPadding(activity.dp(2), 0, activity.dp(2), activity.dp(10))
            })

            // 1. All Books combined export
            addExportCard(
                title = L10n.t("전체 도서 통합 내보내기", "All Books Combined"),
                subtitle = L10n.t(
                    "${byBook.size}권 · 총 ${allHl.size}건의 하이라이트/메모",
                    "${byBook.size} books · ${allHl.size} highlights & notes"
                ),
                author = "",
                items = allHl
            )

            // 2. Per-book exports
            for ((meta, items) in byBook.entries.sortedByDescending { it.value.size }) {
                val (bTitle, bAuthor, _) = meta
                val memoCnt = items.count { it.note.isNotBlank() }
                val sub = if (L10n.isKorean) {
                    "${if (bAuthor.isNotBlank()) "$bAuthor · " else ""}기록 ${items.size}건 (메모 ${memoCnt}건)"
                } else {
                    "${if (bAuthor.isNotBlank()) "$bAuthor · " else ""}${items.size} notes ($memoCnt memos)"
                }
                addExportCard(bTitle, sub, bAuthor, items)
            }

            dlg = AlertDialog.Builder(activity)
                .setTitle(L10n.t("📝 Markdown / TXT 직접 내보내기", "📝 Direct Markdown / TXT Export"))
                .setView(scroll)
                .create()
            dlg.showWithOptimalWidth(activity, onBack = onBack)
        }
    }
}
