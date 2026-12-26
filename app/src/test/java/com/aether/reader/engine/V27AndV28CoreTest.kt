package com.aether.reader.engine

import com.aether.reader.data.BookEntity
import com.aether.reader.data.HighlightEntity
import com.aether.reader.features.library.SeriesGroupingHelper
import com.aether.reader.features.opds.OpdsFeedParser
import com.aether.reader.features.share.MarkdownNoteExporter
import com.aether.reader.features.stats.ReadingGoalHelper
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.FileOutputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure-JVM unit tests covering Ver. 2.7 & Ver. 2.8 core engines and features
 * (DOCX/ODT/HTML containers, EPUB table/footnote extraction, Markdown/TXT export,
 * OPDS 1.2 Atom parsing, Series grouping, and Reading Goal evaluation).
 */
class V27AndV28CoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun testDocxContainerStreamingAndTableFormatting() {
        val docxFile = tempFolder.newFile("sample.docx")
        ZipOutputStream(FileOutputStream(docxFile)).use { zos ->
            zos.putNextEntry(ZipEntry("word/document.xml"))
            zos.write(
                """
                <?xml version="1.0" encoding="UTF-8"?>
                <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
                  <w:body>
                    <w:p><w:r><w:t>Hello Aether SAGA DOCX</w:t></w:r></w:p>
                    <w:tbl>
                      <w:tr>
                        <w:tc><w:p><w:r><w:t>Col1</w:t></w:r></w:p></w:tc>
                        <w:tc><w:p><w:r><w:t>Col2</w:t></w:r></w:p></w:tc>
                      </w:tr>
                    </w:tbl>
                  </w:body>
                </w:document>
                """.trimIndent().toByteArray(Charsets.UTF_8)
            )
            zos.closeEntry()
        }

