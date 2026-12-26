package com.aether.reader.features.dict

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Environment
import android.text.Html
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.aether.reader.data.L10n
import com.aether.reader.app.ReaderTheme
import com.aether.reader.app.showWithOptimalWidth
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.util.Locale
import java.util.zip.GZIPInputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream

/**
 * Zero-dependency Offline StarDict (.ifo / .idx / .dict / .dict.dz) dictionary engine.
 * Designed for 2GB RAM E-Ink devices: uses a sparse jump index (every 64 entries) and
 * dictzip Random Access (RA) chunk seeking so 100k+ word dictionaries look up in <15ms with minimal RAM.
 */
object StarDictEngine {

    data class DictEntry(
        val dictName: String,
        val headword: String,
        val definition: String
    )

    private data class DictMeta(
        val bookName: String,
        val idxFile: File,
        val dictFile: File,
        val isDictZip: Boolean,
        val offsetBits: Int,
        val sameTypeSequence: String
    )

    private data class SparseMark(val wordBytes: ByteArray, val idxBytePos: Long)

    private fun stardictStrcmp(a: ByteArray, b: ByteArray): Int {
        val len = minOf(a.size, b.size)
        for (i in 0 until len) {
            var ba = a[i].toInt() and 0xFF
            var bb = b[i].toInt() and 0xFF
            if (ba in 65..90) ba += 32 // ASCII A..Z -> a..z
            if (bb in 65..90) bb += 32
            if (ba != bb) return ba - bb
        }
        if (a.size != b.size) return a.size - b.size
        // Tie-break by raw unsigned strcmp (StarDict standard)
        for (i in 0 until len) {
            val ba = a[i].toInt() and 0xFF
            val bb = b[i].toInt() and 0xFF
            if (ba != bb) return ba - bb
        }
        return 0
    }

    private data class LoadedDict(
        val meta: DictMeta,
        val sparseMarks: List<SparseMark>,
        val dzHeader: DictZipHeader?
    )

    private data class DictZipHeader(
        val chunkLength: Int,
        val chunkSizes: IntArray,
        val dataStartOffset: Long
    )

    @Volatile
    private var cachedDicts: List<LoadedDict>? = null
    @Volatile
    private var lastScanTime: Long = 0L

