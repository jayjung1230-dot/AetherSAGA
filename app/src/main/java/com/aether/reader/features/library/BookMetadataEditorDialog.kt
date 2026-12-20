package com.aether.reader.features.library

import android.app.Activity
import android.app.AlertDialog
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.aether.reader.App
import com.aether.reader.app.FolderPickerHelper
import com.aether.reader.app.ReaderTheme
import com.aether.reader.app.cardDrawable
import com.aether.reader.app.dp
import com.aether.reader.app.enableVisibleScrollbar
import com.aether.reader.app.setPtSize
import com.aether.reader.app.showWithOptimalWidth
import com.aether.reader.data.BookEntity
import com.aether.reader.data.L10n
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Ver. 2.9 Book Metadata Editor Dialog (Title, Author, and Custom Cover Image).
 * Adapts cleanly to both E-Ink (high-contrast paper/ink) and LCD/OLED (light & dark mode).
 */
object BookMetadataEditorDialog {

    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp")

    fun show(
        activity: Activity,
        app: App,
        book: BookEntity,
        isDark: Boolean,
        isLcd: Boolean,
        scope: CoroutineScope,
        onSaved: (updatedCoverPath: String?) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val inkCol = if (isDark) ReaderTheme.DARK_TEXT else ReaderTheme.EINK_INK
        val mutedCol = if (isDark) ReaderTheme.DARK_MUTED else ReaderTheme.EINK_MUTED
        val cardBg = if (isDark) ReaderTheme.DARK_CARD else (if (isLcd) Color.WHITE else ReaderTheme.EINK_CARD_BG)
        val inputBg = if (isDark) ReaderTheme.DARK_SURFACE else Color.WHITE
        val borderCol = if (isDark) ReaderTheme.DARK_BORDER else (if (isLcd) 0xFFDADADA.toInt() else ReaderTheme.EINK_BORDER_CONTRAST)
        val strokePx = ReaderTheme.einkStrokePx(activity, isLcd)

        var pendingCoverPath: String? = book.coverPath
        var pendingCoverFile: File? = null
        var clearCoverRequested = false

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            enableVisibleScrollbar(isDark = isDark, widthDp = 6)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(16), activity.dp(12), activity.dp(16), activity.dp(10))
        }
        scroll.addView(root)

        // Cover preview + buttons row
        val coverRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = cardDrawable(cardBg, 8, borderCol, strokePx)
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
        }
        val coverIv = ImageView(activity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = cardDrawable(inputBg, 6, borderCol, strokePx)
        }

        fun refreshCoverPreview() {
            val fileToLoad = pendingCoverFile ?: pendingCoverPath?.let { File(it) }
            if (!clearCoverRequested && fileToLoad != null && fileToLoad.exists() && fileToLoad.length() > 0L) {
                try {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(fileToLoad.absolutePath, bounds)
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= 240 && bounds.outHeight / (sample * 2) >= 340) {
                        sample *= 2
                    }
                    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                    val bmp = BitmapFactory.decodeFile(fileToLoad.absolutePath, opts)
                    if (bmp != null) {
                        coverIv.setImageBitmap(bmp)
                        return
                    }
                } catch (_: Throwable) {}
            }
            coverIv.setImageDrawable(null)
        }
        refreshCoverPreview()

        val coverBtnsCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun makeActionBtn(label: String, primary: Boolean, onClick: () -> Unit): TextView = TextView(activity).apply {
            text = label
            setPtSize(8.2f)
            typeface = ReaderTheme.uiFontBold
            gravity = Gravity.CENTER
            val bg = if (primary) (if (isDark) Color.WHITE else ReaderTheme.ACCENT_CHARCOAL) else inputBg
            val fg = if (primary) (if (isDark) Color.BLACK else Color.WHITE) else inkCol
            setTextColor(fg)
            background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = activity.dp(6).toFloat()
                if (!primary) setStroke(strokePx, borderCol)
            }
            setPadding(activity.dp(10), activity.dp(7), activity.dp(10), activity.dp(7))
            setOnClickListener { onClick() }
        }

        val pickCoverBtn = makeActionBtn(L10n.t("🖼 표지 이미지 선택", "🖼 Pick Cover Image"), true) {
            FolderPickerHelper.show(
                context = activity,
                dialogTitle = L10n.t("표지 이미지 선택 (.jpg/.png/.webp)", "Select Cover Image (.jpg/.png/.webp)"),
                allowedExtensions = IMAGE_EXTENSIONS,
                onFileSelected = { file ->
                    pendingCoverFile = file
                    clearCoverRequested = false
                    refreshCoverPreview()
                }
            )
        }
        val resetCoverBtn = makeActionBtn(L10n.t("↺ 표지 초기화", "↺ Clear Cover"), false) {
            pendingCoverFile = null
            pendingCoverPath = null
            clearCoverRequested = true
            refreshCoverPreview()
        }
        coverBtnsCol.addView(pickCoverBtn, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = activity.dp(6)
        })
        coverBtnsCol.addView(resetCoverBtn, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))

        coverRow.addView(coverIv, LinearLayout.LayoutParams(activity.dp(62), activity.dp(86)).apply {
            rightMargin = activity.dp(12)
        })
        coverRow.addView(coverBtnsCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(coverRow, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = activity.dp(12)
        })

        // Title input
        root.addView(TextView(activity).apply {
            text = L10n.t("도서 제목", "Book Title")
            setPtSize(8f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(mutedCol)
            setPadding(activity.dp(2), 0, 0, activity.dp(4))
        })
        val titleEt = EditText(activity).apply {
            setText(book.title)
            hint = L10n.t("도서 제목을 입력하세요", "Enter book title")
            setTextColor(inkCol)
            setHintTextColor(mutedCol)
            setPtSize(9f)
            background = cardDrawable(inputBg, 6, borderCol, strokePx)
            setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8))
            setSelection(text.length)
        }
        root.addView(titleEt, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = activity.dp(10)
        })

        // Author input
        root.addView(TextView(activity).apply {
            text = L10n.t("저자", "Author")
            setPtSize(8f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(mutedCol)
            setPadding(activity.dp(2), 0, 0, activity.dp(4))
        })
        val authorEt = EditText(activity).apply {
            setText(book.author)
            hint = L10n.t("저자명을 입력하세요 (선택)", "Enter author name (optional)")
            setTextColor(inkCol)
            setHintTextColor(mutedCol)
            setPtSize(9f)
            background = cardDrawable(inputBg, 6, borderCol, strokePx)
            setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8))
        }
        root.addView(authorEt, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = activity.dp(6)
        })

        AlertDialog.Builder(activity)
            .setTitle(L10n.t("✏ 도서 정보 편집", "✏ Edit Book Metadata"))
            .setView(scroll)
            .setPositiveButton(L10n.t("저장", "Save")) { _, _ ->
                val newTitle = titleEt.text.toString().trim().ifBlank { book.title }
                val newAuthor = authorEt.text.toString().trim()
                scope.launch {
                    val finalCoverPath = withContext(Dispatchers.IO) {
                        val picked = pendingCoverFile
                        val storedCover = when {
                            clearCoverRequested -> {
                                app.covers.delete(book.path)
                                null
                            }
                            picked != null && picked.exists() && picked.length() > 0L -> {
                                try {
                                    app.covers.storeFile(book.path, picked)
                                } catch (_: Throwable) {
                                    pendingCoverPath
                                }
                            }
                            else -> pendingCoverPath
                        }
                        app.db.books().updateMeta(book.path, newTitle, newAuthor, storedCover)
                        app.db.highlights().updateBookMeta(book.path, newTitle, newAuthor)
                        app.db.highlights().updateBookMeta("file://${book.path}", newTitle, newAuthor)
                        storedCover
                    }
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        Toast.makeText(
                            activity,
                            L10n.t("도서 정보가 저장되었습니다.", "Book metadata saved."),
                            Toast.LENGTH_SHORT
                        ).show()
                        onSaved(finalCoverPath)
                    }
                }
            }
            .setNegativeButton(L10n.t("취소", "Cancel"), null)
            .create()
            .showWithOptimalWidth(activity)
    }
}
