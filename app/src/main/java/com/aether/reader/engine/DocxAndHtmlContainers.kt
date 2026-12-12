package com.aether.reader.engine

import android.text.SpannableStringBuilder
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.util.zip.ZipFile

/**
 * Zero-dependency Microsoft Word (.docx) container.
 * Streams `word/document.xml` via XmlPullParser and chunks text into ~24 KB chapters for 2GB E-Ink stability.
 */
class DocxContainer(rawPath: String, customTitle: String? = null) : BookContainer {
    private val path = Containers.normalizePath(rawPath)
    override var title: String = customTitle?.takeIf { it.isNotBlank() } ?: File(path).nameWithoutExtension
        private set
    override var author: String = ""
        private set
    private val sections = ArrayList<String>()
    override val chapters: List<ChapterInfo>
    override val documentStyle: DocumentStyle = DocumentStyle(
        fontFamily = "serif", lineHeight = 1.45f, paragraphSpacingDp = 6, marginHorizontalDp = 18, marginVerticalDp = 16
    )

    init {
        ZipFile(path).use { zip ->
            // Extract optional metadata from docProps/core.xml
            zip.getEntry("docProps/core.xml")?.let { core ->
                try {
                    zip.getInputStream(core).use { inp ->
                        val p = Xml.newPullParser()
                        p.setInput(inp, "UTF-8")
                        var ev = p.eventType
                        while (ev != XmlPullParser.END_DOCUMENT) {
                            if (ev == XmlPullParser.START_TAG) {
                                when (p.name.substringAfterLast(':').lowercase()) {
                                    "title" -> p.nextText().trim().takeIf { it.isNotBlank() }?.let { if (customTitle.isNullOrBlank()) title = it }
                                    "creator" -> p.nextText().trim().takeIf { it.isNotBlank() }?.let { author = it }
                                }
                            }
                            ev = p.next()
                        }
                    }
                } catch (_: Throwable) {}
            }

            // Stream word/document.xml
            val docEntry = zip.getEntry("word/document.xml")
                ?: throw IllegalStateException("유효하지 않은 DOCX 파일입니다 (word/document.xml 없음)")
            val sb = StringBuilder()
            val para = StringBuilder()
            var inTableCell = false
            val cellBuf = StringBuilder()
            val rowCells = ArrayList<String>()
            zip.getInputStream(docEntry).use { inp ->
                val p = Xml.newPullParser()
                p.setInput(inp, "UTF-8")
                var ev = p.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    when (ev) {
                        XmlPullParser.START_TAG -> {
                            when (p.name.substringAfterLast(':')) {
                                "tr" -> rowCells.clear()
                                "tc" -> { inTableCell = true; cellBuf.setLength(0) }
                                "t" -> para.append(p.nextText())
                                "tab" -> para.append("    ")
                                "br", "cr" -> para.append('\n')
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            val tag = p.name.substringAfterLast(':')
                            if (tag == "p") {
                                val line = para.toString().trimEnd()
                                para.setLength(0)
                                if (inTableCell) {
                                    if (line.isNotEmpty()) {
                                        if (cellBuf.isNotEmpty()) cellBuf.append(' ')
                                        cellBuf.append(line)
                                    }
                                } else if (line.isNotEmpty()) {
                                    if (sb.isNotEmpty()) sb.append("\n\n")
                                    sb.append(line)
                                    if (sb.length >= 24_000) {
                                        sections.add(sb.toString())
                                        sb.setLength(0)
                                    }
                                }
                            } else if (tag == "tc") {
                                inTableCell = false
                                rowCells.add(cellBuf.toString().trim())
                                cellBuf.setLength(0)
                            } else if (tag == "tr") {
                                val rowLine = rowCells.filter { it.isNotEmpty() }.joinToString(" | ")
                                rowCells.clear()
                                if (rowLine.isNotEmpty()) {
                                    if (sb.isNotEmpty()) sb.append("\n\n")
                                    sb.append(rowLine)
                                    if (sb.length >= 24_000) {
                                        sections.add(sb.toString())
                                        sb.setLength(0)
                                    }
                                }
                            }
                        }
                    }
                    ev = p.next()
                }
            }
            if (sb.isNotEmpty()) sections.add(sb.toString())
        }
        if (sections.isEmpty()) sections.add("(빈 DOCX 문서입니다)")
        chapters = sections.mapIndexed { idx, s -> ChapterInfo(idx, "섹션 ${idx + 1}", s.length.toLong().coerceAtLeast(1L)) }
    }