    fun searchDirectories(context: Context): List<File> {
        val dirs = LinkedHashSet<File>()
        try {
            val docs = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
            if (docs != null) dirs.add(File(docs, "AetherSAGA/dicts"))
        } catch (_: Throwable) {}
        try {
            context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)?.let {
                dirs.add(File(it, "dicts"))
            }
        } catch (_: Throwable) {}
        dirs.add(File(context.filesDir, "dicts"))
        // Common E-Ink / KOReader / StarDict folders
        try {
            val ext = Environment.getExternalStorageDirectory()
            if (ext != null) {
                dirs.add(File(ext, "dicts"))
                dirs.add(File(ext, "StarDict/dic"))
                dirs.add(File(ext, "koreader/data/dict"))
            }
        } catch (_: Throwable) {}
        return dirs.toList()
    }

    fun invalidateCache() {
        cachedDicts = null
        lastScanTime = 0L
    }

    private fun getDictionaries(context: Context): List<LoadedDict> {
        val now = System.currentTimeMillis()
        val existing = cachedDicts
        if (existing != null && (now - lastScanTime) < 60_000L) return existing

        val found = ArrayList<LoadedDict>()
        val seenIfo = HashSet<String>()
        for (root in searchDirectories(context)) {
            if (!root.exists() || !root.isDirectory) continue
            scanDirRecursive(root, 0, seenIfo, found)
        }
        cachedDicts = found
        lastScanTime = now
        return found
    }

    private fun scanDirRecursive(dir: File, depth: Int, seen: MutableSet<String>, out: MutableList<LoadedDict>) {
        if (depth > 3) return
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (f.isDirectory) {
                scanDirRecursive(f, depth + 1, seen, out)
            } else if (f.name.endsWith(".ifo", ignoreCase = true)) {
                val key = f.canonicalPath
                if (seen.add(key)) {
                    loadDictFromIfo(f)?.let { out.add(it) }
                }
            }
        }
    }

    private fun loadDictFromIfo(ifoFile: File): LoadedDict? {
        val basePath = ifoFile.absolutePath.dropLast(4)
        val idxFile = File("$basePath.idx").takeIf { it.exists() && it.isFile } ?: return null
        val dzFile = File("$basePath.dict.dz").takeIf { it.exists() && it.isFile }
        val rawFile = File("$basePath.dict").takeIf { it.exists() && it.isFile }
        val dictFile = dzFile ?: rawFile ?: return null

        var bookName = ifoFile.nameWithoutExtension
        var offsetBits = 32
        var sameType = "m"
        try {
            ifoFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (line in lines) {
                    val eq = line.indexOf('=')
                    if (eq <= 0) continue
                    val k = line.substring(0, eq).trim()
                    val v = line.substring(eq + 1).trim()
                    when (k) {
                        "bookname" -> if (v.isNotBlank()) bookName = v
                        "idxoffsetbits" -> offsetBits = v.toIntOrNull() ?: 32
                        "sametypesequence" -> sameType = v
                    }
                }
            }
        } catch (_: Throwable) {
            return null
        }

        val marks = buildSparseIndex(idxFile, offsetBits)
        val dzHeader = if (dzFile != null) parseDictZipHeader(dzFile) else null
        return LoadedDict(
            meta = DictMeta(bookName, idxFile, dictFile, dzFile != null, offsetBits, sameType),
            sparseMarks = marks,
            dzHeader = dzHeader
        )
    }

    private fun buildSparseIndex(idxFile: File, offsetBits: Int): List<SparseMark> {
        val marks = ArrayList<SparseMark>(512)
        val extraBytes = if (offsetBits == 64) 12 else 8
        try {
            java.io.BufferedInputStream(FileInputStream(idxFile), 65536).use { bis ->
                val wordBuf = ByteArrayOutputStream(64)
                var pos = 0L
                var count = 0
                while (true) {
                    val startPos = pos
                    wordBuf.reset()
                    var b = bis.read()
                    if (b < 0) break
                    while (b > 0) {
                        if (wordBuf.size() < 512) wordBuf.write(b)
                        pos++
                        b = bis.read()
                        if (b < 0) break
                    }
                    if (b < 0) break
                    pos++ // NUL byte
                    var skipped = 0
                    while (skipped < extraBytes) {
                        val s = bis.read()
                        if (s < 0) break
                        skipped++
                    }
                    if (skipped < extraBytes) break
                    pos += extraBytes
                    if (count % 64 == 0) {
                        marks.add(SparseMark(wordBuf.toByteArray(), startPos))
                    }
                    count++
                }
            }
        } catch (_: Throwable) {}
        return marks
    }

    /** Extracts a clean headword candidate from a user-selected phrase or sentence. */
    fun extractLookupWord(raw: String): String {
        val cleaned = raw.trim()
            .replace(Regex("""^[“”"'‘’(\[{\s,.;:!?]+"""), "")
            .replace(Regex("""[“”"'‘’)\]}\s,.;:!?]+$"""), "")
        val firstToken = cleaned.split(Regex("""\s+""")).firstOrNull()?.trim().orEmpty()
        return firstToken.replace(Regex("""^[^\p{L}\p{N}]+|[^\p{L}\p{N}]+$"""), "")
    }

    private fun candidateForms(word: String): List<String> {
        val w = word.trim()
        if (w.isEmpty()) return emptyList()
        val forms = LinkedHashSet<String>()
        forms.add(w)
        val lower = w.lowercase(Locale.ROOT)
        forms.add(lower)
        // Simple English inflection stripping
        if (lower.length > 4) {
            if (lower.endsWith("ies")) forms.add(lower.dropLast(3) + "y")
            if (lower.endsWith("es")) forms.add(lower.dropLast(2))
            if (lower.endsWith("s")) forms.add(lower.dropLast(1))
            if (lower.endsWith("ing")) {
                forms.add(lower.dropLast(3))
                forms.add(lower.dropLast(3) + "e")
            }
            if (lower.endsWith("ed")) {
                forms.add(lower.dropLast(2))
                forms.add(lower.dropLast(1))
            }
        }
        // Simple Korean particle stripping
        val koParticles = listOf("에서는", "으로", "에서", "에게", "부터", "까지", "처럼", "은", "는", "이", "가", "을", "를", "에", "의", "로", "와", "과", "도", "만")
        for (p in koParticles) {
            if (w.length > p.length + 1 && w.endsWith(p)) {
                forms.add(w.dropLast(p.length))
            }
        }
        return forms.toList()
    }

    fun lookup(context: Context, query: String): Pair<Int, List<DictEntry>> {
        val dicts = getDictionaries(context)
        if (dicts.isEmpty()) return 0 to emptyList()
        val forms = candidateForms(query)
        if (forms.isEmpty()) return dicts.size to emptyList()

        val results = ArrayList<DictEntry>()
        for (dict in dicts) {
            var matched: DictEntry? = null
            for (form in forms) {
                matched = lookupInDict(dict, form)
                if (matched != null) break
            }
            if (matched != null) results.add(matched)
        }
        return dicts.size to results
    }

    private fun lookupInDict(dict: LoadedDict, query: String): DictEntry? {
        val targetBytes = query.toByteArray(Charsets.UTF_8)
        val marks = dict.sparseMarks
        if (marks.isEmpty()) return null

        // Binary search sparse marks using StarDict g_ascii_strcasecmp + strcmp collation
        var lo = 0
        var hi = marks.size - 1
        var blockIdx = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val cmp = stardictStrcmp(marks[mid].wordBytes, targetBytes)
            if (cmp <= 0) {
                blockIdx = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        // Check blockIdx and blockIdx-1 (handles ASCII/Unicode case collation differences in StarDict .idx)
        val startIdx = (blockIdx - 1).coerceAtLeast(0)
        val startByte = marks[startIdx].idxBytePos
        val endByte = if (blockIdx + 2 < marks.size) marks[blockIdx + 2].idxBytePos else dict.meta.idxFile.length()

        val readLen = (endByte - startByte).coerceIn(0L, 256 * 1024L).toInt()
        if (readLen <= 0) return null

        val buf = ByteArray(readLen)
        try {
            RandomAccessFile(dict.meta.idxFile, "r").use { raf ->
                raf.seek(startByte)
                raf.readFully(buf)
            }
        } catch (_: Throwable) {
            return null
        }

        val is64 = dict.meta.offsetBits == 64
        val extra = if (is64) 12 else 8
        var pos = 0
        while (pos < buf.size) {
            val wStart = pos
            var nul = pos
            while (nul < buf.size && buf[nul] != 0.toByte()) nul++
            if (nul + 1 + extra > buf.size) break
            val headword = String(buf, wStart, nul - wStart, Charsets.UTF_8)
            val dataOffset: Long
            val dataSize: Int
            if (is64) {
                dataOffset = readLongBE(buf, nul + 1)
                dataSize = readIntBE(buf, nul + 9)
            } else {
                dataOffset = readIntBE(buf, nul + 1).toLong() and 0xFFFFFFFFL
                dataSize = readIntBE(buf, nul + 5)
            }
            if (headword.equals(query, ignoreCase = true)) {
                val rawDef = readDefinition(dict, dataOffset, dataSize) ?: return null
                return DictEntry(dict.meta.bookName, headword, cleanDefinition(rawDef, dict.meta.sameTypeSequence))
            }
            pos = nul + 1 + extra
        }
        return null
    }

    private fun readDefinition(dict: LoadedDict, offset: Long, size: Int): String? {
        if (offset < 0L || size <= 0 || size > 512 * 1024) return null
        return try {
            if (!dict.meta.isDictZip) {
                val out = ByteArray(size)
                RandomAccessFile(dict.meta.dictFile, "r").use { raf ->
                    if (offset + size > raf.length()) return null
                    raf.seek(offset)
                    raf.readFully(out)
                }
                String(out, Charsets.UTF_8)
            } else if (dict.dzHeader != null) {
                readDictZipRange(dict.meta.dictFile, dict.dzHeader, offset, size)?.let { String(it, Charsets.UTF_8) }
            } else {
                // Fallback for plain .gz without RA header
                GZIPInputStream(FileInputStream(dict.meta.dictFile)).use { gz ->
                    var skipped = 0L
                    val discard = ByteArray(4096)
                    while (skipped < offset) {
                        val s = gz.skip(offset - skipped)
                        if (s > 0) {
                            skipped += s
                        } else {
                            val r = gz.read(discard, 0, minOf(discard.size.toLong(), offset - skipped).toInt())
                            if (r <= 0) return null
                            skipped += r
                        }
                    }
                    val out = ByteArray(size)
                    var read = 0
                    while (read < size) {
                        val r = gz.read(out, read, size - read)
                        if (r <= 0) break
                        read += r
                    }
                    if (read <= 0) null else String(out, 0, read, Charsets.UTF_8)
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** Parses RFC 1952 gzip header + dictzip RA extra field for O(1) random-access chunk decompression. */
    private fun parseDictZipHeader(file: File): DictZipHeader? {
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val fileLen = raf.length()
                if (fileLen < 18L) return null
                fun readU8(): Int {
                    val v = raf.read()
                    if (v < 0) throw java.io.EOFException()
                    return v
                }
                fun readU16LE(): Int = readU8() or (readU8() shl 8)

                if (readU8() != 0x1f || readU8() != 0x8b) return null
                if (readU8() != 8) return null // deflate
                val flg = readU8()
                if (raf.skipBytes(6) < 6) return null // mtime(4) + xfl(1) + os(1)

                var chunkLength = 0
                var chunkSizes: IntArray? = null

                if ((flg and 0x04) != 0) { // FEXTRA
                    val xlen = readU16LE()
                    val extraEnd = raf.filePointer + xlen
                    if (extraEnd > fileLen) return null
                    while (raf.filePointer + 4 <= extraEnd) {
                        val si1 = readU8()
                        val si2 = readU8()
                        val slen = readU16LE()
                        if (raf.filePointer + slen > extraEnd) return null
                        if (si1 == 'R'.code && si2 == 'A'.code && slen >= 6) {
                            val ver = readU16LE()
                            if (ver == 1) {
                                chunkLength = readU16LE()
                                val chunkCount = readU16LE()
                                if (chunkCount <= 0 || raf.filePointer + chunkCount * 2L > extraEnd) return null
                                val sizes = IntArray(chunkCount)
                                for (i in 0 until chunkCount) {
                                    sizes[i] = readU16LE()
                                }
                                chunkSizes = sizes
                            }
                            raf.seek(extraEnd)
                            break
                        } else {
                            if (raf.skipBytes(slen) < slen) return null
                        }
                    }
                    raf.seek(extraEnd)
                }
                if ((flg and 0x08) != 0) { // FNAME
                    while (true) {
                        val c = raf.read()
                        if (c < 0) return null
                        if (c == 0) break
                    }
                }
                if ((flg and 0x10) != 0) { // FCOMMENT
                    while (true) {
                        val c = raf.read()
                        if (c < 0) return null
                        if (c == 0) break
                    }
                }
                if ((flg and 0x02) != 0) { // FHCRC
                    if (raf.skipBytes(2) < 2) return null
                }
                val sizes = chunkSizes ?: return null
                if (chunkLength <= 0 || raf.filePointer >= fileLen) return null
                DictZipHeader(chunkLength, sizes, raf.filePointer)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun readDictZipRange(file: File, header: DictZipHeader, offset: Long, size: Int): ByteArray? {
        val firstChunk = (offset / header.chunkLength).toInt()
        val lastChunk = ((offset + size - 1) / header.chunkLength).toInt()
        if (firstChunk < 0 || lastChunk >= header.chunkSizes.size) return null

        var compPos = header.dataStartOffset
        for (i in 0 until firstChunk) compPos += header.chunkSizes[i]

        val out = ByteArrayOutputStream(size + 64)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(compPos)
            for (c in firstChunk..lastChunk) {
                val cSize = header.chunkSizes[c]
                val compressed = ByteArray(cSize)
                raf.readFully(compressed)
                val inflater = Inflater(true) // raw deflate stream per dictzip chunk
                try {
                    InflaterInputStream(ByteArrayInputStream(compressed), inflater).use { iis ->
                        val tmp = ByteArray(4096)
                        while (true) {
                            val r = iis.read(tmp)
                            if (r <= 0) break
                            out.write(tmp, 0, r)
                        }
                    }
                } finally {
                    inflater.end()
                }
            }
        }
        val all = out.toByteArray()
        val startInBuf = (offset - firstChunk.toLong() * header.chunkLength).toInt().coerceIn(0, all.size)
        val copyLen = size.coerceAtMost(all.size - startInBuf)
        if (copyLen <= 0) return null
        return all.copyOfRange(startInBuf, startInBuf + copyLen)
    }

    private fun cleanDefinition(raw: String, sameType: String): String {
        val text = if (sameType.contains('h', true) || sameType.contains('x', true) || raw.contains("<br", true) || raw.contains("<p", true)) {
            try { Html.fromHtml(raw, Html.FROM_HTML_MODE_COMPACT).toString() } catch (_: Throwable) { raw.replace(Regex("<[^>]+>"), "") }
        } else {
            raw
        }
        return text.replace(Regex("""\n{3,}"""), "\n\n").trim()
    }

    private fun readIntBE(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or
            ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or
            (b[o + 3].toInt() and 0xFF)

    private fun readLongBE(b: ByteArray, o: Int): Long =
        ((readIntBE(b, o).toLong() and 0xFFFFFFFFL) shl 32) or
            (readIntBE(b, o + 4).toLong() and 0xFFFFFFFFL)

    /** Displays an E-Ink/LCD adaptive offline StarDict lookup dialog. */
    fun showDialog(
        context: Context,
        initialQuery: String,
        dictCount: Int,
        entries: List<DictEntry>,
        isDark: Boolean,
        isLcd: Boolean,
        onRequery: (String) -> Unit,
        onSaveToVocab: ((headword: String, definition: String) -> Unit)? = null
    ) {
        val dp = { v: Int -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt() }
        val bg = if (isDark) ReaderTheme.DARK_SURFACE else ReaderTheme.EINK_PAPER
        val fg = if (isDark) ReaderTheme.DARK_TEXT else ReaderTheme.EINK_INK
        val muted = if (isDark) ReaderTheme.DARK_MUTED else ReaderTheme.EINK_MUTED
        val border = if (isDark) ReaderTheme.DARK_BORDER else ReaderTheme.EINK_INK

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            setBackgroundColor(bg)
        }

        // Search bar row
        val searchRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val input = EditText(context).apply {
            setText(initialQuery)
            setTextColor(fg)
            setHintTextColor(muted)
            hint = L10n.t("단어 입력...", "Enter word...")
            setSingleLine(true)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(bg)
                setStroke(dp(1).coerceAtLeast(1), border)
                cornerRadius = dp(4).toFloat()
            }
        }
        val searchBtn = TextView(context).apply {
            text = L10n.t("검색", "Look up")
            setTextColor(bg)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = ReaderTheme.uiFontBold
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(9), dp(14), dp(9))
            background = GradientDrawable().apply {
                setColor(fg)
                cornerRadius = dp(4).toFloat()
            }
        }
        searchRow.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(8) })
        searchRow.addView(searchBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(searchRow, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(12) })

        val scroll = ScrollView(context)
        val contentBox = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        if (dictCount == 0) {
            val guide = TextView(context).apply {
                text = L10n.t(
                    "설치된 오프라인 사전(StarDict)이 없습니다.\n\n" +
                        "아래 폴더 중 하나에 StarDict 사전 파일(.ifo, .idx, .dict 또는 .dict.dz)을 복사하면 Wi-Fi 없이 즉시 단어 뜻을 조회할 수 있습니다:\n\n" +
                        "• Documents/AetherSAGA/dicts/\n" +
                        "• /sdcard/dicts/\n" +
                        "• /sdcard/koreader/data/dict/",
                    "No offline StarDict dictionaries found.\n\n" +
                        "Copy StarDict files (.ifo, .idx, .dict or .dict.dz) into one of these folders for instant offline lookup:\n\n" +
                        "• Documents/AetherSAGA/dicts/\n" +
                        "• /sdcard/dicts/\n" +
                        "• /sdcard/koreader/data/dict/"
                )
                setTextColor(fg)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setLineSpacing(0f, 1.35f)
            }
            contentBox.addView(guide)
        } else if (entries.isEmpty()) {
            val emptyTv = TextView(context).apply {
                text = L10n.t(
                    "“$initialQuery”에 대한 검색 결과가 없습니다. (설치된 사전 ${dictCount}권)\n상단 입력창에서 원형 단어로 다시 검색해 보세요.",
                    "No entry found for \"$initialQuery\" ($dictCount dictionaries installed).\nTry searching the base form above."
                )
                setTextColor(muted)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setLineSpacing(0f, 1.35f)
            }
            contentBox.addView(emptyTv)
        } else {
            for (e in entries) {
                val card = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(10), dp(10), dp(10), dp(10))
                    background = GradientDrawable().apply {
                        setColor(bg)
                        setStroke(dp(1).coerceAtLeast(1), border)
                        cornerRadius = dp(6).toFloat()
                    }
                }
                val headerRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                }
                val header = TextView(context).apply {
                    text = "${e.headword}  ·  ${e.dictName}"
                    setTextColor(fg)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    typeface = ReaderTheme.uiFontBold
                }
                headerRow.addView(header, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                if (onSaveToVocab != null) {
                    val addVocabBtn = TextView(context).apply {
                        text = L10n.t("+ 단어장", "+ Add to Vocabulary")
                        setTextColor(fg)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = ReaderTheme.uiFontBold
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                        background = GradientDrawable().apply {
                            setColor(bg)
                            setStroke(dp(1).coerceAtLeast(1), border)
                            cornerRadius = dp(6).toFloat()
                        }
                        setOnClickListener {
                            onSaveToVocab(e.headword, e.definition)
                            isEnabled = false
                            alpha = 0.5f
                        }
                    }
                    headerRow.addView(addVocabBtn)
                }
                val defTv = TextView(context).apply {
                    text = e.definition
                    setTextColor(fg)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setLineSpacing(0f, 1.35f)
                    setPadding(0, dp(6), 0, 0)
                }
                card.addView(headerRow)
                card.addView(defTv)
                contentBox.addView(card, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) })
            }
        }
        scroll.addView(contentBox)
        root.addView(scroll, LinearLayout.LayoutParams(-1, dp(300)))

        val dlg = AlertDialog.Builder(context)
            .setTitle(L10n.t("📖 오프라인 사전 (StarDict)", "📖 Offline Dictionary (StarDict)"))
            .setView(root)
            .setNegativeButton(L10n.t("닫기", "Close"), null)
            .create()

        searchBtn.setOnClickListener {
            val q = input.text?.toString()?.trim().orEmpty()
            if (q.isNotEmpty()) {
                dlg.dismiss()
                onRequery(q)
            }
        }
        dlg.showWithOptimalWidth(context, enforceBalancedMargins = !isLcd)
    }
}
