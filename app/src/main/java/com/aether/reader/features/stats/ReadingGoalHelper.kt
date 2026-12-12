package com.aether.reader.features.stats

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.aether.reader.App
import com.aether.reader.app.ReaderTheme
import com.aether.reader.app.cardDrawable
import com.aether.reader.app.dp
import com.aether.reader.app.setPtSize
import com.aether.reader.app.showWithOptimalWidth
import com.aether.reader.data.L10n

data class GoalProgressStatus(
    val current: Int,
    val target: Int,
    val percent: Int,
    val remaining: Int,
    val achieved: Boolean
)

/**
 * Ver. 2.8 Reading Goal Tracker (Daily Reading Minutes Goal & Yearly Completed Books Goal).
 * Purely additive companion for StatsDashboardDialog without modifying existing charts or aggregation.
 */
object ReadingGoalHelper {

    fun evaluateGoal(current: Int, target: Int): GoalProgressStatus {
        val safeCur = current.coerceAtLeast(0)
        val safeTarget = target.coerceAtLeast(0)
        if (safeTarget <= 0) {
            return GoalProgressStatus(safeCur, 0, 0, 0, false)
        }
        val pct = ((safeCur * 100f) / safeTarget).toInt().coerceIn(0, 100)
        val rem = (safeTarget - safeCur).coerceAtLeast(0)
        return GoalProgressStatus(safeCur, safeTarget, pct, rem, safeCur >= safeTarget)
    }

    fun buildGoalCardView(
        activity: Activity,
        app: App,
        todayMinutes: Int,
        yearCompletedBooks: Int,
        isEink: Boolean,
        onGoalUpdated: () -> Unit
    ): View {
        val inkCol = ReaderTheme.EINK_INK
        val mutedCol = ReaderTheme.EINK_MUTED
        val cardBg = if (isEink) Color.WHITE else Color.WHITE
        val borderCol = if (isEink) ReaderTheme.EINK_BORDER_CONTRAST else 0xFFDADADA.toInt()
        val strokePx = if (isEink) activity.dp(2) else activity.dp(1)

        val dailyGoal = app.prefs.dailyGoalMinutes
        val yearlyGoal = app.prefs.yearlyGoalBooks
        val daily = evaluateGoal(todayMinutes, dailyGoal)
        val yearly = evaluateGoal(yearCompletedBooks, yearlyGoal)

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardDrawable(cardBg, 8, borderCol, strokePx)
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        headerRow.addView(TextView(activity).apply {
            text = L10n.t("🎯 독서 목표 달성 현황", "🎯 Reading Goals")
            setPtSize(8.8f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(inkCol)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        val editBtn = TextView(activity).apply {
            text = L10n.t("⚙ 목표 설정", "⚙ Set Goals")
            setPtSize(7.8f)
            typeface = ReaderTheme.uiFontBold
            setTextColor(inkCol)
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = activity.dp(6).toFloat()
                setStroke(strokePx, borderCol)
            }
            setPadding(activity.dp(9), activity.dp(4), activity.dp(9), activity.dp(4))
            setOnClickListener {
                showGoalSettingsDialog(activity, app, onGoalUpdated)
            }
        }
        headerRow.addView(editBtn)
        card.addView(headerRow)

        fun addGoalBar(title: String, status: GoalProgressStatus, unitStr: String) {
            val statusText = if (status.target <= 0) {
                L10n.t("목표 미설정", "Not set")
            } else if (status.achieved) {
                L10n.t("${status.current}/${status.target}$unitStr (달성 완료! ✓)", "${status.current}/${status.target}$unitStr (Goal Met! ✓)")
            } else {
                L10n.t("${status.current}/${status.target}$unitStr (${status.percent}% · 남은 목표 ${status.remaining}$unitStr)", "${status.current}/${status.target}$unitStr (${status.percent}%)")
            }

            card.addView(TextView(activity).apply {
                text = "$title: $statusText"
                setPtSize(8f)
                setTextColor(if (status.achieved) inkCol else mutedCol)
                typeface = if (status.achieved) ReaderTheme.uiFontBold else android.graphics.Typeface.DEFAULT
                setPadding(0, activity.dp(8), 0, activity.dp(4))
            })

            val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 100
                progress = status.percent
                val track = GradientDrawable().apply {
                    setColor(if (isEink) 0xFFE5E5E5.toInt() else 0xFFE2E8F0.toInt())
                    cornerRadius = activity.dp(3).toFloat()
                }
                val fill = GradientDrawable().apply {
                    setColor(if (isEink) Color.BLACK else ReaderTheme.ACCENT_PRIMARY_BLUE)
                    cornerRadius = activity.dp(3).toFloat()
                }
                val clip = ClipDrawable(fill, Gravity.START, ClipDrawable.HORIZONTAL)
                progressDrawable = LayerDrawable(arrayOf(track, clip)).apply {
                    setId(0, android.R.id.background)
                    setId(1, android.R.id.progress)
                }
            }
            card.addView(bar, LinearLayout.LayoutParams(-1, activity.dp(6)))
        }

        addGoalBar(
            L10n.t("일일 독서 목표", "Daily Goal"),
            daily,
            if (L10n.isKorean) "분" else "m"
        )
        addGoalBar(
            L10n.t("연간 완독 목표", "Yearly Books Goal"),
            yearly,
            if (L10n.isKorean) "권" else " books"
        )

        return card
    }

    private fun showGoalSettingsDialog(activity: Activity, app: App, onGoalUpdated: () -> Unit) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(16), activity.dp(10), activity.dp(16), activity.dp(6))
        }
        val dailyLabel = TextView(activity).apply {
            text = L10n.t("일일 목표 독서 시간 (분, 0=끄기)", "Daily Reading Goal (minutes, 0=off)")
            setPtSize(8.2f)
        }
        val dailyEt = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(app.prefs.dailyGoalMinutes.toString())
        }
        val yearlyLabel = TextView(activity).apply {
            text = L10n.t("연간 완독 목표 권수 (권, 0=끄기)", "Yearly Completed Books Goal (books, 0=off)")
            setPtSize(8.2f)
            setPadding(0, activity.dp(10), 0, 0)
        }
        val yearlyEt = EditText(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(app.prefs.yearlyGoalBooks.toString())
        }
        box.addView(dailyLabel)
        box.addView(dailyEt)
        box.addView(yearlyLabel)
        box.addView(yearlyEt)

        AlertDialog.Builder(activity)
            .setTitle(L10n.t("🎯 독서 목표 설정", "🎯 Set Reading Goals"))
            .setView(box)
            .setPositiveButton(L10n.t("저장", "Save")) { _, _ ->
                app.prefs.dailyGoalMinutes = (dailyEt.text.toString().toIntOrNull() ?: 30).coerceIn(0, 1440)
                app.prefs.yearlyGoalBooks = (yearlyEt.text.toString().toIntOrNull() ?: 12).coerceIn(0, 999)
                Toast.makeText(activity, L10n.t("독서 목표가 저장되었습니다.", "Reading goals saved."), Toast.LENGTH_SHORT).show()
                onGoalUpdated()
            }
            .setNegativeButton(L10n.t("취소", "Cancel"), null)
            .create()
            .showWithOptimalWidth(activity)
    }
}
