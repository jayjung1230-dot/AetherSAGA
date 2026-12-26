package com.aether.reader.features.vocab

import android.app.Activity
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.ViewGroup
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
import com.aether.reader.data.L10n
import com.aether.reader.data.ShareFileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Modular Vocabulary Builder + Anki (.tsv / .csv) Exporter.
 * Persists saved words in filesDir/aether_vocabulary.json (zero Room DB migration risk).
 */
object VocabularyManager {

    data class VocabEntry(
        val word: String,
        val definition: String,
        val contextQuote: String = "",
        val bookTitle: String = "",
        val createdAt: Long = System.currentTimeMillis()
    )

    private const val FILE_NAME = "aether_vocabulary.json"

    private fun storeFile(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    @Synchronized
    fun loadAll(ctx: Context): List<VocabEntry> {
        val f = storeFile(ctx)
        if (!f.exists() || f.length() == 0L || f.length() > 10L * 1024L * 1024L) return emptyList()
        return try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            val out = ArrayList<VocabEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val w = o.optString("word").trim()
                if (w.isEmpty()) continue
                out.add(
                    VocabEntry(
                        word = w,
                        definition = o.optString("definition", ""),
                        contextQuote = o.optString("contextQuote", ""),
                        bookTitle = o.optString("bookTitle", ""),
                        createdAt = o.optLong("createdAt", System.currentTimeMillis())
                    )
                )
            }
            out.sortedByDescending { it.createdAt }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    @Synchronized
    private fun saveAll(ctx: Context, list: List<VocabEntry>) {
        try {
            val arr = JSONArray()
            for (e in list) {
                arr.put(JSONObject().apply {
                    put("word", e.word)
                    put("definition", e.definition)
                    put("contextQuote", e.contextQuote)
                    put("bookTitle", e.bookTitle)
                    put("createdAt", e.createdAt)
                })
            }
            val tmp = File(ctx.filesDir, "$FILE_NAME.tmp")
            tmp.writeText(arr.toString(2), Charsets.UTF_8)
            tmp.renameTo(storeFile(ctx))
        } catch (_: Throwable) {}
    }

    fun addOrUpdate(ctx: Context, entry: VocabEntry) {
        val w = entry.word.trim()
        if (w.isEmpty()) return
        val existing = loadAll(ctx).filterNot { it.word.equals(w, ignoreCase = true) }.toMutableList()
        existing.add(0, entry.copy(word = w))
        saveAll(ctx, existing)
    }

    fun deleteWord(ctx: Context, word: String) {
        val filtered = loadAll(ctx).filterNot { it.word.equals(word, ignoreCase = true) }
        saveAll(ctx, filtered)
    }

    /** Builds Anki-ready Tab-Separated (.tsv) deck: Word<TAB>Definition + Context<TAB>Tag */
    fun buildAnkiTsv(entries: List<VocabEntry>): String {
        fun clean(s: String) = s.replace("\t", " ").replace("\r", " ").replace("\n", "<br>").trim()
        return buildString {
            for (e in entries) {
                val front = clean(e.word)
                val backParts = mutableListOf<String>()
                if (e.definition.isNotBlank()) backParts.add(clean(e.definition))
                if (e.contextQuote.isNotBlank()) backParts.add("<i>\"${clean(e.contextQuote)}\"</i>")
                if (e.bookTitle.isNotBlank()) backParts.add("— ${clean(e.bookTitle)}")
                val tag = "aether_saga"
                append(front).append('\t').append(backParts.joinToString("<br><br>")).append('\t').append(tag).append('\n')
            }
        }
    }

    fun showDialog(activity: Activity, scope: CoroutineScope, onBack: (() -> Unit)? = null) {
        scope.launch {
            val entries = withContext(Dispatchers.IO) { loadAll(activity) }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            showLoadedDialog(activity, scope, entries, onBack)
        }
    }

    private fun showLoadedDialog(
        activity: Activity,
        scope: CoroutineScope,
        entries: List<VocabEntry>,
        onBack: (() -> Unit)?
    ) {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(14), activity.dp(10), activity.dp(14), activity.dp(10))
        }

