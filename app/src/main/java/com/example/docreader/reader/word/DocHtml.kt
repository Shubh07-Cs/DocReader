package com.example.docreader.reader.word

import org.apache.poi.hwpf.HWPFDocument
import org.apache.poi.hwpf.converter.WordToHtmlConverter
import org.apache.poi.hwpf.extractor.Word6Extractor
import org.apache.poi.hwpf.usermodel.HeaderStories
import java.io.File
import java.io.InputStream
import java.io.StringWriter
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.dom.DOMSource
import javax.xml.transform.stream.StreamResult

/**
 * Old Word files (.doc / .dot, Word 97–2003). Uses POI's own Word-to-HTML converter, which
 * understands real tables, numbered lists and character styles, then lays the result out as pages.
 */
object DocHtml {

    private val SUPPORTED = setOf("png", "jpg", "jpeg", "gif", "bmp", "webp")

    fun convert(doc: HWPFDocument, outDir: File): String {
        val dom = DocumentBuilderFactory.newInstance().newDocumentBuilder().newDocument()
        val converter = WordToHtmlConverter(dom)
        var count = 0
        converter.setPicturesManager { content, type, _, _, _ ->
            val ext = (type?.extension ?: "").lowercase()
            if (content == null || ext !in SUPPORTED) {
                null
            } else {
                val name = "img${count++}.$ext"
                try {
                    File(outDir, name).writeBytes(content)
                    name
                } catch (_: Throwable) {
                    null
                }
            }
        }
        converter.processDocument(doc)

        val writer = StringWriter()
        TransformerFactory.newInstance().newTransformer().apply {
            setOutputProperty(OutputKeys.METHOD, "html")
            setOutputProperty(OutputKeys.ENCODING, "utf-8")
            setOutputProperty(OutputKeys.INDENT, "no")
        }.transform(DOMSource(converter.document), StreamResult(writer))
        val html = writer.toString()

        val css = Regex("<style[^>]*>(.*?)</style>", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1) ?: ""
        var body = Regex("<body[^>]*>(.*)</body>", RegexOption.DOT_MATCHES_ALL).find(html)?.groupValues?.get(1) ?: html
        body = outline(body)

        var page = PageSetup.DEFAULT
        try {
            val s = doc.range.getSection(0)
            page = PageSetup.fromTwips(
                s.pageWidth, s.pageHeight, s.marginTop, s.marginBottom, s.marginLeft, s.marginRight, null, null
            )
        } catch (_: Throwable) {
        }

        var header: String? = null
        var footer: String? = null
        var firstHeader: String? = null
        var firstFooter: String? = null
        try {
            val hs = HeaderStories(doc)
            header = hfText(hs.oddHeader)
            footer = hfText(hs.oddFooter)
            firstHeader = hfText(hs.firstHeader)
            firstFooter = hfText(hs.firstFooter)
        } catch (_: Throwable) {
        }

        // POI's CSS sizes the whole body like a page; our page layout replaces that.
        val cleanCss = css.replace(Regex("\\.b\\d+\\{[^}]*margin[^}]*\\}"), "")
        return WordHtml.build(page, body, header, footer, firstHeader, firstFooter, extraCss = cleanCss)
    }

    /** Marks headings (h1–h6 written by POI) for the Contents list. */
    private fun outline(body: String): String {
        var n = 0
        return Regex("<h([1-6])(\\s[^>]*)?>").replace(body) { m ->
            val lvl = m.groupValues[1].toInt() - 1
            "<h${m.groupValues[1]}${m.groupValues[2]} id=\"ol${n++}\" data-outline=\"$lvl\">"
        }
    }

    /** Header/footer text; Word field codes become live page numbers. */
    private fun hfText(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var t = raw
        // Field = \u0013 code \u0014 result \u0015
        t = Regex("\u0013\\s*PAGE\\b[^\u0014\u0015]*(\u0014[^\u0015]*)?\u0015").replace(t, "\u0002PG\u0002")
        t = Regex("\u0013\\s*NUMPAGES\\b[^\u0014\u0015]*(\u0014[^\u0015]*)?\u0015").replace(t, "\u0002PGS\u0002")
        t = Regex("\u0013[^\u0014\u0015]*\u0014([^\u0015]*)\u0015").replace(t) { it.groupValues[1] }
        t = Regex("\u0013[^\u0015]*\u0015").replace(t, "")
        t = t.replace(Regex("[\u0000-\u0001\u0003-\u0008\u000b\u000c\u000e-\u001f]"), "")
        if (t.replace("\u0002PG\u0002", "x").replace("\u0002PGS\u0002", "x").isBlank()) return null
        return t.trim().split('\r', '\n').filter { it.isNotBlank() }.joinToString("<br>") { line ->
            WordHtml.esc(line).replace("\u0002PGS\u0002", "<span class=\"pgs\"></span>")
                .replace("\u0002PG\u0002", "<span class=\"pg\"></span>")
                .replace("\t", "<span class=\"tab\"></span>")
        }.let { "<div style=\"text-align:center;font-size:9pt\">$it</div>" }
    }

    /** Word 6.0 / Word 95 files: only the text can be read. */
    fun convertWord6(input: InputStream): String {
        val text = Word6Extractor(input).text ?: ""
        return WordHtml.plainText(text)
    }
}
