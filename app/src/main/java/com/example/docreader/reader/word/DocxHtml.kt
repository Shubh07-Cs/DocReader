package com.example.docreader.reader.word

import org.apache.poi.ooxml.POIXMLDocumentPart
import org.apache.poi.xwpf.usermodel.IBodyElement
import org.apache.poi.xwpf.usermodel.XWPFDocument
import org.apache.poi.xwpf.usermodel.XWPFHeaderFooter
import org.apache.poi.xwpf.usermodel.XWPFHyperlinkRun
import org.apache.poi.xwpf.usermodel.XWPFParagraph
import org.apache.poi.xwpf.usermodel.XWPFPictureData
import org.apache.poi.xwpf.usermodel.XWPFRun
import org.apache.poi.xwpf.usermodel.XWPFSDT
import org.apache.poi.xwpf.usermodel.XWPFTable
import java.io.File

/**
 * Converts a .docx (also .docm/.dotx/.dotm) into paged HTML.
 * Pictures are written as files next to the HTML (less memory than embedding them).
 */
class DocxHtml(private val doc: XWPFDocument, private val outDir: File) {

    private val styles = StyleSheet(readPart { doc.styles?.packagePart?.inputStream })
    private val numbering = Numbering(readPart { doc.numbering?.packagePart?.inputStream })

    private var imageCount = 0
    private var outlineCount = 0
    private val footnoteOrder = LinkedHashMap<String, Int>()

    // Space after each paragraph is written as a placeholder, so the next paragraph can cancel it
    // (Word's "don't add space between paragraphs of the same style").
    private val afterValues = ArrayList<Int>()
    private var lastStyle: String? = null
    private var lastAfterIndex = -1

    private class Frag(val html: String, val isTab: Boolean)

    fun convert(): String {
        val body = StringBuilder()
        renderBody(doc.bodyElements, body, header = false)
        renderFootnotes(body)

        val sect = try { doc.document?.body?.sectPr?.xmlText() } catch (_: Throwable) { null } ?: ""
        val pgSz = Xml.tag(sect, "pgSz")
        val pgMar = Xml.tag(sect, "pgMar")
        val page = PageSetup.fromTwips(
            Xml.int(Xml.attr(pgSz, "w")), Xml.int(Xml.attr(pgSz, "h")),
            Xml.int(Xml.attr(pgMar, "top"))?.let { kotlin.math.abs(it) }, Xml.int(Xml.attr(pgMar, "bottom"))?.let { kotlin.math.abs(it) },
            Xml.int(Xml.attr(pgMar, "left")), Xml.int(Xml.attr(pgMar, "right")),
            Xml.int(Xml.attr(pgMar, "header")), Xml.int(Xml.attr(pgMar, "footer"))
        )

        var header: String? = null
        var footer: String? = null
        var firstHeader: String? = null
        var firstFooter: String? = null
        try {
            val policy = doc.headerFooterPolicy
            if (policy != null) {
                header = policy.defaultHeader?.let { hf(it) }
                footer = policy.defaultFooter?.let { hf(it) }
                if (Xml.flag(sect, "titlePg") == true) {
                    firstHeader = policy.firstPageHeader?.let { hf(it) } ?: ""
                    firstFooter = policy.firstPageFooter?.let { hf(it) } ?: ""
                }
            }
        } catch (_: Throwable) {
        }

        var html = body.toString()
        html = Regex("\u0001(\\d+)\u0001").replace(html) { m -> afterValues[m.groupValues[1].toInt()].toString() }
        val def = styles.runProps(null)
        return WordHtml.build(
            page, html, header, footer, firstHeader?.ifEmpty { "&nbsp;" }, firstFooter?.ifEmpty { "&nbsp;" },
            defaultFont = def.font, defaultSizePt = def.sizePt ?: 11f
        )
    }

