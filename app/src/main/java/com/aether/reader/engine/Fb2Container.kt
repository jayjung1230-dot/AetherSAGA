package com.aether.reader.engine

import android.util.Base64
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.Charset
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory

/**
 * Zero-dependency FictionBook 2 (.fb2 & .fb2.zip) streaming container.
 * Uses standard javax.xml.parsers.SAXParserFactory (works identically on Android and pure JVM tests)
 * with charset auto-detection (UTF-8 / UTF-16 / Windows-1251 / ISO-8859-1).
 * Extracts <title-info> title & author, base64 cover binary, <section> chapters, and <body name="notes"> footnotes.
 * Throws on malformed XML so Containers.open() can cleanly fall back to TxtContainer.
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
            if (filePath.endsWith(".zip", ignoreCase = true) || isZipHeader(f)) {
                ZipFile(f).use { zf ->
                    val entry = zf.entries().asSequence()
                        .firstOrNull { !it.isDirectory && it.name.endsWith(".fb2", ignoreCase = true) }
                        ?: zf.entries().asSequence().firstOrNull { !it.isDirectory }
                    if (entry != null) {
                        zf.getInputStream(entry).use { parseFromStream(it, fallbackTitle) }
                    } else {
                        throw IllegalArgumentException("Empty FB2 zip archive")
                    }
                }
            } else {
                f.inputStream().use { parseFromStream(it, fallbackTitle) }
            }
        } else {
            throw IllegalArgumentException("FB2 file not found: $filePath")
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

        /** Pure-JVM parse entry point (unit-testable without Android Context). */
        fun parseFromStream(input: InputStream, fallbackTitle: String = "Untitled"): ParsedFb2 {
            val rawBytes = readBounded(input, 24 * 1024 * 1024)
            if (rawBytes.isEmpty()) throw IllegalArgumentException("Empty FB2 stream")

            val charset = detectXmlCharset(rawBytes)
            val factory = SAXParserFactory.newInstance().apply {
                isNamespaceAware = false
                runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
                runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
                runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            }

            val chapterTitles = mutableListOf<String>()
            val chapterBodies = mutableListOf<String>()
            val footnotes = LinkedHashMap<String, String>()
            val authorParts = mutableListOf<String>()
            var bookTitle = ""
            var coverBase64: String? = null

            val handler = object : DefaultHandler() {
                private var inTitleInfo = false
                private var inAuthor = false
                private var inBookTitle = false
                private var inAuthorPart = false
                private var inCoverPage = false
                private var inBody = false
                private var inNotesBody = false
                private var inTitleTag = false
                private var sectionDepth = 0
                private var currentNoteId: String? = null
                private var currentBinaryId: String? = null
                private var coverBinaryId: String? = null

                private val metaBuf = StringBuilder()
                private val curTitleBuf = StringBuilder()
                private val curSectionBuf = StringBuilder()
                private val curNoteBuf = StringBuilder()
                private val curBinBuf = StringBuilder()

                private fun flushSectionIfNonEmpty() {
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

                override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                    val tag = (qName ?: localName).orEmpty().lowercase()
                    when (tag) {
                        "title-info" -> inTitleInfo = true
                        "book-title" -> if (inTitleInfo && bookTitle.isEmpty()) {
                            inBookTitle = true
                            metaBuf.setLength(0)
                        }
                        "author" -> if (inTitleInfo && authorParts.isEmpty()) inAuthor = true
                        "first-name", "middle-name", "last-name", "nickname" -> if (inAuthor) {
                            inAuthorPart = true
                            metaBuf.setLength(0)
                        }
                        "coverpage" -> if (inTitleInfo) inCoverPage = true
                        "image" -> {
                            if (inCoverPage && coverBinaryId == null && attributes != null) {
                                for (i in 0 until attributes.length) {
                                    val an = attributes.getQName(i).lowercase()
                                    if (an.endsWith("href")) {
                                        coverBinaryId = attributes.getValue(i).trim().removePrefix("#")
                                        break
                                    }
                                }
                            }
                        }
                        "body" -> {
                            val nameAttr = attributes?.getValue("name").orEmpty().lowercase()
                            if (nameAttr == "notes" || nameAttr == "comments") {
                                inNotesBody = true
                                inBody = false
                            } else if (!inNotesBody) {
                                inBody = true
                            }
                        }
                        "section" -> {
                            if (inNotesBody) {
                                currentNoteId = attributes?.getValue("id")?.trim()
                                curNoteBuf.setLength(0)
                            } else if (inBody) {
                                if (sectionDepth == 0) flushSectionIfNonEmpty()
                                sectionDepth++
                            }
                        }
                        "title" -> if (inBody) inTitleTag = true
                        "empty-line" -> if (inBody) curSectionBuf.append("\n")
                        "binary" -> {
                            val bid = attributes?.getValue("id")?.trim()
                            if (bid != null && (coverBinaryId == null || bid == coverBinaryId)) {
                                currentBinaryId = bid
                                curBinBuf.setLength(0)
                            }
                        }
                    }
                }

                override fun characters(ch: CharArray, start: Int, length: Int) {
                    if (length <= 0) return
                    when {
                        currentBinaryId != null -> {
                            if (curBinBuf.length < 4 * 1024 * 1024) {
                                curBinBuf.append(ch, start, length)
                            }
                        }
                        inBookTitle || inAuthorPart -> metaBuf.append(ch, start, length)
                        inNotesBody && currentNoteId != null -> curNoteBuf.append(ch, start, length)
                        inBody -> {
                            if (inTitleTag) curTitleBuf.append(ch, start, length)
                            curSectionBuf.append(ch, start, length)
                        }
                    }
                }

                override fun endElement(uri: String?, localName: String?, qName: String?) {
                    val tag = (qName ?: localName).orEmpty().lowercase()
                    when (tag) {
                        "title-info" -> inTitleInfo = false
                        "book-title" -> if (inBookTitle) {
                            inBookTitle = false
                            bookTitle = metaBuf.toString().trim().replace(Regex("\\s+"), " ")
                        }
                        "first-name", "middle-name", "last-name", "nickname" -> if (inAuthorPart) {
                            inAuthorPart = false
                            val part = metaBuf.toString().trim()
                            if (part.isNotEmpty()) authorParts.add(part)
                        }
                        "author" -> inAuthor = false
                        "coverpage" -> inCoverPage = false
                        "title" -> if (inTitleTag) {
                            inTitleTag = false
                            curSectionBuf.append("\n\n")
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
                                val nid = currentNoteId
                                if (nid != null && noteTxt.isNotEmpty()) footnotes[nid] = noteTxt
                                currentNoteId = null
                            } else if (inBody) {
                                sectionDepth = (sectionDepth - 1).coerceAtLeast(0)
                                if (sectionDepth == 0) flushSectionIfNonEmpty()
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
                                    coverBase64 = curBinBuf.toString().replace(Regex("\\s+"), "")
                                }
                            }
                            currentBinaryId = null
                            curBinBuf.setLength(0)
                        }
                    }
                }
            }

            factory.newSAXParser().parse(InputSource(InputStreamReader(ByteArrayInputStream(rawBytes), charset)), handler)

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
