package com.aether.reader.engine

import android.util.Base64
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.Charset
import java.util.zip.ZipFile

/**
 * Zero-dependency FictionBook 2 (.fb2 & .fb2.zip) streaming container.
 * Uses standard XmlPullParser with charset auto-detection (UTF-8 / UTF-16 / Windows-1251 / ISO-8859-1).
 * Extracts title, author, base64 cover binary, structured <section> chapters, and <body name="notes"> footnotes.
 */
class Fb2Container(
    private val filePath: String,
    customTitle: String? = null
) : BookContainer {

    data class ParsedFb2(
        val title: String,
        val author: String,
        val chapters: List<ChapterInfo>,
        val chapterTexts: List<String>,
        val footnotes: Map<String, String>,
        val coverBase64: String?
    )

    private val parsed: ParsedFb2

    override val title: String
    override val author: String
    override val chapters: List<ChapterInfo>

    init {
        val f = File(filePath)
        val fallbackTitle = customTitle?.takeIf { it.isNotBlank() }
            ?: f.nameWithoutExtension.removeSuffix(".fb2").ifBlank { "Untitled" }
        parsed = if (f.exists() && f.isFile) {
            try {
                if (filePath.endsWith(".zip", ignoreCase = true) || isZipHeader(f)) {
                    ZipFile(f).use { zf ->
                        val entry = zf.entries().asSequence()
                            .firstOrNull { !it.isDirectory && it.name.endsWith(".fb2", ignoreCase = true) }
                            ?: zf.entries().asSequence().firstOrNull { !it.isDirectory }
                        if (entry != null) {
                            zf.getInputStream(entry).use { parseFromStream(it, fallbackTitle) }
                        } else {
                            emptyFb2(fallbackTitle)
                        }
                    }
                } else {
                    f.inputStream().use { parseFromStream(it, fallbackTitle) }
                }
            } catch (_: Throwable) {
                emptyFb2(fallbackTitle)
            }
        } else {
            emptyFb2(fallbackTitle)
        }
        title = parsed.title.ifBlank { fallbackTitle }
        author = parsed.author
        chapters = parsed.chapters
    }

    override fun chapterText(index: Int): String = parsed.chapterTexts.getOrElse(index) { "" }

    override fun footnotesForChapter(index: Int): Map<String, String> = parsed.footnotes

    override fun coverBytes(): ByteArray? {
        val b64 = parsed.coverBase64 ?: return null
        return try {
            Base64.decode(b64, Base64.DEFAULT)
        } catch (_: Throwable) {
            null
        }
    }

    override fun close() {}

    companion object {
        private val XML_ENCODING_RE = Regex("""encoding\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)

        private fun isZipHeader(f: File): Boolean = try {
            f.inputStream().use { inp ->
                val b = ByteArray(2)
                inp.read(b) == 2 && b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte()
            }
        } catch (_: Throwable) {
            false
        }

        private fun emptyFb2(fallbackTitle: String) = ParsedFb2(
            title = fallbackTitle,
            author = "",
            chapters = listOf(ChapterInfo(0, fallbackTitle, 0)),
            chapterTexts = listOf(""),
            footnotes = emptyMap(),
            coverBase64 = null
        )

        /** Pure-JVM parse entry point (unit-testable without Android Context). */
        fun parseFromStream(input: InputStream, fallbackTitle: String = "Untitled"): ParsedFb2 {
            // Cap FB2 file to 24MB to prevent OOM on low-RAM E-Ink devices
            val rawBytes = readBounded(input, 24 * 1024 * 1024)
            if (rawBytes.isEmpty()) return emptyFb2(fallbackTitle)

            val charset = detectXmlCharset(rawBytes)
            val factory = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }
            val parser = factory.newPullParser()
            parser.setInput(InputStreamReader(ByteArrayInputStream(rawBytes), charset))

            var inTitleInfo = false
            var inAuthor = false
            var inCoverPage = false
            var inBody = false
            var inNotesBody = false
            var inTitleTag = false
            var sectionDepth = 0
            var currentNoteId: String? = null
            var currentBinaryId: String? = null
            var coverBinaryId: String? = null

            var bookTitle = ""
            val authorParts = mutableListOf<String>()
            var coverBase64: String? = null

            val chapterTitles = mutableListOf<String>()
            val chapterBodies = mutableListOf<String>()
            val footnotes = LinkedHashMap<String, String>()

            val curTitleBuf = StringBuilder()
            val curSectionBuf = StringBuilder()
            val curNoteBuf = StringBuilder()
            val curBinBuf = StringBuilder()

            fun flushSectionIfNonEmpty() {
                val txt = curSectionBuf.toString().trim()
                if (txt.isNotEmpty()) {
                    val t = curTitleBuf.toString().trim().replace(Regex("\\s+"), " ")
                    val idx = chapterBodies.size
                    chapterTitles.add(t.ifBlank { "Chapter ${idx + 1}" })
                    chapterBodies.add(txt)
                }
                curTitleBuf.setLength(0)
                curSectionBuf.setLength(0)
            }

            var ev = parser.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                when (ev) {
                    XmlPullParser.START_TAG -> {
                        val tag = parser.name?.lowercase().orEmpty()
                        when (tag) {
                            "title-info" -> inTitleInfo = true
                            "author" -> if (inTitleInfo) inAuthor = true
                            "coverpage" -> if (inTitleInfo) inCoverPage = true
                            "image" -> {
                                if (inCoverPage && coverBinaryId == null) {
                                    for (i in 0 until parser.attributeCount) {
                                        val an = parser.getAttributeName(i).lowercase()
                                        if (an.endsWith("href")) {
                                            coverBinaryId = parser.getAttributeValue(i).trim().removePrefix("#")
                                            break
                                        }
                                    }
                                }
                            }
                            "body" -> {
                                val nameAttr = parser.getAttributeValue(null, "name").orEmpty().lowercase()
                                if (nameAttr == "notes" || nameAttr == "comments") {
                                    inNotesBody = true
                                    inBody = false
                                } else if (!inNotesBody) {
                                    inBody = true
                                }
                            }
                            "section" -> {
                                if (inNotesBody) {
                                    currentNoteId = parser.getAttributeValue(null, "id")?.trim()
                                    curNoteBuf.setLength(0)
                                } else if (inBody) {
                                    if (sectionDepth == 0) {
                                        flushSectionIfNonEmpty()
                                    }
                                    sectionDepth++
                                }
                            }
                            "title" -> if (inBody) inTitleTag = true
                            "empty-line" -> if (inBody) curSectionBuf.append("\n")
                            "binary" -> {
                                val bid = parser.getAttributeValue(null, "id")?.trim()
                                if (bid != null && (coverBinaryId == null || bid == coverBinaryId)) {
                                    currentBinaryId = bid
                                    curBinBuf.setLength(0)
                                }
                            }
                        }
                    }
                    XmlPullParser.TEXT -> {
                        val text = parser.text.orEmpty()
                        if (text.isNotEmpty()) {
                            when {
                                currentBinaryId != null -> {
                                    if (curBinBuf.length < 4 * 1024 * 1024) curBinBuf.append(text.trim())
                                }
                                inNotesBody && currentNoteId != null -> {
                                    curNoteBuf.append(text)
                                }
                                inTitleInfo && !inBody -> {
                                    // Handled via parent tracking below
                                }
                                inBody -> {
                                    if (inTitleTag) {
                                        curTitleBuf.append(text)
                                    }
                                    curSectionBuf.append(text)
                                }
                            }
                        }
                        if (inTitleInfo && !inBody && text.isNotBlank()) {
                            // Capture text inside metadata leaf tags using a lightweight helper below
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val tag = parser.name?.lowercase().orEmpty()
                        when (tag) {
                            "title-info" -> inTitleInfo = false
                            "author" -> inAuthor = false
                            "coverpage" -> inCoverPage = false
                            "title" -> {
                                if (inTitleTag) {
                                    inTitleTag = false
                                    curSectionBuf.append("\n\n")
                                }
                            }
                            "p", "v", "subtitle", "text-author" -> {
                                if (inNotesBody && currentNoteId != null) {
                                    curNoteBuf.append(" ")
                                } else if (inBody) {
                                    if (inTitleTag) curTitleBuf.append(" ")
                                    curSectionBuf.append("\n")
                                }
                            }
                            "section" -> {
                                if (inNotesBody && currentNoteId != null) {
                                    val noteTxt = curNoteBuf.toString().trim().replace(Regex("\\s+"), " ")
                                    if (noteTxt.isNotEmpty()) footnotes[currentNoteId!!] = noteTxt
                                    currentNoteId = null
                                } else if (inBody) {
                                    sectionDepth = (sectionDepth - 1).coerceAtLeast(0)
                                    if (sectionDepth == 0) {
                                        flushSectionIfNonEmpty()
                                    }
                                }
                            }
                            "body" -> {
                                if (inBody) flushSectionIfNonEmpty()
                                inBody = false
                                inNotesBody = false
                            }
                            "binary" -> {
                                if (currentBinaryId != null && curBinBuf.isNotEmpty()) {
                                    if (coverBase64 == null || currentBinaryId == coverBinaryId) {
                                        coverBase64 = curBinBuf.toString()
                                    }
                                }
                                currentBinaryId = null
                                curBinBuf.setLength(0)
                            }
                        }
                    }
                }
                ev = parser.next()
            }

            // Fast metadata extraction pass for <book-title> and <author> from header (first 16KB)
            val headerStr = String(rawBytes, 0, rawBytes.size.coerceAtMost(16384), charset)
            Regex("""<book-title[^>]*>(.*?)</book-title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .find(headerStr)?.groupValues?.getOrNull(1)?.let { t ->
                    bookTitle = t.replace(Regex("<[^>]+>"), "")
                        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                        .replace("&quot;", "\"").replace("&apos;", "'").trim()
                }
            Regex("""<author[^>]*>(.*?)</author>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .find(headerStr)?.groupValues?.getOrNull(1)?.let { aBlock ->
                    for (partTag in listOf("first-name", "middle-name", "last-name", "nickname")) {
                        Regex("""<$partTag[^>]*>(.*?)</$partTag>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                            .find(aBlock)?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                            ?.let { authorParts.add(it) }
                    }
                }

            val finalTitle = bookTitle.ifBlank { fallbackTitle }
            val finalAuthor = authorParts.joinToString(" ").trim()
            if (chapterBodies.isEmpty()) {
                return ParsedFb2(
                    title = finalTitle,
                    author = finalAuthor,
                    chapters = listOf(ChapterInfo(0, finalTitle, 0)),
                    chapterTexts = listOf(""),
                    footnotes = footnotes,
                    coverBase64 = coverBase64
                )
            }
            val infos = chapterTitles.mapIndexed { idx, ct ->
                ChapterInfo(idx, ct, chapterBodies[idx].length.toLong())
            }
            return ParsedFb2(
                title = finalTitle,
                author = finalAuthor,
                chapters = infos,
                chapterTexts = chapterBodies,
                footnotes = footnotes,
                coverBase64 = coverBase64
            )
        }

        private fun detectXmlCharset(bytes: ByteArray): Charset {
            if (bytes.size >= 2) {
                val b0 = bytes[0].toInt() and 0xFF
                val b1 = bytes[1].toInt() and 0xFF
                if (b0 == 0xFE && b1 == 0xFF) return Charsets.UTF_16BE
                if (b0 == 0xFF && b1 == 0xFE) return Charsets.UTF_16LE
            }
            val head = String(bytes, 0, bytes.size.coerceAtMost(256), Charsets.ISO_8859_1)
            val enc = XML_ENCODING_RE.find(head)?.groupValues?.getOrNull(1)?.trim()
            if (!enc.isNullOrBlank()) {
                try {
                    return Charset.forName(enc)
                } catch (_: Throwable) {}
            }
            return Charsets.UTF_8
        }

        private fun readBounded(inp: InputStream, maxBytes: Int): ByteArray {
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (total < maxBytes) {
                val n = inp.read(buf, 0, minOf(buf.size, maxBytes - total))
                if (n <= 0) break
                out.write(buf, 0, n)
                total += n
            }
            return out.toByteArray()
        }
    }
}