    private fun readPart(open: () -> java.io.InputStream?): String? =
        try { open()?.use { String(it.readBytes(), Charsets.UTF_8) } } catch (_: Throwable) { null }

    private fun hf(part: XWPFHeaderFooter): String {
        val sb = StringBuilder()
        renderBody(part.bodyElements, sb, header = true)
        return Regex("\u0001(\\d+)\u0001").replace(sb.toString()) { m -> afterValues[m.groupValues[1].toInt()].toString() }
    }

    // ── Blocks ───────────────────────────────────────────────────────────────

    private fun renderBody(elements: List<IBodyElement>, out: StringBuilder, header: Boolean) {
        for (e in elements) {
            try {
                when (e) {
                    is XWPFParagraph -> renderParagraph(e, out, header)
                    is XWPFTable -> renderTable(e, out, header)
                    is XWPFSDT -> renderSdt(e, out)
                }
            } catch (_: Throwable) {
                // one broken element should not lose the whole document
            }
        }
    }

    /** Content controls (often a table of contents or a form): their text, line by line. */
    private fun renderSdt(sdt: XWPFSDT, out: StringBuilder) {
        val text = sdt.content?.text ?: return
        for (line in text.split('\n')) {
            if (line.isBlank()) continue
            if (isTocLine(line)) {
                val i = line.lastIndexOf('\t')
                out.append("<div class=\"toc\" style=\"padding-bottom:4px\"><span class=\"l\">")
                    .append(WordHtml.esc(line.substring(0, i).replace("\t", " ")))
                    .append("</span><span class=\"d\"></span><span class=\"r\">")
                    .append(WordHtml.esc(line.substring(i + 1))).append("</span></div>")
            } else {
                out.append("<p style=\"padding-bottom:6px\">").append(WordHtml.esc(line).replace("\t", "<span class=\"tab\"></span>")).append("</p>")
            }
        }
        lastStyle = null
    }

    private fun isTocLine(text: String): Boolean {
        val i = text.lastIndexOf('\t')
        if (i <= 0) return false
        val r = text.substring(i + 1).trim()
        return r.isNotEmpty() && r.length <= 6 && r.all { it.isDigit() || it in "ivxlcIVXLC" }
    }

