package com.aether.reader.engine

import android.graphics.Canvas
import android.graphics.Paint
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ReplacementSpan
import android.text.style.UnderlineSpan
import kotlin.math.max
import kotlin.math.min

/**
 * Marks an inline footnote reference (e.g. `<a href="#fn1">[1]</a>`) inside chapter text
 * so a single tap on the marker opens [InlineFootnoteResolver] immediately.
 */
class FootnoteLinkSpan(val noteId: String) : UnderlineSpan()

/**
 * Lightweight zero-dependency Canvas table renderer for HTML `<table>` elements in EPUB/HTML.
 * Renders crisp 1px E-Ink-friendly borders, proportional column widths, and wrapped cell text.
 */
class BookTableSpan(
    val rows: List<List<String>>,
    val hasHeaderRow: Boolean = true
) : ReplacementSpan() {
    var colWidthPx: Int = 600
        private set
    private var measuredHeightPx: Int = 60
    val totalHeightPx: Int get() = measuredHeightPx
    private var colWidths: IntArray = IntArray(0)
    private var rowHeights: IntArray = IntArray(0)
    private var cachedLayouts: List<List<StaticLayout>> = emptyList()
    private var lastTextSize: Float = -1f

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f
    }
    private val headerBgPaint = Paint().apply {
        style = Paint.Style.FILL
    }

    fun configureViewport(colW: Int, paint: Paint? = null) {
        val targetW = colW.coerceAtLeast(120)
        if (targetW != colWidthPx) {
            colWidthPx = targetW
            lastTextSize = -1f
        }
        if (paint != null) {
            ensureMeasured(paint)
        }
    }

    private fun ensureMeasured(paint: Paint) {
        val ts = paint.textSize
        if (lastTextSize == ts && cachedLayouts.isNotEmpty()) return
        lastTextSize = ts

        val colCount = rows.maxOfOrNull { it.size }?.coerceIn(1, 8) ?: 1
        val cellPadH = max(6, (ts * 0.35f).toInt())
        val cellPadV = max(5, (ts * 0.3f).toInt())

        // Proportional column width weighting based on max character length per column
        val weights = FloatArray(colCount) { 1f }
        for (r in rows) {
            for (c in 0 until min(colCount, r.size)) {
                val len = r[c].length.coerceIn(2, 28).toFloat()
                if (len > weights[c]) weights[c] = len
            }
        }
        val weightSum = weights.sum().coerceAtLeast(1f)
        val minColW = (colWidthPx / colCount).coerceIn(16, 36)
        val widths = IntArray(colCount)
        var usedW = 0
        for (c in 0 until colCount) {
            val remainingCols = colCount - 1 - c
            val maxAllowed = (colWidthPx - usedW - remainingCols * minColW).coerceAtLeast(minColW)
            val w = if (c == colCount - 1) {
                (colWidthPx - usedW).coerceAtLeast(16)
            } else {
                ((colWidthPx * (weights[c] / weightSum)).toInt()).coerceIn(minColW, maxAllowed)
            }
            widths[c] = w
            usedW += w
        }
        colWidths = widths

        val cellPaint = TextPaint(paint).apply {
            textSize = (ts * 0.86f).coerceAtLeast(14f)
        }
        val headerPaint = TextPaint(cellPaint).apply {
            isFakeBoldText = true
        }

        val allLayouts = ArrayList<List<StaticLayout>>(rows.size)
        val heights = IntArray(rows.size)
        var totalH = 0
        for (rIdx in rows.indices) {
            val row = rows[rIdx]
            val p = if (hasHeaderRow && rIdx == 0) headerPaint else cellPaint
            val rowLayouts = ArrayList<StaticLayout>(colCount)
            var maxRowH = (cellPaint.textSize * 1.3f).toInt() + cellPadV * 2
            for (c in 0 until colCount) {
                val cellText = row.getOrNull(c) ?: ""
                val innerW = (widths[c] - cellPadH * 2).coerceAtLeast(20)
                val sl = StaticLayout.Builder.obtain(cellText, 0, cellText.length, p, innerW)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(0f, 1.15f)
                    .setIncludePad(false)
                    .build()
                rowLayouts.add(sl)
                val needed = sl.height + cellPadV * 2
                if (needed > maxRowH) maxRowH = needed
            }
            allLayouts.add(rowLayouts)
            heights[rIdx] = maxRowH
            totalH += maxRowH
        }
        cachedLayouts = allLayouts
        rowHeights = heights
        measuredHeightPx = totalH.coerceAtLeast(40)
    }

    override fun getSize(
        paint: Paint,
        text: CharSequence?,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?
    ): Int {
        ensureMeasured(paint)
        if (fm != null) {
            val padV = 10
            fm.ascent = -(measuredHeightPx + padV)
            fm.top = -(measuredHeightPx + padV)
            fm.descent = padV
            fm.bottom = padV
        }
        return colWidthPx
    }

    override fun draw(
        canvas: Canvas,
        text: CharSequence?,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint
    ) {
        ensureMeasured(paint)
        if (cachedLayouts.isEmpty()) return

        val fg = paint.color
        val alpha = 0x55
        borderPaint.color = (fg and 0x00FFFFFF) or (alpha shl 24)
        headerBgPaint.color = (fg and 0x00FFFFFF) or (0x16 shl 24)

        val ts = paint.textSize
        val cellPadH = max(6, (ts * 0.35f).toInt())
        val cellPadV = max(5, (ts * 0.3f).toInt())

        var curY = top + 6f
        val tableRight = x + colWidthPx.toFloat()

        for (rIdx in cachedLayouts.indices) {
            val rh = rowHeights[rIdx].toFloat()
            if (hasHeaderRow && rIdx == 0) {
                canvas.drawRect(x, curY, tableRight, curY + rh, headerBgPaint)
            }
            var curX = x
            val rowLayouts = cachedLayouts[rIdx]
            for (cIdx in rowLayouts.indices) {
                val cw = colWidths[cIdx].toFloat()
                canvas.drawRect(curX, curY, curX + cw, curY + rh, borderPaint)
                val sl = rowLayouts[cIdx]
                sl.paint.color = fg
                canvas.save()
                canvas.translate(curX + cellPadH, curY + cellPadV)
                sl.draw(canvas)
                canvas.restore()
                curX += cw
            }
            curY += rh
        }
    }
}

