package com.aether.reader.features.library

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.aether.reader.app.ReaderTheme
import com.aether.reader.app.cardDrawable
import com.aether.reader.app.dp
import com.aether.reader.app.setPtSize
import com.aether.reader.app.showWithOptimalWidth
import com.aether.reader.data.BookEntity
import com.aether.reader.data.L10n
import com.aether.reader.data.Prefs

/**
 * Modular Book Star Rating (1..5) & One-Line Review editor dialog.
 * Persists per-book in Prefs (zero Room DB schema migration) and syncs via GoogleDriveSyncHelper & MarkdownNoteExporter.
 */
object BookReviewDialog {

    fun formatStars(rating: Int): String {
        val r = rating.coerceIn(0, 5)
        if (r == 0) return ""
        return "★".repeat(r) + "☆".repeat(5 - r)
    }

    fun show(
        activity: Activity,
        prefs: Prefs,
        book: BookEntity,
        onSaved: () -> Unit
    ) {
        var currentRating = prefs.getBookRating(book.path)
        val existingReview = prefs.getBookReview(book.path)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(18), activity.dp(12), activity.dp(18), activity.dp(12))
        }

        val bookLabel = TextView(activity).apply {
            text = book.title.ifBlank { L10n.t("제목 없음", "Untitled") }
            setPtSize(9.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ReaderTheme.EINK_INK)
            maxLines = 2
            setPadding(0, 0, 0, activity.dp(10))
        }
        root.addView(bookLabel)

        val starRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, activity.dp(4), 0, activity.dp(12))
        }
        val starButtons = ArrayList<TextView>(5)
        fun refreshStars() {
            for (i in 0 until 5) {
                val filled = (i + 1) <= currentRating
                starButtons[i].text = if (filled) "★" else "☆"
                starButtons[i].setTextColor(if (filled) ReaderTheme.EINK_INK else ReaderTheme.EINK_MUTED)
            }
        }
        for (i in 1..5) {
            val tv = TextView(activity).apply {
                textSize = 26f
                gravity = Gravity.CENTER
                setPadding(activity.dp(8), activity.dp(4), activity.dp(8), activity.dp(4))
                setOnClickListener {
                    currentRating = if (currentRating == i) 0 else i
                    refreshStars()
                }
            }
            starButtons.add(tv)
            starRow.addView(tv)
        }
        refreshStars()
        root.addView(starRow)

        val reviewLabel = TextView(activity).apply {
            text = L10n.t("한줄평 (선택)", "One-Line Review (optional)")
            setPtSize(8f)
            setTextColor(ReaderTheme.EINK_MUTED)
            setPadding(0, 0, 0, activity.dp(4))
        }
        root.addView(reviewLabel)

        val reviewInput = EditText(activity).apply {
            setText(existingReview)
            hint = L10n.t("이 책에 대한 한 줄 감상을 남겨보세요...", "Write a short thought about this book...")
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
            maxLines = 4
            setPtSize(9f)
            setTextColor(ReaderTheme.EINK_INK)
            background = cardDrawable(ReaderTheme.EINK_PAPER, 6, ReaderTheme.EINK_BORDER)
            setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8))
        }
        root.addView(reviewInput, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))

        val dlg = AlertDialog.Builder(activity)
            .setTitle(L10n.t("⭐ 별점 및 한줄평", "⭐ Book Rating & Review"))
            .setView(root)
            .setPositiveButton(L10n.t("저장", "Save")) { _, _ ->
                prefs.setBookRating(book.path, currentRating)
                prefs.setBookReview(book.path, reviewInput.text?.toString()?.trim().orEmpty())
                Toast.makeText(activity, L10n.t("별점과 한줄평이 저장되었습니다.", "Rating & review saved."), Toast.LENGTH_SHORT).show()
                onSaved()
            }
            .setNegativeButton(L10n.t("취소", "Cancel"), null)
            .create()
        dlg.showWithOptimalWidth(activity)
    }
}