    private fun renderParagraph(p: XWPFParagraph, out: StringBuilder, header: Boolean) {
        val pXml = try { p.ctp.pPr?.xmlText() } catch (_: Throwable) { null } ?: ""
        val direct = ParaProps.parse(pXml)
        val styleId = p.style ?: styles.defaultParagraphStyle
        val pp = styles.paraProps(styleId).merge(direct)
        val baseRun = styles.runProps(styleId)

        if (!header && pp.pageBreakBefore == true) out.append(WordHtml.PAGE_BREAK)

        val frags = ArrayList<Frag>()
        val breakBefore = renderRuns(p, baseRun, frags, header)
        if (!header && breakBefore == 1) out.append(WordHtml.PAGE_BREAK)

        // List label
        var label: Numbering.Label? = null
        val numId = pp.numId
        if (numId != null && numId > 0) label = numbering.next(numId, pp.ilvl ?: 0)

        // Spacing (px). Padding is used so spacing adds up like in Word instead of collapsing.
        var before = (pp.before ?: 0) / 15
        val after = (pp.after ?: 0) / 15
        val sameStyleContextual = pp.contextual == true && styleId == lastStyle
        if (sameStyleContextual) {
            before = 0
            if (lastAfterIndex >= 0) afterValues[lastAfterIndex] = 0
        }
        val afterIndex = afterValues.size
        afterValues.add(if (pp.contextual == true) after else after)
        lastAfterIndex = afterIndex
        lastStyle = styleId

        var left = (pp.left ?: label?.left ?: 0) / 15
        var first = (pp.firstLine ?: label?.hanging?.let { -it } ?: 0) / 15
        if (label != null && pp.left == null && label.left == null) { left = 24; first = -24 }
        val right = (pp.right ?: 0) / 15

        val css = StringBuilder()
        css.append("padding:").append(before).append("px ").append(right).append("px \u0001").append(afterIndex)
            .append("\u0001px ").append(left.coerceAtLeast(0)).append("px;")
        if (first != 0) css.append("text-indent:").append(first).append("px;")
        pp.align?.let { css.append("text-align:").append(it).append(';') }
        pp.shade?.let { css.append("background:").append(it).append(';') }
        val line = pp.line
        if (line != null && line > 0) {
            when (pp.lineRule) {
                "exact", "atLeast" -> css.append("line-height:").append(line / 15).append("px;")
                else -> css.append("line-height:").append(String.format(java.util.Locale.US, "%.2f", line / 240f * 1.17f)).append(';')
            }
        }
        css.append(baseRun.css())

        val level = if (header) null else (pp.outline?.takeIf { it in 0..8 } ?: styles.headingLevel(styleId))
        val plain = frags.joinToString("") { if (it.isTab) " " else it.html }
        val idAttr = if (level != null && plain.replace(Regex("<[^>]*>"), "").isNotBlank()) {
            " id=\"ol${outlineCount++}\" data-outline=\"$level\""
        } else ""

        val styleName = styles.name(styleId).lowercase()
        val isToc = frags.any { it.isTab } && (styleName.startsWith("toc") || isTocLine(p.text ?: ""))
        if (isToc) {
            val lastTab = frags.indexOfLast { it.isTab }
            out.append("<div class=\"toc\" style=\"").append(css).append("\"><span class=\"l\">")
            for (i in 0 until lastTab) out.append(if (frags[i].isTab) " " else frags[i].html)
            out.append("</span><span class=\"d\"></span><span class=\"r\">")
            for (i in lastTab + 1 until frags.size) out.append(frags[i].html)
            out.append("</span></div>")
        } else {
            out.append("<p style=\"").append(css).append('"').append(idAttr).append('>')
            label?.let {
                if (it.text.isNotEmpty()) {
                    val numCss = baseRun.css()
                    out.append("<span style=\"display:inline-block;min-width:${(-first).coerceAtLeast(18)}px;text-indent:0;$numCss\">")
                        .append(WordHtml.esc(it.text)).append("</span>")
                }
            }
            var empty = true
            for (f in frags) {
                out.append(if (f.isTab) "<span class=\"tab\"></span>" else f.html)
                if (f.html.isNotEmpty()) empty = false
            }
            if (empty && label == null) out.append("<br>")
            out.append("</p>")
        }

        if (!header && Xml.tag(pXml, "sectPr") != null) {
            val type = Xml.attr(Xml.tag(Xml.inner(pXml, "sectPr") ?: "", "type"), "val")
            if (type != "continuous") out.append(WordHtml.PAGE_BREAK)
        }
    }

    // ── Runs (text pieces) ───────────────────────────────────────────────────

