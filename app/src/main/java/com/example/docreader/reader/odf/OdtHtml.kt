package com.example.docreader.reader.odf

import com.example.docreader.reader.slides.Pkg
import com.example.docreader.reader.slides.at
import com.example.docreader.reader.slides.kid
import com.example.docreader.reader.slides.kids
import com.example.docreader.reader.slides.ln
import com.example.docreader.reader.word.PageSetup
import com.example.docreader.reader.word.WordHtml
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File

/** OpenDocument text (.odt/.ott) → the paged Word viewer. */
internal class OdtHtml(private val pkg: Pkg, private val outDir: File) {

    private lateinit var st: Odf.Styles
    private var imageCount = 0
    private var outlineCount = 0
    private val notes = ArrayList<String>()

    fun convert(): String {
        val content = pkg.xml("content.xml") ?: throw IllegalStateException("No content")
        val styles = pkg.xml("styles.xml")
        st = Odf.Styles(listOf(styles, content))

        // page size, margins, header and footer from the first master page
        val master = styles?.kid("master-styles")?.kids("master-page")?.let { mps -> mps.firstOrNull { it.at("name") == "Standard" } ?: mps.firstOrNull() }
        val layout = master?.at("page-layout-name")?.let { st.extra["page-layout:$it"] }
        val lp = layout?.kids()?.firstOrNull { it.ln == "page-layout-properties" }
        fun len(a: String, def: Int) = Odf.px(lp?.at(a))?.toInt() ?: def
        val page = PageSetup(len("page-width", 794), len("page-height", 1123), len("margin-top", 76), len("margin-bottom", 76),
            len("margin-left", 76), len("margin-right", 76), 30, 30)
        val header = master?.kid("header")?.let { h -> StringBuilder().also { body(h, it) }.toString().ifBlank { null } }
        val footer = master?.kid("footer")?.let { f -> StringBuilder().also { body(f, it) }.toString().ifBlank { null } }

        val out = StringBuilder()
        content.kid("body")?.kid("text")?.let { body(it, out) }
        if (notes.isNotEmpty()) {
            out.append("<hr style=\"width:30%;margin:16px 0 8px 0\"><div style=\"font-size:9pt\">")
            notes.forEachIndexed { i, n -> out.append("<p><sup>${i + 1}</sup> $n</p>") }
            out.append("</div>")
        }
        val def = st.resolve(null, "paragraph")
        return WordHtml.build(page, out.toString(), header, footer,
            defaultFont = (def["font-name"] ?: def["font-family"])?.trim('\'', '"'),
            defaultSizePt = Odf.pt(def["font-size"]) ?: 12f)
    }

    private fun body(e: Element, out: StringBuilder) {
        for (k in e.kids()) {
            try {
                when (k.ln) {
                    "p", "h" -> paragraph(k, out)
                    "list" -> list(k, out, 1)
                    "table" -> table(k, out)
                    "section", "index-body", "table-of-content", "alphabetical-index", "illustration-index", "deletion" ->
                        if (k.ln != "deletion") body(k, out)
                    "soft-page-break" -> {}
                    "frame" -> frame(k, out)
                }
            } catch (e: OutOfMemoryError) { throw e } catch (_: Throwable) { }
        }
    }

    private fun paragraph(p: Element, out: StringBuilder, prefix: String = "") {
        val props = st.resolve(p.at("style-name"), "paragraph")
        if (props["break-before"] == "page") out.append(WordHtml.PAGE_BREAK)
        val isH = p.ln == "h"
        val level = if (isH) (p.at("outline-level")?.toIntOrNull() ?: 1).coerceIn(1, 6) else 0
        val tag = if (isH) "h$level" else "p"
        val css = Odf.paraCss(props) + Odf.textCss(props) + if (isH) "margin-block:0.4em;" else "margin:0;"
        val idAttr = if (isH) " id=\"ol${outlineCount++}\" data-outline=\"$level\"" else ""
        val inner = StringBuilder()
        inline(p, inner)
        out.append("<$tag style=\"$css\"$idAttr>").append(prefix).append(if (inner.isEmpty()) "<br>" else inner).append("</$tag>")
        if (props["break-after"] == "page") out.append(WordHtml.PAGE_BREAK)
    }

    private fun inline(e: Element, out: StringBuilder) {
        var n = e.firstChild
        while (n != null) {
            when (n.nodeType) {
                Node.TEXT_NODE -> out.append(Odf.esc(n.nodeValue ?: ""))
                Node.ELEMENT_NODE -> {
                    val k = n as Element
                    when (k.ln) {
                        "span" -> { val css = Odf.textCss(st.resolve(k.at("style-name"), "text")); out.append("<span style=\"$css\">"); inline(k, out); out.append("</span>") }
                        "a" -> { val href = k.at("href") ?: ""; out.append("<a href=\"${Odf.esc(href)}\">"); inline(k, out); out.append("</a>") }
                        "s" -> repeat((k.at("c")?.toIntOrNull() ?: 1).coerceAtMost(200)) { out.append("&nbsp;") }
                        "tab" -> out.append("<span class=\"tab\"></span>")
                        "line-break" -> out.append("<br>")
                        "page-number" -> out.append("<span class=\"pg\"></span>")
                        "page-count" -> out.append("<span class=\"pgs\"></span>")
                        "note" -> {
                            val body = StringBuilder(); k.kid("note-body")?.let { nb -> nb.kids().forEach { c -> inline(c, body); body.append(' ') } }
                            notes.add(body.toString().trim())
                            out.append("<sup>${notes.size}</sup>")
                        }
                        "frame" -> frame(k, out)
                        "annotation", "bookmark", "bookmark-start", "bookmark-end", "soft-page-break", "change", "change-start", "change-end", "deletion" -> {}
                        else -> inline(k, out)
                    }
                }
            }
            n = n.nextSibling
        }
    }

