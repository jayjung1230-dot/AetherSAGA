package com.aether.reader.features.library

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.aether.reader.App
import com.aether.reader.app.ReaderTheme
import com.aether.reader.app.cardDrawable
import com.aether.reader.app.dp
import com.aether.reader.app.enableVisibleScrollbar
import com.aether.reader.app.setPtSize
import com.aether.reader.app.showWithOptimalWidth
import com.aether.reader.data.BookEntity
import com.aether.reader.data.L10n

data class SeriesMatch(
    val seriesName: String,
    val volumeNumber: Double
)

data class BookSeriesGroup(
    val seriesName: String,
    val volumes: List<Pair<Double, BookEntity>>,
    val avgProgress: Float,
    val completedCount: Int
)

/**
 * Pure-Kotlin series detector & natural volume grouper (works for novels, manga, comics).
 */
object SeriesGroupingHelper {
    private val patterns = listOf(
        // e.g. "원피스 제12권", "슬램덩크 1권", "삼체 2부", "ワンピース 第3巻", "三体 第2册", "第1集"
        Regex("""^(.+?)\s*(?:제\s*|第\s*)?(\d+(?:\.\d+)?)\s*(?:권|화|부|편|巻|卷|册|冊|話|集|季|回)\s*$"""),
        // e.g. "Dune Vol. 2", "Berserk Volume 14", "Book 3", "Part 2", "Tome 4", "Band 2", "Tomo 3", "Livro 2", "Teil 2"
        Regex("""^(.+?)\s*(?:vol\.?|volume|book|part|parte|tome|band|bd\.?|buch|teil|tomo|livro|livre|libro|partie|cap\.?|ch\.?|ep\.?|n[º°]\.?|#)\s*(\d+(?:\.\d+)?)\s*$""", RegexOption.IGNORE_CASE),
        // e.g. "드래곤볼 (05)", "Naruto [12]"
        Regex("""^(.+?)\s*[\(\[]\s*(\d+(?:\.\d+)?)\s*[\)\]]\s*$"""),
        // e.g. "슬램덩크 01", "One Piece 104" (trailing number, excluding years 1900..2099)
        Regex("""^(.+?)\s+(\d{1,3}(?:\.\d+)?)\s*$""")
    )

    fun extractSeries(title: String): SeriesMatch? {
        val cleaned = title.trim()
        if (cleaned.length < 3) return null
        for (regex in patterns) {
            val m = regex.find(cleaned) ?: continue
            val base = m.groupValues[1].trim().trimEnd('-', '_', ':', '·', '/')
            val num = m.groupValues[2].toDoubleOrNull() ?: continue
            if (base.length < 2) continue
            // Avoid mistaking standalone years (e.g., "1984", "Space Odyssey 2001")
            if (num >= 1900.0 && num <= 2099.0) continue
            return SeriesMatch(base, num)
        }
        return null
    }

    fun groupBooks(books: List<BookEntity>): List<BookSeriesGroup> {
        val bucket = LinkedHashMap<String, MutableList<Pair<Double, BookEntity>>>()
        val displayNames = HashMap<String, String>()
        for (b in books) {
            val match = extractSeries(b.title) ?: continue
            val key = match.seriesName.lowercase()
            displayNames.putIfAbsent(key, match.seriesName)
            bucket.getOrPut(key) { mutableListOf() }.add(match.volumeNumber to b)
        }
        return bucket.entries
            .filter { it.value.size >= 2 }
            .map { (key, list) ->
                val sorted = list.sortedWith(compareBy<Pair<Double, BookEntity>> { it.first }.thenBy { it.second.title })
                val avg = sorted.map { it.second.progress }.average().toFloat().coerceIn(0f, 1f)
                val done = sorted.count { it.second.progress >= 0.98f }
                BookSeriesGroup(
                    seriesName = displayNames[key] ?: key,
                    volumes = sorted,
                    avgProgress = avg,
                    completedCount = done
                )
            }
            .sortedBy { it.seriesName.lowercase() }
    }
}

/**
 * Ver. 2.8 Library Organizer UI: Series Grouping Viewer, Tag Filter, and Batch Tagging.
 */
object LibraryOrganizerDialog {

