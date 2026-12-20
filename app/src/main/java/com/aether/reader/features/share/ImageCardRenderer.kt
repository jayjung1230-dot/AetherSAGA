package com.aether.reader.features.share

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.aether.reader.app.ReaderTheme
import com.aether.reader.app.cardDrawable
import com.aether.reader.app.dp
import com.aether.reader.app.enableVisibleScrollbar
import com.aether.reader.app.setPtSize
import com.aether.reader.app.showWithOptimalWidth
import com.aether.reader.data.AndroidShareHelper
import com.aether.reader.data.L10n

/**
 * Renders a 1:1 (1080x1080) or 9:16 (1080x1920) aesthetic Image Reading Card
 * featuring a book illustration/page image, optional reader caption, book title, author,
 * and Aether SAGA signature footer — and dispatches via the exact same SNS channels as Quote Cards.
 */
object ImageCardRenderer {

    fun renderImageCard(
        imageBitmap: Bitmap,
        bookTitle: String,
        bookAuthor: String,
        caption: String? = null,
        isStory9x16: Boolean = false,
        isEinkClassic: Boolean = false
    ): Bitmap {
        val w = 1080
        val h = if (isStory9x16) 1920 else 1080
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)

        val bgColor = if (isEinkClassic) 0xFFFBFBF8.toInt() else 0xFFF7F5F0.toInt()
        val inkColor = 0xFF1A1A1A.toInt()
        val mutedColor = 0xFF666666.toInt()
        val borderColor = if (isEinkClassic) 0xFF222222.toInt() else 0xFFD8D3C8.toInt()
        val frameBg = Color.WHITE

        c.drawColor(bgColor)

