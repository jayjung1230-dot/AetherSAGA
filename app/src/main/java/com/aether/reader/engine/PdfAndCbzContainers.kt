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
 * Pure-Kotlin 2-page spread pairing engine shared by [CbzContainer] and [PdfContainer].
 * Handles LTR (left-to-right) and RTL (right-to-left Japanese manga) ordering,
 * solo cover page + 1-page shift toggle (`coverSingle xor shiftOne`), and automatic solo display
 * of already-merged wide spread images so 2-page action spreads never get squished.
 */
data class SpreadSlot(
    val leftPage: Int,
    val rightPage: Int = -1,
    val halfPart: Int = 0 // 0=full/pair, 1=left-half split, 2=right-half split
)

object SpreadPairingHelper {
    fun buildDoublePageSlots(
        pageCount: Int,
        isRtl: Boolean,
        coverSingle: Boolean,
        shiftOne: Boolean,
        isWidePage: (Int) -> Boolean = { false }
    ): List<SpreadSlot> {
        if (pageCount <= 0) return emptyList()
        val out = ArrayList<SpreadSlot>(pageCount)
        val firstSolo = coverSingle xor shiftOne
        var i = 0
        while (i < pageCount) {
            if (i == 0 && firstSolo) {
                out += SpreadSlot(leftPage = 0, rightPage = -1)
                i++
                continue
            }
            if (isWidePage(i)) {
                out += SpreadSlot(leftPage = i, rightPage = -1)
                i++
                continue
            }
            if (i + 1 < pageCount && !isWidePage(i + 1)) {
                if (isRtl) {
                    // RTL (Japanese Manga): read right page (i) first, then left page (i+1)
                    out += SpreadSlot(leftPage = i + 1, rightPage = i)
                } else {
                    // LTR (Korean/Western): read left page (i) first, then right page (i+1)
                    out += SpreadSlot(leftPage = i, rightPage = i + 1)
                }
                i += 2
            } else {
                out += SpreadSlot(leftPage = i, rightPage = -1)
                i++
            }
        }
        return out
    }
}

/**
 * Native Android PdfRenderer container for zero-dependency, low-memory PDF viewing.
 * Supports:
 * - FIT_PAGE: standard full page fit
 * - AUTO_CROP: automatic white-margin detection & zoom (25-35% larger text on 6" E-Ink)
 * - HALF_SPLIT: top/bottom half split with 8% seam overlap
 * - TWO_COLUMN: 4-quadrant split (Left-Top -> Left-Bottom -> Right-Top -> Right-Bottom) for 2-column papers
 * - DOUBLE_PAGE: 2-page facing spread (LTR / RTL manga ordering + cover solo / +1p shift)
 * - E-Ink scan contrast booster
 */
