package com.aether.reader.features.viewer

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.aether.reader.app.ReaderTheme
import com.aether.reader.app.dp
import com.aether.reader.app.setPtSize
import com.aether.reader.data.L10n

/**
 * Fullscreen image pinch-zoom & pan lightbox viewer.
 * Zero external dependencies: pure Android Matrix + ScaleGestureDetector + GestureDetector.
 * Supports pinch-to-zoom (1x..4x), double-tap zoom cycle, drag panning, 90-degree rotation,
 * and E-Ink button controls ([-], [100%], [+], [Rotate], [Share Card], [Save], [Close]).
 */
object ImageZoomDialog {

    fun show(
        activity: Activity,
        sourceBitmap: Bitmap,
        bookTitle: String,
        isEink: Boolean,
        onShareCard: (Bitmap) -> Unit,
        onSaveRaw: (Bitmap) -> Unit
    ) {
        if (sourceBitmap.isRecycled || activity.isFinishing || activity.isDestroyed) return

        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(
            ColorDrawable(if (isEink) ReaderTheme.EINK_PAPER else 0xF2101014.toInt())
        )

        val root = FrameLayout(activity).apply {
            setBackgroundColor(if (isEink) ReaderTheme.EINK_PAPER else 0xF2101014.toInt())
        }

        val zoomView = ZoomableImageView(activity, sourceBitmap)
        root.addView(zoomView, FrameLayout.LayoutParams(-1, -1))

        val inkCol = if (isEink) ReaderTheme.EINK_INK else Color.WHITE
        val barBg = if (isEink) Color.WHITE else 0xCC1C1C22.toInt()
        val barBorder = if (isEink) ReaderTheme.EINK_INK else 0x55FFFFFF
        val strokePx = if (isEink) activity.dp(2) else activity.dp(1)

        // Top Bar: Title + Zoom % + Close
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(barBg)
                setStroke(strokePx, barBorder)
                cornerRadius = activity.dp(8).toFloat()
            }
            setPadding(activity.dp(12), activity.dp(8), activity.dp(8), activity.dp(8))
        }
        val titleCol = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        val titleTv = TextView(activity).apply {
            text = bookTitle.ifBlank { L10n.t("이미지 확대 보기", "Image Zoom") }
            setPtSize(8.5f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(inkCol)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val hintTv = TextView(activity).apply {
            text = L10n.t("두 손가락 핀치 확대/축소 · 한 손가락 이동", "Pinch to zoom · Drag to pan")
            setPtSize(7f)
            setTextColor(if (isEink) ReaderTheme.EINK_MUTED else 0xFFB0B0B8.toInt())
            maxLines = 1
        }
        titleCol.addView(titleTv)
        titleCol.addView(hintTv)
        val zoomPctTv = TextView(activity).apply {
            text = "100%"
            setPtSize(8.2f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(inkCol)
            setPadding(activity.dp(8), 0, activity.dp(8), 0)
        }
        val closeBtn = TextView(activity).apply {
            text = "✕"
            setPtSize(10f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(inkCol)
            gravity = Gravity.CENTER
            setPadding(activity.dp(10), activity.dp(4), activity.dp(10), activity.dp(4))
            setOnClickListener { dialog.dismiss() }
        }
        topBar.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(zoomPctTv)
        topBar.addView(closeBtn)

        root.addView(
            topBar,
            FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
                setMargins(activity.dp(10), activity.dp(10), activity.dp(10), 0)
            }
        )

        // Bottom Control Bar (Fit + Rotate + Share Card + Save)
        val bottomBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(barBg)
                setStroke(strokePx, barBorder)
                cornerRadius = activity.dp(10).toFloat()
            }
            setPadding(activity.dp(6), activity.dp(6), activity.dp(6), activity.dp(6))
        }

        fun makeCtrlBtn(label: String, emphasized: Boolean = false, onClick: () -> Unit): TextView = TextView(activity).apply {
            text = label
            setPtSize(8.2f)
            typeface = ReaderTheme.uiFontBold
            gravity = Gravity.CENTER
            isSingleLine = true
            val bg = if (emphasized) {
                if (isEink) ReaderTheme.EINK_INK else ReaderTheme.ACCENT_PRIMARY_BLUE
            } else {
                if (isEink) Color.WHITE else 0x33FFFFFF
            }
            val fg = if (emphasized) Color.WHITE else inkCol
            setTextColor(fg)
            background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = activity.dp(6).toFloat()
                if (!emphasized) setStroke(if (isEink) activity.dp(1) else 1, barBorder)
            }
            setPadding(activity.dp(9), activity.dp(7), activity.dp(9), activity.dp(7))
            setOnClickListener { onClick() }
        }

        zoomView.onZoomChanged = { scale ->
            zoomPctTv.text = "${(scale * 100f).toInt()}%"
        }

        val btnReset = makeCtrlBtn(L10n.t("맞춤 (100%)", "Fit")) { zoomView.resetFit() }
        val btnRotate = makeCtrlBtn(L10n.t("↻ 회전", "↻ Rotate")) { zoomView.rotate90() }
        val btnShare = makeCtrlBtn(L10n.t("📢 카드 공유", "📢 Share Card"), emphasized = true) {
            onShareCard(zoomView.currentOrientedBitmap())
        }
        val btnSave = makeCtrlBtn(L10n.t("💾 저장", "💾 Save")) {
            onSaveRaw(zoomView.currentOrientedBitmap())
        }

        val gap = activity.dp(6)
        bottomBar.addView(btnReset, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = gap })
        bottomBar.addView(btnRotate, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = gap })
        bottomBar.addView(btnShare, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = gap })
        bottomBar.addView(btnSave, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        root.addView(
            bottomBar,
            FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
                setMargins(activity.dp(10), 0, activity.dp(10), activity.dp(12))
            }
        )

        dialog.setContentView(root)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        dialog.setOnDismissListener { zoomView.releaseRotatedCopy() }
        dialog.show()
    }

    private class ZoomableImageView(ctx: Context, private val baseBitmap: Bitmap) : ImageView(ctx) {
        private val imgMatrix = Matrix()
        private var activeBitmap: Bitmap = baseBitmap
        private var rotationDeg: Int = 0
        private var minScale = 1f
        private var maxScale = 4.5f
        private var curScale = 1f
        private val lastTouch = PointF()
        private var activePointerId = MotionEvent.INVALID_POINTER_ID
        private var isDragging = false
        private var initialized = false

        var onZoomChanged: ((Float) -> Unit)? = null

        private val scaleDetector = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                applyScale(detector.scaleFactor, detector.focusX, detector.focusY)
                return true
            }
        })

        private val gestureDetector = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                val rel = curScale / minScale.coerceAtLeast(0.01f)
                val targetRel = when {
                    rel < 1.75f -> 2.0f
                    rel < 2.75f -> 3.0f
                    else -> 1.0f
                }
                val factor = (minScale * targetRel) / curScale.coerceAtLeast(0.01f)
                applyScale(factor, e.x, e.y)
                return true
            }
        })

        init {
            scaleType = ScaleType.MATRIX
            setImageBitmap(activeBitmap)
        }

        fun currentOrientedBitmap(): Bitmap {
            if (activeBitmap !== baseBitmap && !activeBitmap.isRecycled) {
                return try {
                    activeBitmap.copy(activeBitmap.config ?: Bitmap.Config.ARGB_8888, false) ?: activeBitmap
                } catch (_: Throwable) {
                    activeBitmap
                }
            }
            return activeBitmap
        }

        fun releaseRotatedCopy() {
            if (activeBitmap !== baseBitmap && !activeBitmap.isRecycled) {
                setImageDrawable(null)
                activeBitmap.recycle()
                activeBitmap = baseBitmap
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0) {
                resetFit()
            }
        }

        fun resetFit() {
            val vw = width.toFloat()
            val vh = height.toFloat()
            val bw = activeBitmap.width.toFloat().coerceAtLeast(1f)
            val bh = activeBitmap.height.toFloat().coerceAtLeast(1f)
            if (vw <= 0f || vh <= 0f) return

            val padV = vh * 0.14f
            val availH = (vh - padV * 2f).coerceAtLeast(100f)
            val fit = minOf(vw / bw, availH / bh)
            minScale = fit
            maxScale = fit * 4.5f
            curScale = fit

            imgMatrix.reset()
            imgMatrix.postScale(fit, fit)
            imgMatrix.postTranslate((vw - bw * fit) / 2f, (vh - bh * fit) / 2f)
            imageMatrix = imgMatrix
            initialized = true
            onZoomChanged?.invoke(1.0f)
        }

        fun stepZoom(multiplier: Float) {
            if (!initialized) resetFit()
            applyScale(multiplier, width / 2f, height / 2f)
        }

        fun rotate90() {
            rotationDeg = (rotationDeg + 90) % 360
            val m = Matrix().apply { postRotate(rotationDeg.toFloat()) }
            val prev = activeBitmap
            activeBitmap = try {
                if (rotationDeg == 0) baseBitmap
                else Bitmap.createBitmap(baseBitmap, 0, 0, baseBitmap.width, baseBitmap.height, m, true)
            } catch (_: Throwable) {
                baseBitmap
            }
            setImageBitmap(activeBitmap)
            if (prev !== baseBitmap && prev !== activeBitmap && !prev.isRecycled) {
                prev.recycle()
            }
            resetFit()
        }

        private fun applyScale(factor: Float, focusX: Float, focusY: Float) {
            val next = (curScale * factor).coerceIn(minScale, maxScale)
            val actual = next / curScale.coerceAtLeast(0.001f)
            curScale = next
            imgMatrix.postScale(actual, actual, focusX, focusY)
            clampTranslation()
            imageMatrix = imgMatrix
            onZoomChanged?.invoke((curScale / minScale.coerceAtLeast(0.001f)).coerceAtLeast(1f))
        }

        private fun clampTranslation() {
            val rect = RectF(0f, 0f, activeBitmap.width.toFloat(), activeBitmap.height.toFloat())
            imgMatrix.mapRect(rect)
            val vw = width.toFloat()
            val vh = height.toFloat()
            val dx = when {
                rect.width() <= vw -> (vw - rect.width()) / 2f - rect.left
                rect.left > 0f -> -rect.left
                rect.right < vw -> vw - rect.right
                else -> 0f
            }
            val dy = when {
                rect.height() <= vh -> (vh - rect.height()) / 2f - rect.top
                rect.top > 0f -> -rect.top
                rect.bottom < vh -> vh - rect.bottom
                else -> 0f
            }
            imgMatrix.postTranslate(dx, dy)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            scaleDetector.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    activePointerId = event.getPointerId(0)
                    lastTouch.set(event.getX(0), event.getY(0))
                    isDragging = true
                }
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // Pinch started: pause 1-finger drag until back to 1 finger
                    isDragging = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isDragging && !scaleDetector.isInProgress && event.pointerCount == 1) {
                        val idx = event.findPointerIndex(activePointerId)
                        if (idx >= 0) {
                            val x = event.getX(idx)
                            val y = event.getY(idx)
                            val dx = x - lastTouch.x
                            val dy = y - lastTouch.y
                            imgMatrix.postTranslate(dx, dy)
                            clampTranslation()
                            imageMatrix = imgMatrix
                            lastTouch.set(x, y)
                        }
                    }
                }
                MotionEvent.ACTION_POINTER_UP -> {
                    val upIdx = event.actionIndex
                    val upId = event.getPointerId(upIdx)
                    if (upId == activePointerId) {
                        val newIdx = if (upIdx == 0) 1 else 0
                        if (newIdx < event.pointerCount) {
                            activePointerId = event.getPointerId(newIdx)
                            lastTouch.set(event.getX(newIdx), event.getY(newIdx))
                        }
                    } else {
                        val curIdx = event.findPointerIndex(activePointerId)
                        if (curIdx >= 0) {
                            lastTouch.set(event.getX(curIdx), event.getY(curIdx))
                        }
                    }
                    isDragging = (event.pointerCount - 1 == 1)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                }
            }
            return true
        }
    }
}
