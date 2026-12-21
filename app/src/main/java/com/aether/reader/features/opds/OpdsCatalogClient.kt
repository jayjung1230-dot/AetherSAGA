package com.aether.reader.features.opds

import org.w3c.dom.Element
import org.xml.sax.InputSource
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.StringReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Base64
import javax.xml.parsers.DocumentBuilderFactory

data class OpdsCatalogBookmark(
    val name: String,
    val url: String,
    val username: String = "",
    val password: String = ""
)

data class OpdsAcquisitionLink(
    val href: String,
    val mimeType: String,
    val formatExt: String
)

data class OpdsEntry(
    val title: String,
    val author: String,
    val summary: String,
    val navHref: String?,
    val acquisitions: List<OpdsAcquisitionLink>
)

data class OpdsFeed(
    val title: String,
    val entries: List<OpdsEntry>,
    val nextHref: String?,
    val searchHref: String?
)

/**
 * Pure-Kotlin OPDS 1.2 Atom XML feed parser (Calibre-Web, Kavita, Komga, Standard Ebooks, etc.).
 */
object OpdsFeedParser {

    fun resolveUrl(baseUrl: String, href: String): String {
        val trimmed = href.trim()
        if (trimmed.isEmpty()) return ""
        return try {
            URI(baseUrl).resolve(trimmed).toString()
        } catch (_: Throwable) {
            trimmed
        }
    }

    fun inferExtension(mimeType: String, href: String): String? {
        val m = mimeType.lowercase()
        val path = href.substringBefore('?').substringBefore('#').lowercase()
        return when {
            m.contains("epub") || path.endsWith(".epub") -> "epub"
            m.contains("pdf") || path.endsWith(".pdf") -> "pdf"
            m.contains("cbz") || m.contains("x-cbz") || path.endsWith(".cbz") -> "cbz"
            m.contains("mobipocket") || path.endsWith(".mobi") || path.endsWith(".prc") -> "mobi"
            m.contains("wordprocessingml") || path.endsWith(".docx") -> "docx"
            m.contains("opendocument.text") || path.endsWith(".odt") -> "odt"
            m.contains("text/plain") || path.endsWith(".txt") -> "txt"
            m.contains("text/html") || path.endsWith(".html") || path.endsWith(".htm") -> "html"
            else -> null
        }
    }

    fun parse(xml: String, baseUrl: String): OpdsFeed {
        val dbf = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            try { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) } catch (_: Throwable) {}
            try { setFeature("http://xml.org/sax/features/external-general-entities", false) } catch (_: Throwable) {}
            try { setFeature("http://xml.org/sax/features/external-parameter-entities", false) } catch (_: Throwable) {}
        }
        val doc = dbf.newDocumentBuilder().parse(InputSource(StringReader(xml)))
        val root = doc.documentElement

        var feedTitle = ""
        var nextHref: String? = null
        var searchHref: String? = null
        val entries = mutableListOf<OpdsEntry>()

        fun directChildElements(parent: Element): List<Element> {
            val out = mutableListOf<Element>()
            val nodes = parent.childNodes
            for (i in 0 until nodes.length) {
                val n = nodes.item(i)
                if (n is Element) out.add(n)
            }
            return out
        }

        fun cleanText(raw: String): String =
            raw.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()

        for (child in directChildElements(root)) {
            val tag = (child.localName ?: child.tagName).lowercase()
            when (tag) {
                "title" -> if (feedTitle.isEmpty()) feedTitle = cleanText(child.textContent.orEmpty())
                "link" -> {
                    val rel = child.getAttribute("rel").orEmpty().lowercase()
                    val href = resolveUrl(baseUrl, child.getAttribute("href").orEmpty())
                    val type = child.getAttribute("type").orEmpty().lowercase()
                    if (href.isNotEmpty()) {
                        when {
                            rel == "next" -> nextHref = href
                            rel == "search" && (type.contains("atom+xml") || type.contains("opensearch")) -> searchHref = href
                        }
                    }
                }
                "entry" -> {
                    var entryTitle = ""
                    val authors = mutableListOf<String>()
                    var entrySummary = ""
                    var entryNavHref: String? = null
                    val entryAcq = mutableListOf<OpdsAcquisitionLink>()

                    for (ec in directChildElements(child)) {
                        val eTag = (ec.localName ?: ec.tagName).lowercase()
                        when (eTag) {
                            "title" -> if (entryTitle.isEmpty()) entryTitle = cleanText(ec.textContent.orEmpty())
                            "author" -> {
                                for (ac in directChildElements(ec)) {
                                    if ((ac.localName ?: ac.tagName).lowercase() == "name") {
                                        val nm = cleanText(ac.textContent.orEmpty())
                                        if (nm.isNotEmpty()) authors.add(nm)
                                    }
                                }
                            }
                            "summary", "content" -> if (entrySummary.isEmpty()) {
                                val cleaned = cleanText(ec.textContent.orEmpty())
                                if (cleaned.isNotEmpty()) entrySummary = cleaned
                            }
                            "link" -> {
                                val rel = ec.getAttribute("rel").orEmpty().lowercase()
                                val resolved = resolveUrl(baseUrl, ec.getAttribute("href").orEmpty())
                                val type = ec.getAttribute("type").orEmpty().lowercase()
                                if (resolved.isNotEmpty()) {
                                    val isPaidOrBorrow = rel.endsWith("/buy") || rel.endsWith("/borrow") || rel.endsWith("/subscribe")
                                    val isAcq = rel.contains("opds-spec.org/acquisition") && !isPaidOrBorrow
                                    val isNav = rel == "subsection" ||
                                        rel == "http://opds-spec.org/sort/new" ||
                                        rel == "http://opds-spec.org/sort/popular" ||
                                        rel == "http://opds-spec.org/featured" ||
                                        (type.contains("application/atom+xml") && !isAcq && !isPaidOrBorrow && rel != "self" && rel != "start")
                                    if (isAcq) {
                                        val ext = inferExtension(type, resolved)
                                        if (ext != null) {
                                            entryAcq.add(OpdsAcquisitionLink(resolved, type, ext))
                                        }
                                    } else if (isNav && entryNavHref == null) {
                                        entryNavHref = resolved
                                    }
                                }
                            }
                        }
                    }

                    if (entryTitle.isNotBlank() && (entryNavHref != null || entryAcq.isNotEmpty())) {
                        entries.add(
                            OpdsEntry(
                                title = entryTitle,
                                author = authors.joinToString(", "),
                                summary = entrySummary,
                                navHref = entryNavHref,
                                acquisitions = entryAcq
                            )
                        )
                    }
                }
            }
        }

        return OpdsFeed(
            title = feedTitle.ifBlank { "OPDS Catalog" },
            entries = entries,
            nextHref = nextHref,
            searchHref = searchHref
        )
    }
}