class PdfContainer(
    private val pfd: ParcelFileDescriptor,
    override val title: String,
    private val layoutMode: String = "AUTO_CROP",
    private val contrastBoostProvider: () -> Boolean = { false },
    private val sourcePath: String = "",
    private val direction: String = "LTR",
    private val coverSingle: Boolean = true,
    private val spreadShift: Boolean = false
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

    private data class PdfSlice(
        val rawPage: Int,
        val subLabel: String,
        val rx0: Float,
        val ry0: Float,
        val rx1: Float,
        val ry1: Float,
        val secondRawPage: Int = -1 // >= 0 in DOUBLE_PAGE mode: rawPage=LEFT, secondRawPage=RIGHT
    )
    private val inkBoundsCache = android.util.LruCache<Int, RectF>(24)
    private val slices: List<PdfSlice> = buildSlices()

    private fun buildSlices(): List<PdfSlice> {
        val count = renderer.pageCount
        if (count <= 0) return emptyList()
        if (layoutMode == "DOUBLE_PAGE") {
            val isRtl = (direction == "RTL")
            // Fast large-file guard: if >250 pages and none of the first 12 pages are wide spreads,
            // skip per-page openPage() probing on remaining pages to guarantee instant open on E-Ink.
            val checkWide: (Int) -> Boolean = run {
                val probeSingle: (Int) -> Boolean = { idx ->
                    try {
                        renderer.openPage(idx).use { p -> p.height > 0 && p.width > (p.height * 1.15f) }
                    } catch (_: Throwable) { false }
                }
                if (count <= 250) {
                    probeSingle
                } else {
                    val sampleHasWide = (0 until minOf(12, count)).any { probeSingle(it) }
                    if (!sampleHasWide) { _ -> false } else { idx -> idx < 250 && probeSingle(idx) }
                }
            }
            val slots = SpreadPairingHelper.buildDoublePageSlots(
                pageCount = count,
                isRtl = isRtl,
                coverSingle = coverSingle,
                shiftOne = spreadShift,
                isWidePage = checkWide
            )
            return slots.map { s ->
                if (s.rightPage >= 0) {
                    val pMin = minOf(s.leftPage, s.rightPage) + 1
                    val pMax = maxOf(s.leftPage, s.rightPage) + 1
                    val dirTag = if (isRtl) "우→좌" else "좌→우"
                    PdfSlice(s.leftPage, "${pMin}–${pMax}p $dirTag", 0f, 0f, 1f, 1f, secondRawPage = s.rightPage)
                } else {
                    PdfSlice(s.leftPage, "", 0f, 0f, 1f, 1f, secondRawPage = -1)
                }
            }
        }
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
            val label = when {
                s.secondRawPage >= 0 -> "페이지 ${s.subLabel}"
                s.subLabel.isEmpty() -> "페이지 ${s.rawPage + 1}"
                else -> "페이지 ${s.rawPage + 1} (${s.subLabel})"
            }
            ChapterInfo(idx, label, 1000L)
        }
    } else {
        listOf(ChapterInfo(0, "빈 PDF", 1L))
    }

    @Volatile private var extractedPageTexts: List<String>? = null
    @Volatile private var textExtractStarted = false
    private val textExtractLock = Any()

    fun warmTextCacheAsync() {
        if (extractedPageTexts != null || textExtractStarted) return
        synchronized(textExtractLock) {
            if (extractedPageTexts != null || textExtractStarted) return
            textExtractStarted = true
        }
        Thread({
            ensureExtractedTexts()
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
        if (s.secondRawPage >= 0) {
            val firstIdx = if (direction == "RTL") s.secondRawPage else s.rawPage
            val secondIdx = if (direction == "RTL") s.rawPage else s.secondRawPage
            val t1 = list.getOrNull(firstIdx)?.trim().orEmpty()
            val t2 = list.getOrNull(secondIdx)?.trim().orEmpty()
            return listOf(t1, t2).filter { it.isNotEmpty() }.joinToString("\n").takeIf { it.isNotEmpty() }
        }
        return list.getOrNull(s.rawPage)?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun ensureExtractedTexts(): List<String> {
        extractedPageTexts?.let { return it }
        synchronized(textExtractLock) {
            extractedPageTexts?.let { return it }
            val parsed = try {
                if (sourcePath.isNotBlank()) PdfTextExtractor.extractPagesText(File(sourcePath)) else emptyList()
            } catch (_: Throwable) { emptyList() }
            extractedPageTexts = parsed
            return parsed
        }
    }

    override fun chapterText(index: Int): String {
        val s = slices.getOrNull(index) ?: return "[PDF Page ${index + 1}]"
        val texts = ensureExtractedTexts()
        if (s.secondRawPage >= 0) {
            val firstIdx = if (direction == "RTL") s.secondRawPage else s.rawPage
            val secondIdx = if (direction == "RTL") s.rawPage else s.secondRawPage
            val combined = listOf(
                texts.getOrNull(firstIdx)?.trim().orEmpty(),
                texts.getOrNull(secondIdx)?.trim().orEmpty()
            ).filter { it.isNotEmpty() }.joinToString("\n")
            if (combined.isNotEmpty()) return combined
            return "[PDF Pages ${s.subLabel} / $rawPageCount]"
        }
        val realText = texts.getOrNull(s.rawPage)?.trim().orEmpty()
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

    @Volatile private var closed = false

    @Synchronized
    override fun renderPageBitmap(index: Int, targetBmp: Bitmap, bgColor: Int): Boolean {
        if (closed) {
            targetBmp.eraseColor(bgColor)
            return false
        }
        warmTextCacheAsync()
        val slice = slices.getOrNull(index)
        if (slice == null) {
            targetBmp.eraseColor(bgColor)
            return false
        }
        return try {
            if (slice.rawPage !in 0 until renderer.pageCount) {
                targetBmp.eraseColor(bgColor)
                return false
            }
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

            // DOUBLE_PAGE mode: draw rawPage on LEFT half (flush to center spine) and secondRawPage on RIGHT half
            if (slice.secondRawPage in 0 until renderer.pageCount) {
                val vw = targetBmp.width.toFloat()
                val vh = targetBmp.height.toFloat()
                val halfW = vw / 2f
                fun renderHalf(canvasTarget: Bitmap, rawIdx: Int, slotLeft: Float, slotRight: Float, alignRight: Boolean) {
                    renderer.openPage(rawIdx).use { page ->
                        val pw = page.width.toFloat().coerceAtLeast(1f)
                        val ph = page.height.toFloat().coerceAtLeast(1f)
                        val slotW = (slotRight - slotLeft).coerceAtLeast(1f)
                        val scale = minOf(slotW / pw, vh / ph)
                        val dw = pw * scale
                        val dh = ph * scale
                        val dstX = if (alignRight) (slotRight - dw) else slotLeft
                        val dstY = (vh - dh) / 2f
                        val m = Matrix().apply {
                            postScale(scale, scale)
                            postTranslate(dstX, dstY)
                        }
                        val clip = android.graphics.Rect(
                            dstX.toInt().coerceIn(0, canvasTarget.width),
                            dstY.toInt().coerceIn(0, canvasTarget.height),
                            (dstX + dw).toInt().coerceIn(0, canvasTarget.width),
                            (dstY + dh).toInt().coerceIn(0, canvasTarget.height)
                        )
                        page.render(canvasTarget, clip, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                }
                if (targetBmp.config == Bitmap.Config.ARGB_8888 && filterPaint == null) {
                    targetBmp.eraseColor(Color.WHITE)
                    renderHalf(targetBmp, slice.rawPage, 0f, halfW, alignRight = true)
                    renderHalf(targetBmp, slice.secondRawPage, halfW, vw, alignRight = false)
                } else {
                    val tmp = Bitmap.createBitmap(targetBmp.width, targetBmp.height, Bitmap.Config.ARGB_8888)
                    try {
                        tmp.eraseColor(Color.WHITE)
                        renderHalf(tmp, slice.rawPage, 0f, halfW, alignRight = true)
                        renderHalf(tmp, slice.secondRawPage, halfW, vw, alignRight = false)
                        targetBmp.eraseColor(if (isDarkBg) bgColor else Color.WHITE)
                        Canvas(targetBmp).drawBitmap(tmp, 0f, 0f, filterPaint)
                    } finally {
                        if (!tmp.isRecycled) tmp.recycle()
                    }
                }
                return true
            }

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
        if (closed) return null
        val slice = slices.getOrNull(index) ?: return null
        if (slice.secondRawPage >= 0) return RectF(0f, 0f, targetW.toFloat(), targetH.toFloat())
        return try {
            if (slice.rawPage !in 0 until renderer.pageCount) return null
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

    override fun rawPageForChapter(index: Int): Int {
        val s = slices.getOrNull(index) ?: return index.coerceIn(0, (rawPageCount - 1).coerceAtLeast(0))
        return if (s.secondRawPage >= 0) minOf(s.rawPage, s.secondRawPage) else s.rawPage
    }

    override fun chapterForRawPage(rawPage: Int): Int {
        if (slices.isEmpty()) return 0
        val idx = slices.indexOfFirst { it.rawPage == rawPage || it.secondRawPage == rawPage }
        return if (idx >= 0) idx else rawPage.coerceIn(0, slices.size - 1)
    }

    @Synchronized
    override fun close() {
        closed = true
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
    private val contrastBoostProvider: () -> Boolean = { true },
    private val doublePage: Boolean = false,
    private val coverSingle: Boolean = true,
    private val spreadShift: Boolean = false
) : BookContainer {
    private val streamer = com.aether.reader.comic.ArchiveStreamManager(null, path)
    override val title: String = customTitle?.takeIf { it.isNotBlank() } ?: File(path).nameWithoutExtension
    override val author: String = "Comic Archive"
    override val isImageBased: Boolean = true

    private val virtualPages: List<SpreadSlot> = buildVirtualPages()

    private fun buildVirtualPages(): List<SpreadSlot> {
        val n = streamer.pages.size
        if (n <= 0) return emptyList()
        val isRtl = (direction == "RTL")
        if (doublePage) {
            val checkWide: (Int) -> Boolean = run {
                val probeSingle: (Int) -> Boolean = { idx ->
                    val dims = streamer.peekPageDimensions(idx)
                    dims != null && dims.second > 0 && dims.first > (dims.second * 1.15f)
                }
                if (n <= 250) {
                    probeSingle
                } else {
                    val sampleHasWide = (0 until minOf(12, n)).any { probeSingle(it) }
                    if (!sampleHasWide) { _ -> false } else { idx -> idx < 250 && probeSingle(idx) }
                }
            }
            return SpreadPairingHelper.buildDoublePageSlots(
                pageCount = n,
                isRtl = isRtl,
                coverSingle = coverSingle,
                shiftOne = spreadShift,
                isWidePage = checkWide
            )
        }
        val out = ArrayList<SpreadSlot>(n)
        val allowSplit = (splitMode == "AUTO_SPLIT")
        for (i in 0 until n) {
            val dims = if (allowSplit) streamer.peekPageDimensions(i) else null
            val isSpread = dims != null && dims.second > 0 && dims.first > (dims.second * 1.15f)
            if (isSpread) {
                if (isRtl) {
                    out += SpreadSlot(i, -1, 2) // Right half first for Manga RTL
                    out += SpreadSlot(i, -1, 1) // Left half second
                } else {
                    out += SpreadSlot(i, -1, 1) // Left half first for LTR
                    out += SpreadSlot(i, -1, 2) // Right half second
                }
            } else {
                out += SpreadSlot(i, -1, 0)
            }
        }
        return out
    }

    override val chapters: List<ChapterInfo> = if (virtualPages.isNotEmpty()) {
        virtualPages.mapIndexed { idx, slot ->
            val label = if (slot.rightPage >= 0) {
                val pMin = minOf(slot.leftPage, slot.rightPage) + 1
                val pMax = maxOf(slot.leftPage, slot.rightPage) + 1
                val dirTag = if (direction == "RTL") " (우→좌)" else ""
                "페이지 ${pMin}–${pMax}$dirTag"
            } else {
                val suffix = when (slot.halfPart) {
                    1 -> " (좌)"
                    2 -> " (우)"
                    else -> ""
                }
                "페이지 ${slot.leftPage + 1}$suffix"
            }
            ChapterInfo(idx, label, 1000L)
        }
    } else {
        listOf(ChapterInfo(0, "이미지 없음", 1L))
    }

    override fun chapterText(index: Int): String {
        val slot = virtualPages.getOrNull(index) ?: return "[Comic Page ${index + 1}]"
        if (slot.rightPage >= 0) {
            val pMin = minOf(slot.leftPage, slot.rightPage) + 1
            val pMax = maxOf(slot.leftPage, slot.rightPage) + 1
            return "[Comic Pages $pMin-$pMax / ${streamer.pages.size}]"
        }
        val suffix = when (slot.halfPart) { 1 -> " L"; 2 -> " R"; else -> "" }
        return "[Comic Page ${slot.leftPage + 1}$suffix / ${streamer.pages.size}]"
    }

    @Synchronized
    override fun renderPageBitmap(index: Int, targetBmp: Bitmap, bgColor: Int): Boolean {
        targetBmp.eraseColor(bgColor)
        val slot = virtualPages.getOrNull(index) ?: return false
        val isLightBg = (bgColor == Color.WHITE || bgColor == 0xFFFBFBF8.toInt())
        val enhance = contrastBoostProvider() && isLightBg
        if (slot.rightPage >= 0) {
            val vw = targetBmp.width.toFloat()
            val vh = targetBmp.height.toFloat()
            val halfW = vw / 2f
            val okL = streamer.renderPageIntoSlot(slot.leftPage, targetBmp, RectF(0f, 0f, halfW, vh), alignRight = true, enhanceEink = enhance)
            val okR = streamer.renderPageIntoSlot(slot.rightPage, targetBmp, RectF(halfW, 0f, vw, vh), alignRight = false, enhanceEink = enhance)
            return okL || okR
        }
        return streamer.renderPageRegion(
            pageIndex = slot.leftPage,
            halfPart = slot.halfPart,
            targetBmp = targetBmp,
            reqW = targetBmp.width,
            reqH = targetBmp.height,
            enhanceEink = enhance
        )
    }

    override fun getPageBounds(index: Int, targetW: Int, targetH: Int): RectF? =
        RectF(0f, 0f, targetW.toFloat(), targetH.toFloat())

    override fun rawPageForChapter(index: Int): Int {
        val s = virtualPages.getOrNull(index) ?: return index.coerceIn(0, (streamer.pages.size - 1).coerceAtLeast(0))
        return if (s.rightPage >= 0) minOf(s.leftPage, s.rightPage) else s.leftPage
    }

    override fun chapterForRawPage(rawPage: Int): Int {
        if (virtualPages.isEmpty()) return 0
        val idx = virtualPages.indexOfFirst { it.leftPage == rawPage || it.rightPage == rawPage }
        return if (idx >= 0) idx else rawPage.coerceIn(0, virtualPages.size - 1)
    }

    @Synchronized
    override fun coverBytes(): ByteArray? = streamer.extractFastCoverBytes(true)

    @Synchronized
    override fun close() {
        streamer.close()
    }
}