    /** Returns 1 if the paragraph starts with a page break, 0 otherwise. Fills [frags]. */
    private fun renderRuns(p: XWPFParagraph, baseRun: RunProps, frags: MutableList<Frag>, header: Boolean): Int {
        var breakBefore = 0
        var sawText = false

        // Fields: { PAGE } etc. Word writes the code and then the last result; we show live page numbers.
        val fieldStack = ArrayList<StringBuilder>()
        var suppress = 0
        val simpleInstrs = try {
            Xml.all(p.ctp.xmlText(), "<(?:[A-Za-z0-9]+:)?fldSimple\\b[^>]*?instr=\"([^\"]*)\"").map { it.groupValues[1] }.toMutableList()
        } catch (_: Throwable) { mutableListOf() }

        for (ir in p.iRuns) {
            if (ir is XWPFSDT) {
                val t = ir.content?.text ?: continue
                if (t.isNotEmpty()) { sawText = true; addText(t, baseRun, frags) }
                continue
            }
            val r = ir as? XWPFRun ?: continue
            val rx = try { r.ctr.xmlText() } catch (_: Throwable) { "" }

            // Field handling
            val fc = Xml.attr(Xml.tag(rx, "fldChar"), "fldCharType")
            if (fc == "begin") { fieldStack.add(StringBuilder()); continue }
            Xml.inner(rx, "instrText")?.let { if (fieldStack.isNotEmpty()) fieldStack.last().append(it) }
            if (fc == "separate") {
                val instr = fieldStack.lastOrNull()?.toString()?.trim()?.uppercase() ?: ""
                when {
                    instr.startsWith("PAGE") && !instr.startsWith("PAGEREF") -> { frags.add(Frag("<span class=\"pg\"></span>", false)); suppress = fieldStack.size }
                    instr.startsWith("NUMPAGES") || instr.startsWith("SECTIONPAGES") -> { frags.add(Frag("<span class=\"pgs\"></span>", false)); suppress = fieldStack.size }
                }
                continue
            }
            if (fc == "end") {
                if (suppress == fieldStack.size) suppress = 0
                if (fieldStack.isNotEmpty()) fieldStack.removeAt(fieldStack.size - 1)
                continue
            }
            if (Xml.tag(rx, "instrText") != null) continue
            if (suppress > 0) continue
            if (r.javaClass.simpleName == "XWPFFieldRun" && simpleInstrs.isNotEmpty()) {
                val instr = simpleInstrs.removeAt(0).trim().uppercase()
                if (instr.startsWith("PAGE") && !instr.startsWith("PAGEREF")) { frags.add(Frag("<span class=\"pg\"></span>", false)); continue }
                if (instr.startsWith("NUMPAGES")) { frags.add(Frag("<span class=\"pgs\"></span>", false)); continue }
            }

            val rProps = baseRun.merge(styles.charStyle(Xml.attr(Xml.tag(rx, "rStyle"), "val")))
                .merge(RunProps.parse(Xml.inner(rx, "rPr")))
            if (rProps.hidden == true) continue

            // Page break inside the run
            if (!header && Regex("<(?:[A-Za-z0-9]+:)?br\\b[^>]*type=\"page\"").containsMatchIn(rx)) {
                if (!sawText) breakBefore = 1
            }

            // Pictures, text boxes, charts
            renderObjects(p, r, rx, frags)

            // Footnote reference
            Xml.attr(Xml.tag(rx, "footnoteReference"), "id")?.let { id ->
                val n = footnoteOrder.getOrPut(id) { footnoteOrder.size + 1 }
                frags.add(Frag("<sup><a href=\"#fn$id\">$n</a></sup>", false))
            }
            // Symbol characters (Wingdings ticks etc.)
            Xml.tag(rx, "sym")?.let { s ->
                Xml.attr(s, "char")?.toIntOrNull(16)?.let { code ->
                    val ch = when (code) { 0xF0FC -> "✓"; 0xF0FB -> "✗"; 0xF0A8 -> "□"; 0xF0FE -> "☑"; 0xF0B7 -> "•"; else -> "•" }
                    frags.add(Frag(ch, false))
                }
            }

            val text = try { r.text() } catch (_: Throwable) { "" } ?: ""
            if (text.isEmpty()) continue
            sawText = true

            var css = rProps.css()
            // The paragraph already carries the base style; only write what differs.
            val baseCss = baseRun.css()
            if (css == baseCss) css = ""
            val vert = rProps.vert
            val link = if (r is XWPFHyperlinkRun) {
                try { r.getHyperlink(doc)?.url } catch (_: Throwable) { null } ?: r.anchor?.let { "#$it" }
            } else null

            val start = frags.size
            addText(text, null, frags, css)
            if (vert == "superscript" || vert == "subscript") {
                val tag = if (vert == "superscript") "sup" else "sub"
                for (i in start until frags.size) if (!frags[i].isTab) frags[i] = Frag("<$tag>${frags[i].html}</$tag>", false)
            }
            if (link != null) {
                for (i in start until frags.size) if (!frags[i].isTab) {
                    frags[i] = Frag("<a href=\"${WordHtml.esc(link)}\">${frags[i].html}</a>", false)
                }
            }
        }
        return breakBefore
    }

