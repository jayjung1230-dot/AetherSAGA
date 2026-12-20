package com.aether.reader.engine

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.LeadingMarginSpan
import android.text.style.LineBackgroundSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ReplacementSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.text.style.UnderlineSpan
import kotlin.math.max
import kotlin.math.min

/**
 * Marks an inline footnote reference (e.g. `<a href="#fn1">[1]</a>`) inside chapter text
 * so a single tap on the marker opens [InlineFootnoteResolver] immediately.
 */
class FootnoteLinkSpan(val noteId: String) : UnderlineSpan()

/**
 * Ver. 2.9 technical book `<pre><code>` block renderer.
 * Automatically adapts to E-Ink, LCD Light/Sepia, and LCD Dark/OLED Black via text paint luminance.
 */
class CodeBlockSpan : LineBackgroundSpan, LeadingMarginSpan {
    private val bgPaint = Paint().apply { style = Paint.Style.FILL }
    private val barPaint = Paint().apply { style = Paint.Style.FILL }

    private fun isDarkTextPaint(paint: Paint): Boolean {
        val c = paint.color
        val lum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
        return lum > 140.0 // Bright text means dark background (Dark / OLED Black theme)
    }

    override fun drawBackground(
        canvas: Canvas, paint: Paint, left: Int, right: Int,
        top: Int, baseline: Int, bottom: Int,
        text: CharSequence, start: Int, end: Int, lineNumber: Int
    ) {
        val darkTheme = isDarkTextPaint(paint)
        bgPaint.color = if (darkTheme) 0xFF22252D.toInt() else 0xFFEEEDE8.toInt()
        canvas.drawRect(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat(), bgPaint)
    }

    override fun getLeadingMargin(first: Boolean): Int = 22

    override fun drawLeadingMargin(
        c: Canvas, p: Paint, x: Int, dir: Int,
        top: Int, baseline: Int, bottom: Int,
        text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout
    ) {
        val darkTheme = isDarkTextPaint(p)
        barPaint.color = if (darkTheme) 0xFF60A5FA.toInt() else 0xFF333333.toInt()
        val barW = 5f
        val left = if (dir > 0) x.toFloat() else (x - barW)
        c.drawRect(left, top.toFloat(), left + barW, bottom.toFloat(), barPaint)
    }
}

/**
 * Ver. 2.9 editorial `<blockquote>` left vertical bar + indent span.
 * Adapts cleanly to E-Ink and LCD/OLED themes.
 */
class BookQuoteSpan : LeadingMarginSpan {
    private val barPaint = Paint().apply { style = Paint.Style.FILL }

    override fun getLeadingMargin(first: Boolean): Int = 28

