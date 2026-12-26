package com.aether.reader.features.library

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.LruCache
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.ZipFile

/**
 * Lightweight, low-memory async cover & first-page thumbnail extractor for the in-app Book Picker.
 * Supports EPUB (cover image), PDF (page 0), CBZ/ZIP (first image), and MOBI/AZW3 (via MobiContainer).
 * Uses a single background worker + tiny LruCache (~1.5 MB max) so 2GB RAM E-Ink devices stay smooth.
 */
object PickerCoverThumbnailer {

    private const val TARGET_W = 104
    private const val TARGET_H = 144

    private val supportedExts = setOf("epub", "pdf", "cbz", "zip", "mobi", "azw3", "fb2")
    private val imageExts = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif")

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "aether-picker-thumb").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    private val cache = object : LruCache<String, Bitmap>(48) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    // Track files known to have no cover so we don't re-open them on every re-render
    private val noCoverKeys = java.util.Collections.synchronizedSet(HashSet<String>())

    fun supportsPreview(file: File): Boolean =
        file.isFile && file.extension.lowercase(Locale.ROOT) in supportedExts

    private fun cacheKey(file: File): String = "${file.absolutePath}|${file.lastModified()}"

    fun getCached(file: File): Bitmap? {
        val bmp = cache.get(cacheKey(file))
        return if (bmp != null && !bmp.isRecycled) bmp else null
    }

    fun loadAsync(
        file: File,
        isStillValid: () -> Boolean,
        onLoaded: (Bitmap) -> Unit
    ) {
        if (!supportsPreview(file)) return
        val key = cacheKey(file)
        val cached = cache.get(key)
        if (cached != null && !cached.isRecycled) {
            onLoaded(cached)
            return
        }
        if (noCoverKeys.contains(key)) return

        executor.execute {
            if (!isStillValid()) return@execute
            val bmp = try {
                extractThumbnail(file)
            } catch (_: Throwable) {
                null
            }
            if (bmp != null && !bmp.isRecycled) {
                cache.put(key, bmp)
                if (isStillValid()) {
                    mainHandler.post {
                        if (isStillValid() && !bmp.isRecycled) {
                            onLoaded(bmp)
                        }
                    }
                }
            } else {
                if (noCoverKeys.size > 200) noCoverKeys.clear()
                noCoverKeys.add(key)
            }
        }
    }

    private fun extractThumbnail(file: File): Bitmap? {
        val nameLower = file.name.lowercase(Locale.ROOT)
        if (nameLower.endsWith(".fb2") || nameLower.endsWith(".fb2.zip")) {
            return try {
                val bytes = com.aether.reader.engine.Fb2Container(file.absolutePath).use { it.coverBytes() }
                bytes?.let { decodeSubsampled(it) }
            } catch (_: Throwable) { null }
        }
        return when (file.extension.lowercase(Locale.ROOT)) {
            "epub" -> extractEpubCover(file)
            "pdf" -> extractPdfFirstPage(file)
            "cbz", "zip" -> extractArchiveFirstImage(file)
            "mobi", "azw3" -> extractMobiCover(file)
            else -> null
        }
    }

    private fun decodeSubsampled(bytes: ByteArray): Bitmap? {
        if (bytes.isEmpty()) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null

        var sample = 1
        while (opts.outWidth / (sample * 2) >= TARGET_W && opts.outHeight / (sample * 2) >= TARGET_H) {
            sample *= 2
        }
        val decOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decOpts) ?: return null
        return scaleDownIfNeeded(raw)
    }

    private fun scaleDownIfNeeded(src: Bitmap): Bitmap {
        if (src.width <= TARGET_W * 2 && src.height <= TARGET_H * 2) return src
        val ratio = minOf(TARGET_W.toFloat() / src.width, TARGET_H.toFloat() / src.height)
        val nw = (src.width * ratio).toInt().coerceAtLeast(1)
        val nh = (src.height * ratio).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(src, nw, nh, true)
        if (scaled !== src && !src.isRecycled) src.recycle()
        return scaled
    }

    private fun extractEpubCover(file: File): Bitmap? {
        ZipFile(file).use { zip ->
            val entries = zip.entries().toList().filter { !it.isDirectory }
            val imageEntries = entries.filter { e ->
                val lower = e.name.lowercase(Locale.ROOT)
                !lower.startsWith("__macosx/") &&
                    imageExts.any { ext -> lower.endsWith(".$ext") }
            }
            if (imageEntries.isEmpty()) return null

            // 1. Try OPF metadata cover hint quickly
            val opfEntry = entries.firstOrNull { it.name.lowercase(Locale.ROOT).endsWith(".opf") }
            if (opfEntry != null) {
                val opfText = try {
                    zip.getInputStream(opfEntry).bufferedReader(Charsets.UTF_8).use { it.readText().take(32_768) }
                } catch (_: Throwable) { "" }

                val opfDir = opfEntry.name.substringBeforeLast('/', "")
                val coverHref = findCoverHrefInOpf(opfText)
                if (!coverHref.isNullOrBlank()) {
                    val decodedHref = try { java.net.URLDecoder.decode(coverHref, "UTF-8") } catch (_: Throwable) { coverHref }
                    val candidatePath = if (opfDir.isNotEmpty()) "$opfDir/$decodedHref" else decodedHref
                    val matched = imageEntries.firstOrNull {
                        it.name.equals(candidatePath, ignoreCase = true) ||
                            it.name.endsWith("/$decodedHref", ignoreCase = true) ||
                            it.name.equals(decodedHref, ignoreCase = true)
                    }
                    if (matched != null) {
                        val bytes = readCapped(zip, matched)
                        decodeSubsampled(bytes)?.let { return it }
                    }
                }
            }

            // 2. Fallback: entry whose name contains "cover"
            val namedCover = imageEntries.firstOrNull {
                it.name.substringAfterLast('/').lowercase(Locale.ROOT).contains("cover")
            } ?: imageEntries.firstOrNull()

            if (namedCover != null) {
                return decodeSubsampled(readCapped(zip, namedCover))
            }
        }
        return null
    }

    private fun findCoverHrefInOpf(opf: String): String? {
        if (opf.isEmpty()) return null
        // EPUB 3: properties="cover-image"
        val epub3 = Regex("""<item\b[^>]*properties\s*=\s*["'][^"']*cover-image[^"']*["'][^>]*>""", RegexOption.IGNORE_CASE).find(opf)
        if (epub3 != null) {
            Regex("""href\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(epub3.value)?.groupValues?.get(1)?.let { return it }
        }
        // EPUB 2: <meta name="cover" content="cover-id"/>
        val metaMatch = Regex("""<meta\b[^>]*name\s*=\s*["']cover["'][^>]*content\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(opf)
            ?: Regex("""<meta\b[^>]*content\s*=\s*["']([^"']+)["'][^>]*name\s*=\s*["']cover["']""", RegexOption.IGNORE_CASE).find(opf)
        val coverId = metaMatch?.groupValues?.get(1)?.trim()
        if (!coverId.isNullOrEmpty()) {
            val escaped = Regex.escape(coverId)
            val itemTag = Regex("""<item\b[^>]*id\s*=\s*["']$escaped["'][^>]*>""", RegexOption.IGNORE_CASE).find(opf)
            if (itemTag != null) {
                Regex("""href\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(itemTag.value)?.groupValues?.get(1)?.let { return it }
            }
        }
        return null
    }

    private fun extractPdfFirstPage(file: File): Bitmap? {
        val pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        try {
            PdfRenderer(pfd).use { renderer ->
                if (renderer.pageCount <= 0) return null
                renderer.openPage(0).use { page ->
                    val pw = page.width.coerceAtLeast(1)
                    val ph = page.height.coerceAtLeast(1)
                    val scale = minOf(TARGET_W.toFloat() / pw, TARGET_H.toFloat() / ph)
                    val bw = (pw * scale).toInt().coerceIn(24, TARGET_W)
                    val bh = (ph * scale).toInt().coerceIn(24, TARGET_H)
                    val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    canvas.drawColor(Color.WHITE)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return bmp
                }
            }
        } finally {
            try { pfd.close() } catch (_: Throwable) {}
        }
    }

    private fun naturalCompare(a: String, b: String): Int {
        var ia = 0
        var ib = 0
        val la = a.length
        val lb = b.length
        while (ia < la && ib < lb) {
            val ca = a[ia]
            val cb = b[ib]
            if (ca.isDigit() && cb.isDigit()) {
                var na = 0L
                while (ia < la && a[ia].isDigit()) { na = na * 10 + (a[ia++] - '0') }
                var nb = 0L
                while (ib < lb && b[ib].isDigit()) { nb = nb * 10 + (b[ib++] - '0') }
                if (na != nb) return na.compareTo(nb)
            } else {
                val diff = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (diff != 0) return diff
                ia++
                ib++
            }
        }
        return la - lb
    }

    private fun extractArchiveFirstImage(file: File): Bitmap? {
        ZipFile(file).use { zip ->
            val firstImg = zip.entries().toList()
                .filter { e ->
                    !e.isDirectory &&
                        !e.name.lowercase(Locale.ROOT).startsWith("__macosx/") &&
                        imageExts.any { ext -> e.name.lowercase(Locale.ROOT).endsWith(".$ext") }
                }
                .minWithOrNull { a, b -> naturalCompare(a.name, b.name) }
                ?: return null
            return decodeSubsampled(readCapped(zip, firstImg))
        }
    }

    private fun extractMobiCover(file: File): Bitmap? {
        return try {
            com.aether.reader.engine.MobiContainer(file.absolutePath).use { c ->
                val bytes = c.coverBytes() ?: return null
                decodeSubsampled(bytes)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readCapped(zip: ZipFile, entry: java.util.zip.ZipEntry, maxBytes: Int = 4 * 1024 * 1024): ByteArray {
        return zip.getInputStream(entry).use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) break
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }
}