/**
 * Shared HTML table & inline footnote extraction helper for EPUB and HTML containers.
 */
object EpubBlockHelper {
    // Match innermost tables first (no nested <table inside body)
    private val INNERMOST_TABLE_REGEX = Regex("(?is)<table\\b[^>]*>((?:(?!<table\\b).)*?)</table>")
    private val TR_REGEX = Regex("(?is)<tr\\b[^>]*>(.*?)</tr>")
    private val CELL_REGEX = Regex("(?is)<(th|td)\\b[^>]*>(.*?)</\\1>")
    private val NOTEREF_REGEX = Regex("(?is)<a\\b[^>]*href=[\"'][^\"']*#([^\"']+)[\"'][^>]*>(.*?)</a>")

    private const val PUA_START = '\uE001'
    private const val PUA_SEP = '\uE002'
    private const val PUA_END = '\uE003'

    const val TABLE_SENTINEL_PREFIX = "\uE001AETHER_TBL_"
    const val TABLE_SENTINEL_SUFFIX = "\uE003"

    /** Replaces `<table>...</table>` with sentinel tokens and returns parsed [BookTableSpan]s (chunked <= 8 rows so tall tables never clip). */
    fun extractTables(html: String): Pair<String, List<BookTableSpan>> {
        if (!html.contains("<table", ignoreCase = true)) return html to emptyList()
        val spans = ArrayList<BookTableSpan>()
        var current = html
        var guard = 0
        while (current.contains("<table", ignoreCase = true) && guard < 12) {
            guard++
            var changed = false
            current = INNERMOST_TABLE_REGEX.replace(current) { match ->
                changed = true
                val body = match.groupValues[1]
                val rows = ArrayList<List<String>>()
                var hasHeader = false
                TR_REGEX.findAll(body).forEachIndexed { rIdx, trMatch ->
                    val cells = ArrayList<String>()
                    CELL_REGEX.findAll(trMatch.groupValues[1]).forEach { cellMatch ->
                        if (rIdx == 0 && cellMatch.groupValues[1].equals("th", ignoreCase = true)) {
                            hasHeader = true
                        }
                        val txt = Containers.safeFromHtml(cellMatch.groupValues[2]).toString()
                            .replace(Regex("\\s+"), " ").trim()
                        cells.add(txt)
                    }
                    if (cells.isNotEmpty()) rows.add(cells)
                }
                if (rows.isEmpty()) {
                    ""
                } else {
                    val tokens = StringBuilder()
                    val headerRow = if (hasHeader && rows.size > 1) rows.first() else null
                    val dataRows = if (headerRow != null) rows.drop(1) else rows
                    val chunkSize = 7
                    var i = 0
                    while (i < dataRows.size || (i == 0 && headerRow != null)) {
                        val chunk = ArrayList<List<String>>()
                        if (headerRow != null) chunk.add(headerRow)
                        if (i < dataRows.size) {
                            chunk.addAll(dataRows.subList(i, min(dataRows.size, i + chunkSize)))
                        }
                        val idx = spans.size
                        spans.add(BookTableSpan(chunk, hasHeader))
                        tokens.append("<p>$TABLE_SENTINEL_PREFIX$idx$TABLE_SENTINEL_SUFFIX</p>")
                        i += chunkSize
                        if (dataRows.isEmpty()) break
                    }
                    tokens.toString()
                }
            }
            if (!changed) break
        }
        return current to spans
    }