    fun showOrganizerHub(
        activity: Activity,
        app: App,
        allBooks: List<BookEntity>,
        isDark: Boolean,
        isLcd: Boolean,
        onOpenBook: (BookEntity) -> Unit,
        onTagFilterChanged: () -> Unit
    ) {
        val inkCol = if (isDark) ReaderTheme.DARK_TEXT else ReaderTheme.EINK_INK
        val mutedCol = if (isDark) ReaderTheme.DARK_MUTED else ReaderTheme.EINK_MUTED
        val cardBg = if (isDark) ReaderTheme.DARK_CARD else (if (isLcd) Color.WHITE else ReaderTheme.EINK_CARD_BG)
        val cardBorder = if (isDark) ReaderTheme.DARK_BORDER else (if (isLcd) 0xFFDADADA.toInt() else ReaderTheme.EINK_BORDER_CONTRAST)
        val strokePx = ReaderTheme.einkStrokePx(activity, isLcd)

        val seriesList = SeriesGroupingHelper.groupBooks(allBooks)
        val liveBookPaths = allBooks.map { it.path }.toSet()
        val allTags = app.prefs.getAllUniqueTags().filter { tag ->
            liveBookPaths.any { path -> app.prefs.getBookTags(path).contains(tag) }
        }
        val activeTag = app.prefs.selectedTag

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            enableVisibleScrollbar(isDark = isDark, widthDp = 6)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(14), activity.dp(10), activity.dp(14), activity.dp(10))
        }
        scroll.addView(root)
        lateinit var dlg: AlertDialog

        // Section 1: Tag Filter
        root.addView(TextView(activity).apply {
            text = L10n.t("🏷 도서 태그 필터", "🏷 Book Tag Filter")
            setPtSize(8.5f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(mutedCol)
            setPadding(activity.dp(2), 0, activity.dp(2), activity.dp(6))
        })

        val tagCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(cardBg, 8, cardBorder, strokePx)
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
        }

        if (allTags.isEmpty() && activeTag.isBlank()) {
            tagCard.addView(TextView(activity).apply {
                text = L10n.t(
                    "등록된 태그가 없습니다. 도서를 길게 누르거나 상단 '선택' 모드에서 여러 권에 #태그를 일괄 지정해 보세요.",
                    "No tags yet. Long-press a book or use 'Select' mode to batch-tag multiple books."
                )
                setPtSize(8f)
                setTextColor(mutedCol)
            })
        } else {
            val tagOptions = listOf("") + allTags
            for (tag in tagOptions) {
                val isSelected = activeTag == tag
                val label = if (tag.isEmpty()) {
                    L10n.t("전체 보기 (태그 필터 해제)", "Show All (Clear Tag Filter)")
                } else {
                    val cnt = allBooks.count { app.prefs.getBookTags(it.path).contains(tag) }
                    "#$tag ($cnt)"
                }
                val row = TextView(activity).apply {
                    text = if (isSelected) "✓ $label" else label
                    setPtSize(8.8f)
                    typeface = if (isSelected) ReaderTheme.uiFontBold else Typeface.DEFAULT
                    setTextColor(if (isSelected) (if (isDark) Color.BLACK else Color.WHITE) else inkCol)
                    background = GradientDrawable().apply {
                        setColor(if (isSelected) (if (isDark) Color.WHITE else ReaderTheme.ACCENT_CHARCOAL) else Color.TRANSPARENT)
                        cornerRadius = activity.dp(6).toFloat()
                    }
                    setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8))
                    setOnClickListener {
                        app.prefs.selectedTag = tag
                        dlg.dismiss()
                        onTagFilterChanged()
                    }
                }
                tagCard.addView(row, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = activity.dp(4)
                })
            }
        }
        root.addView(tagCard, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = activity.dp(14)
        })

        // Section 2: Auto-Detected Series Groups
        root.addView(TextView(activity).apply {
            text = L10n.t(
                "📚 자동 시리즈 묶음 (${seriesList.size}개 시리즈)",
                "📚 Auto-Grouped Series (${seriesList.size} series)"
            )
            setPtSize(8.5f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(mutedCol)
            setPadding(activity.dp(2), 0, activity.dp(2), activity.dp(6))
        })

        if (seriesList.isEmpty()) {
            val emptyCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = cardDrawable(cardBg, 8, cardBorder, strokePx)
                setPadding(activity.dp(12), activity.dp(12), activity.dp(12), activity.dp(12))
            }
            emptyCard.addView(TextView(activity).apply {
                text = L10n.t(
                    "같은 제목의 2권 이상 시리즈(예: '슬램덩크 1권', 'Dune Vol. 2')가 자동으로 묶여 표시됩니다.",
                    "Books sharing a series title with 2+ volumes (e.g., 'Dune Vol. 1', 'Dune Vol. 2') are automatically grouped here."
                )
                setPtSize(8f)
                setTextColor(mutedCol)
            })
            root.addView(emptyCard)
        } else {
            for (group in seriesList) {
                val pct = (group.avgProgress * 100f).toInt().coerceIn(0, 100)
                val sCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = cardDrawable(cardBg, 8, cardBorder, strokePx)
                    setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
                    setOnClickListener {
                        dlg.dismiss()
                        showSeriesVolumesDialog(activity, group, isDark, isLcd, onOpenBook) {
                            showOrganizerHub(activity, app, allBooks, isDark, isLcd, onOpenBook, onTagFilterChanged)
                        }
                    }
                }
                sCard.addView(TextView(activity).apply {
                    text = "📚 ${group.seriesName}"
                    setPtSize(9.2f)
                    typeface = ReaderTheme.uiFontBold
                    setTextColor(inkCol)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                sCard.addView(TextView(activity).apply {
                    text = L10n.t(
                        "총 ${group.volumes.size}권 · 완독 ${group.completedCount}권 · 평균 진행률 ${pct}%",
                        "${group.volumes.size} volumes · ${group.completedCount} finished · Avg ${pct}%"
                    )
                    setPtSize(7.8f)
                    setTextColor(mutedCol)
                    setPadding(0, activity.dp(3), 0, 0)
                })
                root.addView(sCard, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = activity.dp(8)
                })
            }
        }

        dlg = AlertDialog.Builder(activity)
            .setTitle(L10n.t("🗂 시리즈 묶음 및 태그", "🗂 Series & Tags"))
            .setView(scroll)
            .create()
        dlg.showWithOptimalWidth(activity)
    }

    private fun showSeriesVolumesDialog(
        activity: Activity,
        group: BookSeriesGroup,
        isDark: Boolean,
        isLcd: Boolean,
        onOpenBook: (BookEntity) -> Unit,
        onBack: () -> Unit
    ) {
        val inkCol = if (isDark) ReaderTheme.DARK_TEXT else ReaderTheme.EINK_INK
        val mutedCol = if (isDark) ReaderTheme.DARK_MUTED else ReaderTheme.EINK_MUTED
        val cardBg = if (isDark) ReaderTheme.DARK_CARD else (if (isLcd) Color.WHITE else ReaderTheme.EINK_CARD_BG)
        val cardBorder = if (isDark) ReaderTheme.DARK_BORDER else (if (isLcd) 0xFFDADADA.toInt() else ReaderTheme.EINK_BORDER_CONTRAST)
        val strokePx = ReaderTheme.einkStrokePx(activity, isLcd)

        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            enableVisibleScrollbar(isDark = isDark, widthDp = 6)
        }
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(14), activity.dp(8), activity.dp(14), activity.dp(10))
        }
        scroll.addView(root)
        lateinit var dlg: AlertDialog

        for ((volNum, book) in group.volumes) {
            val pct = (book.progress * 100f).toInt().coerceIn(0, 100)
            val volLabel = if (volNum == volNum.toLong().toDouble()) volNum.toLong().toString() else volNum.toString()
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = cardDrawable(cardBg, 8, cardBorder, strokePx)
                setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
                setOnClickListener {
                    dlg.dismiss()
                    onOpenBook(book)
                }
            }
            val info = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            info.addView(TextView(activity).apply {
                text = "[$volLabel] ${book.title}"
                setPtSize(8.8f)
                typeface = ReaderTheme.uiFontBold
                setTextColor(inkCol)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            info.addView(TextView(activity).apply {
                text = "${book.format} · ${if (pct >= 98) L10n.t("완독", "Finished") else "$pct%"}"
                setPtSize(7.5f)
                setTextColor(mutedCol)
            })
            row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(activity).apply {
                text = "▶"
                setPtSize(8.5f)
                setTextColor(mutedCol)
            })
            root.addView(row, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = activity.dp(6)
            })
        }

        dlg = AlertDialog.Builder(activity)
            .setTitle("📚 ${group.seriesName} (${group.volumes.size})")
            .setView(scroll)
            .create()
        dlg.showWithOptimalWidth(activity, onBack = onBack)
    }

    /**
     * Edits tags for a single book or adds tags in batch to multiple selected books.
     */
    fun showTagEditorDialog(
        activity: Activity,
        app: App,
        bookPaths: Collection<String>,
        isBatch: Boolean,
        onUpdated: () -> Unit
    ) {
        if (bookPaths.isEmpty()) return
        val existingTags = if (!isBatch) app.prefs.getBookTags(bookPaths.first()) else emptyList()
        val input = EditText(activity).apply {
            hint = L10n.t("쉼표로 구분하여 입력 (예: 소설, 추천, 완독예정)", "Comma-separated tags (e.g. sci-fi, favorite)")
            if (existingTags.isNotEmpty()) {
                setText(existingTags.joinToString(", "))
                setSelection(text.length)
            }
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(16), activity.dp(10), activity.dp(16), activity.dp(6))
            addView(input)
        }
        val title = if (isBatch) {
            L10n.t("🏷 선택 도서 ${bookPaths.size}권 일괄 태그 추가", "🏷 Add Tags to ${bookPaths.size} Selected Books")
        } else {
            L10n.t("🏷 도서 태그 편집", "🏷 Edit Book Tags")
        }

        AlertDialog.Builder(activity)
            .setTitle(title)
            .setView(box)
            .setPositiveButton(L10n.t("저장", "Save")) { _, _ ->
                val parsed = input.text.toString()
                    .split(',', '#', '\n')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .distinct()
                if (isBatch) {
                    app.prefs.addTagsToBooks(bookPaths, parsed)
                    Toast.makeText(
                        activity,
                        L10n.t("${bookPaths.size}권에 태그를 적용했습니다.", "Applied tags to ${bookPaths.size} books."),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    app.prefs.setBookTags(bookPaths.first(), parsed)
                    Toast.makeText(activity, L10n.t("도서 태그가 저장되었습니다.", "Book tags saved."), Toast.LENGTH_SHORT).show()
                }
                onUpdated()
            }
            .setNegativeButton(L10n.t("취소", "Cancel"), null)
            .create()
            .showWithOptimalWidth(activity)
    }
}
