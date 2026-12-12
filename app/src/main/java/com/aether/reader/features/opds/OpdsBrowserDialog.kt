package com.aether.reader.features.opds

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
import com.aether.reader.engine.Containers
import com.aether.reader.features.share.MarkdownNoteExporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Ver. 2.8 OPDS 1.2 Catalog Browser Dialog (Calibre-Web, Kavita, Komga, Standard Ebooks).
 * Downloads books directly into the managed app books folder and registers them in Room DB.
 */
object OpdsBrowserDialog {

    fun showCatalogList(
        activity: Activity,
        app: App,
        isDark: Boolean,
        isLcd: Boolean,
        scope: CoroutineScope,
        onBookImported: () -> Unit
    ) {
        val inkCol = if (isDark) ReaderTheme.DARK_TEXT else ReaderTheme.EINK_INK
        val mutedCol = if (isDark) ReaderTheme.DARK_MUTED else ReaderTheme.EINK_MUTED
        val cardBg = if (isDark) ReaderTheme.DARK_CARD else (if (isLcd) Color.WHITE else ReaderTheme.EINK_CARD_BG)
        val cardBorder = if (isDark) ReaderTheme.DARK_BORDER else (if (isLcd) 0xFFDADADA.toInt() else ReaderTheme.EINK_BORDER_CONTRAST)
        val strokePx = ReaderTheme.einkStrokePx(activity, isLcd)

        val bookmarks = app.prefs.getOpdsCatalogs()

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

        root.addView(TextView(activity).apply {
            text = L10n.t(
                "Calibre-Web, Kavita, Komga 등 개인 전자책 서버(OPDS 1.2)에 연결해 앱 안에서 바로 검색·다운로드합니다.",
                "Connect to personal e-book servers (Calibre-Web, Kavita, Komga) via OPDS 1.2 to browse and download directly."
            )
            setPtSize(8f)
            setTextColor(mutedCol)
            setPadding(activity.dp(2), 0, activity.dp(2), activity.dp(10))
        })

        // Add Catalog Button
        val addBtn = TextView(activity).apply {
            text = L10n.t("+ 새 OPDS 카탈로그 추가", "+ Add OPDS Catalog")
            setPtSize(8.8f)
            typeface = ReaderTheme.uiFontBold
            gravity = Gravity.CENTER
            setTextColor(if (isDark) Color.BLACK else Color.WHITE)
            background = GradientDrawable().apply {
                setColor(if (isDark) Color.WHITE else ReaderTheme.ACCENT_CHARCOAL)
                cornerRadius = activity.dp(8).toFloat()
            }
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
            setOnClickListener {
                dlg.dismiss()
                showAddCatalogDialog(activity, app, isDark, isLcd, scope, onBookImported)
            }
        }
        root.addView(addBtn, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = activity.dp(10)
        })

        for (bm in bookmarks) {
            val card = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = cardDrawable(cardBg, 8, cardBorder, strokePx)
                setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
                setOnClickListener {
                    dlg.dismiss()
                    openFeed(activity, app, bm, bm.url, emptyList(), isDark, isLcd, scope, onBookImported)
                }
            }
            val info = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            info.addView(TextView(activity).apply {
                text = "🌐 ${bm.name}"
                setPtSize(9f)
                typeface = ReaderTheme.uiFontBold
                setTextColor(inkCol)
                maxLines = 1
            })
            info.addView(TextView(activity).apply {
                text = bm.url
                setPtSize(7.2f)
                setTextColor(mutedCol)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            card.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = activity.dp(8)
            })