    /** Replaces inline `#fn`/`#note` anchor links with PUA sentinel tokens so labels like `[1]` never break regex. */
    fun markFootnoteLinks(html: String, knownNoteIds: Set<String>): String {
        if (knownNoteIds.isEmpty() || !html.contains("<a", ignoreCase = true)) return html
        return NOTEREF_REGEX.replace(html) { m ->
            val targetId = m.groupValues[1].trim()
                .replace(PUA_START.toString(), "").replace(PUA_SEP.toString(), "").replace(PUA_END.toString(), "")
            if (targetId.isNotEmpty() && (targetId in knownNoteIds || targetId.contains("fn", true) || targetId.contains("note", true))) {
                val label = Containers.safeFromHtml(m.groupValues[2]).toString().trim()
                    .replace(PUA_START.toString(), "").replace(PUA_SEP.toString(), "").replace(PUA_END.toString(), "")
                    .ifBlank { "[*]" }
                "${PUA_START}AETHER_FN${PUA_SEP}${targetId}${PUA_SEP}${label}${PUA_END}"
            } else {
                m.value
            }
        }
    }

    /** Upgrades table and footnote sentinels inside a [SpannableStringBuilder] into real spans. */
    fun applyExtractedSpans(ssb: SpannableStringBuilder, tables: List<BookTableSpan>) {
        // 1. Replace table sentinels with dedicated-line BookTableSpan
        if (tables.isNotEmpty()) {
            val tokenRegex = Regex("""\uE001AETHER_TBL_(\d+)\uE003""")
            val matches = tokenRegex.findAll(ssb.toString()).toList().asReversed()
            for (m in matches) {
                val idx = m.groupValues[1].toIntOrNull() ?: continue
                val span = tables.getOrNull(idx) ?: continue
                val s = m.range.first
                val e = m.range.last + 1
                ssb.replace(s, e, "\n\uFFFC\n")
                ssb.setSpan(span, s + 1, s + 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        // 2. Replace footnote sentinels with tappable FootnoteLinkSpan
        val fnRegex = Regex("""\uE001AETHER_FN\uE002([^\uE002\uE003]+)\uE002([^\uE003]*)\uE003""")
        val fnMatches = fnRegex.findAll(ssb.toString()).toList().asReversed()
        for (m in fnMatches) {
            val noteId = m.groupValues[1]
            val label = m.groupValues[2].ifBlank { "[*]" }
            val s = m.range.first
            val e = m.range.last + 1
            ssb.replace(s, e, label)
            ssb.setSpan(FootnoteLinkSpan(noteId), s, s + label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}
