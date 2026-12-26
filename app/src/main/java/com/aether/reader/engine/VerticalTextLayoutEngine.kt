package com.aether.reader.engine

import android.graphics.Canvas
import android.graphics.Paint
import android.text.TextPaint

/**
 * Pure-Canvas Vertical Text (縦書き / 縱排) pagination & rendering engine for Japanese,
 * Traditional Chinese, and vertical Korean books.
 *
 * Completely isolated from horizontal StaticLayout so horizontal reading has 0% regression risk.
 * Columns flow top-to-bottom and advance right-to-left (rightmost column first).
 */
object VerticalTextLayoutEngine {

    data class GlyphCell(
        val charOffset: Int,
        val text: String,
        val col: Int,
        val y: Float,
        val advance: Float,
        val rotate90: Boolean = false,
        val shiftTopRight: Boolean = false,
        val shiftSmallKana: Boolean = false
    )

    data class VerticalPage(
        val startOffset: Int,
        val endOffset: Int,
        val cells: List<GlyphCell>,
        val colPitch: Float,
        val startX: Float,
        val charSize: Float
    )

    private val ROTATE_90_CHARS = setOf(
        '「', '」', '『', '』', '（', '）', '【', '】', '《', '》', '〈', '〉',
        '〔', '〕', '［', '］', '｛', '｝', '(', ')', '[', ']', '{', '}',
        '—', '–', '―', 'ー', '〜', '～', '…', '‥', '=', '<', '>', '−', '-'
    )

    private val TOP_RIGHT_PUNCT = setOf('、', '。', '，', '．', ',', '.')

    private val SMALL_KANA = setOf(
        'ぁ', 'ぃ', 'ぅ', 'ぇ', 'ぉ', 'っ', 'ゃ', 'ゅ', 'ょ', 'ゎ',
        'ァ', 'ィ', 'ゥ', 'ェ', 'ォ', 'ッ', 'ャ', 'ュ', 'ョ', 'ヮ', 'ヵ', 'ヶ'
    )

    fun isRotatedChar(c: Char): Boolean = c in ROTATE_90_CHARS
    fun isTopRightPunct(c: Char): Boolean = c in TOP_RIGHT_PUNCT