        // Outer editorial frame border
        val outerPad = 48f
        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = borderColor
            strokeWidth = if (isEinkClassic) 4f else 3f
        }
        c.drawRect(outerPad, outerPad, w - outerPad, h - outerPad, borderPaint)

        // Header brand pill
        val brandPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mutedColor
            textSize = 26f
            typeface = Typeface.create("serif", Typeface.ITALIC)
            textAlign = Paint.Align.CENTER
        }
        val headerY = outerPad + 54f
        c.drawText("Aether SAGA  ·  Reading Moment", w / 2f, headerY, brandPaint)

        // Reserve bottom region for caption + book meta
        val cleanCaption = caption?.trim().orEmpty()
        val captionReserve = if (cleanCaption.isNotEmpty()) 130f else 0f
        val footerReserve = 160f + captionReserve

        val imgBoxLeft = outerPad + 48f
        val imgBoxRight = w - outerPad - 48f
        val imgBoxTop = headerY + 34f
        val imgBoxBottom = (h - outerPad - footerReserve).coerceAtLeast(imgBoxTop + 260f)
        val boxW = imgBoxRight - imgBoxLeft
        val boxH = imgBoxBottom - imgBoxTop

        // Matte background behind image
        val mattePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = frameBg
        }
        val matteRect = RectF(imgBoxLeft, imgBoxTop, imgBoxRight, imgBoxBottom)
        c.drawRoundRect(matteRect, 14f, 14f, mattePaint)
        c.drawRoundRect(matteRect, 14f, 14f, borderPaint)

        // Draw source image centered with aspect ratio preserved (FIT_CENTER)
        if (!imageBitmap.isRecycled && imageBitmap.width > 0 && imageBitmap.height > 0) {
            val innerPad = 24f
            val availW = (boxW - innerPad * 2f).coerceAtLeast(10f)
            val availH = (boxH - innerPad * 2f).coerceAtLeast(10f)
            val scale = minOf(availW / imageBitmap.width.toFloat(), availH / imageBitmap.height.toFloat())
            val drawW = imageBitmap.width * scale
            val drawH = imageBitmap.height * scale
            val dx = imgBoxLeft + (boxW - drawW) / 2f
            val dy = imgBoxTop + (boxH - drawH) / 2f
            val dst = RectF(dx, dy, dx + drawW, dy + drawH)
            val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            c.drawBitmap(imageBitmap, null, dst, imgPaint)
        }

        // Optional reader caption
        var cursorY = imgBoxBottom + 36f
        if (cleanCaption.isNotEmpty()) {
            val capPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                color = inkColor
                textSize = 32f
                typeface = Typeface.create("serif", Typeface.NORMAL)
            }
            val capWidth = (w - (outerPad + 60f) * 2f).toInt().coerceAtLeast(200)
            val capLayout = StaticLayout.Builder.obtain(cleanCaption, 0, cleanCaption.length, capPaint, capWidth)
                .setAlignment(Layout.Alignment.ALIGN_CENTER)
                .setMaxLines(3)
                .setLineSpacing(6f, 1.15f)
                .build()
            c.save()
            c.translate(outerPad + 60f, cursorY)
            capLayout.draw(c)
            c.restore()
            cursorY += capLayout.height + 24f
        }

        // Divider line above book metadata
        val divPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = borderColor
            strokeWidth = 2f
        }
        val metaTop = maxOf(cursorY, h - outerPad - 132f)
        c.drawLine(w / 2f - 120f, metaTop, w / 2f + 120f, metaTop, divPaint)

        // Book title & author
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkColor
            textSize = 34f
            typeface = Typeface.create("serif", Typeface.BOLD)
            textAlign = Paint.Align.CENTER
        }
        val cleanTitle = bookTitle.trim().ifBlank { "Aether SAGA" }
        val displayTitle = if (cleanTitle.length > 34) "《${cleanTitle.take(33)}…》" else "《$cleanTitle》"
        c.drawText(displayTitle, w / 2f, metaTop + 48f, titlePaint)

        val authorPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = mutedColor
            textSize = 26f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            textAlign = Paint.Align.CENTER
        }
        val subLine = if (bookAuthor.isNotBlank()) "$bookAuthor  •  Aether SAGA" else "Aether SAGA"
        c.drawText(subLine, w / 2f, metaTop + 92f, authorPaint)

        return bmp
    }

    /** Saves a copy of the raw book image directly to Gallery (Pictures/AetherSAGA). */
    fun saveRawImageToGallery(activity: Activity, sourceBitmap: Bitmap) {
        if (sourceBitmap.isRecycled) return
        val copy = try {
            sourceBitmap.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: Throwable) {
            null
        } ?: return
        val ok = AndroidShareHelper.saveCardToGallery(activity, copy, "AetherSAGA_Image")
        Toast.makeText(
            activity,
            if (ok) L10n.t("원본 이미지가 갤러리(Pictures/AetherSAGA)에 저장되었습니다. 💾", "Image saved to Gallery (Pictures/AetherSAGA). 💾")
            else L10n.t("이미지 저장에 실패했습니다.", "Failed to save image."),
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * Shows the unified Card-Style Image Share Dialog reusing AndroidShareHelper.SnsTarget channels.
     */
    fun showImageShareDialog(
        activity: Activity,
        bookTitle: String,
        bookAuthor: String,
        imageBitmap: Bitmap,
        isEink: Boolean
    ) {
        if (imageBitmap.isRecycled || activity.isFinishing || activity.isDestroyed) return

        val inkCol = ReaderTheme.EINK_INK
        val mutedCol = ReaderTheme.EINK_MUTED
        val cardBg = if (isEink) ReaderTheme.EINK_CARD_BG else Color.WHITE
        val borderCol = if (isEink) ReaderTheme.EINK_BORDER_CONTRAST else 0xFFDADADA.toInt()
        val strokePx = if (isEink) activity.dp(2) else activity.dp(1)

        var isStory9x16 = false

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            enableVisibleScrollbar(isDark = false, widthDp = 6)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(14), activity.dp(10), activity.dp(14), activity.dp(10))
        }
        scroll.addView(root)
        lateinit var dlg: AlertDialog

        // Optional 1-line caption input
        val captionEt = EditText(activity).apply {
            hint = L10n.t("카드 하단에 넣을 한 줄 감상 메모 (선택)", "Optional caption below image")
            setTextColor(inkCol)
            setHintTextColor(mutedCol)
            setPtSize(8.5f)
            background = cardDrawable(Color.WHITE, 6, borderCol, strokePx)
            setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8))
        }
        root.addView(captionEt, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = activity.dp(10)
        })

        // Ratio toggle (1:1 Feed vs 9:16 Story)
        val ratioRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        lateinit var btnSquare: TextView
        lateinit var btnStory: TextView

        fun styleRatio() {
            btnSquare.setTextColor(if (!isStory9x16) Color.WHITE else inkCol)
            btnSquare.background = GradientDrawable().apply {
                setColor(if (!isStory9x16) ReaderTheme.ACCENT_CHARCOAL else Color.WHITE)
                cornerRadius = activity.dp(6).toFloat()
                setStroke(strokePx, borderCol)
            }
            btnStory.setTextColor(if (isStory9x16) Color.WHITE else inkCol)
            btnStory.background = GradientDrawable().apply {
                setColor(if (isStory9x16) ReaderTheme.ACCENT_CHARCOAL else Color.WHITE)
                cornerRadius = activity.dp(6).toFloat()
                setStroke(strokePx, borderCol)
            }
        }

        btnSquare = TextView(activity).apply {
            text = L10n.t("1:1 정방형 카드 (피드/카톡)", "1:1 Square Card")
            setPtSize(8.2f)
            typeface = ReaderTheme.uiFontBold
            gravity = Gravity.CENTER
            setPadding(activity.dp(8), activity.dp(8), activity.dp(8), activity.dp(8))
            setOnClickListener { isStory9x16 = false; styleRatio() }
        }
        btnStory = TextView(activity).apply {
            text = L10n.t("9:16 세로 카드 (스토리)", "9:16 Story Card")
            setPtSize(8.2f)
            typeface = ReaderTheme.uiFontBold
            gravity = Gravity.CENTER
            setPadding(activity.dp(8), activity.dp(8), activity.dp(8), activity.dp(8))
            setOnClickListener { isStory9x16 = true; styleRatio() }
        }
        styleRatio()
        ratioRow.addView(btnSquare, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = activity.dp(6) })
        ratioRow.addView(btnStory, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(ratioRow, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = activity.dp(12)
        })

        // Share Channel Buttons (same SnsTarget list as existing Quote Card share)
        val targets = AndroidShareHelper.SnsTarget.values().filter { target ->
            !(isEink && target == AndroidShareHelper.SnsTarget.SMS)
        }

        fun dispatchToTarget(target: AndroidShareHelper.SnsTarget) {
            val cap = captionEt.text.toString().trim().ifBlank { null }
            val cardBmp = renderImageCard(
                imageBitmap = imageBitmap,
                bookTitle = bookTitle,
                bookAuthor = bookAuthor,
                caption = cap,
                isStory9x16 = isStory9x16,
                isEinkClassic = isEink
            )

            if (target == AndroidShareHelper.SnsTarget.SAVE_IMAGE) {
                val ok = AndroidShareHelper.saveCardToGallery(activity, cardBmp, "AetherSAGA_ImageCard")
                Toast.makeText(
                    activity,
                    if (ok) L10n.t("이미지 독서 카드가 갤러리(Pictures/AetherSAGA)에 저장되었습니다. 💾", "Image reading card saved to Gallery. 💾")
                    else L10n.t("카드 저장에 실패했습니다.", "Failed to save card."),
                    Toast.LENGTH_SHORT
                ).show()
                return
            }

            if (target != AndroidShareHelper.SnsTarget.SMS && !target.isInstalled(activity)) {
                if (!cardBmp.isRecycled) cardBmp.recycle()
                AndroidShareHelper.showSnsAppNotInstalledDialog(activity, target)
                return
            }

            val cardUri = AndroidShareHelper.prepareSnsCardUri(activity, cardBmp, "AetherSAGA_Image_Card.png")
            if (cardUri == null) {
                Toast.makeText(activity, L10n.t("카드 이미지 생성에 실패했습니다.", "Failed to prepare card image."), Toast.LENGTH_SHORT).show()
                return
            }

            val shareText = buildString {
                append("📖 《$bookTitle》")
                if (bookAuthor.isNotBlank()) append(" ($bookAuthor)")
                if (!cap.isNullOrBlank()) append("\n\n$cap")
                append("\n\n— Aether SAGA")
            }

            try {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "image/png"
                    putExtra(Intent.EXTRA_STREAM, cardUri)
                    putExtra(Intent.EXTRA_TEXT, shareText)
                    clipData = ClipData.newRawUri("Aether SAGA Image Card", cardUri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (target.androidPackage.isNotBlank()) {
                        setPackage(target.androidPackage)
                        activity.grantUriPermission(target.androidPackage, cardUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                }
                if (target.androidPackage.isNotBlank()) {
                    activity.startActivity(intent)
                } else {
                    activity.startActivity(Intent.createChooser(intent, L10n.t("이미지 독서 카드 공유", "Share Image Card")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                }
            } catch (_: Throwable) {
                // Fallback to system chooser if targeted package failed
                try {
                    val fallback = Intent(Intent.ACTION_SEND).apply {
                        type = "image/png"
                        putExtra(Intent.EXTRA_STREAM, cardUri)
                        putExtra(Intent.EXTRA_TEXT, shareText)
                        clipData = ClipData.newRawUri("Aether SAGA Image Card", cardUri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    activity.startActivity(Intent.createChooser(fallback, L10n.t("이미지 독서 카드 공유", "Share Image Card")).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                } catch (_: Throwable) {
                    Toast.makeText(activity, L10n.t("공유 앱을 실행할 수 없습니다.", "Unable to open share app."), Toast.LENGTH_SHORT).show()
                }
            }
        }

        for (t in targets) {
            val row = TextView(activity).apply {
                text = t.localizedTitle
                setPtSize(8.8f)
                typeface = ReaderTheme.uiFontBold
                setTextColor(inkCol)
                background = cardDrawable(cardBg, 8, borderCol, strokePx)
                setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
                setOnClickListener {
                    dlg.dismiss()
                    dispatchToTarget(t)
                }
            }
            root.addView(row, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = activity.dp(6)
            })
        }

        dlg = AlertDialog.Builder(activity)
            .setTitle(L10n.t("📢 이미지 독서 카드 공유", "📢 Share Image Reading Card"))
            .setView(scroll)
            .create()
        dlg.showWithOptimalWidth(activity)
    }
}
