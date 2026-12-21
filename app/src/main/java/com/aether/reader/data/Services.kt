package com.aether.reader.data

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.*
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import com.aether.reader.app.ReaderTheme
import com.aether.reader.app.cardDrawable
import com.aether.reader.app.dp
import com.aether.reader.app.enableVisibleScrollbar
import com.aether.reader.app.setPtSize
import com.aether.reader.app.showWithOptimalWidth
import android.widget.Toast
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.DashPathEffect
import android.graphics.PointF
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Telephony
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.Base64
import com.aether.reader.engine.BookFormat
import com.aether.reader.engine.Containers
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.*
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

fun md5(s: String): String =
    MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

/** Shared memory-safe RGB_565 subsampled file decoder for covers and thumbnails. */
fun decodeSampledBitmapFile(path: String, reqWidth: Int, reqHeight: Int): Bitmap? {
    return try {
        val f = File(path)
        if (!f.exists()) return null
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        var inSampleSize = 1
        if (options.outHeight > reqHeight || options.outWidth > reqWidth) {
            val halfHeight = options.outHeight / 2
            val halfWidth = options.outWidth / 2
            while ((halfHeight / inSampleSize) >= reqHeight && (halfWidth / inSampleSize) >= reqWidth) {
                inSampleSize *= 2
            }
        }
        options.inSampleSize = inSampleSize.coerceAtLeast(1)
        options.inJustDecodeBounds = false
        options.inPreferredConfig = Bitmap.Config.RGB_565
        BitmapFactory.decodeFile(path, options)
    } catch (_: Throwable) {
        null
    }
}

/** Grayscale WebP thumbnails, stored persistently in internal filesDir/covers (never wiped by cache trimming). */
class CoverCache(private val ctx: Context) {
    private val dir: File by lazy {
        File(ctx.filesDir, "covers").apply { mkdirs() }
    }

    fun store(bookPath: String, bytes: ByteArray): String? = try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        var sample = 1
        while (opts.outWidth / sample > 480) sample *= 2
        val src = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
        )
        if (src == null) null else {
            var out: Bitmap? = null
            try {
                val w = 240
                val h = (src.height * (w / src.width.toFloat())).toInt().coerceIn(1, 640)
                out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val p = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
                    colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
                }
                Canvas(out).drawBitmap(src, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), p)
                val f = File(dir, md5(bookPath) + ".webp")
                val tmp = File(dir, md5(bookPath) + ".webp.tmp.${Thread.currentThread().id}")
                try {
                    FileOutputStream(tmp).use {
                        @Suppress("DEPRECATION")
                        out.compress(if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP, 70, it)
                    }
                    if (!tmp.renameTo(f)) {
                        tmp.copyTo(f, overwrite = true)
                        tmp.delete()
                    }
                } catch (t: Throwable) {
                    tmp.delete()
                    throw t
                }
                f.path
            } finally {
                if (!src.isRecycled) src.recycle()
                if (out != null && !out.isRecycled) out.recycle()
            }
        }
    } catch (_: Throwable) { null }

    /** OOM-safe file-based cover storage that subsamples directly from disk without loading raw bytes into heap. */
    fun storeFile(bookPath: String, file: File): String? = try {
        if (!file.exists() || !file.isFile || file.length() <= 0L) null else {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, opts)
            var sample = 1
            while (opts.outWidth / sample > 480 || opts.outHeight / sample > 1280) sample *= 2
            val src = BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
            )
            if (src == null) null else {
                var out: Bitmap? = null
                try {
                    val w = 240
                    val h = (src.height * (w / src.width.toFloat())).toInt().coerceIn(1, 640)
                    out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    val p = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
                        colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
                    }
                    Canvas(out).drawBitmap(src, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), p)
                    val f = File(dir, md5(bookPath) + ".webp")
                    val tmp = File(dir, md5(bookPath) + ".webp.tmp.${Thread.currentThread().id}")
                    try {
                        FileOutputStream(tmp).use {
                            @Suppress("DEPRECATION")
                            out.compress(if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP, 70, it)
                        }
                        if (!tmp.renameTo(f)) {
                            tmp.copyTo(f, overwrite = true)
                            tmp.delete()
                        }
                    } catch (t: Throwable) {
                        tmp.delete()
                        throw t
                    }
                    f.path
                } finally {
                    if (!src.isRecycled) src.recycle()
                    if (out != null && !out.isRecycled) out.recycle()
                }
            }
        }
    } catch (_: Throwable) { null }

    fun delete(bookPath: String) {
        try { File(dir, md5(bookPath) + ".webp").delete() } catch (_: Throwable) {}
    }
}