    /**
     * Pure-JVM testable vertical pagination math (independent of Android Canvas).
     * Strips EPUB \uFFFC placeholders, respects UTF-16 surrogate pairs, prevents double hanging punctuation,
     * and applies optional real paint width measurement for rotated ASCII runs.
     */
    fun paginate(
        rawText: String,
        charSize: Float,
        lineHeightMult: Float,
        contentLeft: Float,
        contentTop: Float,
        contentWidth: Float,
        contentHeight: Float,
        paraGapPx: Float = 0f,
        measureText: ((String) -> Float)? = null
    ): List<VerticalPage> {
        val text = rawText.replace("\r\n", "\n").replace('\r', '\n')
        if (text.isEmpty() || contentWidth <= 10f || contentHeight <= 10f) {
            return listOf(VerticalPage(0, 0, emptyList(), charSize * 1.6f, contentLeft + contentWidth - charSize, charSize))
        }

        val em = charSize.coerceAtLeast(10f)
        val colPitch = (em * lineHeightMult.coerceIn(1.25f, 2.6f)).coerceAtLeast(em * 1.25f)
        val maxCols = (contentWidth / colPitch).toInt().coerceAtLeast(1)
        val usableColH = contentHeight.coerceAtLeast(em * 2f)
        val startX = contentLeft + contentWidth - colPitch * 0.5f

        val pages = mutableListOf<VerticalPage>()
        var cells = mutableListOf<GlyphCell>()
        var pageStart = 0
        var col = 0
        var y = contentTop
        var hungInCol = false

        fun flushPage(endOff: Int) {
            pages.add(VerticalPage(pageStart, endOff, cells, colPitch, startX, em))
            cells = mutableListOf()
            pageStart = endOff
            col = 0
            y = contentTop
            hungInCol = false
        }

        fun advanceColumn(offsetNow: Int, extraPara: Boolean = false) {
            col++
            y = contentTop
            hungInCol = false
            // If user configured wide paragraph spacing (>= 12dp equivalent), add 1 subtle breathing column on multi-col pages
            if (extraPara && paraGapPx >= em * 0.7f && maxCols >= 5 && col < maxCols && cells.isNotEmpty()) {
                col++
            }
            if (col >= maxCols) {
                flushPage(offsetNow)
            }
        }

        var i = 0
        val n = text.length
        while (i < n) {
            val ch = text[i]
            // Skip non-text object replacement chars (\uFFFC) and BOM (\uFEFF) so no tofu/box renders
            if (ch == '\uFFFC' || ch == '\uFEFF') {
                i++
                continue
            }
            if (ch == '\n') {
                if (y > contentTop || cells.isNotEmpty()) {
                    advanceColumn(i + 1, extraPara = true)
                }
                i++
                continue
            }

            if ((ch == ' ' || ch == '\t') && y == contentTop) {
                i++
                continue
            }

            // 2-digit Tate-Chu-Yoko (upright compact 2-digit number)
            if (ch in '0'..'9' && i + 1 < n && text[i + 1] in '0'..'9' &&
                (i + 2 >= n || text[i + 2] !in '0'..'9') &&
                (i == 0 || text[i - 1] !in '0'..'9')
            ) {
                val adv = em * 1.05f
                if (y + adv > contentTop + usableColH && y > contentTop) {
                    advanceColumn(i)
                }
                cells.add(GlyphCell(i, text.substring(i, i + 2), col, y, adv, rotate90 = false))
                y += adv
                i += 2
                continue
            }

            // Runs of ASCII letters/numbers rotated 90 degrees sideways
            if (ch.code in 0x21..0x7E && ch !in ROTATE_90_CHARS && ch !in TOP_RIGHT_PUNCT) {
                var j = i + 1
                while (j < n && text[j].code in 0x21..0x7E && text[j] !in ROTATE_90_CHARS && (j - i) < 16) {
                    j++
                }
                val run = text.substring(i, j)
                val measured = measureText?.invoke(run) ?: (run.length * em * 0.62f)
                val adv = measured.coerceAtLeast(em * 0.7f)
                if (y + adv > contentTop + usableColH && y > contentTop) {
                    advanceColumn(i)
                }
                cells.add(GlyphCell(i, run, col, y, adv, rotate90 = true))
                y += adv + em * 0.08f
                i = j
                continue
            }

            // Preserve UTF-16 surrogate pairs (e.g. CJK Extension B kanji)
            val charLen = if (Character.isHighSurrogate(ch) && i + 1 < n && Character.isLowSurrogate(text[i + 1])) 2 else 1
            val glyphStr = if (charLen == 2) text.substring(i, i + 2) else ch.toString()

            val adv = if (ch == ' ') em * 0.45f else em * 1.04f
            // Kinsoku: allow at most ONE hanging punctuation char per column to avoid footer collision on `。」`
            val canHang = !hungInCol && (ch in TOP_RIGHT_PUNCT || ch == '」' || ch == '』' || ch == '）' || ch == '】')
            if (y + adv > contentTop + usableColH && y > contentTop) {
                if (canHang) {
                    hungInCol = true
                } else {
                    advanceColumn(i)
                }
            }
            if (ch != ' ' && ch != '\t') {
                cells.add(
                    GlyphCell(
                        charOffset = i,
                        text = glyphStr,
                        col = col,
                        y = y,
                        advance = adv,
                        rotate90 = charLen == 1 && ch in ROTATE_90_CHARS,
                        shiftTopRight = charLen == 1 && ch in TOP_RIGHT_PUNCT,
                        shiftSmallKana = charLen == 1 && ch in SMALL_KANA
                    )
                )
            }
            y += adv
            i += charLen
        }

        if (cells.isNotEmpty() || pages.isEmpty()) {
            pages.add(VerticalPage(pageStart, n, cells, colPitch, startX, em))
        }
        return pages
    }

    /** Renders a paginated [VerticalPage] onto [canvas] with authentic vertical glyph orientation. */
    fun renderPage(
        canvas: Canvas,
        page: VerticalPage,
        paint: TextPaint,
        bgColor: Int,
        fgColor: Int
    ) {
        canvas.drawColor(bgColor)
        val p = Paint(paint).apply {
            color = fgColor
            textAlign = Paint.Align.CENTER
        }
        val fm = p.fontMetrics
        val baselineOffset = -(fm.ascent + fm.descent) * 0.5f
        val em = page.charSize

        for (cell in page.cells) {
            val cx = page.startX - cell.col * page.colPitch
            val cy = cell.y + cell.advance * 0.5f

            if (cell.rotate90) {
                canvas.save()
                canvas.translate(cx, cy)
                canvas.rotate(90f)
                canvas.drawText(cell.text, 0f, baselineOffset, p)
                canvas.restore()
            } else if (cell.shiftTopRight) {
                canvas.drawText(cell.text, cx + em * 0.52f, cy + baselineOffset - em * 0.48f, p)
            } else if (cell.shiftSmallKana) {
                canvas.drawText(cell.text, cx + em * 0.12f, cy + baselineOffset - em * 0.08f, p)
            } else if (cell.text.length == 2 && cell.text[0] in '0'..'9') {
                val prevScale = p.textScaleX
                p.textScaleX = 0.78f
                canvas.drawText(cell.text, cx, cy + baselineOffset, p)
                p.textScaleX = prevScale
            } else {
                canvas.drawText(cell.text, cx, cy + baselineOffset, p)
            }
        }
    }
}
