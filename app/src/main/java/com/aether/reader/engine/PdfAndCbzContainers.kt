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
 * Native Android PdfRenderer container for zero-dependency, low-memory PDF viewing.
 */
class PdfContainer(
    private val pfd: ParcelFileDescriptor,
    override val title: String
) : BookContainer {
    private val renderer: PdfRenderer = try {
        PdfRenderer(pfd)
    } catch (e: SecurityException) {
        try { pfd.close() } catch (_: Exception) {}
        throw IllegalStateException("암호가 설정된 PDF 파일입니다.")
    } catch (e: Exception) {
        try { pfd.close() } catch (_: Exception) {}
        throw IllegalStateException("손상되었거나 읽을 수 없는 PDF 파일입니다.")
    }

    override val author: String = "PDF Document"
    override val isImageBased: Boolean = true
    override val chapters: List<ChapterInfo> = if (renderer.pageCount > 0) {
        (0 until renderer.pageCount).map { ChapterInfo(it, "페이지 ${it + 1}", 1000L) }
    } else {
        listOf(ChapterInfo(0, "빈 PDF", 1L))
    }

    override fun chapterText(index: Int): String = "[PDF Page ${index + 1} / ${renderer.pageCount}]"

    @Synchronized
    override fun renderPageBitmap(index: Int, targetBmp: Bitmap, bgColor: Int): Boolean {
        if (index < 0 || index >= renderer.pageCount) {
            targetBmp.eraseColor(bgColor)
            return false
        }
        return try {
            targetBmp.eraseColor(Color.WHITE)
            renderer.openPage(index).use { page ->
                val vw = targetBmp.width.toFloat()
                val vh = targetBmp.height.toFloat()
                val pw = page.width.toFloat().coerceAtLeast(1f)
                val ph = page.height.toFloat().coerceAtLeast(1f)
                val scale = minOf(vw / pw, vh / ph)
                val dw = pw * scale
                val dh = ph * scale
                val dx = (vw - dw) / 2f
                val dy = (vh - dh) / 2f
                val matrix = Matrix().apply {
                    postScale(scale, scale)
                    postTranslate(dx, dy)
                }
                if (targetBmp.config == Bitmap.Config.ARGB_8888) {
                    page.render(targetBmp, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                } else {
                    val tmp = Bitmap.createBitmap(targetBmp.width, targetBmp.height, Bitmap.Config.ARGB_8888)
                    try {
                        tmp.eraseColor(Color.WHITE)
                        page.render(tmp, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        Canvas(targetBmp).drawBitmap(tmp, 0f, 0f, null)
                    } finally {
                        if (!tmp.isRecycled) tmp.recycle()
                    }
                }
            }
            if (bgColor == Color.BLACK || bgColor == 0xFF121212.toInt() || bgColor == 0xFF141416.toInt()) {
                val c = Canvas(targetBmp)
                val invertMatrix = ColorMatrix(floatArrayOf(
                    -1f,  0f,  0f, 0f, 255f,
                     0f, -1f,  0f, 0f, 255f,
                     0f,  0f, -1f, 0f, 255f,
                     0f,  0f,  0f, 1f,   0f
                ))
                val p = Paint().apply { colorFilter = ColorMatrixColorFilter(invertMatrix) }
                val copy = targetBmp.copy(targetBmp.config, false)
                if (copy != null) {
                    c.drawBitmap(copy, 0f, 0f, p)
                    copy.recycle()
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    override fun getPageBounds(index: Int, targetW: Int, targetH: Int): RectF? {
        if (index < 0 || index >= renderer.pageCount) return null
        return try {
            renderer.openPage(index).use { page ->
                val vw = targetW.toFloat()
                val vh = targetH.toFloat()
                val pw = page.width.toFloat().coerceAtLeast(1f)
                val ph = page.height.toFloat().coerceAtLeast(1f)
                val scale = minOf(vw / pw, vh / ph)
                val dw = pw * scale
                val dh = ph * scale
                val dx = (vw - dw) / 2f
                val dy = (vh - dh) / 2f
                RectF(dx, dy, dx + dw, dy + dh)
            }
        } catch (_: Throwable) {
            RectF(0f, 0f, targetW.toFloat(), targetH.toFloat())
        }
    }

    @Synchronized
    override fun coverBytes(): ByteArray? = try {
        if (renderer.pageCount <= 0) null else {
            val bmp = Bitmap.createBitmap(300, 420, Bitmap.Config.ARGB_8888)
            bmp.eraseColor(Color.WHITE)
            renderer.openPage(0).use { page ->
                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
            val bos = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.PNG, 80, bos)
            bmp.recycle()
            bos.toByteArray()
        }
    } catch (_: Throwable) { null }

    @Synchronized
    override fun close() {
        try { renderer.close() } catch (_: Exception) {}
        try { pfd.close() } catch (_: Exception) {}
    }
}

/**
 * Streaming CBZ Comic / Image Archive Container.
 */
/**
 * Streaming CBZ / Comic / Image Archive Container powered by SubsampledBitmapDecoder & ArchiveStreamManager.
 */
class CbzContainer(path: String, customTitle: String? = null) : BookContainer {
    private val streamer = com.aether.reader.comic.ArchiveStreamManager(null, path)
    override val title: String = customTitle?.takeIf { it.isNotBlank() } ?: File(path).nameWithoutExtension
    override val author: String = "Comic Archive"
    override val isImageBased: Boolean = true
    override val chapters: List<ChapterInfo> = if (streamer.pages.isNotEmpty()) {
        streamer.pages.mapIndexed { i, _ -> ChapterInfo(i, "페이지 ${i + 1}", 1000L) }
    } else {
        listOf(ChapterInfo(0, "이미지 없음", 1L))
    }

    override fun chapterText(index: Int): String = "[Comic Page ${index + 1} / ${streamer.pages.size}]"

    @Synchronized
    override fun renderPageBitmap(index: Int, targetBmp: Bitmap, bgColor: Int): Boolean {
        targetBmp.eraseColor(bgColor)
        return streamer.renderPage(
            pageIndex = index,
            targetBmp = targetBmp,
            reqW = targetBmp.width,
            reqH = targetBmp.height,
            enhanceEink = (bgColor == Color.WHITE || bgColor == 0xFFFBFBF8.toInt())
        )
    }

    override fun getPageBounds(index: Int, targetW: Int, targetH: Int): RectF? =
        RectF(0f, 0f, targetW.toFloat(), targetH.toFloat())

    override fun coverBytes(): ByteArray? = streamer.extractFastCoverBytes(true)

    override fun close() {
        streamer.close()
    }
}