    override fun chapterText(index: Int): String = sections.getOrElse(index) { "" }
    override fun close() {}
}

/**
 * Zero-dependency OpenDocument Text (.odt) container.
 * Streams `content.xml` and `meta.xml` via XmlPullParser.
 */
class OdtContainer(rawPath: String, customTitle: String? = null) : BookContainer {
    private val path = Containers.normalizePath(rawPath)
    override var title: String = customTitle?.takeIf { it.isNotBlank() } ?: File(path).nameWithoutExtension
        private set
    override var author: String = ""
        private set
    private val sections = ArrayList<String>()
    override val chapters: List<ChapterInfo>
    override val documentStyle: DocumentStyle = DocumentStyle(
        fontFamily = "serif", lineHeight = 1.45f, paragraphSpacingDp = 6, marginHorizontalDp = 18, marginVerticalDp = 16
    )

    init {
        ZipFile(path).use { zip ->
            zip.getEntry("meta.xml")?.let { meta ->
                try {
                    zip.getInputStream(meta).use { inp ->
                        val p = Xml.newPullParser()
                        p.setInput(inp, "UTF-8")
                        var ev = p.eventType
                        while (ev != XmlPullParser.END_DOCUMENT) {
                            if (ev == XmlPullParser.START_TAG) {
                                when (p.name.substringAfterLast(':').lowercase()) {
                                    "title" -> p.nextText().trim().takeIf { it.isNotBlank() }?.let { if (customTitle.isNullOrBlank()) title = it }
                                    "creator", "initial-creator" -> p.nextText().trim().takeIf { it.isNotBlank() }?.let { if (author.isBlank()) author = it }
                                }
                            }
                            ev = p.next()
                        }
                    }
                } catch (_: Throwable) {}
            }

            val contentEntry = zip.getEntry("content.xml")
                ?: throw IllegalStateException("유효하지 않은 ODT 파일입니다 (content.xml 없음)")
            val sb = StringBuilder()
            val paraStack = ArrayDeque<StringBuilder>()
            zip.getInputStream(contentEntry).use { inp ->
                val p = Xml.newPullParser()
                p.setInput(inp, "UTF-8")
                var ev = p.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    when (ev) {
                        XmlPullParser.START_TAG -> {
                            when (p.name.substringAfterLast(':')) {
                                "p", "h" -> paraStack.addLast(StringBuilder())
                                "tab" -> paraStack.lastOrNull()?.append("    ")
                                "line-break" -> paraStack.lastOrNull()?.append('\n')
                                "s" -> paraStack.lastOrNull()?.append(' ')
                            }
                        }
                        XmlPullParser.TEXT -> {
                            paraStack.lastOrNull()?.append(p.text)
                        }
                        XmlPullParser.END_TAG -> {
                            val tag = p.name.substringAfterLast(':')
                            if (tag == "p" || tag == "h") {
                                val finished = if (paraStack.isNotEmpty()) paraStack.removeLast() else null
                                val line = finished?.toString()?.trim().orEmpty()
                                if (line.isNotEmpty()) {
                                    if (sb.isNotEmpty()) sb.append("\n\n")
                                    sb.append(line)
                                    if (sb.length >= 24_000) {
                                        sections.add(sb.toString())
                                        sb.setLength(0)
                                    }
                                }
                            }
                        }
                    }
                    ev = p.next()
                }
            }
            if (sb.isNotEmpty()) sections.add(sb.toString())
        }
        if (sections.isEmpty()) sections.add("(빈 ODT 문서입니다)")
        chapters = sections.mapIndexed { idx, s -> ChapterInfo(idx, "섹션 ${idx + 1}", s.length.toLong().coerceAtLeast(1L)) }
    }

    override fun chapterText(index: Int): String = sections.getOrElse(index) { "" }
    override fun close() {}
}

/**
 * Standalone HTML / HTM document container with charset detection, lazy chunked parsing,
 * and table preservation via [EpubBlockHelper].
 */
class HtmlContainer(rawPath: String, customTitle: String? = null) : BookContainer {
    private val path = Containers.normalizePath(rawPath)
    override var title: String = customTitle?.takeIf { it.isNotBlank() } ?: File(path).nameWithoutExtension
        private set
    override val author: String = ""
    private val rawChunks = ArrayList<String>()
    private val parsedCache = android.util.LruCache<Int, CharSequence>(4)
    override val chapters: List<ChapterInfo>
    override val documentStyle: DocumentStyle = DocumentStyle(
        fontFamily = "serif", lineHeight = 1.45f, paragraphSpacingDp = 6, marginHorizontalDp = 18, marginVerticalDp = 16
    )