            val delBtn = TextView(activity).apply {
                text = "✕"
                setPtSize(8.5f)
                setTextColor(mutedCol)
                setPadding(activity.dp(8), activity.dp(4), activity.dp(8), activity.dp(4))
                setOnClickListener {
                    app.prefs.removeOpdsCatalog(bm.url)
                    dlg.dismiss()
                    showCatalogList(activity, app, isDark, isLcd, scope, onBookImported)
                }
            }
            card.addView(delBtn)
            root.addView(card, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = activity.dp(8)
            })
        }

        dlg = AlertDialog.Builder(activity)
            .setTitle(L10n.t("🌐 OPDS 카탈로그 브라우저", "🌐 OPDS Catalog Browser"))
            .setView(scroll)
            .create()
        dlg.showWithOptimalWidth(activity)
    }

    private fun showAddCatalogDialog(
        activity: Activity,
        app: App,
        isDark: Boolean,
        isLcd: Boolean,
        scope: CoroutineScope,
        onBookImported: () -> Unit
    ) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(16), activity.dp(10), activity.dp(16), activity.dp(6))
        }
        val nameEt = EditText(activity).apply { hint = L10n.t("카탈로그 이름 (예: 내 Calibre 서버)", "Catalog Name (e.g. My Calibre)") }
        val urlEt = EditText(activity).apply { hint = "https://example.com/opds" }
        val userEt = EditText(activity).apply { hint = L10n.t("아이디 (선택)", "Username (optional)") }
        val passEt = EditText(activity).apply {
            hint = L10n.t("비밀번호 (선택)", "Password (optional)")
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        box.addView(nameEt)
        box.addView(urlEt)
        box.addView(userEt)
        box.addView(passEt)

        AlertDialog.Builder(activity)
            .setTitle(L10n.t("OPDS 카탈로그 추가", "Add OPDS Catalog"))
            .setView(box)
            .setPositiveButton(L10n.t("저장", "Save")) { _, _ ->
                val url = urlEt.text.toString().trim()
                val name = nameEt.text.toString().trim().ifBlank { url }
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    Toast.makeText(activity, L10n.t("http:// 또는 https:// 주소를 입력하세요.", "Enter a valid http:// or https:// URL."), Toast.LENGTH_SHORT).show()
                } else {
                    app.prefs.addOpdsCatalog(OpdsCatalogBookmark(name, url, userEt.text.toString().trim(), passEt.text.toString()))
                }
                showCatalogList(activity, app, isDark, isLcd, scope, onBookImported)
            }
            .setNegativeButton(L10n.t("취소", "Cancel")) { _, _ ->
                showCatalogList(activity, app, isDark, isLcd, scope, onBookImported)
            }
            .create()
            .showWithOptimalWidth(activity)
    }

    private fun openFeed(
        activity: Activity,
        app: App,
        catalog: OpdsCatalogBookmark,
        url: String,
        historyStack: List<String>,
        isDark: Boolean,
        isLcd: Boolean,
        scope: CoroutineScope,
        onBookImported: () -> Unit
    ) {
        var cancelled = false
        val loadingDlg = AlertDialog.Builder(activity)
            .setTitle("🌐 ${catalog.name}")
            .setMessage(L10n.t("카탈로그를 불러오는 중입니다...", "Loading OPDS feed..."))
            .setCancelable(true)
            .setOnCancelListener { cancelled = true }
            .create()
        loadingDlg.showWithOptimalWidth(activity)

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { OpdsCatalogClient.fetchFeed(url, catalog.username, catalog.password) }
            }
            if (cancelled || activity.isFinishing || activity.isDestroyed) return@launch
            try { loadingDlg.dismiss() } catch (_: Throwable) {}

            val feed = result.getOrNull()
            if (feed == null) {
                val err = result.exceptionOrNull()?.message ?: "Network error"
                Toast.makeText(activity, L10n.t("OPDS 연결 실패: $err", "OPDS failed: $err"), Toast.LENGTH_LONG).show()
                showCatalogList(activity, app, isDark, isLcd, scope, onBookImported)
                return@launch
            }

            renderFeedDialog(activity, app, catalog, url, feed, historyStack, isDark, isLcd, scope, onBookImported)
        }
    }

    private fun renderFeedDialog(
        activity: Activity,
        app: App,
        catalog: OpdsCatalogBookmark,
        currentUrl: String,
        feed: OpdsFeed,
        historyStack: List<String>,
        isDark: Boolean,
        isLcd: Boolean,
        scope: CoroutineScope,
        onBookImported: () -> Unit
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

        if (feed.entries.isEmpty()) {
            root.addView(TextView(activity).apply {
                text = L10n.t("표시할 항목이 없습니다.", "No entries found in this catalog.")
                setPtSize(8.5f)
                setTextColor(mutedCol)
                setPadding(activity.dp(8), activity.dp(20), activity.dp(8), activity.dp(20))
                gravity = Gravity.CENTER
            })
        } else {
            for (entry in feed.entries) {
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = cardDrawable(cardBg, 8, cardBorder, strokePx)
                    setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
                }
                val prefix = if (entry.acquisitions.isNotEmpty()) "📖 " else "📁 "
                card.addView(TextView(activity).apply {
                    text = "$prefix${entry.title}"
                    setPtSize(9f)
                    typeface = ReaderTheme.uiFontBold
                    setTextColor(inkCol)
                    maxLines = 2
                })
                if (entry.author.isNotBlank()) {
                    card.addView(TextView(activity).apply {
                        text = entry.author
                        setPtSize(7.5f)
                        setTextColor(mutedCol)
                        maxLines = 1
                    })
                }
                if (entry.summary.isNotBlank()) {
                    card.addView(TextView(activity).apply {
                        text = entry.summary.take(120)
                        setPtSize(7.5f)
                        setTextColor(mutedCol)
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(0, activity.dp(3), 0, 0)
                    })
                }

                if (entry.acquisitions.isNotEmpty()) {
                    val dlRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, activity.dp(8), 0, 0)
                    }
                    for (acq in entry.acquisitions.distinctBy { it.formatExt }.take(3)) {
                        val btn = TextView(activity).apply {
                            text = "⬇ ${acq.formatExt.uppercase()}"
                            setPtSize(8f)
                            typeface = ReaderTheme.uiFontBold
                            setTextColor(if (isDark) Color.BLACK else Color.WHITE)
                            background = GradientDrawable().apply {
                                setColor(if (isDark) Color.WHITE else ReaderTheme.ACCENT_PRIMARY_BLUE)
                                cornerRadius = activity.dp(6).toFloat()
                            }
                            setPadding(activity.dp(10), activity.dp(6), activity.dp(10), activity.dp(6))
                            setOnClickListener {
                                dlg.dismiss()
                                downloadAndImport(activity, app, catalog, entry, acq, scope, onBookImported)
                            }
                        }
                        dlRow.addView(btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            rightMargin = activity.dp(6)
                        })
                    }
                    card.addView(dlRow)
                } else if (entry.navHref != null) {
                    card.setOnClickListener {
                        dlg.dismiss()
                        openFeed(activity, app, catalog, entry.navHref, historyStack + currentUrl, isDark, isLcd, scope, onBookImported)
                    }
                }

                root.addView(card, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = activity.dp(8)
                })
            }
        }

        if (feed.nextHref != null) {
            val nextBtn = TextView(activity).apply {
                text = L10n.t("다음 페이지 ▶", "Next Page ▶")
                setPtSize(8.5f)
                typeface = ReaderTheme.uiFontBold
                gravity = Gravity.CENTER
                setTextColor(inkCol)
                background = cardDrawable(cardBg, 8, cardBorder, strokePx)
                setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
                setOnClickListener {
                    dlg.dismiss()
                    openFeed(activity, app, catalog, feed.nextHref, historyStack + currentUrl, isDark, isLcd, scope, onBookImported)
                }
            }
            root.addView(nextBtn, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = activity.dp(4)
            })
        }

        val backAction: () -> Unit = {
            if (historyStack.isNotEmpty()) {
                openFeed(activity, app, catalog, historyStack.last(), historyStack.dropLast(1), isDark, isLcd, scope, onBookImported)
            } else {
                showCatalogList(activity, app, isDark, isLcd, scope, onBookImported)
            }
        }

        dlg = AlertDialog.Builder(activity)
            .setTitle(feed.title)
            .setView(scroll)
            .create()
        dlg.showWithOptimalWidth(activity, onBack = backAction)
    }

    private fun downloadAndImport(
        activity: Activity,
        app: App,
        catalog: OpdsCatalogBookmark,
        entry: OpdsEntry,
        acq: OpdsAcquisitionLink,
        scope: CoroutineScope,
        onBookImported: () -> Unit
    ) {
        Toast.makeText(
            activity,
            L10n.t("다운로드 중: ${entry.title}...", "Downloading: ${entry.title}..."),
            Toast.LENGTH_SHORT
        ).show()

        scope.launch {
            val importedBook = withContext(Dispatchers.IO) {
                val booksDir = File(activity.filesDir, "books").apply { mkdirs() }
                val baseName = MarkdownNoteExporter.sanitizeFileName(entry.title, "opds_book")
                var target = File(booksDir, "${baseName}.${acq.formatExt}")
                if (target.exists()) {
                    target = File(booksDir, "${baseName}_${System.currentTimeMillis() % 10000}.${acq.formatExt}")
                }
                val ok = OpdsCatalogClient.downloadBook(acq.href, target, catalog.username, catalog.password)
                if (!ok || !target.exists() || target.length() <= 0L) return@withContext null

                var title = entry.title
                var author = entry.author
                var coverPath: String? = null
                try {
                    Containers.open(target.absolutePath, activity).use { c ->
                        if (c.title.isNotBlank()) title = c.title
                        if (c.author.isNotBlank()) author = c.author
                        c.coverBytes()?.let { bytes ->
                            val coversDir = File(activity.filesDir, "covers").apply { mkdirs() }
                            val cFile = File(coversDir, "${target.absolutePath.hashCode()}.jpg")
                            FileOutputStream(cFile).use { it.write(bytes) }
                            coverPath = cFile.absolutePath
                        }
                    }
                } catch (_: Throwable) {}

                val entity = BookEntity(
                    path = target.absolutePath,
                    title = title,
                    author = author,
                    format = acq.formatExt.uppercase(),
                    sizeBytes = target.length(),
                    addedAt = System.currentTimeMillis(),
                    coverPath = coverPath
                )
                app.db.books().insertAll(listOf(entity))
                entity
            }

            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (importedBook != null) {
                Toast.makeText(
                    activity,
                    L10n.t("책장에 추가됨: ${importedBook.title}", "Added to library: ${importedBook.title}"),
                    Toast.LENGTH_LONG
                ).show()
                onBookImported()
            } else {
                Toast.makeText(
                    activity,
                    L10n.t("다운로드에 실패했습니다.", "Download failed."),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }
}
