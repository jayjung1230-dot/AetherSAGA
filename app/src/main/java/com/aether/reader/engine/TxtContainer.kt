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
 * TXT / MD / FB2 Container:
 * - Cuts large files into ~24 KB chunks on newline boundaries (including 2-byte aligned UTF-16LE/BE!).
 * - Handles 0-byte files, BOMs, FB2 XML tags, and legacy Korean/Japanese encodings without OOM.
 */
class TxtContainer(
    rawPath: String,
    private val markdown: Boolean,
    forcedEncoding: String? = null,
    customTitle: String? = null
) : BookContainer {
    private val path: String = Containers.normalizePath(rawPath)
    private val raf = RandomAccessFile(path, "r")
    private val charset: Charset
    private val starts = ArrayList<Long>()
    private val isFb2: Boolean
    override val title: String = customTitle?.takeIf { it.isNotBlank() } ?: File(path).nameWithoutExtension
    override val author: String = ""
    override val chapters: List<ChapterInfo>
    override val documentStyle: DocumentStyle = DocumentStyle(
        fontFamily = "serif",
        lineHeight = 1.38f,
        paragraphSpacingDp = 0,
        marginHorizontalDp = 18,
        marginVerticalDp = 16
    )

    init {
        try {
            val len = raf.length()
            val head = ByteArray(minOf(len, 65536L).toInt())
            if (head.isNotEmpty()) raf.readFully(head)
            charset = if (!forcedEncoding.isNullOrBlank()) {
                try { Charset.forName(forcedEncoding) } catch (_: Exception) { detect(head) }
            } else detect(head)

            val headSample = if (head.isNotEmpty()) {
                try { String(head, 0, minOf(head.size, 2048), charset) } catch (_: Exception) { "" }
            } else ""
            isFb2 = path.endsWith(".fb2", ignoreCase = true) || headSample.contains("<FictionBook", ignoreCase = true)

            starts += 0L
            if (len > CHUNK) {
                val buf = ByteArray(65536)
                raf.seek(0)
                var pos = 0L
                var last = 0L
                val cname = charset.name().uppercase()
                val isUtf16Le = cname.contains("UTF-16LE")
                val isUtf16Be = cname.contains("UTF-16") && !isUtf16Le

                while (pos < len) {
                    val n = raf.read(buf)
                    if (n <= 0) break
                    if (isUtf16Le) {
                        var i = 0
                        while (i + 1 < n) {
                            val isBreak = (buf[i] == 10.toByte() || buf[i] == 13.toByte()) && buf[i + 1] == 0.toByte()
                            val chunkSpan = pos + i + 2 - last
                            if ((isBreak && chunkSpan >= CHUNK) || chunkSpan >= MAX_CHUNK) {
                                last = pos + i + 2
                                if (last < len) starts += last
                            }
                            i += 2
                        }
                    } else if (isUtf16Be) {
                        var i = 0
                        while (i + 1 < n) {
                            val isBreak = buf[i] == 0.toByte() && (buf[i + 1] == 10.toByte() || buf[i + 1] == 13.toByte())
                            val chunkSpan = pos + i + 2 - last
                            if ((isBreak && chunkSpan >= CHUNK) || chunkSpan >= MAX_CHUNK) {
                                last = pos + i + 2
                                if (last < len) starts += last
                            }
                            i += 2
                        }
                    } else {
                        for (i in 0 until n) {
                            val b = buf[i].toInt()
                            val isBreak = b == 10 || b == 13
                            val chunkSpan = pos + i + 1 - last
                            if (isBreak && chunkSpan >= CHUNK) {
                                last = pos + i + 1
                                if (last < len) starts += last
                            } else if (chunkSpan >= MAX_CHUNK && (b and 0xC0) != 0x80 && (pos + i) > last) {
                                // Split BEFORE a UTF-8 leading byte (never after it) so multibyte chars are never torn
                                last = pos + i
                                if (last < len) starts += last
                            }
                        }
                    }
                    pos += n
                }
            }
            if (starts.last() != len) starts += len
            if (starts.size < 2) starts += len

            chapters = (0 until starts.size - 1).map {
                ChapterInfo(it, "섹션 ${it + 1}", (starts[it + 1] - starts[it]).coerceAtLeast(1L))
            }
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    private fun detect(head: ByteArray): Charset {
        if (head.isEmpty()) return Charsets.UTF_8
        if (head.size >= 3 && head[0] == 0xEF.toByte() && head[1] == 0xBB.toByte() && head[2] == 0xBF.toByte()) return Charsets.UTF_8
        if (head.size >= 2 && head[0] == 0xFF.toByte() && head[1] == 0xFE.toByte()) return Charsets.UTF_16LE
        if (head.size >= 2 && head[0] == 0xFE.toByte() && head[1] == 0xFF.toByte()) return Charsets.UTF_16BE
        // Heuristic for BOM-less UTF-16LE/BE (high ratio of 0x00 at odd/even indices)
        if (head.size >= 64) {
            var evenZeros = 0; var oddZeros = 0
            val checkLen = minOf(head.size, 512)
            for (i in 0 until checkLen) {
                if (head[i] == 0.toByte()) { if (i % 2 == 0) evenZeros++ else oddZeros++ }
            }
            if (oddZeros > checkLen / 5 && evenZeros == 0) return Charsets.UTF_16LE
            if (evenZeros > checkLen / 5 && oddZeros == 0) return Charsets.UTF_16BE
        }
        for (cut in 0..3) {
            if (head.size - cut <= 0) break
            try {
                Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(head, 0, head.size - cut))
                return Charsets.UTF_8
            } catch (_: Exception) { }
        }
        return try { Charset.forName("x-windows-949") } catch (_: Exception) {
            try { Charset.forName("EUC-KR") } catch (_: Exception) { Charsets.ISO_8859_1 }
        }
    }

    @Synchronized
    override fun chapterText(index: Int): String {
        if (index < 0 || index + 1 >= starts.size) return ""
        val s = starts[index]
        val e = starts[index + 1]
        val byteLen = (e - s).toInt().coerceAtLeast(0)
        if (byteLen == 0) return "(빈 문서입니다)"
        val bytes = ByteArray(byteLen)
        raf.seek(s)
        raf.readFully(bytes)
        var t = String(bytes, charset).replace("\uFEFF", "").replace("\r\n", "\n").replace('\r', '\n')
        if (isFb2) {
            t = t.replace(HtmlPatterns.FB2_BINARY, "")
                .replace(HtmlPatterns.FB2_DESC, "")
                .replace(HtmlPatterns.FB2_CLOSE, "\n")
                .replace(HtmlPatterns.TAG, "")
                .replace(HtmlPatterns.MULTI_NL, "\n\n")
        } else if (markdown) {
            t = t.replace(HtmlPatterns.MD_HEADING, "")
                .replace("**", "").replace("__", "").replace("`", "")
        }
        return t.ifBlank { " " }
    }

    @Synchronized
    override fun close() { try { raf.close() } catch (_: Exception) {} }

    private companion object {
        const val CHUNK = 24_000L
        const val MAX_CHUNK = 128_000L
    }
}
