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


/**
 * EPUB 2/3 Resilient Container:
 * - Case-insensitive & URL-decoded zip entry resolution.
 * - Supports both EPUB 2 NCX and EPUB 3 `<nav>` TOC, plus regex fallback for malformed OPF XML.
 * - Extracts publisher CSS typography defaults and inline HTML formatting spans.
 */
class EpubContainer(path: String, customTitle: String? = null) : BookContainer {
    private val normalizedPath = Containers.normalizePath(path)
    private val zip = ZipFile(normalizedPath)
    private val entryMap = HashMap<String, String>() // lowercase normalized path -> actual ZipEntry name
    private val fileNameMap = HashMap<String, String>() // lowercase file basename -> actual ZipEntry name
    private val spine = ArrayList<String>()
    private var opfBaseDir: String = ""
    private var coverEntry: String? = null
    private val footnoteCache = java.util.concurrent.ConcurrentHashMap<Int, Map<String, String>>()
    // Byte-bounded (20 MB) LRU image cache so illustrated EPUBs never cause OOM on 2GB RAM E-Ink devices
    private val imageCache = object : android.util.LruCache<String, Bitmap>(20 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.allocationByteCount / 1024).coerceAtLeast(1)
    }
    override var title: String = customTitle?.takeIf { it.isNotBlank() } ?: File(normalizedPath).nameWithoutExtension
        private set
    override var author: String = ""
        private set
    override var translator: String = ""
        private set
    override var publisher: String = ""
        private set
    override var publishYear: String = ""
        private set
    override val chapters: List<ChapterInfo>
    override var documentStyle: DocumentStyle = DocumentStyle()
        private set

    init {
        try {
            val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val e = entries.nextElement()
            if (!e.isDirectory) {
                val norm = e.name.trimStart('/').replace('\\', '/')
                entryMap[norm.lowercase()] = e.name
                val baseName = norm.substringAfterLast('/').lowercase()
                if (baseName.isNotEmpty()) fileNameMap.putIfAbsent(baseName, e.name)
                try {
                    val decoded = URLDecoder.decode(norm, "UTF-8").lowercase()
                    entryMap.putIfAbsent(decoded, e.name)
                    val decBase = decoded.substringAfterLast('/').lowercase()
                    if (decBase.isNotEmpty()) fileNameMap.putIfAbsent(decBase, e.name)
                } catch (_: Exception) {}
            }
        }

        val opfPath = findOpf()
        val base = opfPath.substringBeforeLast('/', "")
        opfBaseDir = base
        val manifest = LinkedHashMap<String, Triple<String, String, String>>() // id -> (href, type, props)
        val spineIds = ArrayList<String>()
        var tocId: String? = null
        var coverId: String? = null

        fun resolve(href: String): String = resolveRelativeTo(base, href)

        val opfEntry = getZipEntry(opfPath)
        if (opfEntry != null) {
            val opfXml = readEntryText(opfEntry)
            try {
                val p = Xml.newPullParser()
                p.setInput(opfXml.reader())
                var gotTitle = false
                var gotAuthor = false
                var gotPublisher = false
                var gotDate = false
                var ev = p.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    if (ev == XmlPullParser.START_TAG) {
                        val tag = p.name.substringAfterLast(':').lowercase()
                        when (tag) {
                            "item" -> {
                                val id = p.getAttributeValue(null, "id") ?: ""
                                val href = p.getAttributeValue(null, "href") ?: ""
                                val type = p.getAttributeValue(null, "media-type") ?: ""
                                val props = p.getAttributeValue(null, "properties") ?: ""
                                if (id.isNotEmpty() && href.isNotEmpty()) manifest[id] = Triple(href, type, props)
                            }
                            "itemref" -> p.getAttributeValue(null, "idref")?.let { spineIds += it }
                            "spine" -> tocId = p.getAttributeValue(null, "toc")
                            "meta" -> if (p.getAttributeValue(null, "name").equals("cover", true)) {
                                coverId = p.getAttributeValue(null, "content")
                            }
                            "title" -> if (!gotTitle) {
                                val t = p.nextText().trim()
                                if (t.isNotEmpty()) { title = t; gotTitle = true }
                            }
                            "creator" -> {
                                val role = (p.getAttributeValue(null, "role") ?: p.getAttributeValue("http://www.idpf.org/2007/opf", "role") ?: "").lowercase()
                                val t = p.nextText().trim()
                                if (t.isNotEmpty()) {
                                    if (role == "trl" || role.contains("translator")) {
                                        if (translator.isEmpty()) translator = t
                                    } else if (!gotAuthor) {
                                        author = t; gotAuthor = true
                                    }
                                }
                            }
                            "contributor" -> {
                                val role = (p.getAttributeValue(null, "role") ?: p.getAttributeValue("http://www.idpf.org/2007/opf", "role") ?: "").lowercase()
                                val t = p.nextText().trim()
                                if (t.isNotEmpty()) {
                                    if (role == "trl" || role.contains("translator") || t.contains("옮긴") || t.contains("역자") || t.contains("번역")) {
                                        if (translator.isEmpty()) {
                                            translator = t.replace(Regex("^(옮긴이|역자|번역)\\s*[:：]?\\s*"), "").trim()
                                        }
                                    }
                                }
                            }
                            "publisher" -> if (!gotPublisher) {
                                val t = p.nextText().trim()
                                if (t.isNotEmpty()) { publisher = t; gotPublisher = true }
                            }
                            "date" -> if (!gotDate) {
                                val t = p.nextText().trim()
                                if (t.isNotEmpty()) {
                                    val y = HtmlPatterns.YEAR.find(t)
                                    publishYear = y?.value ?: t.take(4)
                                    gotDate = true
                                }
                            }
                        }
                    }
                    ev = p.next()
                }
            } catch (_: Throwable) {
                // Regex fallback if OPF has malformed XML entities
                Regex("(?is)<item\\b([^>]+)>").findAll(opfXml).forEach { m ->
                    val attrs = m.groupValues[1]
                    val id = Regex("id=[\"']([^\"']+)[\"']").find(attrs)?.groupValues?.get(1) ?: ""
                    val href = Regex("href=[\"']([^\"']+)[\"']").find(attrs)?.groupValues?.get(1) ?: ""
                    val type = Regex("media-type=[\"']([^\"']+)[\"']").find(attrs)?.groupValues?.get(1) ?: ""
                    if (id.isNotEmpty() && href.isNotEmpty()) manifest[id] = Triple(href, type, "")
                }
                Regex("(?is)<itemref\\b[^>]*idref=[\"']([^\"']+)[\"']").findAll(opfXml).forEach { m ->
                    spineIds += m.groupValues[1]
                }
            }
            if (publisher.isEmpty()) {
                Regex("(?is)<(?:[a-zA-Z0-9]+:)?publisher[^>]*>([^<]+)").find(opfXml)?.let {
                    publisher = it.groupValues[1].trim()
                }
            }
            if (publishYear.isEmpty()) {
                Regex("(?is)<(?:[a-zA-Z0-9]+:)?date[^>]*>([^<]+)").find(opfXml)?.let {
                    val y = HtmlPatterns.YEAR.find(it.groupValues[1])
                    publishYear = y?.value ?: it.groupValues[1].trim().take(4)
                }
            }
            if (translator.isEmpty()) {
                Regex("(?is)<(?:[a-zA-Z0-9]+:)?contributor[^>]*role=[\"']trl[\"'][^>]*>([^<]+)").find(opfXml)?.let {
                    translator = it.groupValues[1].trim()
                } ?: Regex("(?is)<(?:[a-zA-Z0-9]+:)?contributor[^>]*>([^<]+)").findAll(opfXml).firstOrNull {
                    val text = it.groupValues[1]
                    text.contains("옮긴") || text.contains("역자") || text.contains("번역")
                }?.let {
                    translator = it.groupValues[1].trim().replace(Regex("^(옮긴이|역자|번역)\\s*[:：]?\\s*"), "").trim()
                }
            }
        }

        for (id in spineIds) {
            val m = manifest[id] ?: continue
            val ext = m.first.substringBefore('#').substringAfterLast('.', "").lowercase()
            if (m.second.contains("html", true) || m.second.contains("xml", true) || ext in listOf("xhtml", "html", "htm", "xml")) {
                val resolved = resolve(m.first)
                if (getZipEntry(resolved) != null && resolved !in spine) spine += resolved
            }
        }

        // Fallback if spine was empty or broken: collect all HTML/XHTML files in archive
        if (spine.isEmpty()) {
            entryMap.values.filter {
                val l = it.lowercase()
                (l.endsWith(".xhtml") || l.endsWith(".html") || l.endsWith(".htm")) && !l.contains("toc") && !l.contains("nav")
            }.sorted().forEach { spine += it }
        }

        coverEntry = manifest.values.firstOrNull { it.third.contains("cover-image", true) }?.let { resolve(it.first) }
            ?: coverId?.let { manifest[it] }?.let { resolve(it.first) }
            ?: manifest.values.firstOrNull {
                it.second.startsWith("image/", true) && it.first.contains("cover", true)
            }?.let { resolve(it.first) }
            ?: manifest.values.firstOrNull { it.second.startsWith("image/", true) }?.let { resolve(it.first) }

        // Extract publisher CSS defaults
        val cssBuilder = StringBuilder()
        manifest.values.filter { it.second.contains("css", true) || it.first.endsWith(".css", true) }.take(4).forEach { cssItem ->
            try {
                val entry = getZipEntry(resolve(cssItem.first))
                if (entry != null && entry.size in 1..150_000) {
                    cssBuilder.append(readEntryText(entry)).append("\n")
                }
            } catch (_: Exception) {}
        }
        if (cssBuilder.isNotEmpty()) {
            documentStyle = parseCssDocumentStyle(cssBuilder.toString())
        }

        // Parse TOC titles (EPUB 2 NCX + EPUB 3 nav)
        val titles = HashMap<String, String>()
        tocId?.let { manifest[it] }?.let { ncx ->
            try {
                getZipEntry(resolve(ncx.first))?.let { entry ->
                    val p = Xml.newPullParser()
                    p.setInput(readEntryText(entry).reader())
                    var label: String? = null
                    var navDepth = 0
                    var ev = p.eventType
                    while (ev != XmlPullParser.END_DOCUMENT) {
                        if (ev == XmlPullParser.START_TAG) {
                            val tag = p.name.substringAfterLast(':').lowercase()
                            if (tag == "navpoint") {
                                navDepth++
                                label = null
                            } else if (tag == "text" && navDepth > 0 && label == null) {
                                val rawLbl = p.nextText().trim()
                                label = if (navDepth >= 2 && rawLbl.isNotEmpty()) {
                                    "  ".repeat((navDepth - 1).coerceAtMost(3)) + "└ " + rawLbl
                                } else rawLbl
                            } else if (tag == "content" && navDepth > 0) {
                                val src = p.getAttributeValue(null, "src")
                                if (src != null && !label.isNullOrBlank()) {
                                    val r = resolve(src)
                                    titles.putIfAbsent(r, label)
                                    titles.putIfAbsent(r.lowercase(), label)
                                    val bName = r.substringAfterLast('/').lowercase()
                                    if (bName.isNotEmpty()) titles.putIfAbsent(bName, label)
                                    label = null
                                }
                            }
                        } else if (ev == XmlPullParser.END_TAG) {
                            val tag = p.name.substringAfterLast(':').lowercase()
                            if (tag == "navpoint") {
                                navDepth = (navDepth - 1).coerceAtLeast(0)
                                label = null
                            }
                        }
                        ev = p.next()
                    }
                }
            } catch (_: Exception) { }
        }

        // EPUB 3 nav fallback
        if (titles.isEmpty()) {
            manifest.values.firstOrNull { it.third.contains("nav", true) }?.let { navItem ->
                try {
                    getZipEntry(resolve(navItem.first))?.let { entry ->
                        val navHtml = readEntryText(entry)
                        Regex("(?is)<a\\b[^>]*href=[\"']([^\"']+)[\"'][^>]*>(.*?)</a>").findAll(navHtml).forEach { m ->
                            val href = resolve(m.groupValues[1])
                            val text = Containers.safeFromHtml(m.groupValues[2]).toString().trim()
                            if (text.isNotEmpty()) {
                                titles.putIfAbsent(href, text)
                                titles.putIfAbsent(href.lowercase(), text)
                                val bName = href.substringAfterLast('/').lowercase()
                                if (bName.isNotEmpty()) titles.putIfAbsent(bName, text)
                            }
                        }
                    }
                } catch (_: Exception) {}
            }
        }

        chapters = if (spine.isNotEmpty()) {
            spine.mapIndexed { i, name ->
                val titleMatch = titles[name]
                    ?: titles[name.lowercase()]
                    ?: titles[name.substringAfterLast('/').lowercase()]
                ChapterInfo(i, titleMatch ?: "챕터 ${i + 1}", (getZipEntry(name)?.size ?: 1000L).coerceAtLeast(1L))
            }
        } else {
            listOf(ChapterInfo(0, "챕터 1", 100L))
        }
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun resolveRelativeTo(baseDir: String, href: String): String {
        val raw = href.substringBefore('#').substringBefore('?').trim()
        val clean = try { URLDecoder.decode(raw, "UTF-8") } catch (_: Exception) { raw }
        val parts = ArrayList<String>()
        val combined = if (baseDir.isEmpty() || clean.startsWith("/")) clean.trimStart('/') else "$baseDir/$clean"
        combined.replace('\\', '/').split('/').forEach {
            when (it) {
                "", "." -> {}
                ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1)
                else -> parts += it
            }
        }
        val joined = parts.joinToString("/")
        return entryMap[joined.lowercase()]
            ?: entryMap[clean.trimStart('/').lowercase()]
            ?: entryMap[raw.trimStart('/').lowercase()]
            ?: fileNameMap[clean.substringAfterLast('/').lowercase()]
            ?: joined
    }

    private fun getZipEntry(name: String): ZipEntry? {
        val norm = name.trimStart('/').replace('\\', '/')
        return zip.getEntry(name)
            ?: entryMap[norm.lowercase()]?.let { zip.getEntry(it) }
            ?: fileNameMap[norm.substringAfterLast('/').lowercase()]?.let { zip.getEntry(it) }
    }

    @Synchronized
    private fun decodeEpubBitmap(chapterEntryName: String, rawSrc: String): Bitmap? {
        if (rawSrc.isBlank()) return null
        val chapterDir = chapterEntryName.replace('\\', '/').substringBeforeLast('/', "")
        val resolvedName = resolveRelativeTo(chapterDir, rawSrc).let { candidate ->
            if (getZipEntry(candidate) != null) candidate else resolveRelativeTo(opfBaseDir, rawSrc)
        }
        imageCache.get(resolvedName)?.let { if (!it.isRecycled) return it }

        val entry = getZipEntry(resolvedName) ?: return null
        if (entry.size <= 0L || entry.size > 25_000_000L) return null
        return try {
            val bytes = zip.getInputStream(entry).use { it.readBytes() }
            if (bytes.isEmpty()) return null
            val boundsOpt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpt)
            if (boundsOpt.outWidth <= 0 || boundsOpt.outHeight <= 0) return null

            var sample = 1
            val maxDim = 1800 // Crisp on both 6" E-Ink (1072x1448) and tablets/foldables without risking OOM
            while (boundsOpt.outWidth / sample > maxDim || boundsOpt.outHeight / sample > maxDim) {
                sample *= 2
            }
            val decodeOpt = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpt)
            if (bmp != null) {
                imageCache.put(resolvedName, bmp)
            }
            bmp
        } catch (_: Throwable) {
            null
        }
    }

    private fun readEntryText(entry: ZipEntry): String {
        val bytes = zip.getInputStream(entry).use { it.readBytes() }
        if (bytes.isEmpty()) return ""
        val cs = when {
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> Charsets.UTF_16LE
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> Charsets.UTF_16BE
            else -> {
                val headStr = String(bytes, 0, minOf(bytes.size, 256), Charsets.ISO_8859_1).lowercase()
                if (headStr.contains("euc-kr") || headStr.contains("ks_c_5601") || headStr.contains("cp949")) {
                    try { Charset.forName("x-windows-949") } catch (_: Exception) { Charsets.UTF_8 }
                } else Charsets.UTF_8
            }
        }
        return String(bytes, cs).replace("\uFEFF", "")
    }

    private fun parseCssDocumentStyle(css: String): DocumentStyle {
        var fontFamily = "serif"
        var lineHeight = 1.42f
        var paraGapDp = 6
        var marginHDp = 18
        val marginVDp = 16

        val ffMatch = Regex("(?i)font-family\\s*:\\s*([^;}{]+)").find(css)
        if (ffMatch != null) {
            val ff = ffMatch.groupValues[1].lowercase()
            fontFamily = when {
                ff.contains("sans") || ff.contains("gothic") || ff.contains("dotum") ||
                    ff.contains("gulim") || ff.contains("pretendard") || ff.contains("arial") ||
                    ff.contains("고딕") || ff.contains("돋움") -> "sans-serif"
                ff.contains("mono") || ff.contains("courier") -> "monospace"
                else -> "serif"
            }
        }

        val lhMatch = Regex("(?i)line-height\\s*:\\s*([0-9.]+)(%|em|rem)?").find(css)
        if (lhMatch != null) {
            val rawVal = lhMatch.groupValues[1].toFloatOrNull()
            val unit = lhMatch.groupValues[2].lowercase()
            if (rawVal != null) {
                val computed = if (unit == "%") rawVal / 100f else rawVal
                if (computed in 1.1f..2.4f) lineHeight = computed
            }
        }

        val pBlockMatch = Regex("(?is)\\bp\\s*\\{([^}]*)\\}").find(css)
        if (pBlockMatch != null) {
            val pBody = pBlockMatch.groupValues[1]
            val mbMatch = Regex("(?i)margin-bottom\\s*:\\s*([0-9.]+)(em|rem|px|pt)?").find(pBody)
            if (mbMatch != null) {
                val v = mbMatch.groupValues[1].toFloatOrNull() ?: 0f
                val u = mbMatch.groupValues[2].lowercase()
                paraGapDp = when (u) {
                    "em", "rem" -> (v * 14f).toInt().coerceIn(0, 24)
                    "px", "pt" -> v.toInt().coerceIn(0, 24)
                    else -> if (v == 0f) 0 else 6
                }
            }
        }

        val bodyMatch = Regex("(?is)\\bbody\\s*\\{([^}]*)\\}").find(css)
        if (bodyMatch != null) {
            val bBody = bodyMatch.groupValues[1]
            val mlMatch = Regex("(?i)(?:margin-left|padding-left)\\s*:\\s*([0-9.]+)(%|em|rem|px)?").find(bBody)
            if (mlMatch != null) {
                val v = mlMatch.groupValues[1].toFloatOrNull() ?: 0f
                val u = mlMatch.groupValues[2].lowercase()
                marginHDp = when (u) {
                    "%" -> (v * 3.2f).toInt().coerceIn(10, 42)
                    "em", "rem" -> (v * 14f).toInt().coerceIn(10, 42)
                    "px" -> v.toInt().coerceIn(10, 42)
                    else -> 18
                }
            }
        }

        return DocumentStyle(fontFamily, lineHeight, paraGapDp, marginHDp, marginVDp)
    }

    private fun findOpf(): String {
        getZipEntry("META-INF/container.xml")?.let { containerEntry ->
            try {
                val xml = readEntryText(containerEntry)
                val m = Regex("full-path=[\"']([^\"']+)[\"']").find(xml)
                if (m != null) return m.groupValues[1]
            } catch (_: Exception) {}
        }
        // Fallback: search for any .opf file in the ZIP
        entryMap.values.firstOrNull { it.endsWith(".opf", ignoreCase = true) }?.let { return it }
        return ""
    }

    private fun parseHtmlChapter(index: Int, decodeImages: Boolean = true): CharSequence {
        if (index < 0 || index >= spine.size) return ""
        val chapterEntryName = spine[index]
        val entry = getZipEntry(chapterEntryName) ?: return ""
        var html = try { readEntryText(entry) } catch (_: Throwable) { return "" }

        // 1. Preserve SVG-wrapped images (<svg>...<image xlink:href="..."/>...</svg>) and standalone <image> tags as <img>
        html = html
            .replace(
                Regex("(?is)<svg\\b[^>]*>.*?<image\\b[^>]*?(?:xlink:href|href)\\s*=\\s*[\"']([^\"']+)[\"'][^>]*>.*?</svg>"),
                "<p><img src=\"$1\"/></p>"
            )
            .replace(
                Regex("(?is)<image\\b[^>]*?(?:xlink:href|href)\\s*=\\s*[\"']([^\"']+)[\"'][^>]*/?>"),
                "<img src=\"$1\"/>"
            )
            .replace(HtmlPatterns.HEAD, "")
            .replace(HtmlPatterns.SCRIPT_STYLE_SVG, "")
            // 2. Clean ruby annotations and normalize self-closing non-void XHTML tags so TagSoup never leaves open spans
            .replace(HtmlPatterns.RP, "")
            .replace(HtmlPatterns.RT, "($1)")
            .replace(
                HtmlPatterns.VOID_TAGS,
                "<$1$2></$1>"
            )

        val notes = LinkedHashMap<String, String>()
        val asideRegex = Regex("(?is)<(aside|li|div|p)[^>]*\\bid=[\"']([^\"']*(?:fn|note)[^\"']*)[\"'][^>]*>(.*?)</\\1>")
        asideRegex.findAll(html).forEach { m ->
            val id = m.groupValues[2]
            val cleanNote = Containers.safeFromHtml(m.groupValues[3]).toString().trim()
            if (cleanNote.isNotEmpty()) {
                notes[id] = cleanNote
            }
        }
        footnoteCache[index] = notes

        // Extract HTML tables into placeholder markers and tag footnote links before Html.fromHtml
        val (htmlWithTables, extractedTables) = EpubBlockHelper.extractTables(html)
        val htmlWithBlocks = EpubBlockHelper.markCodeAndQuoteBlocks(htmlWithTables)
        html = EpubBlockHelper.markFootnoteLinks(htmlWithBlocks, notes.keys)

        val decodedBitmaps = HashMap<String, Bitmap>()
        val spanned: CharSequence = try {
            val getter = if (decodeImages) {
                Html.ImageGetter { src ->
                    if (src.isNullOrBlank()) return@ImageGetter null
                    val bmp = decodeEpubBitmap(chapterEntryName, src) ?: return@ImageGetter null
                    decodedBitmaps[src] = bmp
                    @Suppress("DEPRECATION")
                    android.graphics.drawable.BitmapDrawable(bmp).apply {
                        setBounds(0, 0, bmp.width.coerceAtLeast(1), bmp.height.coerceAtLeast(1))
                    }
                }
            } else {
                null
            }
            Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT, getter, null)
        } catch (_: Throwable) {
            null
        } ?: Containers.safeFromHtml(html)

        val ssb = try { SpannableStringBuilder(spanned) } catch (_: Throwable) { null }
        if (ssb != null && ssb.isNotEmpty()) {
            // Upgrade ImageSpans from Html.fromHtml into viewport-aware BookImageSpans
            val imgSpans = ssb.getSpans(0, ssb.length, android.text.style.ImageSpan::class.java)
            for (imgSpan in imgSpans) {
                val s = ssb.getSpanStart(imgSpan)
                val e = ssb.getSpanEnd(imgSpan)
                ssb.removeSpan(imgSpan)
                if (decodeImages) {
                    val src = imgSpan.source ?: ""
                    val bmp = decodedBitmaps[src]
                        ?: (imgSpan.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                        ?: decodeEpubBitmap(chapterEntryName, src)
                    if (bmp != null && !bmp.isRecycled && s >= 0 && e > s && e <= ssb.length) {
                        ssb.setSpan(BookImageSpan(bmp), s, e, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    }
                }
            }

            // Strip all spans that shift vertical baseline or change font family/size mid-line
            // (SubscriptSpan, SuperscriptSpan, TypefaceSpan, RelativeSizeSpan, AbsoluteSizeSpan, etc.)
            val allSpans = ssb.getSpans(0, ssb.length, Any::class.java)
            for (span in allSpans) {
                when (span) {
                    is BookImageSpan,
                    is BookTableSpan,
                    is FootnoteLinkSpan,
                    is CodeBlockSpan,
                    is BookQuoteSpan,
                    is android.text.style.StyleSpan,
                    is android.text.style.UnderlineSpan,
                    is android.text.style.StrikethroughSpan,
                    is android.text.style.AlignmentSpan,
                    is android.text.style.LeadingMarginSpan -> { /* keep safe inline/block styles, tables & images */ }
                    else -> ssb.removeSpan(span)
                }
            }

            // Re-attach extracted BookTableSpans and FootnoteLinkSpans from placeholders
            EpubBlockHelper.applyExtractedSpans(ssb, extractedTables)

            // Ensure block-level BookImageSpans sit on their own dedicated line (\n\uFFFC\n)
            val bookImages = ssb.getSpans(0, ssb.length, BookImageSpan::class.java)
                .sortedByDescending { ssb.getSpanStart(it) }
            for (bSpan in bookImages) {
                if (!bSpan.isInline) {
                    val e = ssb.getSpanEnd(bSpan)
                    if (e in 1 until ssb.length && ssb[e] != '\n') {
                        ssb.insert(e, "\n")
                    }
                    val s = ssb.getSpanStart(bSpan)
                    if (s > 0 && ssb[s - 1] != '\n') {
                        ssb.insert(s, "\n")
                    }
                }
            }

            // Remove any unattached \uFFFC placeholders (failed/missing images) so no blank boxes appear
            var i = ssb.length - 1
            while (i >= 0) {
                if (ssb[i] == '\uFFFC') {
                    val hasBookImg = ssb.getSpans(i, i + 1, BookImageSpan::class.java).isNotEmpty()
                    val hasTable = ssb.getSpans(i, i + 1, BookTableSpan::class.java).isNotEmpty()
                    if (!hasBookImg && !hasTable) {
                        ssb.delete(i, i + 1)
                    }
                }
                i--
            }

            // Trim leading/trailing whitespace without removing valid \uFFFC image characters
            while (ssb.isNotEmpty() && ssb[0] != '\uFFFC' && ssb[0].isWhitespace()) {
                ssb.delete(0, 1)
            }
            while (ssb.isNotEmpty() && ssb[ssb.length - 1] != '\uFFFC' && ssb[ssb.length - 1].isWhitespace()) {
                ssb.delete(ssb.length - 1, ssb.length)
            }
            return ssb
        }
        return spanned.toString().replace('\uFFFC', ' ').trim()
    }

    override fun chapterSpanned(index: Int): CharSequence = parseHtmlChapter(index, decodeImages = true)

    override fun chapterText(index: Int): String {
        // Text-only path (0 bitmap decoding) with identical char offsets to chapterSpanned() for accurate search jumps
        return parseHtmlChapter(index, decodeImages = false).toString()
    }

    override fun footnotesForChapter(index: Int): Map<String, String> {
        if (!footnoteCache.containsKey(index)) parseHtmlChapter(index, decodeImages = false)
        return footnoteCache[index] ?: emptyMap()
    }

    override fun coverBytes(): ByteArray? = coverEntry?.let { n ->
        getZipEntry(n)?.let { e -> try { zip.getInputStream(e).use { it.readBytes() } } catch (_: Throwable) { null } }
    }

    override fun close() {
        try { imageCache.evictAll() } catch (_: Throwable) {}
        try { zip.close() } catch (_: Exception) { }
    }
}
