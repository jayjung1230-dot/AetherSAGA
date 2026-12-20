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
 * Supports:
 * - FIT_PAGE: standard full page fit
 * - AUTO_CROP: automatic white-margin detection & zoom (25-35% larger text on 6" E-Ink)
 * - HALF_SPLIT: top/bottom half split with 8% seam overlap
 * - TWO_COLUMN: 4-quadrant split (Left-Top -> Left-Bottom -> Right-Top -> Right-Bottom) for 2-column papers
 * - E-Ink scan contrast booster
 */
class PdfContainer(
    private val pfd: ParcelFileDescriptor,
    override val title: String,
    private val layoutMode: String = "AUTO_CROP",
    private val contrastBoostProvider: () -> Boolean = { false },
    private val sourcePath: String = ""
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

    private data class PdfSlice(val rawPage: Int, val subLabel: String, val rx0: Float, val ry0: Float, val rx1: Float, val ry1: Float)
    private val inkBoundsCache = android.util.LruCache<Int, RectF>(24)
    private val slices: List<PdfSlice> = buildSlices()

    private fun buildSlices(): List<PdfSlice> {
        val count = renderer.pageCount
        if (count <= 0) return emptyList()
        val out = ArrayList<PdfSlice>(count * 2)
        for (p in 0 until count) {
            when (layoutMode) {
                "HALF_SPLIT" -> {
                    out += PdfSlice(p, "상", 0f, 0f, 1f, 0.54f)
                    out += PdfSlice(p, "하", 0f, 0.46f, 1f, 1f)
                }
                "TWO_COLUMN" -> {
                    out += PdfSlice(p, "좌상", 0f, 0f, 0.52f, 0.54f)
                    out += PdfSlice(p, "좌하", 0f, 0.46f, 0.52f, 1f)
                    out += PdfSlice(p, "우상", 0.48f, 0f, 1f, 0.54f)
                    out += PdfSlice(p, "우하", 0.48f, 0.46f, 1f, 1f)
                }
                else -> {
                    out += PdfSlice(p, "", 0f, 0f, 1f, 1f)
                }
            }
        }
        return out
    }

    override val author: String = "PDF Document"
    private val rawPageCount: Int = renderer.pageCount
    override val isImageBased: Boolean = true
    override val chapters: List<ChapterInfo> = if (slices.isNotEmpty()) {
        slices.mapIndexed { idx, s ->
            val label = if (s.subLabel.isEmpty()) "페이지 ${s.rawPage + 1}" else "페이지 ${s.rawPage + 1} (${s.subLabel})"
            ChapterInfo(idx, label, 1000L)
        }
    } else {
        listOf(ChapterInfo(0, "빈 PDF", 1L))
    }

    @Volatile private var extractedPageTexts: List<String>? = null
    @Volatile private var textExtractStarted = false

    fun warmTextCacheAsync() {
        if (extractedPageTexts != null || textExtractStarted) return
        textExtractStarted = true
        Thread({
            try {
                extractedPageTexts = if (sourcePath.isNotBlank()) PdfTextExtractor.extractPagesText(File(sourcePath)) else emptyList()
            } catch (_: Throwable) {
                extractedPageTexts = emptyList()
            }
        }, "aether-pdf-text").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
            start()
        }
    }

    fun cachedPageTextOrNull(index: Int): String? {
        val s = slices.getOrNull(index) ?: return null
        val list = extractedPageTexts
        if (list == null) {
            warmTextCacheAsync()
            return null
        }
        return list.getOrNull(s.rawPage)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun ensureExtractedTexts(): List<String> {
        extractedPageTexts?.let { return it }
        val parsed = try {
            if (sourcePath.isNotBlank()) PdfTextExtractor.extractPagesText(File(sourcePath)) else emptyList()
        } catch (_: Throwable) { emptyList() }
        extractedPageTexts = parsed
        return parsed
    }

    override fun chapterText(index: Int): String {
        val s = slices.getOrNull(index) ?: return "[PDF Page ${index + 1}]"
        val realText = ensureExtractedTexts().getOrNull(s.rawPage)?.trim().orEmpty()
        if (realText.isNotEmpty()) return realText
        return if (s.subLabel.isEmpty()) "[PDF Page ${s.rawPage + 1} / $rawPageCount]"
        else "[PDF Page ${s.rawPage + 1} (${s.subLabel}) / $rawPageCount]"
    }

    /** Detects normalized (0..1) ink bounding box on a low-res 240px probe bitmap (~3ms, cached). */
    private fun detectInkBounds(rawPageIdx: Int, page: PdfRenderer.Page): RectF {
        inkBoundsCache.get(rawPageIdx)?.let { return it }
        val pw = page.width.coerceAtLeast(1)
        val ph = page.height.coerceAtLeast(1)
        val probeW = 240
        val probeH = (probeW * (ph.toFloat() / pw.toFloat())).toInt().coerceIn(80, 480)
        val probe = Bitmap.createBitmap(probeW, probeH, Bitmap.Config.ARGB_8888)
        return try {
            probe.eraseColor(Color.WHITE)
            page.render(probe, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val pixels = IntArray(probeW * probeH)
            probe.getPixels(pixels, 0, probeW, 0, 0, probeW, probeH)
            var minX = probeW; var minY = probeH; var maxX = -1; var maxY = -1
            for (y in 0 until probeH) {
                val rowOff = y * probeW
                for (x in 0 until probeW) {
                    val c = pixels[rowOff + x]
                    val lum = (Color.red(c) * 299 + Color.green(c) * 587 + Color.blue(c) * 114) / 1000
                    if (lum < 238) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            val result = if (maxX > minX && maxY > minY) {
                val padX = 0.025f
                val padY = 0.025f
                val l = (minX.toFloat() / probeW - padX).coerceIn(0f, 0.45f)
                val t = (minY.toFloat() / probeH - padY).coerceIn(0f, 0.45f)
                val r = ((maxX + 1).toFloat() / probeW + padX).coerceIn(0.55f, 1f)
                val b = ((maxY + 1).toFloat() / probeH + padY).coerceIn(0.55f, 1f)
                if (r - l >= 0.35f && b - t >= 0.35f) RectF(l, t, r, b) else RectF(0f, 0f, 1f, 1f)
            } else {
                RectF(0f, 0f, 1f, 1f)
            }
            inkBoundsCache.put(rawPageIdx, result)
            result
        } catch (_: Throwable) {
            RectF(0f, 0f, 1f, 1f)
        } finally {
            if (!probe.isRecycled) probe.recycle()
        }
    }

    private fun computeSourceRegion(slice: PdfSlice, page: PdfRenderer.Page): RectF {
        val pw = page.width.toFloat().coerceAtLeast(1f)
        val ph = page.height.toFloat().coerceAtLeast(1f)
        val base = if (layoutMode == "FIT_PAGE") RectF(0f, 0f, 1f, 1f) else detectInkBounds(slice.rawPage, page)
        val bw = base.width()
        val bh = base.height()
        val sx0 = (base.left + bw * slice.rx0) * pw
        val sy0 = (base.top + bh * slice.ry0) * ph
        val sx1 = (base.left + bw * slice.rx1) * pw
        val sy1 = (base.top + bh * slice.ry1) * ph
        return RectF(sx0, sy0, sx1.coerceAtLeast(sx0 + 1f), sy1.coerceAtLeast(sy0 + 1f))
    }

    @Synchronized
    override fun renderPageBitmap(index: Int, targetBmp: Bitmap, bgColor: Int): Boolean {
        warmTextCacheAsync()
        val slice = slices.getOrNull(index)
        if (slice == null || slice.rawPage !in 0 until renderer.pageCount) {
            targetBmp.eraseColor(bgColor)
            return false
        }
        return try {
            targetBmp.eraseColor(Color.WHITE)
            renderer.openPage(slice.rawPage).use { page ->
                val vw = targetBmp.width.toFloat()
                val vh = targetBmp.height.toFloat()
                val src = computeSourceRegion(slice, page)
                val sw = src.width().coerceAtLeast(1f)
                val sh = src.height().coerceAtLeast(1f)
                val scale = minOf(vw / sw, vh / sh)
                val dw = sw * scale
                val dh = sh * scale
                val dstX = (vw - dw) / 2f
                val dstY = (vh - dh) / 2f
                val dx = dstX - src.left * scale
                val dy = dstY - src.top * scale
                val matrix = Matrix().apply {
                    postScale(scale, scale)
                    postTranslate(dx, dy)
                }
                val destClip = android.graphics.Rect(
                    dstX.toInt().coerceIn(0, targetBmp.width),
                    dstY.toInt().coerceIn(0, targetBmp.height),
                    (dstX + dw).toInt().coerceIn(0, targetBmp.width),
                    (dstY + dh).toInt().coerceIn(0, targetBmp.height)
                )
                val isDarkBg = (bgColor == Color.BLACK || bgColor == 0xFF121212.toInt() || bgColor == 0xFF141416.toInt())
                val contrastBoost = contrastBoostProvider()
                val filterPaint = if (contrastBoost || isDarkBg) {
                    val cm = ColorMatrix()
                    if (contrastBoost) {
                        val c = 1.38f
                        val t = -48f
                        cm.postConcat(ColorMatrix(floatArrayOf(
                            c, 0f, 0f, 0f, t,
                            0f, c, 0f, 0f, t,
                            0f, 0f, c, 0f, t,
                            0f, 0f, 0f, 1f, 0f
                        )))
                    }
                    if (isDarkBg) {
                        cm.postConcat(ColorMatrix(floatArrayOf(
                            -1f,  0f,  0f, 0f, 255f,
                             0f, -1f,  0f, 0f, 255f,
                             0f,  0f, -1f, 0f, 255f,
                             0f,  0f,  0f, 1f,   0f
                        )))
                    }
                    Paint().apply { colorFilter = ColorMatrixColorFilter(cm) }
                } else null

                if (targetBmp.config == Bitmap.Config.ARGB_8888 && filterPaint == null) {
                    page.render(targetBmp, destClip, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                } else {
                    val tmp = Bitmap.createBitmap(targetBmp.width, targetBmp.height, Bitmap.Config.ARGB_8888)
                    try {
                        tmp.eraseColor(Color.WHITE)
                        page.render(tmp, destClip, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        targetBmp.eraseColor(if (isDarkBg) bgColor else Color.WHITE)
                        Canvas(targetBmp).drawBitmap(tmp, 0f, 0f, filterPaint)
                    } finally {
                        if (!tmp.isRecycled) tmp.recycle()
                    }
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    @Synchronized
    override fun getPageBounds(index: Int, targetW: Int, targetH: Int): RectF? {
        val slice = slices.getOrNull(index) ?: return null
        if (slice.rawPage !in 0 until renderer.pageCount) return null
        return try {
            renderer.openPage(slice.rawPage).use { page ->
                val vw = targetW.toFloat()
                val vh = targetH.toFloat()
                val src = computeSourceRegion(slice, page)
                val sw = src.width().coerceAtLeast(1f)
                val sh = src.height().coerceAtLeast(1f)
                val scale = minOf(vw / sw, vh / sh)
                val dw = sw * scale
                val dh = sh * scale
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
        try { inkBoundsCache.evictAll() } catch (_: Throwable) {}
        try { renderer.close() } catch (_: Exception) {}
        try { pfd.close() } catch (_: Exception) {}
    }
}

/**
 * Streaming CBZ / Comic / Image Archive Container powered by SubsampledBitmapDecoder,
 * ArchiveStreamManager, and BitmapRegionDecoder for automatic double-page spread splitting.
 */
class CbzContainer(
    path: String,
    customTitle: String? = null,
    private val splitMode: String = "AUTO_SPLIT",
    private val direction: String = "LTR",
    private val contrastBoostProvider: () -> Boolean = { true }
) : BookContainer {
    private val streamer = com.aether.reader.comic.ArchiveStreamManager(null, path)
    override val title: String = customTitle?.takeIf { it.isNotBlank() } ?: File(path).nameWithoutExtension
    override val author: String = "Comic Archive"
    override val isImageBased: Boolean = true

    // Virtual page table: Pair(rawPageIndex, halfPart: 0=full, 1=left, 2=right)
    private val virtualPages: List<Pair<Int, Int>> = buildVirtualPages()

    private fun buildVirtualPages(): List<Pair<Int, Int>> {
        val n = streamer.pages.size
        if (n <= 0) return emptyList()
        val out = ArrayList<Pair<Int, Int>>(n)
        val allowSplit = (splitMode == "AUTO_SPLIT")
        val isRtl = (direction == "RTL")
        for (i in 0 until n) {
            val dims = if (allowSplit) streamer.peekPageDimensions(i) else null
            val isSpread = dims != null && dims.second > 0 && dims.first > (dims.second * 1.15f)
            if (isSpread) {
                if (isRtl) {
                    out += i to 2 // Right half first for Manga RTL
                    out += i to 1 // Left half second
                } else {
                    out += i to 1 // Left half first for LTR
                    out += i to 2 // Right half second
                }
            } else {
                out += i to 0
            }
        }
        return out
    }

    override val chapters: List<ChapterInfo> = if (virtualPages.isNotEmpty()) {
        virtualPages.mapIndexed { idx, (rawIdx, part) ->
            val suffix = when (part) {
                1 -> " (좌)"
                2 -> " (우)"
                else -> ""
            }
            ChapterInfo(idx, "페이지 ${rawIdx + 1}$suffix", 1000L)
        }
    } else {
        listOf(ChapterInfo(0, "이미지 없음", 1L))
    }

    override fun chapterText(index: Int): String {
        val (rawIdx, part) = virtualPages.getOrNull(index) ?: return "[Comic Page ${index + 1}]"
        val suffix = when (part) { 1 -> " L"; 2 -> " R"; else -> "" }
        return "[Comic Page ${rawIdx + 1}$suffix / ${streamer.pages.size}]"
    }

    @Synchronized
    override fun renderPageBitmap(index: Int, targetBmp: Bitmap, bgColor: Int): Boolean {
        targetBmp.eraseColor(bgColor)
        val (rawIdx, part) = virtualPages.getOrNull(index) ?: return false
        val isLightBg = (bgColor == Color.WHITE || bgColor == 0xFFFBFBF8.toInt())
        return streamer.renderPageRegion(
            pageIndex = rawIdx,
            halfPart = part,
            targetBmp = targetBmp,
            reqW = targetBmp.width,
            reqH = targetBmp.height,
            enhanceEink = contrastBoostProvider() && isLightBg
        )
    }

    override fun getPageBounds(index: Int, targetW: Int, targetH: Int): RectF? =
        RectF(0f, 0f, targetW.toFloat(), targetH.toFloat())

    @Synchronized
    override fun coverBytes(): ByteArray? = streamer.extractFastCoverBytes(true)

    @Synchronized
    override fun close() {
        streamer.close()
    }
}