    init {
        val f = File(path)
        val charset = detectHtmlCharset(f)
        val raw = f.bufferedReader(charset).use { it.readText() }
        Regex("(?is)<title[^>]*>(.*?)</title>").find(raw)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }?.let {
            if (customTitle.isNullOrBlank()) title = Containers.safeFromHtml(it).toString().trim()
        }
        val cleaned = raw.replace(HtmlPatterns.HEAD, "")
            .replace(HtmlPatterns.SCRIPT_STYLE, "")
            .replace(HtmlPatterns.RP, "")
            .replace(HtmlPatterns.RT, "($1)")

        // Split raw HTML into ~32KB block-aligned chunks so Html.fromHtml never runs over multi-MB files at once
        val total = cleaned.length
        var start = 0
        val blockClose = Regex("(?i)</(?:p|div|section|article|table|h[1-6]|li)>")
        while (start < total) {
            var end = minOf(total, start + 32_000)
            if (end < total) {
                val m = blockClose.find(cleaned, end)
                if (m != null && m.range.last < end + 4_000) {
                    end = m.range.last + 1
                } else {
                    val nl = cleaned.indexOf('\n', end)
                    if (nl in end..(end + 2_000)) end = nl + 1
                }
            }
            val chunk = cleaned.substring(start, end)
            if (chunk.isNotBlank()) rawChunks.add(chunk)
            start = end
        }
        if (rawChunks.isEmpty()) rawChunks.add("<p>(빈 HTML 문서입니다)</p>")
        chapters = rawChunks.mapIndexed { idx, s -> ChapterInfo(idx, "섹션 ${idx + 1}", (s.length / 2).toLong().coerceAtLeast(1L)) }
    }

    private fun detectHtmlCharset(file: File): java.nio.charset.Charset {
        return try {
            val probe = ByteArray(minOf(file.length(), 4096L).toInt())
            java.io.FileInputStream(file).use { it.read(probe) }
            if (probe.size >= 3 && probe[0] == 0xEF.toByte() && probe[1] == 0xBB.toByte() && probe[2] == 0xBF.toByte()) {
                return Charsets.UTF_8
            }
            if (probe.size >= 2 && probe[0] == 0xFF.toByte() && probe[1] == 0xFE.toByte()) {
                return Charsets.UTF_16LE
            }
            if (probe.size >= 2 && probe[0] == 0xFE.toByte() && probe[1] == 0xFF.toByte()) {
                return Charsets.UTF_16BE
            }
            val asciiHead = String(probe, Charsets.ISO_8859_1)
            val metaMatch = Regex("""(?i)charset\s*=\s*["']?([a-z0-9_\-]+)""").find(asciiHead)
            if (metaMatch != null) {
                val name = metaMatch.groupValues[1].trim()
                val mapped = if (name.equals("euc-kr", true) || name.equals("ks_c_5601-1987", true)) "CP949" else name
                return runCatching { java.nio.charset.Charset.forName(mapped) }.getOrDefault(Charsets.UTF_8)
            }
            // Validate UTF-8; fall back to CP949 if invalid byte sequences appear
            val dec = Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            try {
                dec.decode(java.nio.ByteBuffer.wrap(probe))
                Charsets.UTF_8
            } catch (_: Throwable) {
                runCatching { java.nio.charset.Charset.forName("CP949") }.getOrDefault(Charsets.UTF_8)
            }
        } catch (_: Throwable) {
            Charsets.UTF_8
        }
    }

    override fun chapterSpanned(index: Int): CharSequence {
        parsedCache.get(index)?.let { return it }
        val chunk = rawChunks.getOrNull(index) ?: return ""
        val (withTableTokens, tables) = EpubBlockHelper.extractTables(chunk)
        val ssb = SpannableStringBuilder(Containers.safeFromHtml(withTableTokens))
        EpubBlockHelper.applyExtractedSpans(ssb, tables)
        parsedCache.put(index, ssb)
        return ssb
    }

    override fun chapterText(index: Int): String = chapterSpanned(index).toString()
    override fun close() { parsedCache.evictAll() }
}