/**
 * Zero-dependency HttpURLConnection OPDS network client (no OkHttp/Retrofit).
 */
object OpdsCatalogClient {
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 25_000
    private const val MAX_FEED_BYTES = 2 * 1024 * 1024 // 2 MB
    private const val MAX_BOOK_BYTES = 250L * 1024L * 1024L // 250 MB

    private fun openConnectionFollowingRedirects(
        urlStr: String,
        username: String,
        password: String,
        maxHops: Int = 5
    ): HttpURLConnection {
        val originalHost = try { URL(urlStr).host.lowercase() } catch (_: Throwable) { "" }
        var current = urlStr
        var hops = 0
        while (hops <= maxHops) {
            val targetUrl = URL(current)
            val sameHost = originalHost.isNotEmpty() && targetUrl.host.lowercase() == originalHost
            val conn = (targetUrl.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                requestMethod = "GET"
                setRequestProperty("User-Agent", "AetherSAGA/2.8 (Android; OPDS)")
                setRequestProperty("Accept", "application/atom+xml, application/xml, */*")
                if (username.isNotBlank() && sameHost) {
                    val token = Base64.getEncoder().encodeToString("$username:$password".toByteArray(Charsets.UTF_8))
                    setRequestProperty("Authorization", "Basic $token")
                }
            }
            val code = conn.responseCode
            if (code in 301..308 && code != 304) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("Redirect without Location ($code)")
                current = OpdsFeedParser.resolveUrl(current, loc)
                hops++
                continue
            }
            return conn
        }
        throw IllegalStateException("Too many redirects")
    }

    fun fetchFeed(urlStr: String, username: String = "", password: String = ""): OpdsFeed {
        val conn = openConnectionFollowingRedirects(urlStr, username, password)
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            val bytes = BufferedInputStream(conn.inputStream).use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_FEED_BYTES) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            val xml = String(bytes, Charsets.UTF_8).trimStart('\uFEFF')
            return OpdsFeedParser.parse(xml, conn.url.toString())
        } finally {
            conn.disconnect()
        }
    }

    fun downloadBook(
        urlStr: String,
        targetFile: File,
        username: String = "",
        password: String = ""
    ): Boolean {
        val tmpFile = File(targetFile.parentFile, "${targetFile.name}.part")
        var conn: HttpURLConnection? = null
        try {
            val activeConn = openConnectionFollowingRedirects(urlStr, username, password)
            conn = activeConn
            val code = activeConn.responseCode
            if (code !in 200..299) return false
            val ct = activeConn.contentType.orEmpty().lowercase()
            val ext = targetFile.extension.lowercase()
            if (ct.startsWith("text/html") && ext != "html" && ext != "htm") {
                return false
            }
            targetFile.parentFile?.mkdirs()
            BufferedInputStream(activeConn.inputStream).use { input ->
                FileOutputStream(tmpFile).use { out ->
                    val buf = ByteArray(32 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_BOOK_BYTES) {
                            throw IllegalStateException("Book file exceeds 250MB limit")
                        }
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
            }
            if (targetFile.exists()) targetFile.delete()
            return tmpFile.renameTo(targetFile)
        } catch (_: Throwable) {
            try { tmpFile.delete() } catch (_: Throwable) {}
            return false
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }
}