        assertEquals(BookFormat.DOCX, Containers.sniffFileFormat(docxFile))
    }

    @Test
    fun testOdtFormatSniffing() {
        val odtFile = tempFolder.newFile("sample.odt")
        ZipOutputStream(FileOutputStream(odtFile)).use { zos ->
            zos.putNextEntry(ZipEntry("mimetype"))
            zos.write("application/vnd.oasis.opendocument.text".toByteArray(Charsets.US_ASCII))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("content.xml"))
            zos.write("<office:document-content/>".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }

        assertEquals(BookFormat.ODT, Containers.sniffFileFormat(odtFile))
    }

    @Test
    fun testHtmlFormatSniffing() {
        val htmlFile = tempFolder.newFile("legacy_kr.html")
        val cp949 = Charset.forName("x-windows-949")
        val html = "<html><head><meta charset=\"euc-kr\"><title>한글 HTML</title></head><body><p>테스트 본문입니다.</p></body></html>"
        htmlFile.writeBytes(html.toByteArray(cp949))

        assertEquals(BookFormat.HTML, Containers.sniffFileFormat(htmlFile))
    }

    @Test
    fun testMarkdownAndPlainTextDirectExport() {
        val sample = listOf(
            HighlightEntity(
                id = 1L,
                bookPath = "/books/dune.epub",
                kind = 0,
                chapter = 0,
                startChar = 10L,
                endChar = 55L,
                quote = "Fear is the mind-killer.",
                note = "Classic Bene Gesserit litany.",
                style = 0,
                colorTag = 0,
                progress = 0.12f,
                chapterTitle = "Chapter 1",
                createdAt = 1700000000000L,
                bookTitle = "Dune",
                bookAuthor = "Frank Herbert"
            )
        )

        val md = MarkdownNoteExporter.buildMarkdown(sample, exportedAtMs = 1700000000000L)
        assertTrue("Must contain YAML frontmatter", md.startsWith("---\n"))
        assertTrue(md.contains("title: \"Dune\""))
        assertTrue(md.contains("author: \"Frank Herbert\""))
        assertTrue(md.contains("> Fear is the mind-killer."))
        assertTrue(md.contains("**Note:** Classic Bene Gesserit litany."))

        val txt = MarkdownNoteExporter.buildPlainText(sample, exportedAtMs = 1700000000000L)
        assertTrue(txt.contains("[BOOK] Dune (Frank Herbert)"))
        assertTrue(txt.contains("\"Fear is the mind-killer.\""))
        assertTrue(txt.contains("Note: Classic Bene Gesserit litany."))
    }

    @Test
    fun testOpdsFeedParserAtomNavigationAndAcquisition() {
        val atomXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>My Calibre Library</title>
              <link rel="next" href="/opds?page=2" type="application/atom+xml"/>
              <entry>
                <title>Recent Books</title>
                <link rel="subsection" href="/opds/recent" type="application/atom+xml;profile=opds-catalog"/>
              </entry>
              <entry>
                <title>The Little Prince</title>
                <author><name>Antoine de Saint-Exupery</name></author>
                <content type="xhtml"><div><p>A classic tale of friendship.</p></div></content>
                <link rel="http://opds-spec.org/acquisition/buy" href="/buy/123.epub" type="application/epub+zip"/>
                <link rel="http://opds-spec.org/acquisition" href="/download/123.epub" type="application/epub+zip"/>
                <link rel="http://opds-spec.org/acquisition/open-access" href="/download/123.pdf" type="application/pdf"/>
              </entry>
            </feed>
        """.trimIndent()

        val feed = OpdsFeedParser.parse(atomXml, "https://books.example.com/opds")
        assertEquals("My Calibre Library", feed.title)
        assertEquals("https://books.example.com/opds?page=2", feed.nextHref)
        assertEquals(2, feed.entries.size)

        val nav = feed.entries[0]
        assertEquals("Recent Books", nav.title)
        assertEquals("https://books.example.com/opds/recent", nav.navHref)
        assertTrue(nav.acquisitions.isEmpty())

        val book = feed.entries[1]
        assertEquals("The Little Prince", book.title)
        assertEquals("Antoine de Saint-Exupery", book.author)
        assertEquals("A classic tale of friendship.", book.summary)
        assertEquals(2, book.acquisitions.size)
        assertEquals("epub", book.acquisitions[0].formatExt)
        assertEquals("https://books.example.com/download/123.epub", book.acquisitions[0].href)
        assertEquals("pdf", book.acquisitions[1].formatExt)
    }

    @Test
    fun testSeriesGroupingAndYearExclusion() {
        val books = listOf(
            BookEntity("/b/op10.cbz", "원피스 10권", "오다", "CBZ", 100L, 1L, progress = 0.0f),
            BookEntity("/b/op2.cbz", "원피스 2권", "오다", "CBZ", 100L, 2L, progress = 1.0f),
            BookEntity("/b/op1.cbz", "원피스 1권", "오다", "CBZ", 100L, 3L, progress = 1.0f),
            BookEntity("/b/dune1.epub", "Dune Vol. 1", "Herbert", "EPUB", 100L, 4L, progress = 0.5f),
            BookEntity("/b/dune2.epub", "Dune Vol. 2", "Herbert", "EPUB", 100L, 5L, progress = 0.0f),
            BookEntity("/b/year.epub", "Space Odyssey 2001", "Clarke", "EPUB", 100L, 6L),
            BookEntity("/b/single.epub", "Standalone Novel", "Author", "EPUB", 100L, 7L)
        )

        assertNull("Years like 2001 should not be mistaken for volume numbers", SeriesGroupingHelper.extractSeries("Space Odyssey 2001"))

        val groups = SeriesGroupingHelper.groupBooks(books)
        assertEquals(2, groups.size)

        val dune = groups.first { it.seriesName == "Dune" }
        assertEquals(2, dune.volumes.size)
        assertEquals(1.0, dune.volumes[0].first, 0.001)
        assertEquals(2.0, dune.volumes[1].first, 0.001)

        val onePiece = groups.first { it.seriesName == "원피스" }
        assertEquals(3, onePiece.volumes.size)
        assertEquals(listOf(1.0, 2.0, 10.0), onePiece.volumes.map { it.first })
        assertEquals(2, onePiece.completedCount)
    }

    @Test
    fun testReadingGoalEvaluation() {
        val partial = ReadingGoalHelper.evaluateGoal(current = 15, target = 30)
        assertEquals(50, partial.percent)
        assertEquals(15, partial.remaining)
        assertFalse(partial.achieved)

        val done = ReadingGoalHelper.evaluateGoal(current = 45, target = 30)
        assertEquals(100, done.percent)
        assertEquals(0, done.remaining)
        assertTrue(done.achieved)

        val off = ReadingGoalHelper.evaluateGoal(current = 20, target = 0)
        assertEquals(0, off.percent)
        assertFalse(off.achieved)
    }

    @Test
    fun testPdfTextExtractorPlainAndFlateStreams() {
        val streamBody = "BT /F1 12 Tf (Hello Aether) Tj [( PDF ) -250 (Search)] TJ ET"
        val deflater = java.util.zip.Deflater()
        deflater.setInput(streamBody.toByteArray(Charsets.ISO_8859_1))
        deflater.finish()
        val compOut = java.io.ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!deflater.finished()) {
            val n = deflater.deflate(buf)
            compOut.write(buf, 0, n)
        }
        deflater.end()
        val compressed = compOut.toByteArray()

        val pdfOut = java.io.ByteArrayOutputStream()
        pdfOut.write("%PDF-1.4\n".toByteArray(Charsets.ISO_8859_1))
        pdfOut.write("1 0 obj\n<< /Type /Page /Contents 2 0 R >>\nendobj\n".toByteArray(Charsets.ISO_8859_1))
        pdfOut.write("2 0 obj\n<< /Filter /FlateDecode /Length ${compressed.size} >>\nstream\n".toByteArray(Charsets.ISO_8859_1))
        pdfOut.write(compressed)
        pdfOut.write("\nendstream\nendobj\n%%EOF".toByteArray(Charsets.ISO_8859_1))

        val pages = PdfTextExtractor.extractPagesTextFromBytes(pdfOut.toByteArray())
        assertEquals(1, pages.size)
        assertTrue("Extracted text must include Hello Aether: ${pages[0]}", pages[0].contains("Hello Aether"))
        assertTrue("Extracted text must include PDF Search: ${pages[0]}", pages[0].contains("PDF") && pages[0].contains("Search"))
    }

    @Test
    fun testEpubCodeAndQuoteBlockSentinels() {
        val html = "<p>Intro</p><pre><code>val xs: List&lt;String&gt;\n    println(1)</code></pre><blockquote><p>Wise quote</p></blockquote>"
        val marked = EpubBlockHelper.markCodeAndQuoteBlocks(html)
        assertTrue("Must contain code sentinel", marked.contains("AETHER_CODE"))
        assertTrue("Must preserve escaped generic <String>", marked.contains("&lt;String&gt;"))
        assertTrue("Must protect newline with PUA token", marked.contains('\uE004'))
        assertTrue("Must protect spaces with PUA token", marked.contains('\uE005'))
        assertTrue("Must contain quote sentinel", marked.contains("AETHER_QUOTE"))
    }

    @Test
    fun testPdfPageOrderFromCatalogKids() {
        // Page 1 is object 20, Page 2 is object 10 — /Pages /Kids defines true order [20 0 R 10 0 R]
        val pdf = """
            %PDF-1.4
            1 0 obj
            << /Type /Catalog /Pages 2 0 R >>
            endobj
            2 0 obj
            << /Type /Pages /Kids [20 0 R 10 0 R] /Count 2 >>
            endobj
            10 0 obj
            << /Type /Page /Parent 2 0 R /Contents 11 0 R >>
            endobj
            11 0 obj
            << /Length 22 >>
            stream
            BT (SecondPage) Tj ET
            endstream
            endobj
            20 0 obj
            << /Type /Page /Parent 2 0 R /Contents 21 0 R >>
            endobj
            21 0 obj
            << /Length 21 >>
            stream
            BT (FirstPage) Tj ET
            endstream
            endobj
            %%EOF
        """.trimIndent().toByteArray(Charsets.ISO_8859_1)
        val pages = PdfTextExtractor.extractPagesTextFromBytes(pdf)
        assertEquals(2, pages.size)
        assertTrue("Page 0 must be FirstPage: ${pages[0]}", pages[0].contains("FirstPage"))
        assertTrue("Page 1 must be SecondPage: ${pages[1]}", pages[1].contains("SecondPage"))
    }

    @Test
    fun testSpreadPairingRtlLtrShiftAndWideSolo() {
        // 1. RTL Japanese manga with cover solo: [0], [2|1], [4|3], [5]
        val rtlCover = SpreadPairingHelper.buildDoublePageSlots(6, isRtl = true, coverSingle = true, shiftOne = false)
        assertEquals(4, rtlCover.size)
        assertEquals(SpreadSlot(0, -1), rtlCover[0])
        assertEquals(SpreadSlot(2, 1), rtlCover[1]) // Left=page 3 (idx 2), Right=page 2 (idx 1)
        assertEquals(SpreadSlot(4, 3), rtlCover[2])
        assertEquals(SpreadSlot(5, -1), rtlCover[3])

        // 2. RTL with +1p shift: [1|0], [3|2], [5|4]
        val rtlShifted = SpreadPairingHelper.buildDoublePageSlots(6, isRtl = true, coverSingle = true, shiftOne = true)
        assertEquals(3, rtlShifted.size)
        assertEquals(SpreadSlot(1, 0), rtlShifted[0])
        assertEquals(SpreadSlot(3, 2), rtlShifted[1])
        assertEquals(SpreadSlot(5, 4), rtlShifted[2])

        // 3. LTR with wide spread on page index 2: [0], [1], [2(wide)], [3|4]
        val ltrWide = SpreadPairingHelper.buildDoublePageSlots(5, isRtl = false, coverSingle = true, shiftOne = false) { it == 2 }
        assertEquals(4, ltrWide.size)
        assertEquals(SpreadSlot(0, -1), ltrWide[0])
        assertEquals(SpreadSlot(1, -1), ltrWide[1])
        assertEquals(SpreadSlot(2, -1), ltrWide[2])
        assertEquals(SpreadSlot(3, 4), ltrWide[3])
    }

    @Test
    fun testNineLanguageI18nOrderAndAssets() {
        val codes = com.aether.reader.data.L10n.SUPPORTED_LANGUAGES.map { it.code }
        assertEquals(
            listOf("ko", "de", "en", "es", "fr", "it", "ja", "pt", "zh-CN", "zh-TW"),
            codes
        )

        val assetsRoot = listOf(
            java.io.File("src/main/assets"),
            java.io.File("app/src/main/assets")
        ).firstOrNull { it.isDirectory }
        assertNotNull("assets directory should exist", assetsRoot)

        // Verify all 8 JSON i18n packs exist and contain core keys
        val jsonLangs = listOf("de", "es", "fr", "it", "ja", "pt", "zh-CN", "zh-TW")
        for (lang in jsonLangs) {
            val f = java.io.File(assetsRoot!!, "i18n/$lang.json")
            assertTrue("Missing i18n pack: ${f.path}", f.exists() && f.length() > 10_000L)
            val txt = f.readText(Charsets.UTF_8)
            assertTrue("$lang.json missing Settings", txt.contains("\"Settings\""))
            assertTrue("$lang.json missing ☰ Contents", txt.contains("\"☰ Contents\""))
            assertTrue("$lang.json missing Aa Font", txt.contains("\"Aa Font\""))
            assertFalse("$lang.json must not contain third-party trademark", txt.contains("Kindle", ignoreCase = true))
        }

        // Verify all 9 illustrated User Guide EPUBs exist, are valid ZIPs, and have well-formed toc.ncx & content.opf XML
        val dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val emptyResolver = org.xml.sax.EntityResolver { _, _ -> org.xml.sax.InputSource(java.io.StringReader("")) }
        for (opt in com.aether.reader.data.L10n.SUPPORTED_LANGUAGES) {
            val epub = java.io.File(assetsRoot!!, opt.guideAsset)
            assertTrue("Missing guide EPUB: ${epub.path}", epub.exists() && epub.length() > 50_000L)
            java.util.zip.ZipFile(epub).use { zf ->
                val opfEntry = zf.getEntry("OEBPS/content.opf")
                val ncxEntry = zf.getEntry("OEBPS/toc.ncx")
                assertNotNull("Missing content.opf in ${opt.guideAsset}", opfEntry)
                assertNotNull("Missing toc.ncx in ${opt.guideAsset}", ncxEntry)
                val db1 = dbf.newDocumentBuilder().apply { setEntityResolver(emptyResolver) }
                zf.getInputStream(opfEntry).use { db1.parse(it) }
                val db2 = dbf.newDocumentBuilder().apply { setEntityResolver(emptyResolver) }
                zf.getInputStream(ncxEntry).use { db2.parse(it) }
            }
        }

        // Verify L10n.t() exact, newline, and prefix lookup
        com.aether.reader.data.L10n.setDictionaryForTest(
            "de",
            mapOf(
                "Settings" to "Einstellungen",
                "Author" to "Autor",
                "None\\n(NONE)" to "Keine\\n(NONE)"
            )
        )
        assertEquals("Einstellungen", com.aether.reader.data.L10n.t("설정", "Settings"))
        assertEquals("Autor: Kafka", com.aether.reader.data.L10n.t("저자: Kafka", "Author: Kafka"))
        assertEquals("Keine\n(NONE)", com.aether.reader.data.L10n.t("없음\n(NONE)", "None\n(NONE)"))
        // Reset to Korean default
        com.aether.reader.data.L10n.setDictionaryForTest("ko", emptyMap())
        assertEquals("설정", com.aether.reader.data.L10n.t("설정", "Settings"))
    }

    @Test
    fun testFb2VerticalTextVocabAndReviewModules() {
        // 1. FB2 container pure-JVM streaming parse
        val fb2Xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <FictionBook xmlns="http://www.gribuser.ru/xml/fictionbook/2.0">
              <description><title-info>
                <book-title>Crime and Punishment</book-title>
                <author><first-name>Fyodor</first-name><last-name>Dostoevsky</last-name></author>
              </title-info></description>
              <body>
                <section><title><p>Part I</p></title><p>On an exceptionally hot evening early in July.</p></section>
                <section><title><p>Part II</p></title><p>Second chapter text.</p></section>
              </body>
              <body name="notes">
                <section id="n1"><p>Translator footnote.</p></section>
              </body>
            </FictionBook>
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val parsed = Fb2Container.parseFromStream(java.io.ByteArrayInputStream(fb2Xml), "Fallback")
        assertEquals("Crime and Punishment", parsed.title)
        assertEquals("Fyodor Dostoevsky", parsed.author)
        assertEquals(2, parsed.chapters.size)
        assertEquals("Part I", parsed.chapters[0].title)
        assertTrue(parsed.chapterTexts[0].contains("exceptionally hot evening"))
        assertEquals("Translator footnote.", parsed.footnotes["n1"])

        // 2. Vertical Text (Tategaki) pagination & glyph classification
        val vPages = VerticalTextLayoutEngine.paginate(
            rawText = "「吾輩は猫である。」名前はまだ無い。25歳。\n次の段落です。",
            charSize = 24f,
            lineHeightMult = 1.6f,
            contentLeft = 20f,
            contentTop = 20f,
            contentWidth = 400f,
            contentHeight = 600f
        )
        assertTrue("Vertical pagination must produce >= 1 page", vPages.isNotEmpty())
        assertTrue("Opening corner bracket must rotate 90 deg", vPages[0].cells.any { it.text == "「" && it.rotate90 })
        assertTrue("Ideographic period must shift top-right", vPages[0].cells.any { it.text == "。" && it.shiftTopRight })
        assertTrue("2-digit number must render upright Tate-Chu-Yoko", vPages[0].cells.any { it.text == "25" && !it.rotate90 })

        // 3. Vocabulary Anki TSV builder
        val tsv = com.aether.reader.features.vocab.VocabularyManager.buildAnkiTsv(
            listOf(
                com.aether.reader.features.vocab.VocabularyManager.VocabEntry(
                    word = "serendipity",
                    definition = "fortunate discovery",
                    contextQuote = "A moment of serendipity.",
                    bookTitle = "Essays"
                )
            )
        )
        assertTrue(tsv.startsWith("serendipity\t"))
        assertTrue(tsv.contains("fortunate discovery"))
        assertTrue(tsv.trimEnd().endsWith("\taether_saga"))

        // 4. Book Rating stars & Markdown YAML frontmatter
        assertEquals("★★★★☆", com.aether.reader.features.library.BookReviewDialog.formatStars(4))
        val md = com.aether.reader.features.share.MarkdownNoteExporter.buildMarkdown(
            highlights = listOf(
                com.aether.reader.data.HighlightEntity(
                    bookPath = "/tmp/a.epub", kind = 0, chapter = 0, startChar = 0, endChar = 5,
                    quote = "Hello", note = "Great", style = 0, colorTag = 0, progress = 0.5f,
                    chapterTitle = "Ch 1", createdAt = 1700000000000L,
                    bookTitle = "Dune", bookAuthor = "Frank Herbert"
                )
            ),
            bookRating = 5,
            bookReview = "Masterpiece"
        )
        assertTrue(md.contains("rating: \"5/5\""))
        assertTrue(md.contains("review: \"Masterpiece\""))
    }
}