    override fun drawLeadingMargin(
        c: Canvas, p: Paint, x: Int, dir: Int,
        top: Int, baseline: Int, bottom: Int,
        text: CharSequence, start: Int, end: Int, first: Boolean, layout: Layout
    ) {
        val tc = p.color
        barPaint.color = Color.argb(165, Color.red(tc), Color.green(tc), Color.blue(tc))
        val barW = 5f
        val padX = 6f
        val left = if (dir > 0) (x + padX) else (x - padX - barW)
        c.drawRect(left, top.toFloat(), left + barW, bottom.toFloat(), barPaint)
    }
}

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
    private const val PUA_NL = '\uE004'
    private const val PUA_SP = '\uE005'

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

    private val PRE_BLOCK_REGEX = Regex("""(?is)<pre\b[^>]*>(.*?)</pre>""")
    private val QUOTE_BLOCK_REGEX = Regex("""(?is)<blockquote\b[^>]*>(.*?)</blockquote>""")

    private fun stripPua(s: String): String =
        s.replace(PUA_START.toString(), "")
            .replace(PUA_SEP.toString(), "")
            .replace(PUA_END.toString(), "")
            .replace(PUA_NL.toString(), "")
            .replace(PUA_SP.toString(), "")

    private fun escapeHtmlForSentinel(s: String): String =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /**
     * Marks `<pre>...</pre>` code blocks and `<blockquote>...</blockquote>` blocks with PUA sentinels
     * so [applyExtractedSpans] can style them cleanly for both E-Ink and LCD/OLED themes.
     * Preserves newlines, indentation, and `<T>` generics across `Html.fromHtml()`.
     */
    fun markCodeAndQuoteBlocks(html: String): String {
        var out = html
        if (out.contains("<pre", ignoreCase = true)) {
            out = PRE_BLOCK_REGEX.replace(out) { m ->
                val raw = stripPua(
                    m.groupValues[1]
                        .replace(Regex("""(?is)</?code\b[^>]*>"""), "")
                        .replace(Regex("""(?is)<br\s*/?>"""), "\n")
                        .replace(Regex("""<[^>]+>"""), "")
                        .replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
                ).replace("\r\n", "\n").replace("\r", "\n").trim('\n')
                if (raw.isBlank()) {
                    ""
                } else {
                    val protected = escapeHtmlForSentinel(raw)
                        .replace("\n", PUA_NL.toString())
                        .replace("\t", "${PUA_SP}${PUA_SP}${PUA_SP}${PUA_SP}")
                        .replace(" ", PUA_SP.toString())
                    "<p>${PUA_START}AETHER_CODE${PUA_SEP}${protected}${PUA_END}</p>"
                }
            }
        }
        if (out.contains("<blockquote", ignoreCase = true)) {
            out = QUOTE_BLOCK_REGEX.replace(out) { m ->
                val inner = stripPua(Containers.safeFromHtml(m.groupValues[1]).toString())
                    .replace(Regex("\\s+"), " ").trim()
                if (inner.isBlank()) "" else "<p>${PUA_START}AETHER_QUOTE${PUA_SEP}${escapeHtmlForSentinel(inner)}${PUA_END}</p>"
            }
        }
        return out
    }

    /** Upgrades table, footnote, code-block, and quote sentinels inside a [SpannableStringBuilder] into real spans. */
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
        // 3. Replace <pre><code> sentinels with shaded monospace CodeBlockSpan (strict ParagraphStyle boundaries)
        val codeRegex = Regex("""\uE001AETHER_CODE\uE002([^\uE003]+)\uE003""")
        val codeMatches = codeRegex.findAll(ssb.toString()).toList().asReversed()
        for (m in codeMatches) {
            val codeText = m.groupValues[1]
                .replace(PUA_NL, '\n')
                .replace(PUA_SP, ' ')
            val s = m.range.first
            val e = m.range.last + 1
            val needLeadNl = (s > 0 && ssb[s - 1] != '\n')
            val needTrailNl = (e < ssb.length && ssb[e] != '\n')
            val replacement = buildString {
                if (needLeadNl) append('\n')
                append(codeText)
                if (needTrailNl) append('\n')
            }
            ssb.replace(s, e, replacement)
            val paraStart = if (needLeadNl) s + 1 else s
            val textEnd = paraStart + codeText.length
            val paraEnd = when {
                needTrailNl -> textEnd + 1
                textEnd < ssb.length && ssb[textEnd] == '\n' -> textEnd + 1
                else -> textEnd
            }
            if (paraStart < paraEnd && paraEnd <= ssb.length) {
                ssb.setSpan(CodeBlockSpan(), paraStart, paraEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(TypefaceSpan("monospace"), paraStart, textEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(RelativeSizeSpan(0.88f), paraStart, textEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        // 4. Replace <blockquote> sentinels with vertical-bar BookQuoteSpan (strict ParagraphStyle boundaries)
        val quoteRegex = Regex("""\uE001AETHER_QUOTE\uE002([^\uE003]+)\uE003""")
        val quoteMatches = quoteRegex.findAll(ssb.toString()).toList().asReversed()
        for (m in quoteMatches) {
            val quoteText = m.groupValues[1]
            val s = m.range.first
            val e = m.range.last + 1
            val needLeadNl = (s > 0 && ssb[s - 1] != '\n')
            val needTrailNl = (e < ssb.length && ssb[e] != '\n')
            val replacement = buildString {
                if (needLeadNl) append('\n')
                append(quoteText)
                if (needTrailNl) append('\n')
            }
            ssb.replace(s, e, replacement)
            val paraStart = if (needLeadNl) s + 1 else s
            val textEnd = paraStart + quoteText.length
            val paraEnd = when {
                needTrailNl -> textEnd + 1
                textEnd < ssb.length && ssb[textEnd] == '\n' -> textEnd + 1
                else -> textEnd
            }
            if (paraStart < paraEnd && paraEnd <= ssb.length) {
                ssb.setSpan(BookQuoteSpan(), paraStart, paraEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(StyleSpan(Typeface.ITALIC), paraStart, textEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }
}