        val summary = TextView(activity).apply {
            text = "${L10n.t("저장된 단어", "Saved words")}: ${entries.size} (Anki .tsv)"
            setPtSize(8.5f)
            setTextColor(ReaderTheme.EINK_MUTED)
            setPadding(0, 0, 0, activity.dp(8))
        }
        root.addView(summary)

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, activity.dp(10))
        }
        fun actionBtn(label: String, onClick: () -> Unit): TextView = TextView(activity).apply {
            text = label
            setPtSize(8.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ReaderTheme.EINK_INK)
            gravity = Gravity.CENTER
            background = cardDrawable(ReaderTheme.EINK_CARD_BG, 8, ReaderTheme.EINK_BORDER)
            setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8))
            setOnClickListener { onClick() }
        }
        val saveBtn = actionBtn(L10n.t("💾 Anki .tsv 저장", "💾 Save Anki .tsv")) {
            if (entries.isEmpty()) {
                Toast.makeText(activity, L10n.t("저장된 단어가 없습니다.", "No saved words."), Toast.LENGTH_SHORT).show()
                return@actionBtn
            }
            scope.launch(Dispatchers.IO) {
                val tsv = buildAnkiTsv(entries)
                val ok = saveToDocuments(activity, "AetherSAGA_Vocabulary.tsv", tsv)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        activity,
                        if (ok) L10n.t("Documents/AetherSAGA_Vocab에 저장되었습니다.", "Saved to Documents/AetherSAGA_Vocab.")
                        else L10n.t("파일 저장에 실패했습니다.", "Failed to save file."),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        val shareBtn = actionBtn(L10n.t("↗ Anki 공유", "↗ Share Anki")) {
            if (entries.isEmpty()) {
                Toast.makeText(activity, L10n.t("저장된 단어가 없습니다.", "No saved words."), Toast.LENGTH_SHORT).show()
                return@actionBtn
            }
            scope.launch(Dispatchers.IO) {
                val tsv = buildAnkiTsv(entries)
                val f = File(ShareFileProvider.shareDir(activity), "AetherSAGA_Vocabulary.tsv").also {
                    it.writeText(tsv, Charsets.UTF_8)
                }
                val uri = ShareFileProvider.uriForFile(activity, f)
                withContext(Dispatchers.Main) {
                    try {
                        val intent = Intent(Intent.ACTION_SEND).apply {
                            type = "text/tab-separated-values"
                            putExtra(Intent.EXTRA_STREAM, uri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        activity.startActivity(Intent.createChooser(intent, L10n.t("Anki 단어장 공유", "Share Anki Deck")))
                    } catch (_: Throwable) {
                        Toast.makeText(activity, L10n.t("공유 앱을 열 수 없습니다.", "Could not open share sheet."), Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        btnRow.addView(saveBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = activity.dp(6) })
        btnRow.addView(shareBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(btnRow)

        val listBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        var dlg: AlertDialog? = null
        if (entries.isEmpty()) {
            listBox.addView(TextView(activity).apply {
                text = L10n.t("사전 조회 또는 본문 선택 메뉴에서 단어를 추가해 보세요.", "Add words from Dictionary lookup or text selection menu.")
                setPtSize(8.5f)
                setTextColor(ReaderTheme.EINK_MUTED)
                setPadding(activity.dp(4), activity.dp(16), activity.dp(4), activity.dp(16))
            })
        } else {
            for (e in entries.take(120)) {
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = cardDrawable(ReaderTheme.EINK_CARD_BG, 8, ReaderTheme.EINK_BORDER)
                    setPadding(activity.dp(12), activity.dp(9), activity.dp(12), activity.dp(9))
                }
                val headRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val wTv = TextView(activity).apply {
                    text = e.word
                    setPtSize(10f)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(ReaderTheme.EINK_INK)
                }
                val delTv = TextView(activity).apply {
                    text = "✕"
                    setPtSize(9f)
                    setTextColor(ReaderTheme.EINK_MUTED)
                    setPadding(activity.dp(8), activity.dp(2), activity.dp(4), activity.dp(2))
                    setOnClickListener {
                        dlg?.dismiss()
                        scope.launch {
                            withContext(Dispatchers.IO) { deleteWord(activity, e.word) }
                            if (!activity.isFinishing && !activity.isDestroyed) {
                                showDialog(activity, scope, onBack)
                            }
                        }
                    }
                }
                headRow.addView(wTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                headRow.addView(delTv)
                card.addView(headRow)
                if (e.definition.isNotBlank()) {
                    card.addView(TextView(activity).apply {
                        text = e.definition.take(220)
                        setPtSize(8.5f)
                        setTextColor(ReaderTheme.EINK_INK)
                        setPadding(0, activity.dp(3), 0, 0)
                    })
                }
                if (e.bookTitle.isNotBlank()) {
                    card.addView(TextView(activity).apply {
                        text = "📖 ${e.bookTitle}"
                        setPtSize(7.5f)
                        setTextColor(ReaderTheme.EINK_MUTED)
                        setPadding(0, activity.dp(3), 0, 0)
                    })
                }
                listBox.addView(card, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = activity.dp(6) })
            }
        }
        val scroll = ScrollView(activity).apply {
            addView(listBox)
            enableVisibleScrollbar()
        }
        root.addView(scroll, LinearLayout.LayoutParams(-1, activity.dp(320)))

        dlg = AlertDialog.Builder(activity)
            .setTitle(L10n.t("📝 단어장 (Vocabulary)", "📝 Vocabulary Builder"))
            .setView(root)
            .create()
        dlg.showWithOptimalWidth(activity, onBack = onBack)
    }

    private fun saveToDocuments(ctx: Context, fileName: String, content: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                    put(MediaStore.MediaColumns.MIME_TYPE, "text/tab-separated-values")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOCUMENTS + "/AetherSAGA_Vocab")
                }
                val uri = ctx.contentResolver.insert(MediaStore.Files.getContentUri("external"), values) ?: return false
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) } ?: return false
                true
            } else {
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "AetherSAGA_Vocab").apply { mkdirs() }
                File(dir, fileName).writeText(content, Charsets.UTF_8)
                true
            }
        } catch (_: Throwable) {
            try {
                val fallbackDir = File(ctx.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS), "AetherSAGA_Vocab").apply { mkdirs() }
                File(fallbackDir, fileName).writeText(content, Charsets.UTF_8)
                true
            } catch (_: Throwable) {
                false
            }
        }
    }
}
