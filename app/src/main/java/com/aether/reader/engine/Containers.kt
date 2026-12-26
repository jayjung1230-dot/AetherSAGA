package com.aether.reader.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.Html
import android.text.SpannableStringBuilder
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** Chapter-at-a-time book source. Implementations must never hold the whole book in memory. */
interface BookContainer : Closeable {
    val title: String
    val author: String
    val translator: String get() = ""
    val publisher: String get() = ""
    val publishYear: String get() = ""
    val chapters: List<ChapterInfo>
    val isImageBased: Boolean get() = false
    val documentStyle: DocumentStyle get() = DocumentStyle()
    fun chapterText(index: Int): String
    fun chapterSpanned(index: Int): CharSequence = chapterText(index)
    fun renderPageBitmap(index: Int, targetBmp: Bitmap, bgColor: Int): Boolean = false
    fun footnotesForChapter(index: Int): Map<String, String> = emptyMap()
    fun coverBytes(): ByteArray? = null
    fun getPageBounds(index: Int, targetW: Int, targetH: Int): RectF? = null
    /** Maps a virtual chapter/spread index back to its primary 0-based raw page index. */
    fun rawPageForChapter(index: Int): Int = index
    /** Maps a 0-based raw page index to the virtual chapter/spread index containing it. */
    fun chapterForRawPage(rawPage: Int): Int = rawPage.coerceIn(0, (chapters.size - 1).coerceAtLeast(0))
}

object HtmlPatterns {
    val BR = Regex("""(?i)<br\s*/?>""")
    val BLOCK_END = Regex("""(?i)</(p|div|h[1-6]|li|tr|section|blockquote)>""")
    val TAG = Regex("""<[^>]+>""")
    val MULTI_WS = Regex("""[ \t]+\n""")
    val MULTI_NL = Regex("""\n{3,}""")
    val HEAD = Regex("""(?is)<head.*?</head>""")
    val SCRIPT_STYLE = Regex("""(?is)<(script|style).*?</\1>""")
    val SCRIPT_STYLE_SVG = Regex("""(?is)<(script|style|svg).*?</\1>""")
    val RP = Regex("""(?is)<rp>.*?</rp>""")
    val RT = Regex("""(?is)<rt[^>]*>(.*?)</rt>""")
    val VOID_TAGS = Regex("""(?i)<(span|a|sub|sup|small|big|font|div|p|em|i|b|strong|u|s|del|strike|code|tt)\b([^>]*?)/>""")
    val SVG_IMAGE = Regex("""(?is)<svg\b[^>]*>.*?<image\b[^>]*?(?:xlink:href|href)\s*=\s*["']([^"']+)["'][^>]*>.*?</svg>""")
    val STANDALONE_IMAGE = Regex("""(?is)<image\b[^>]*?(?:xlink:href|href)\s*=\s*["']([^"']+)["'][^>]*/?>""")
    val ASIDE_NOTE = Regex("""(?is)<(aside|li|div|p)[^>]*\bid=["']([^"']*(?:fn|note|comment|footnote|endnote|ref)[^"']*)["'][^>]*>(.*?)</\1>""")
    val FB2_BINARY = Regex("""(?is)<binary[^>]*>.*?</binary>""")
    val FB2_DESC = Regex("""(?is)<description>.*?</description>""")
    val FB2_CLOSE = Regex("""(?i)</(p|title|subtitle|section|v)>""")
    val MD_HEADING = Regex("""(?m)^#{1,6}\s*""")
    val YEAR = Regex("""\b(19\d{2}|20\d{2})\b""")
    val SANITIZE_NAME = Regex("""[^\p{L}\p{N}._-]+""")
}

object Containers {