    /** Adds text, splitting on tabs; line breaks become <br>. */
    private fun addText(text: String, props: RunProps?, frags: MutableList<Frag>, cssIn: String? = null) {
        val css = cssIn ?: props?.css() ?: ""
        val parts = text.replace("\r", "").split('\t')
        for ((i, part) in parts.withIndex()) {
            if (i > 0) frags.add(Frag("", true))
            if (part.isEmpty()) continue
            val inner = WordHtml.esc(part).replace("\n", "<br>")
            frags.add(Frag(if (css.isEmpty()) "<span>$inner</span>" else "<span style=\"$css\">$inner</span>", false))
        }
    }

    private fun renderObjects(p: XWPFParagraph, r: XWPFRun, rxRaw: String, frags: MutableList<Frag>) {
        // Word stores many drawings twice (modern + old fallback); use only the modern copy.
        val rx = rxRaw.replace(Regex("<(?:[A-Za-z0-9]+:)?Fallback\\b.*?</(?:[A-Za-z0-9]+:)?Fallback>", RegexOption.DOT_MATCHES_ALL), "")

        val pics = try { r.embeddedPictures } catch (_: Throwable) { emptyList() }
        val extents = Xml.all(rx, "<(?:[A-Za-z0-9]+:)?extent\\b[^>]*?cx=\"(\\d+)\"[^>]*?cy=\"(\\d+)\"").toList()
        val floating = Xml.tag(rx, "anchor") != null
        var i = 0
        for (pic in pics) {
            val data = try { pic.pictureData } catch (_: Throwable) { null }
            val ext = extents.getOrNull(i++)
            val w = ext?.groupValues?.get(1)?.toLongOrNull()?.div(9525)?.toInt()
            frags.add(Frag(image(data?.data, data?.suggestFileExtension(), w, floating), false))
        }
        if (pics.isEmpty()) {
            // Older documents keep pictures in VML: <v:imagedata r:id="..."/>
            for (m in Xml.all(rx, "<(?:[A-Za-z0-9]+:)?imagedata\\b[^>]*?(?:r:)?id=\"([^\"]+)\"")) {
                val data = try {
                    (p.body.part as? POIXMLDocumentPart)?.getRelationById(m.groupValues[1]) as? XWPFPictureData
                } catch (_: Throwable) { null }
                if (data != null) frags.add(Frag(image(data.data, data.suggestFileExtension(), null, false), false))
            }
        }
        // Text boxes
        for (box in Xml.all(rx, "<(?:[A-Za-z0-9]+:)?txbxContent\\b[^>]*>(.*?)</(?:[A-Za-z0-9]+:)?txbxContent>")) {
            val lines = Xml.all(box.groupValues[1], "<(?:[A-Za-z0-9]+:)?p\\b.*?</(?:[A-Za-z0-9]+:)?p>").map { para ->
                Xml.all(para.value, "<(?:[A-Za-z0-9]+:)?t(?:\\s[^>]*)?>([^<]*)</(?:[A-Za-z0-9]+:)?t>").joinToString("") { it.groupValues[1] }
            }.filter { it.isNotBlank() }.toList()
            if (lines.isNotEmpty()) {
                frags.add(Frag("<span class=\"tb\">" + lines.joinToString("<br>") { unescapeXml(it).let(WordHtml::esc) } + "</span>", false))
            }
        }
        // Charts and SmartArt, sized from the drawing's extent
        val ew = extents.firstOrNull()?.groupValues?.get(1)?.toLongOrNull()?.div(9525)?.toInt()
        val eh = extents.firstOrNull()?.groupValues?.get(2)?.toLongOrNull()?.div(9525)?.toInt()
        for (m in Xml.all(rx, "<(?:[A-Za-z0-9]+:)?chart\\b[^>]*?(?:r:)?id=\"([^\"]+)\"")) {
            val xml = relatedXml(p, m.groupValues[1])
            val svg = try { xml?.let { WordCharts.svg(it, ew, eh) } } catch (_: Throwable) { null }
            frags.add(Frag(svg ?: "<span class=\"ph\">Chart</span>", false))
        }
        for (m in Xml.all(rx, "<(?:[A-Za-z0-9]+:)?relIds\\b([^>]*)>")) {
            val dmId = Xml.attr(m.groupValues[1], "dm")
            val data = dmId?.let { relatedXml(p, it) }
            // Word links the ready-drawn copy from the data part: <dsp:dataModelExt relId="..."/>
            val drawId = data?.let { Xml.attr(Xml.tag(it, "dataModelExt"), "relId") }
            val drawing = drawId?.let { relatedXml(p, it) }
            val html = try { WordSmartArt.html(drawing, data, ew, eh) } catch (_: Throwable) { null }
            frags.add(Frag(html ?: "<span class=\"ph\">Diagram</span>", false))
        }
    }

