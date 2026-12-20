package com.aether.reader.engine

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.Inflater

/**
 * Zero-dependency lightweight PDF text layer extractor for in-book search and text copying.
 * Parses FlateDecode & uncompressed PDF content streams (Tj / TJ / ' / " operators) and
 * ToUnicode CMap tables (beginbfchar / beginbfrange) with strict memory bounds for 2GB RAM E-Ink devices.
 */
object PdfTextExtractor {

    private const val MAX_FILE_SCAN_BYTES = 24 * 1024 * 1024 // 24 MB cap for in-memory stream index
    private const val MAX_STREAM_INFLATE_BYTES = 512 * 1024  // 512 KB cap per single content stream

    /**
     * Extracts plain text per PDF page (0-based list) from [file].
     * Returns an empty list for scanned/image-only PDFs or unsupported encrypted PDFs.
     */
    fun extractPagesText(file: File): List<String> {
        if (!file.exists() || !file.isFile || file.length() <= 0L || file.length() > MAX_FILE_SCAN_BYTES) {
            return emptyList()
        }
        return try {
            val bytes = RandomAccessFile(file, "r").use { raf ->
                val arr = ByteArray(raf.length().toInt())
                raf.readFully(arr)
                arr
            }
            extractPagesTextFromBytes(bytes)
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Pure-JVM entry point for unit testing and direct byte-array extraction. */
    fun extractPagesTextFromBytes(pdfBytes: ByteArray): List<String> {
        if (pdfBytes.size < 16) return emptyList()
        val latin = String(pdfBytes, Charsets.ISO_8859_1)
        if (!latin.contains("%PDF-")) return emptyList()
        // Encrypted PDFs cannot be decoded without decryption key
        if (Regex("""/Encrypt\b""").containsMatchIn(latin)) return emptyList()

        // 1. Index all indirect objects "N G obj ... endobj"
        val objMap = HashMap<Int, Pair<Int, Int>>() // objNum -> (startOffset, endOffset)
        val objRegex = Regex("""(?:^|[\r\n])(\d+)\s+\d+\s+obj\b""")
        val matches = objRegex.findAll(latin).toList()
        for (i in matches.indices) {
            val objNum = matches[i].groupValues[1].toIntOrNull() ?: continue
            val start = matches[i].range.last + 1
            val endLimit = if (i + 1 < matches.size) matches[i + 1].range.first else latin.length
            val endIdx = latin.indexOf("endobj", start)
            val end = if (endIdx in start..endLimit) endIdx else endLimit
            objMap[objNum] = start to end
        }

        // 2. Collect ToUnicode CMap mappings separated by codespace width (1-byte vs 2-byte)
        // so 2-byte CJK CMaps never corrupt 1-byte Latin literal strings.
        val cmap1Byte = HashMap<Int, String>()
        val cmap2Byte = HashMap<Int, String>()
        for ((_, range) in objMap) {
            val header = latin.substring(range.first, minOf(range.second, range.first + 512))
            if (header.contains("beginbfchar") || header.contains("beginbfrange") || header.contains("/FlateDecode")) {
                val streamData = extractStreamBytes(pdfBytes, latin, range.first, range.second) ?: continue
                if (streamData.size > 256 * 1024) continue
                val text = String(streamData, Charsets.ISO_8859_1)
                if (text.contains("beginbfchar") || text.contains("beginbfrange")) {
                    parseCMap(text, cmap1Byte, cmap2Byte)
                }
            }
        }

        // 3. Resolve true PDF page order via /Catalog -> /Pages -> /Kids tree (fallback to objNum sort)
        val pageObjNums = resolvePageOrder(latin, objMap)
        val pageTexts = ArrayList<String>(pageObjNums.size)

        for (pageNum in pageObjNums) {
            val range = objMap[pageNum] ?: continue
            val dict = latin.substring(range.first, range.second)
            val contentRefs = extractContentsRefs(dict)
            if (contentRefs.isEmpty()) {
                pageTexts.add("")
                continue
            }
            val sb = StringBuilder()
            for (refNum in contentRefs) {
                val cRange = objMap[refNum] ?: continue
                val streamBytes = extractStreamBytes(pdfBytes, latin, cRange.first, cRange.second) ?: continue
                val extracted = parseContentStream(String(streamBytes, Charsets.ISO_8859_1), cmap1Byte, cmap2Byte)
                if (extracted.isNotBlank()) {
                    if (sb.isNotEmpty()) sb.append('\n')
                    sb.append(extracted)
                }
            }
            pageTexts.add(sb.toString().trim())
        }

        return pageTexts
    }

    private fun resolvePageOrder(latin: String, objMap: Map<Int, Pair<Int, Int>>): List<Int> {
        val pageTypeRegex = Regex("""/Type\s*/Page\b(?!s)""")
        val pagesTypeRegex = Regex("""/Type\s*/Pages\b""")
        val catalogTypeRegex = Regex("""/Type\s*/Catalog\b""")
        val pagesRefRegex = Regex("""/Pages\s+(\d+)\s+\d+\s+R""")
        val kidsRegex = Regex("""/Kids\s*\[([^\]]+)]""")
        val refRegex = Regex("""(\d+)\s+\d+\s+R""")

        // Locate root /Pages node from /Catalog, or fallback to a /Pages node without /Parent
        var rootPagesObj: Int? = null
        for ((_, range) in objMap) {
            val snippet = latin.substring(range.first, minOf(range.second, range.first + 1024))
            if (catalogTypeRegex.containsMatchIn(snippet)) {
                rootPagesObj = pagesRefRegex.find(snippet)?.groupValues?.get(1)?.toIntOrNull()
                if (rootPagesObj != null) break
            }
        }
        if (rootPagesObj == null) {
            for ((objNum, range) in objMap) {
                val snippet = latin.substring(range.first, minOf(range.second, range.first + 1024))
                if (pagesTypeRegex.containsMatchIn(snippet) && !snippet.contains("/Parent")) {
                    rootPagesObj = objNum
                    break
                }
            }
        }

        if (rootPagesObj != null) {
            val ordered = ArrayList<Int>()
            val visited = HashSet<Int>()
            fun walk(nodeObj: Int) {
                if (!visited.add(nodeObj) || ordered.size >= 10000) return
                val range = objMap[nodeObj] ?: return
                val dict = latin.substring(range.first, minOf(range.second, range.first + 4096))
                if (pageTypeRegex.containsMatchIn(dict)) {
                    ordered.add(nodeObj)
                    return
                }
                val kidsMatch = kidsRegex.find(dict) ?: return
                for (m in refRegex.findAll(kidsMatch.groupValues[1])) {
                    val child = m.groupValues[1].toIntOrNull() ?: continue
                    walk(child)
                }
            }
            walk(rootPagesObj)
            if (ordered.isNotEmpty()) return ordered
        }

        // Fallback: sorted by object number
        val fallback = ArrayList<Int>()
        for ((objNum, range) in objMap.entries.sortedBy { it.key }) {
            val snippet = latin.substring(range.first, minOf(range.second, range.first + 1024))
            if (pageTypeRegex.containsMatchIn(snippet)) {
                fallback.add(objNum)
            }
        }
        return fallback
    }

    private fun extractContentsRefs(pageDict: String): List<Int> {
        val out = mutableListOf<Int>()
        val arrayMatch = Regex("""/Contents\s*\[([^\]]+)]""").find(pageDict)
        if (arrayMatch != null) {
            Regex("""(\d+)\s+\d+\s+R""").findAll(arrayMatch.groupValues[1]).forEach { m ->
                m.groupValues[1].toIntOrNull()?.let { out.add(it) }
            }
            return out
        }
        val singleMatch = Regex("""/Contents\s+(\d+)\s+\d+\s+R""").find(pageDict)
        if (singleMatch != null) {
            singleMatch.groupValues[1].toIntOrNull()?.let { out.add(it) }
        }
        return out
    }

    private fun extractStreamBytes(pdfBytes: ByteArray, latin: String, objStart: Int, objEnd: Int): ByteArray? {
        val streamKeyword = latin.indexOf("stream", objStart)
        if (streamKeyword < 0 || streamKeyword >= objEnd) return null
        val dictPart = latin.substring(objStart, streamKeyword)
        var dataStart = streamKeyword + 6
        if (dataStart < objEnd && pdfBytes[dataStart] == '\r'.code.toByte()) dataStart++
        if (dataStart < objEnd && pdfBytes[dataStart] == '\n'.code.toByte()) dataStart++
        val endStream = latin.indexOf("endstream", dataStart)
        if (endStream < 0 || endStream > objEnd || endStream <= dataStart) return null

        val rawLen = endStream - dataStart
        if (rawLen <= 0 || rawLen > MAX_STREAM_INFLATE_BYTES * 2) return null

        val isFlate = dictPart.contains("/FlateDecode")
        return if (isFlate) {
            inflateBounded(pdfBytes, dataStart, rawLen)
        } else {
            pdfBytes.copyOfRange(dataStart, endStream)
        }
    }

    private fun inflateBounded(src: ByteArray, offset: Int, length: Int): ByteArray? {
        val inflater = Inflater()
        return try {
            inflater.setInput(src, offset, length)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0
            while (!inflater.finished() && total < MAX_STREAM_INFLATE_BYTES) {
                val n = inflater.inflate(buf)
                if (n <= 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) break
                    break
                }
                out.write(buf, 0, n)
                total += n
            }
            out.toByteArray()
        } catch (_: Throwable) {
            null
        } finally {
            inflater.end()
        }
    }

    private fun parseCMap(cmap: String, map1Byte: HashMap<Int, String>, map2Byte: HashMap<Int, String>) {
        // beginbfchar ... endbfchar: <srcHex> <dstHex>
        val bfCharRegex = Regex("""beginbfchar\s*(.*?)\s*endbfchar""", RegexOption.DOT_MATCHES_ALL)
        val pairRegex = Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>""")
        for (block in bfCharRegex.findAll(cmap)) {
            for (m in pairRegex.findAll(block.groupValues[1])) {
                val srcHex = m.groupValues[1]
                val code = srcHex.toIntOrNull(16) ?: continue
                val unicode = decodeHexUtf16(m.groupValues[2])
                if (unicode.isNotEmpty()) {
                    if (srcHex.length <= 2) map1Byte[code] = unicode else map2Byte[code] = unicode
                }
            }
        }
        // beginbfrange ... endbfrange: <start> <end> <dstStart>
        val bfRangeRegex = Regex("""beginbfrange\s*(.*?)\s*endbfrange""", RegexOption.DOT_MATCHES_ALL)
        val rangeRegex = Regex("""<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>\s*<([0-9A-Fa-f]+)>""")
        for (block in bfRangeRegex.findAll(cmap)) {
            for (m in rangeRegex.findAll(block.groupValues[1])) {
                val startHex = m.groupValues[1]
                val start = startHex.toIntOrNull(16) ?: continue
                val end = m.groupValues[2].toIntOrNull(16) ?: continue
                var dst = m.groupValues[3].toIntOrNull(16) ?: continue
                val targetMap = if (startHex.length <= 2) map1Byte else map2Byte
                if (end - start in 0..256) {
                    for (code in start..end) {
                        if (Character.isValidCodePoint(dst)) {
                            targetMap[code] = String(Character.toChars(dst))
                        }
                        dst++
                    }
                }
            }
        }
    }

    private fun decodeHexUtf16(hex: String): String {
        val clean = if (hex.length % 2 == 1) "0$hex" else hex
        val bytes = ByteArray(clean.length / 2)
        for (i in bytes.indices) {
            bytes[i] = clean.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: 0
        }
        return if (bytes.size >= 2 && bytes.size % 2 == 0) {
            String(bytes, Charsets.UTF_16BE)
        } else {
            String(bytes, Charsets.ISO_8859_1)
        }
    }

    internal fun parseContentStream(stream: String, cmap: Map<Int, String>): String =
        parseContentStream(stream, cmap, cmap)

    internal fun parseContentStream(stream: String, cmap1Byte: Map<Int, String>, cmap2Byte: Map<Int, String>): String {
        val out = StringBuilder()
        var i = 0
        val len = stream.length
        while (i < len) {
            val ch = stream[i]
            when {
                ch == '(' -> {
                    val (lit, nextIdx) = readLiteralString(stream, i)
                    i = nextIdx
                    val op = peekOperator(stream, i)
                    if (op == "Tj" || op == "'" || op == "\"") {
                        if (op == "'" || op == "\"") out.append('\n')
                        out.append(decodePdfString(lit, cmap1Byte))
                    }
                }
                ch == '<' && i + 1 < len && stream[i + 1] != '<' -> {
                    val end = stream.indexOf('>', i + 1)
                    if (end > i) {
                        val hex = stream.substring(i + 1, end).replace(Regex("\\s+"), "")
                        i = end + 1
                        val op = peekOperator(stream, i)
                        if (op == "Tj" || op == "'" || op == "\"") {
                            if (op == "'" || op == "\"") out.append('\n')
                            out.append(decodeHexString(hex, cmap1Byte, cmap2Byte))
                        }
                    } else {
                        i++
                    }
                }
                ch == '[' -> {
                    val (arrText, nextIdx) = readTjArray(stream, i, cmap1Byte, cmap2Byte)
                    i = nextIdx
                    if (peekOperator(stream, i) == "TJ") {
                        out.append(arrText)
                    }
                }
                ch == 'T' && i + 1 < len && (stream[i + 1] == '*' || stream[i + 1] == 'd' || stream[i + 1] == 'D') -> {
                    if (out.isNotEmpty() && !out.endsWith("\n") && !out.endsWith(" ")) {
                        out.append(if (stream[i + 1] == '*') '\n' else ' ')
                    }
                    i += 2
                }
                else -> i++
            }
        }
        return out.toString()
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex(" *\\n+ *"), "\n")
            .trim()
    }

    private fun readLiteralString(s: String, start: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var i = start + 1
        var depth = 1
        while (i < s.length && depth > 0) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                val next = s[i + 1]
                when (next) {
                    'n' -> { sb.append('\n'); i += 2 }
                    'r' -> { sb.append('\r'); i += 2 }
                    't' -> { sb.append('\t'); i += 2 }
                    '(', ')', '\\' -> { sb.append(next); i += 2 }
                    in '0'..'7' -> {
                        var oct = 0
                        var k = 0
                        while (k < 3 && i + 1 + k < s.length && s[i + 1 + k] in '0'..'7') {
                            oct = oct * 8 + (s[i + 1 + k] - '0')
                            k++
                        }
                        sb.append(oct.toChar())
                        i += 1 + k
                    }
                    else -> { sb.append(next); i += 2 }
                }
            } else if (c == '(') {
                depth++
                sb.append(c)
                i++
            } else if (c == ')') {
                depth--
                if (depth > 0) sb.append(c)
                i++
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString() to i
    }

    private fun readTjArray(s: String, start: Int, cmap1Byte: Map<Int, String>, cmap2Byte: Map<Int, String>): Pair<String, Int> {
        val sb = StringBuilder()
        var i = start + 1
        while (i < s.length && s[i] != ']') {
            when {
                s[i] == '(' -> {
                    val (lit, nextIdx) = readLiteralString(s, i)
                    sb.append(decodePdfString(lit, cmap1Byte))
                    i = nextIdx
                }
                s[i] == '<' -> {
                    val end = s.indexOf('>', i + 1)
                    if (end > i) {
                        val hex = s.substring(i + 1, end).replace(Regex("\\s+"), "")
                        sb.append(decodeHexString(hex, cmap1Byte, cmap2Byte))
                        i = end + 1
                    } else {
                        i++
                    }
                }
                s[i] == '-' || s[i].isDigit() -> {
                    val numStart = i
                    i++
                    while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
                    val kern = s.substring(numStart, i).toFloatOrNull() ?: 0f
                    if (kern < -180f && sb.isNotEmpty() && !sb.endsWith(" ")) {
                        sb.append(' ')
                    }
                }
                else -> i++
            }
        }
        return sb.toString() to (if (i < s.length) i + 1 else i)
    }

    private fun peekOperator(s: String, start: Int): String {
        var i = start
        while (i < s.length && s[i].isWhitespace()) i++
        val opStart = i
        while (i < s.length && !s[i].isWhitespace() && s[i] !in "()<>[]/") i++
        return s.substring(opStart, i)
    }

    private fun decodePdfString(raw: String, cmap: Map<Int, String>): String {
        if (raw.length >= 2 && raw[0].code == 0xFE && raw[1].code == 0xFF) {
            val bytes = raw.substring(2).toByteArray(Charsets.ISO_8859_1)
            return String(bytes, Charsets.UTF_16BE)
        }
        if (cmap.isNotEmpty()) {
            val sb = StringBuilder()
            for (ch in raw) {
                val mapped = cmap[ch.code and 0xFF]
                if (mapped != null) sb.append(mapped) else sb.append(ch)
            }
            return sb.toString()
        }
        return raw
    }

    private fun decodeHexString(hex: String, cmap1Byte: Map<Int, String>, cmap2Byte: Map<Int, String>): String {
        if (hex.isEmpty()) return ""
        val clean = if (hex.length % 2 == 1) "${hex}0" else hex
        val sb = StringBuilder()
        if (cmap2Byte.isNotEmpty() && clean.length >= 4 && clean.length % 4 == 0) {
            var matchedAny = false
            val tmp = StringBuilder()
            var idx = 0
            while (idx + 4 <= clean.length) {
                val code = clean.substring(idx, idx + 4).toIntOrNull(16) ?: 0
                val mapped = cmap2Byte[code]
                if (mapped != null) {
                    tmp.append(mapped)
                    matchedAny = true
                } else {
                    tmp.append(code.toChar())
                }
                idx += 4
            }
            if (matchedAny) return tmp.toString()
        }
        var idx = 0
        while (idx + 2 <= clean.length) {
            val code = clean.substring(idx, idx + 2).toIntOrNull(16) ?: 0
            val mapped = cmap1Byte[code]
            if (mapped != null) sb.append(mapped) else sb.append(code.toChar())
            idx += 2
        }
        return sb.toString()
    }
}