    internal fun safeFromHtml(html: String): CharSequence {
        val sp = try { Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT) } catch (_: Throwable) { null }
        if (sp != null) return sp
        return html.replace(HtmlPatterns.BR, "\n")
            .replace(HtmlPatterns.BLOCK_END, "\n")
            .replace(HtmlPatterns.TAG, "")
            .replace("&nbsp;", " ")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
    }

    /** Normalizes file:// URIs into clean local filesystem paths. */
    fun normalizePath(path: String): String {
        if (!path.startsWith("file://", ignoreCase = true)) return path
        return try {
            val u = Uri.parse(path)
            u.path ?: path.removePrefix("file://")
        } catch (_: Exception) {
            path.removePrefix("file://")
        }
    }

    /** Resolves format from path, ContentResolver display name/MIME, and file header magic bytes. */
    fun formatOf(path: String, context: Context? = null): BookFormat? {
        val cleanPath = normalizePath(path)
        var displayName = if (cleanPath.startsWith("content://")) {
            val uri = Uri.parse(cleanPath)
            var queriedName: String? = null
            if (context != null) {
                try {
                    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) queriedName = c.getString(0)
                    }
                } catch (_: Exception) {}
            }
            queriedName ?: try { URLDecoder.decode(uri.lastPathSegment ?: cleanPath, "UTF-8") } catch (_: Exception) { cleanPath }
        } else cleanPath

        val ext = displayName.substringAfterLast('.', "").lowercase()
        when (ext) {
            "epub" -> return BookFormat.EPUB
            "pdf" -> return BookFormat.PDF
            "cbz", "cbr" -> return BookFormat.CBZ
            "mobi", "azw", "azw3", "prc" -> return BookFormat.MOBI
            "md", "markdown" -> return BookFormat.MD
            "docx" -> return BookFormat.DOCX
            "odt" -> return BookFormat.ODT
            "html", "htm" -> return BookFormat.HTML
            "fb2" -> return BookFormat.FB2
            "txt", "log" -> return BookFormat.TXT
        }

        // Check MIME type from ContentResolver if extension was absent in SAF URI
        if (cleanPath.startsWith("content://") && context != null) {
            val mime = try { context.contentResolver.getType(Uri.parse(cleanPath))?.lowercase() } catch (_: Exception) { null }
            if (mime != null) {
                when {
                    mime.contains("epub") -> return BookFormat.EPUB
                    mime.contains("pdf") -> return BookFormat.PDF
                    mime.contains("cbz") || mime.contains("cbr") || mime.contains("comicbook") -> return BookFormat.CBZ
                    mime.contains("mobi") || mime.contains("amazon.ebook") -> return BookFormat.MOBI
                    mime.contains("markdown") -> return BookFormat.MD
                    mime.contains("wordprocessingml") -> return BookFormat.DOCX
                    mime.contains("opendocument.text") -> return BookFormat.ODT
                    mime.contains("text/html") || mime.contains("application/xhtml") -> return BookFormat.HTML
                    mime.startsWith("text/") -> return BookFormat.TXT
                }
            }
        }

        // Inspect local file magic bytes if path is a direct file
        if (!cleanPath.startsWith("content://")) {
            val f = File(cleanPath)
            if (f.exists() && f.isFile) return sniffFileFormat(f)
        }

        return when {
            displayName.contains(".epub", ignoreCase = true) -> BookFormat.EPUB
            displayName.contains(".pdf", ignoreCase = true) -> BookFormat.PDF
            displayName.contains(".cbz", ignoreCase = true) || displayName.contains(".cbr", ignoreCase = true) -> BookFormat.CBZ
            displayName.contains(".mobi", ignoreCase = true) || displayName.contains(".azw", ignoreCase = true) -> BookFormat.MOBI
            displayName.contains(".md", ignoreCase = true) -> BookFormat.MD
            displayName.contains(".docx", ignoreCase = true) -> BookFormat.DOCX
            displayName.contains(".odt", ignoreCase = true) -> BookFormat.ODT
            displayName.contains(".html", ignoreCase = true) || displayName.contains(".htm", ignoreCase = true) -> BookFormat.HTML
            displayName.contains(".fb2", ignoreCase = true) -> BookFormat.FB2
            cleanPath.startsWith("content://") -> BookFormat.TXT
            else -> null
        }
    }

    /** Inspects binary magic signature (%PDF, PK zip contents, PalmDOC BOOKMOBI) to guarantee stabilityeven on misnamed files. */
    fun sniffFileFormat(file: File): BookFormat {
        try {
            if (!file.exists() || file.length() < 4L) return BookFormat.TXT
            val head = ByteArray(minOf(file.length(), 128L).toInt())
            RandomAccessFile(file, "r").use { it.readFully(head) }

            // 1. PDF signature: %PDF (0x25 0x50 0x44 0x46)
            if (head.size >= 4 && head[0] == 0x25.toByte() && head[1] == 0x50.toByte() &&
                head[2] == 0x44.toByte() && head[3] == 0x46.toByte()) {
                return BookFormat.PDF
            }

            // 2. ZIP signature: PK\x03\x04 (0x50 0x4B 0x03 0x04) -> distinguish EPUB vs CBZ vs FB2.ZIP
            if (head.size >= 4 && head[0] == 0x50.toByte() && head[1] == 0x4B.toByte() &&
                head[2] == 0x03.toByte() && head[3] == 0x04.toByte()) {
                ZipFile(file).use { z ->
                    if (z.getEntry("META-INF/container.xml") != null) return BookFormat.EPUB
                    if (z.getEntry("word/document.xml") != null) return BookFormat.DOCX
                    if (z.getEntry("content.xml") != null) {
                        val mimeEntry = z.getEntry("mimetype")
                        if (mimeEntry != null) {
                            val mimeStr = runCatching { z.getInputStream(mimeEntry).bufferedReader().use { it.readText() } }.getOrDefault("")
                            if (mimeStr.contains("opendocument", ignoreCase = true)) return BookFormat.ODT
                        }
                    }
                    var hasOpfOrHtml = false
                    var hasImages = false
                    var hasFb2 = false
                    val entries = z.entries()
                    while (entries.hasMoreElements()) {
                        val name = entries.nextElement().name.lowercase()
                        if (name.endsWith(".fb2")) hasFb2 = true
                        if (name.endsWith(".opf") || name.endsWith(".xhtml") || name.endsWith(".ncx")) hasOpfOrHtml = true
                        if (name.endsWith(".jpg") || name.endsWith(".jpeg") || name.endsWith(".png") || name.endsWith(".webp")) hasImages = true
                    }
                    return when {
                        hasFb2 -> BookFormat.FB2
                        hasOpfOrHtml -> BookFormat.EPUB
                        hasImages -> BookFormat.CBZ
                        else -> BookFormat.EPUB
                    }
                }
            }

            // 3. PalmDOC / MOBI / AZW3 signature at offset 60: "BOOKMOBI" or "TEXtREAd"
            if (head.size >= 68) {
                val sig = String(head, 60, 8, Charsets.US_ASCII)
                if (sig == "BOOKMOBI" || sig == "TEXtREAd") return BookFormat.MOBI
            }
        } catch (_: Throwable) {}

        val ext = file.extension.lowercase()
        return when (ext) {
            "md", "markdown" -> BookFormat.MD
            "html", "htm" -> BookFormat.HTML
            "fb2" -> BookFormat.FB2
            else -> BookFormat.TXT
        }
    }

    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    fun resolveContentToFile(
        cleanPath: String,
        context: Context,
        fmt: BookFormat,
        resolvedDisplayName: String = ""
    ): String {
        val booksDir = File(context.filesDir, "books").apply { mkdirs() }
        val cacheDir = context.externalCacheDir ?: context.cacheDir
        val safeKey = md5(cleanPath)
        val ext = fmt.name.lowercase(Locale.ROOT)

        // 1. Check permanent internal storage first (guaranteed persistent across sessions)
        val targetPermanent = File(booksDir, "book_${safeKey}.${ext}")
        if (targetPermanent.exists() && targetPermanent.length() > 0L) {
            return targetPermanent.absolutePath
        }

        // 2. Check cache files from previous sessions or legacy import
        val legacyHashFile = File(cacheDir, "book_${cleanPath.hashCode()}")
        if (legacyHashFile.exists() && legacyHashFile.length() > 0L) {
            try {
                legacyHashFile.copyTo(targetPermanent, overwrite = true)
                return targetPermanent.absolutePath
            } catch (_: Throwable) {
                return legacyHashFile.absolutePath
            }
        }

        val legacyKeyFile = File(cacheDir, "book_${safeKey}.${ext}")
        if (legacyKeyFile.exists() && legacyKeyFile.length() > 0L) {
            try {
                legacyKeyFile.copyTo(targetPermanent, overwrite = true)
                return targetPermanent.absolutePath
            } catch (_: Throwable) {
                return legacyKeyFile.absolutePath
            }
        }

        if (resolvedDisplayName.isNotBlank()) {
            val sanitizedName = resolvedDisplayName.replace(HtmlPatterns.SANITIZE_NAME, "_")
            val dispFile = File(cacheDir, sanitizedName)
            if (dispFile.exists() && dispFile.length() > 0L) {
                try {
                    dispFile.copyTo(targetPermanent, overwrite = true)
                    return targetPermanent.absolutePath
                } catch (_: Throwable) {
                    return dispFile.absolutePath
                }
            }
        }

        // 3. Try reading directly from ContentResolver while permission is available
        val uri = Uri.parse(cleanPath)
        var streamCopied = false
        val tmpPermanent = File(targetPermanent.parentFile, "${targetPermanent.name}.tmp")
        try {
            context.contentResolver.openInputStream(uri)?.use { inp ->
                FileOutputStream(tmpPermanent).use { out -> inp.copyTo(out) }
                if (tmpPermanent.exists() && tmpPermanent.length() > 0L) {
                    if (targetPermanent.exists()) targetPermanent.delete()
                    if (!tmpPermanent.renameTo(targetPermanent)) {
                        tmpPermanent.copyTo(targetPermanent, overwrite = true)
                        tmpPermanent.delete()
                    }
                    streamCopied = (targetPermanent.exists() && targetPermanent.length() > 0L)
                } else {
                    tmpPermanent.delete()
                }
            }
        } catch (_: Throwable) {
            tmpPermanent.delete()
        }

        if (streamCopied) {
            return targetPermanent.absolutePath
        }

        // 4. Try extracting raw path from URI if possible (e.g. raw:/storage/emulated/0/... or primary:...)
        try {
            val decoded = URLDecoder.decode(cleanPath, "UTF-8")
            val directPath = when {
                decoded.contains("raw:/") -> "/" + decoded.substringAfter("raw:/")
                decoded.contains("primary:") -> "/storage/emulated/0/" + decoded.substringAfter("primary:").substringBefore("?")
                else -> null
            }
            if (directPath != null) {
                val directF = File(directPath)
                if (directF.exists() && directF.canRead() && directF.length() > 0L) {
                    try {
                        directF.copyTo(targetPermanent, overwrite = true)
                        return targetPermanent.absolutePath
                    } catch (_: Throwable) {
                        return directF.absolutePath
                    }
                }
            }
        } catch (_: Throwable) {}

        // 5. Safe name-only fallback in cacheDir / externalCacheDir (never copy arbitrary format-matched books)
        try {
            val candidates = listOfNotNull(context.externalCacheDir, context.cacheDir)
                .flatMap { it.listFiles()?.toList() ?: emptyList() }
                .filter { it.isFile && it.length() > 1000L }

            val base = resolvedDisplayName.substringBeforeLast('.').trim()
            if (base.length >= 2) {
                val nameMatch = candidates.firstOrNull { it.name.contains(base, ignoreCase = true) }
                if (nameMatch != null) {
                    nameMatch.copyTo(targetPermanent, overwrite = true)
                    return targetPermanent.absolutePath
                }
            }
        } catch (_: Throwable) {}

        if (targetPermanent.exists() && targetPermanent.length() > 0L) {
            return targetPermanent.absolutePath
        }

        throw IllegalStateException("도서 파일 스트림에 접근할 수 없습니다 (권한 만료 또는 원본 파일 이동)")
    }

    fun open(
        path: String,
        context: Context? = null,
        forcedEncoding: String? = null,
        hintFormat: BookFormat? = null,
        hintTitle: String? = null
    ): BookContainer {
        val cleanPath = normalizePath(path)
        val enc = forcedEncoding?.takeIf { it.isNotBlank() && it != "AUTO" }
        var fmt = hintFormat ?: formatOf(cleanPath, context) ?: BookFormat.TXT

        var resolvedDisplayName = ""
        if (cleanPath.startsWith("content://") && context != null) {
            try {
                context.contentResolver.query(Uri.parse(cleanPath), arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) resolvedDisplayName = c.getString(0) ?: ""
                }
            } catch (_: Exception) {}
        }

        val appCtx = context?.applicationContext as? com.aether.reader.App
        val appPrefs = appCtx?.prefs
        val dm = context?.resources?.displayMetrics
        val isWideScreen = dm != null && dm.widthPixels >= (dm.heightPixels * 0.90f)
        val isLcdDisplay = appCtx?.isLcdMode() ?: false

        val pdfRawMode = appPrefs?.getBookPdfLayoutMode(cleanPath, appPrefs.pdfLayoutMode) ?: "AUTO_CROP"
        val pdfMode = if (pdfRawMode == "DOUBLE_PAGE_AUTO") {
            if (isLcdDisplay && isWideScreen) "DOUBLE_PAGE" else "AUTO_CROP"
        } else {
            pdfRawMode
        }
        val pdfDir = appPrefs?.getBookDirection(cleanPath, appPrefs.pdfDirection) ?: "LTR"
        val pdfCoverSingle = appPrefs?.getBookCoverSingle(cleanPath, appPrefs.pdfCoverSingle) ?: true
        val pdfShift = appPrefs?.getBookSpreadShift(cleanPath) ?: false
        val pdfBoostProvider: () -> Boolean = { appPrefs?.pdfContrastBoost ?: false }

        val comicSplit = appPrefs?.comicSplitMode ?: "AUTO_SPLIT"
        val comicDir = appPrefs?.getBookDirection(cleanPath, appPrefs.comicDirection) ?: "LTR"
        val comicDoublePref = appPrefs?.getBookDoublePageMode(cleanPath, appPrefs.comicDoublePageMode) ?: "AUTO"
        val comicUseDouble = when (comicDoublePref) {
            "DOUBLE" -> true
            "SINGLE" -> false
            else -> isLcdDisplay && isWideScreen
        }
        val comicCoverSingle = appPrefs?.getBookCoverSingle(cleanPath, appPrefs.comicCoverSingle) ?: true
        val comicShift = appPrefs?.getBookSpreadShift(cleanPath) ?: false
        val comicBoostProvider: () -> Boolean = { appPrefs?.comicContrastBoost ?: true }

        // Zero-Copy ParcelFileDescriptor path for PDFs opened via SAF content:// URI
        if (fmt == BookFormat.PDF && cleanPath.startsWith("content://") && context != null) {
            try {
                val uri = Uri.parse(cleanPath)
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    val rawName = hintTitle?.takeIf { it.isNotBlank() } ?: resolvedDisplayName.ifBlank {
                        try { URLDecoder.decode(uri.lastPathSegment ?: "Document.pdf", "UTF-8") } catch (_: Exception) { "Document.pdf" }
                    }.substringAfterLast('/').substringAfterLast(':').substringBeforeLast('.')
                    return PdfContainer(pfd, rawName, pdfMode, pdfBoostProvider, "", pdfDir, pdfCoverSingle, pdfShift)
                }
            } catch (_: Throwable) {
                // Fall through to cached file copy if direct descriptor fails on specific cloud/SAF provider
            }
        }

        val actualPath = if (cleanPath.startsWith("content://") && context != null) {
            val resolved = resolveContentToFile(cleanPath, context, fmt, resolvedDisplayName)
            val targetFile = File(resolved)
            val sniffed = sniffFileFormat(targetFile)
            if (sniffed != BookFormat.TXT || fmt !in listOf(BookFormat.MD, BookFormat.TXT)) {
                fmt = sniffed
            }
            resolved
        } else {
            val f = File(cleanPath)
            if (f.exists()) {
                val sniffed = sniffFileFormat(f)
                if (sniffed != BookFormat.TXT || fmt !in listOf(BookFormat.MD, BookFormat.TXT)) {
                    fmt = sniffed
                }
                cleanPath
            } else {
                if (context != null) {
                    val booksDir = File(context.filesDir, "books").apply { mkdirs() }
                    val copyName = "book_${md5(cleanPath)}.${fmt.name.lowercase(Locale.ROOT)}"
                    val permF = File(booksDir, copyName)
                    if (permF.exists() && permF.length() > 0L) {
                        permF.absolutePath
                    } else {
                        cleanPath
                    }
                } else cleanPath
            }
        }

        val cleanTitle = hintTitle?.takeIf { it.isNotBlank() }
            ?: resolvedDisplayName.substringBeforeLast('.').ifBlank { File(actualPath).nameWithoutExtension }

        return try {
            when (fmt) {
                BookFormat.EPUB -> EpubContainer(actualPath, cleanTitle)
                BookFormat.PDF -> {
                    val f = File(actualPath)
                    val pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
                    PdfContainer(pfd, cleanTitle, pdfMode, pdfBoostProvider, actualPath, pdfDir, pdfCoverSingle, pdfShift)
                }
                BookFormat.CBZ, BookFormat.CBR -> CbzContainer(
                    actualPath, cleanTitle, comicSplit, comicDir, comicBoostProvider,
                    doublePage = comicUseDouble, coverSingle = comicCoverSingle, spreadShift = comicShift
                )
                BookFormat.MOBI, BookFormat.AZW3 -> MobiContainer(actualPath, cleanTitle, enc)
                BookFormat.MD -> TxtContainer(actualPath, true, enc, cleanTitle)
                BookFormat.DOCX -> DocxContainer(actualPath, cleanTitle)
                BookFormat.ODT -> OdtContainer(actualPath, cleanTitle)
                BookFormat.HTML -> HtmlContainer(actualPath, cleanTitle)
                BookFormat.FB2 -> Fb2Container(actualPath, cleanTitle)
                else -> TxtContainer(actualPath, false, enc, cleanTitle)
            }
        } catch (e: Throwable) {
            // Ultimate resilience fallback: if an archive/container fails to parse as EPUB/MOBI, attempt safe text fallback if readable
            if (fmt !in listOf(BookFormat.PDF, BookFormat.CBZ, BookFormat.CBR, BookFormat.DOCX, BookFormat.ODT)) {
                try {
                    TxtContainer(actualPath, false, enc, cleanTitle)
                } catch (_: Throwable) {
                    throw e
                }
            } else throw e
        }
    }
}
