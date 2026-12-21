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
 * Unencrypted MOBI / AZW / PalmDOC Container:
 * - Decodes PalmDOC uncompressed (type 1) and LZ77 compressed (type 2) text records.
 * - Detects DRM-encrypted records gracefully without crashing.
 */
class MobiContainer(
    rawPath: String,
    customTitle: String? = null,
    forcedEncoding: String? = null
) : BookContainer {
    private val path: String = Containers.normalizePath(rawPath)
    override var title: String = customTitle?.takeIf { it.isNotBlank() } ?: File(path).nameWithoutExtension
        private set
    override var author: String = ""
        private set
    override val chapters: List<ChapterInfo>
    private val sectionTexts = ArrayList<String>()

    init {
        RandomAccessFile(path, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 78) throw IllegalStateException("유효하지 않은 MOBI 파일입니다.")

            val pdbName = ByteArray(32)
            raf.readFully(pdbName)
            val rawPdbTitle = String(pdbName, Charsets.UTF_8).substringBefore('\u0000').trim()
            if (rawPdbTitle.isNotBlank() && customTitle.isNullOrBlank()) title = rawPdbTitle

            raf.seek(76)
            val numRecords = raf.readUnsignedShort()
            val recordOffsets = LongArray(numRecords)
            for (i in 0 until numRecords) {
                recordOffsets[i] = raf.readInt().toLong() and 0xFFFFFFFFL
                raf.readInt() // attributes + uniqueID
            }

            if (numRecords < 2) throw IllegalStateException("MOBI 레코드가 비어 있습니다.")

            val rec0Pos = recordOffsets[0]
            raf.seek(rec0Pos)
            val compression = raf.readUnsignedShort()
            raf.readUnsignedShort() // unused
            raf.readInt()           // text length
            val textRecordCount = raf.readUnsignedShort()
            raf.readUnsignedShort() // record size
            val encryptionType = raf.readUnsignedShort()

            if (encryptionType != 0) {
                sectionTexts += "이 전자책(MOBI/AZW)에는 DRM 암호화가 적용되어 있어 열람할 수 없습니다."
            } else {
                // Check MOBI header for UTF-8 vs CP1252/CP949 encoding (offset rec0Pos + 28)
                var charset: Charset = Charsets.UTF_8
                if (recordOffsets[1] - rec0Pos >= 36) {
                    raf.seek(rec0Pos + 16)
                    val mobiMagic = ByteArray(4)
                    raf.readFully(mobiMagic)
                    if (String(mobiMagic, Charsets.US_ASCII) == "MOBI") {
                        raf.seek(rec0Pos + 28)
                        val codepage = raf.readInt()
                        charset = when (codepage) {
                            65001 -> Charsets.UTF_8
                            1252 -> try { Charset.forName("windows-1252") } catch (_: Exception) { Charsets.ISO_8859_1 }
                            949 -> try { Charset.forName("x-windows-949") } catch (_: Exception) { Charsets.UTF_8 }
                            else -> Charsets.UTF_8
                        }
                        // Read full title from MOBI header if available (offset rec0Pos + 84 & 88)
                        if (recordOffsets[1] - rec0Pos >= 92) {
                            raf.seek(rec0Pos + 84)
                            val fullNameOffset = raf.readInt()
                            val fullNameLen = raf.readInt()
                            if (fullNameOffset > 0 && fullNameLen in 1..256 && rec0Pos + fullNameOffset + fullNameLen <= recordOffsets[1]) {
                                raf.seek(rec0Pos + fullNameOffset)
                                val fnBytes = ByteArray(fullNameLen)
                                raf.readFully(fnBytes)
                                val fn = String(fnBytes, charset).trim()
                                if (fn.isNotBlank()) title = fn
                            }
                        }
                    }
                }
                if (!forcedEncoding.isNullOrBlank()) {
                    try { charset = Charset.forName(forcedEncoding) } catch (_: Exception) {}
                }

                val outStream = ByteArrayOutputStream()
                val maxRec = minOf(numRecords - 1, textRecordCount)
                for (r in 1..maxRec) {
                    val start = recordOffsets[r]
                    val end = if (r + 1 < numRecords) recordOffsets[r + 1] else fileLen
                    val size = (end - start).toInt().coerceIn(0, 131072)
                    if (size <= 0) continue
                    val raw = ByteArray(size)
                    raf.seek(start)
                    raf.readFully(raw)

                    val decoded = when (compression) {
                        1 -> raw
                        2 -> decompressPalmDocLz77(raw)
                        else -> raw
                    }
                    outStream.write(decoded)
                    if (outStream.size() >= 36_000 || r == maxRec) {
                        val allBytes = outStream.toByteArray()
                        outStream.reset()
                        var splitLen = allBytes.size
                        // Preserve any trailing incomplete UTF-8 multibyte sequence for the next chunk
                        if (r < maxRec && charset == Charsets.UTF_8 && splitLen > 4) {
                            var back = 0
                            while (back < 3 && splitLen - 1 - back >= 0 && (allBytes[splitLen - 1 - back].toInt() and 0xC0) == 0x80) {
                                back++
                            }
                            val leadIdx = splitLen - 1 - back
                            if (leadIdx >= 0) {
                                val lead = allBytes[leadIdx].toInt() and 0xFF
                                val expected = when {
                                    lead and 0x80 == 0 -> 1
                                    lead and 0xE0 == 0xC0 -> 2
                                    lead and 0xF0 == 0xE0 -> 3
                                    lead and 0xF8 == 0xF0 -> 4
                                    else -> 1
                                }
                                if (back + 1 < expected) {
                                    splitLen = leadIdx
                                    outStream.write(allBytes, splitLen, allBytes.size - splitLen)
                                }
                            }
                        }
                        val htmlChunk = String(allBytes, 0, splitLen, charset)
                        val cleaned = Containers.safeFromHtml(
                            htmlChunk.replace(HtmlPatterns.HEAD, "")
                                .replace(HtmlPatterns.SCRIPT_STYLE, "")
                        ).toString().replace('\uFFFC', ' ').trim()
                        if (cleaned.isNotEmpty()) sectionTexts += cleaned
                    }
                }
            }
        }
        if (sectionTexts.isEmpty()) sectionTexts += "(내용을 추출할 수 없는 문서입니다)"
        chapters = sectionTexts.mapIndexed { i, s -> ChapterInfo(i, "섹션 ${i + 1}", s.length.toLong().coerceAtLeast(1L)) }
    }

    private fun decompressPalmDocLz77(data: ByteArray): ByteArray {
        var buf = ByteArray(maxOf(data.size * 2, 64))
        var size = 0
        fun ensure(extra: Int) {
            val need = size + extra
            if (need > buf.size) {
                var newCap = buf.size
                while (newCap < need) newCap = maxOf(newCap * 2, need)
                buf = buf.copyOf(newCap)
            }
        }
        var i = 0
        val n = data.size
        while (i < n) {
            val b = data[i++].toInt() and 0xFF
            when (b) {
                0x00 -> {
                    ensure(1)
                    buf[size++] = 0
                }
                in 0x01..0x08 -> {
                    val count = minOf(b, n - i)
                    ensure(count)
                    System.arraycopy(data, i, buf, size, count)
                    size += count
                    i += count
                }
                in 0x09..0x7F -> {
                    ensure(1)
                    buf[size++] = b.toByte()
                }
                in 0x80..0xBF -> {
                    if (i >= n) break
                    val next = data[i++].toInt() and 0xFF
                    val pair = ((b shl 8) or next) and 0x3FFF
                    val dist = pair ushr 3
                    val len = (pair and 0x07) + 3
                    if (dist > 0 && dist <= size) {
                        ensure(len)
                        // Live byte-by-byte copy handles overlapping LZ77 runs (len > dist) in O(len)
                        for (k in 0 until len) {
                            buf[size] = buf[size - dist]
                            size++
                        }
                    }
                }
                in 0xC0..0xFF -> {
                    ensure(2)
                    buf[size++] = 32
                    buf[size++] = (b xor 0x80).toByte()
                }
            }
        }
        return buf.copyOf(size)
    }

    override fun chapterText(index: Int): String = sectionTexts.getOrElse(index) { "" }

    override fun close() {}
}