/** Modularized WebDAV client & offline sync manager in `features/sync/WebDavSyncManager.kt`. */
typealias WebDav = com.aether.reader.features.sync.WebDavClient
typealias ExportSync = com.aether.reader.features.sync.WebDavSyncManager

object MarkdownFormatter {
    private val tsLocal = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()) }
    private fun fmtTs(date: Date): String = tsLocal.get()!!.format(date)

    private fun pct(p: Float) = "${(p * 100).toInt()}%"

    /**
     * Formats email share body starting with detailed book metadata (Title, Author, Format, Progress, Cover note)
     * followed by the user's selected sentences / highlights / bookmarks.
     */
    fun formatEmailBody(
        book: BookEntity,
        resolvedTitle: String,
        resolvedAuthor: String,
        totalChapters: Int,
        items: List<HighlightEntity>,
        hasCoverAttachment: Boolean
    ): String {
        val sb = StringBuilder()
        val cleanTitle = resolvedTitle.ifBlank { book.title }.ifBlank { L10n.t("제목 미상", "Unknown Title") }
        val cleanAuthor = resolvedAuthor.ifBlank { book.author }.ifBlank { L10n.t("저자 미상", "Unknown Author") }
        val cleanFormat = book.format.ifBlank { "E-BOOK" }.uppercase(Locale.ROOT)
        val curPct = pct(book.progress.coerceIn(0f, 1f))

        sb.append("━━━━━━━━━━━━━━━━━━━━\n")
        sb.append(L10n.t("📚 도서 정보 (Book Information)\n", "📚 Book Information\n"))
        sb.append("━━━━━━━━━━━━━━━━━━━━\n")
        sb.append(L10n.t("• 도서 제목 : ", "• Title: ")).append(cleanTitle).append("\n")
        sb.append(L10n.t("• 저자 이름 : ", "• Author: ")).append(cleanAuthor).append("\n")
        sb.append(L10n.t("• 문서 형식 : ", "• Format: ")).append(cleanFormat)
        if (totalChapters > 0) sb.append(L10n.t(" (총 ${totalChapters}개 챕터/섹션)", " ($totalChapters chapters/sections)"))
        sb.append("\n")
        sb.append(L10n.t("• 현재 진도 : ", "• Progress: ")).append(curPct).append("\n")
        sb.append(L10n.t("• 공유 일시 : ", "• Shared: ")).append(fmtTs(Date())).append("\n")
        if (hasCoverAttachment) {
            sb.append(L10n.t("• 도서 표지 : 첨부된 표지 이미지 파일을 확인해 주세요.\n", "• Book Cover: Please see attached cover image.\n"))
        }

        sb.append("\n━━━━━━━━━━━━━━━━━━━━\n")
        sb.append(L10n.t("📝 선택한 문장 및 독서 노트 (총 ${items.size}건)\n", "📝 Selected Quotes & Reading Notes (${items.size} items)\n"))
        sb.append("━━━━━━━━━━━━━━━━━━━━\n")

        var lastCh = Int.MIN_VALUE
        for ((idx, h) in items.withIndex()) {
            if (h.chapter != lastCh) {
                val chTitle = h.chapterTitle.ifBlank { L10n.t("챕터 ${h.chapter + 1}", "Chapter ${h.chapter + 1}") }
                sb.append("\n■ [").append(chTitle).append("]\n")
                lastCh = h.chapter
            }
            val kindTag = when {
                h.id == 0L && idx == 0 -> L10n.t("[선택 문장]", "[Selected Quote]")
                h.kind == 1 -> L10n.t("[북마크]", "[Bookmark]")
                else -> L10n.t("[하이라이트]", "[Highlight]")
            }
            val locLabel = L10n.t("위치: ", "Loc: ")
            sb.append("\n").append(idx + 1).append(". ").append(kindTag).append(" ($locLabel").append(pct(h.progress)).append(")\n")
            sb.append("“").append(h.quote.trim()).append("”\n")
            if (h.note.isNotBlank()) {
                val memoLabel = L10n.t("   └ 메모: ", "   └ Note: ")
                sb.append(memoLabel).append(h.note.trim()).append("\n")
            }
        }
        sb.append(L10n.t("\n— Aether SAGA 전자책 뷰어에서 공유됨\n", "\n— Shared from Aether SAGA E-Book Viewer\n"))
        return sb.toString()
    }

    fun format(book: BookEntity, items: List<HighlightEntity>, markdown: Boolean = true): String {
        val sb = StringBuilder()
        if (markdown) {
            sb.append("# ").append(book.title).append("\n")
            if (book.author.isNotBlank()) sb.append("*").append(book.author).append("*\n")
            sb.append("\nExported: ").append(fmtTs(Date())).append("\n")
        } else {
            sb.append(book.title).append("\n")
            if (book.author.isNotBlank()) sb.append(book.author).append("\n")
            sb.append("Exported: ").append(fmtTs(Date())).append("\n")
        }
        var lastCh = Int.MIN_VALUE
        for (h in items) {
            if (h.chapter != lastCh) {
                sb.append("\n").append(if (markdown) "## " else "== ").append(h.chapterTitle).append(if (markdown) "\n" else " ==\n")
                lastCh = h.chapter
            }
            sb.append("\n").append(entry(h, markdown))
        }
        return sb.toString()
    }

    fun single(book: BookEntity, h: HighlightEntity, markdown: Boolean = true): String =
        (if (markdown) "**${book.title}**" else book.title) +
            (if (book.author.isNotBlank()) " - ${book.author}" else "") + "\n\n" + entry(h, markdown)

    private fun entry(h: HighlightEntity, markdown: Boolean): String {
        val sb = StringBuilder()
        val kindTag = if (h.kind == 1) "[북마크] " else "[하이라이트] "
        sb.append(if (markdown) "> $kindTag" else "\"$kindTag").append(h.quote.replace("\n", if (markdown) "\n> " else " "))
        if (!markdown) sb.append("\"")
        sb.append("\n")
        sb.append(if (markdown) "- " else "  ").append(h.chapterTitle).append(" | ").append(pct(h.progress))
            .append(" | ").append(fmtTs(Date(h.createdAt))).append("\n")
        if (h.note.isNotBlank()) sb.append(if (markdown) "\n**Note:** " else "  Note: ").append(h.note).append("\n")
        return sb.toString()
    }
}