    /** XML text of a part linked from this paragraph's part (document, header or footer). */
    private fun relatedXml(p: XWPFParagraph, relId: String): String? = try {
        val pkgPart = (p.body.part as? POIXMLDocumentPart)?.packagePart
        val rel = pkgPart?.getRelationship(relId)
        val part = if (pkgPart != null && rel != null) pkgPart.getRelatedPart(rel) else null
        part?.inputStream?.use { it.readBytes().toString(Charsets.UTF_8) }
    } catch (_: Throwable) { null }

    private fun unescapeXml(s: String) =
        s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    /** Writes a picture next to the HTML and returns the <img> tag (or a placeholder). */
    private fun image(bytes: ByteArray?, extIn: String?, widthPx: Int?, floating: Boolean): String {
        val ext = (extIn ?: "").lowercase()
        if (bytes == null || bytes.isEmpty()) return ""
        if (ext !in setOf("png", "jpg", "jpeg", "gif", "bmp", "webp", "svg")) {
            return "<span class=\"ph\">Picture (${WordHtml.esc(ext.ifEmpty { "unknown" }).uppercase()} format can't be shown)</span>"
        }
        val name = "img${imageCount++}.$ext"
        try {
            File(outDir, name).writeBytes(bytes)
        } catch (_: Throwable) {
            return ""
        }
        val w = if (widthPx != null && widthPx > 0) " width=\"$widthPx\"" else ""
        val style = if (floating) " style=\"display:block;margin:4px auto\"" else " style=\"vertical-align:bottom\""
        return "<img src=\"$name\"$w$style>"
    }

    // ── Tables ───────────────────────────────────────────────────────────────

