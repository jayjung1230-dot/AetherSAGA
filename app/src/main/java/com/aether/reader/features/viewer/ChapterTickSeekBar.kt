package com.aether.reader.features.viewer

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.widget.SeekBar

/**
 * Pure-Canvas SeekBar subclass that renders subtle chapter boundary tick marks
 * along the reader progress track (E-Ink high-contrast & LCD/OLED compatible).
 */
class ChapterTickSeekBar(context: Context) : SeekBar(context) {

    private var tickFractions: FloatArray = FloatArray(0)
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = (context.resources.displayMetrics.density * 1.5f).coerceAtLeast(1.5f)
        strokeCap = Paint.Cap.ROUND
        color = 0x88333333.toInt()
    }

    fun setChapterTicks(fractions: FloatArray, isDarkTheme: Boolean = false) {
        // Avoid overcrowding on 200+ chapter books by sampling to <= 60 visible ticks
        tickFractions = if (fractions.size <= 60) {
            fractions
        } else {
            val step = (fractions.size.toFloat() / 60f)
            FloatArray(60) { idx -> fractions[(idx * step).toInt().coerceIn(0, fractions.size - 1)] }
        }
        tickPaint.color = if (isDarkTheme) 0x99CCCCCC.toInt() else 0x88333333.toInt()
        invalidate()
    }

    @Synchronized
    override fun onDraw(canvas: Canvas) {
        if (tickFractions.isNotEmpty()) {
            val trackLeft = paddingLeft.toFloat()
            val trackRight = (width - paddingRight).toFloat()
            val trackW = trackRight - trackLeft
            if (trackW > 20f) {
                val cy = height * 0.5f
                val halfTick = (resources.displayMetrics.density * 4.5f).coerceAtLeast(4f)
                for (f in tickFractions) {
                    if (f <= 0.01f || f >= 0.99f) continue
                    val x = trackLeft + trackW * f
                    canvas.drawLine(x, cy - halfTick, x, cy + halfTick, tickPaint)
                }
            }
        }
        super.onDraw(canvas)
    }
}