/**
 * Lightweight ContentProvider that exposes cached book cover images in `cacheDir/share_covers`
 * as `content://com.aether.reader.shareprovider/<filename>` URIs for email attachments.
 */
class ShareFileProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "com.aether.reader.shareprovider"

        fun shareDir(ctx: Context): File = File(ctx.cacheDir, "share_covers").apply { mkdirs() }

        fun uriForFile(ctx: Context, file: File): Uri =
            Uri.Builder()
                .scheme("content")
                .authority(AUTHORITY)
                .appendPath(file.name)
                .build()
    }

    override fun onCreate(): Boolean = true

    private fun resolveFile(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("No context")
        val raw = uri.lastPathSegment ?: throw FileNotFoundException("Invalid URI")
        if (raw.isBlank() || raw == "." || raw == "..") throw FileNotFoundException("Invalid filename")
        val name = raw.replace(Regex("[^\\p{L}\\p{N}._-]+"), "_")
        if (name.isBlank() || name == "." || name == "..") throw FileNotFoundException("Invalid filename")
        val baseDir = shareDir(ctx).canonicalFile
        val f = File(baseDir, name).canonicalFile
        if (f.parentFile != baseDir || !f.isFile) throw FileNotFoundException("File not found: ${f.name}")
        return f
    }

    override fun getType(uri: Uri): String {
        val name = uri.lastPathSegment?.lowercase(Locale.ROOT) ?: ""
        return when {
            name.endsWith(".png") -> "image/png"
            name.endsWith(".webp") -> "image/webp"
            name.endsWith(".jpg") || name.endsWith(".jpeg") -> "image/jpeg"
            name.endsWith(".epub") -> "application/epub+zip"
            name.endsWith(".pdf") -> "application/pdf"
            name.endsWith(".txt") -> "text/plain"
            name.endsWith(".md") -> "text/markdown"
            name.endsWith(".cbz") -> "application/x-cbz"
            name.endsWith(".cbr") -> "application/x-cbr"
            name.endsWith(".mobi") -> "application/x-mobipocket-ebook"
            name.endsWith(".azw3") -> "application/vnd.amazon.ebook"
            else -> "application/octet-stream"
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val f = resolveFile(uri)
        val cols = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val values = Array<Any?>(cols.size) { i ->
            when (cols[i]) {
                OpenableColumns.DISPLAY_NAME -> f.name
                OpenableColumns.SIZE -> f.length()
                else -> null
            }
        }
        return MatrixCursor(cols, 1).apply { addRow(values) }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val f = resolveFile(uri)
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