    private fun renderTable(t: XWPFTable, out: StringBuilder, header: Boolean) {
        val tblPr = try { t.ctTbl.tblPr?.xmlText() } catch (_: Throwable) { null } ?: ""
        val styleId = Xml.attr(Xml.tag(tblPr, "tblStyle"), "val") ?: ""
        val borders = Xml.inner(tblPr, "tblBorders")
        val grid = when {
            borders != null -> Regex("val=\"(?!none|nil)[^\"]+\"").containsMatchIn(borders)
            else -> styleId.contains("Grid", true) || styleId.contains("Table", true) && !styleId.equals("TableNormal", true)
        }
        val tblW = Xml.tag(tblPr, "tblW")
        val width = when (Xml.attr(tblW, "type")) {
            "pct" -> Xml.int(Xml.attr(tblW, "w"))?.let { v -> if (Xml.attr(tblW, "w")?.endsWith("%") == true) "${v}%" else "${v / 50}%" }
            "dxa" -> Xml.int(Xml.attr(tblW, "w"))?.let { "${it / 15}px" }
            else -> null
        }
        val align = Xml.attr(Xml.tag(tblPr, "jc"), "val")

        // Work out merged cells: column spans and vertical merges (rowspan).
        class Cell(val cell: org.apache.poi.xwpf.usermodel.XWPFTableCell, val col: Int, val span: Int, val vMerge: String?, val pr: String)
        val rows = t.rows.map { row ->
            var col = 0
            row.tableCells.map { c ->
                val pr = try { c.ctTc.tcPr?.xmlText() } catch (_: Throwable) { null } ?: ""
                val span = Xml.int(Xml.attr(Xml.tag(pr, "gridSpan"), "val")) ?: 1
                val vm = Xml.tag(pr, "vMerge")?.let { Xml.attr(it, "val") ?: "continue" }
                Cell(c, col, span, vm, pr).also { col += span }
            }
        }

        out.append("<table")
        if (grid) out.append(" class=\"grid\"")
        out.append(" style=\"margin-bottom:6px;")
        width?.let { out.append("width:").append(it).append(';') }
        if (align == "center") out.append("margin-left:auto;margin-right:auto;")
        out.append("\"><tbody>")
        for ((ri, cells) in rows.withIndex()) {
            out.append("<tr>")
            for (c in cells) {
                if (c.vMerge == "continue") continue
                var rowspan = 1
                if (c.vMerge == "restart") {
                    var k = ri + 1
                    while (k < rows.size && rows[k].any { it.col == c.col && it.vMerge == "continue" }) { rowspan++; k++ }
                }
                out.append("<td")
                if (c.span > 1) out.append(" colspan=\"").append(c.span).append('"')
                if (rowspan > 1) out.append(" rowspan=\"").append(rowspan).append('"')
                val st = StringBuilder()
                RunProps.hex(Xml.attr(Xml.tag(c.pr, "shd"), "fill"))?.let { st.append("background:").append(it).append(';') }
                val tcW = Xml.tag(c.pr, "tcW")
                if (Xml.attr(tcW, "type") == "dxa") Xml.int(Xml.attr(tcW, "w"))?.let { st.append("width:").append(it / 15).append("px;") }
                when (Xml.attr(Xml.tag(c.pr, "vAlign"), "val")) {
                    "center" -> st.append("vertical-align:middle;")
                    "bottom" -> st.append("vertical-align:bottom;")
                }
                if (st.isNotEmpty()) out.append(" style=\"").append(st).append('"')
                out.append('>')
                val saved = lastStyle
                lastStyle = null
                renderBody(c.cell.bodyElements, out, header)
                lastStyle = saved
                out.append("</td>")
            }
            out.append("</tr>")
        }
        out.append("</tbody></table>")
        lastStyle = null
    }

    // ── Footnotes ────────────────────────────────────────────────────────────

    private fun renderFootnotes(out: StringBuilder) {
        if (footnoteOrder.isEmpty()) return
        val notes = try { doc.footnotes } catch (_: Throwable) { null } ?: return
        val byId = HashMap<String, org.apache.poi.xwpf.usermodel.XWPFFootnote>()
        for (n in notes) {
            val id = try { n.ctFtnEdn.id?.toString() } catch (_: Throwable) { null } ?: continue
            byId[id] = n
        }
        out.append("<div class=\"notes\">")
        for ((id, num) in footnoteOrder) {
            val note = byId[id] ?: continue
            val sb = StringBuilder()
            renderBody(note.bodyElements, sb, header = true)
            val html = Regex("\u0001(\\d+)\u0001").replace(sb.toString()) { "0" }
            out.append("<div id=\"fn$id\" style=\"display:flex;gap:6px\"><span>$num</span><div>").append(html).append("</div></div>")
        }
        out.append("</div>")
    }
}