    private fun frame(f: Element, out: StringBuilder) {
        val w = Odf.px(f.at("width"))?.toInt()
        val img = f.kid("image")
        val href = img?.at("href")
        if (href != null && !href.startsWith("http")) {
            val path = href.removePrefix("./")
            val ext = path.substringAfterLast('.', "").lowercase()
            if (ext in setOf("png", "jpg", "jpeg", "gif", "bmp", "webp", "svg")) {
                val bytes = pkg.bytes(path)
                if (bytes != null) {
                    val name = "img${imageCount++}.$ext"
                    try { File(outDir, name).writeBytes(bytes)
                        out.append("<img src=\"$name\"${if (w != null) " width=\"$w\"" else ""} style=\"max-width:100%;height:auto;vertical-align:bottom\">")
                        return
                    } catch (_: Throwable) {}
                }
            }
            out.append("<span class=\"ph\">Picture</span>")
            return
        }
        f.kid("text-box")?.let { tb -> out.append("<span class=\"tb\">"); val inner = StringBuilder(); body(tb, inner); out.append(inner).append("</span>") }
        if (f.kid("object") != null) out.append("<span class=\"ph\">Chart or object</span>")
    }

    private fun list(l: Element, out: StringBuilder, depth: Int, styleName: String? = null) {
        val name = l.at("style-name") ?: styleName
        val lvl = st.listStyles[name]?.kids()?.firstOrNull { it.at("level") == depth.toString() }
        val numbered = lvl?.ln == "list-level-style-number"
        val fmt = lvl?.at("num-format") ?: "1"
        val bulletChar = lvl?.at("bullet-char")?.takeIf { it.isNotBlank() }
        val tag = if (numbered) "ol" else "ul"
        val type = when (fmt) { "a" -> " type=\"a\""; "A" -> " type=\"A\""; "i" -> " type=\"i\""; "I" -> " type=\"I\""; else -> "" }
        val bullet = if (!numbered && bulletChar != null && bulletChar !in setOf("•", "●")) "list-style-type:'${bulletChar.replace("'", "")} ';" else ""
        out.append("<$tag$type style=\"margin:0;padding-left:24px;$bullet\">")
        for (item in l.kids()) {
            if (item.ln != "list-item" && item.ln != "list-header") continue
            out.append("<li>")
            for (c in item.kids()) when (c.ln) {
                "p", "h" -> paragraph(c, out)
                "list" -> list(c, out, depth + 1, name)
                "table" -> table(c, out)
            }
            out.append("</li>")
        }
        out.append("</$tag>")
    }

    private fun table(t: Element, out: StringBuilder) {
        val cols = ArrayList<Float?>()
        fun columns(e: Element) {
            for (c in e.kids()) when (c.ln) {
                "table-column" -> {
                    val w = Odf.px(st.resolve(c.at("style-name"), "table-column")["column-width"])
                    repeat((c.at("number-columns-repeated")?.toIntOrNull() ?: 1).coerceAtMost(200)) { cols.add(w) }
                }
                "table-columns", "table-header-columns", "table-column-group" -> columns(c)
            }
        }
        columns(t)
        val tprops = st.resolve(t.at("style-name"), "table")
        val width = Odf.px(tprops["width"])
        out.append("<table style=\"border-collapse:collapse;${if (width != null) "width:${width.toInt()}px;" else "width:100%;"}margin:4px 0\">")
        if (cols.isNotEmpty()) { out.append("<colgroup>"); cols.forEach { out.append("<col${if (it != null) " style=\"width:${it.toInt()}px\"" else ""}>") }; out.append("</colgroup>") }
        fun rows(e: Element) {
            for (r in e.kids()) when (r.ln) {
                "table-row" -> {
                    out.append("<tr>")
                    for (c in r.kids()) {
                        if (c.ln != "table-cell") continue
                        val cp = st.resolve(c.at("style-name"), "table-cell")
                        val css = StringBuilder("padding:2px 5px;vertical-align:top;")
                        Odf.color(cp["background-color"])?.let { css.append("background:$it;") }
                        for (side in listOf("top", "bottom", "left", "right")) {
                            Odf.border(cp["border-$side"] ?: cp["border"])?.let { (w, col) -> css.append("border-$side:${Odf.fmt(w)}px solid $col;") }
                        }
                        val cs = c.at("number-columns-spanned")?.toIntOrNull()?.takeIf { it > 1 }?.let { " colspan=\"$it\"" } ?: ""
                        val rs = c.at("number-rows-spanned")?.toIntOrNull()?.takeIf { it > 1 }?.let { " rowspan=\"$it\"" } ?: ""
                        val inner = StringBuilder(); body(c, inner)
                        repeat((c.at("number-columns-repeated")?.toIntOrNull() ?: 1).coerceIn(1, 50)) { out.append("<td$cs$rs style=\"$css\">$inner</td>") }
                    }
                    out.append("</tr>")
                }
                "table-header-rows", "table-rows", "table-row-group" -> rows(r)
            }
        }
        rows(t)
        out.append("</table>")
    }
}
