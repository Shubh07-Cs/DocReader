package com.example.docreader.reader.odf

import com.example.docreader.reader.slides.Geom
import com.example.docreader.reader.slides.Pkg
import com.example.docreader.reader.slides.SlideHtml
import com.example.docreader.reader.slides.at
import com.example.docreader.reader.slides.kid
import com.example.docreader.reader.slides.kids
import com.example.docreader.reader.slides.ln
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.File
import java.util.Locale
import kotlin.math.PI

/** OpenDocument presentations (.odp/.otp) → the slide viewer. */
internal class OdpHtml(private val pkg: Pkg, private val outDir: File) {

    private lateinit var st: Odf.Styles
    private var imageCount = 0
    private var idCount = 0
    private val images = HashMap<String, String?>()

    fun convert(): SlideHtml.Deck {
        val content = pkg.xml("content.xml") ?: throw IllegalStateException("No content")
        val styles = pkg.xml("styles.xml")
        st = Odf.Styles(listOf(styles, content))
        val pres = content.kid("body")?.kid("presentation") ?: throw IllegalStateException("No presentation")
        val pages = pres.kids("page")
        // slide size from the first page's master
        val firstMaster = pages.firstOrNull()?.at("master-page-name")?.let { st.extra["master-page:$it"] }
        val layout = firstMaster?.at("page-layout-name")?.let { st.extra["page-layout:$it"] }
        val lp = layout?.kids()?.firstOrNull { it.ln == "page-layout-properties" }
        val w = Odf.px(lp?.at("page-width")) ?: 1067f
        val h = Odf.px(lp?.at("page-height")) ?: 600f

        val slides = ArrayList<SlideHtml.Slide>()
        for (page in pages) {
            try {
                val master = page.at("master-page-name")?.let { st.extra["master-page:$it"] }
                val sb = StringBuilder()
                val pageProps = st.resolve(page.at("style-name"), "drawing-page")
                val masterProps = st.resolve(master?.at("style-name"), "drawing-page")
                val bg = background(pageProps) ?: background(masterProps) ?: "background:#fff;"
                val showMasterShapes = pageProps["background-objects-visible"] != "false"
                if (master != null && showMasterShapes) shapes(master, sb, true)
                shapes(page, sb, false)
                val notes = page.kid("notes")?.let { n ->
                    n.kids().filter { it.ln == "frame" && it.at("class") == "notes" }.joinToString("\n") { plain(it) }.trim()
                }?.takeIf { it.isNotEmpty() }
                val hidden = pageProps["visibility"] == "hidden" || pageProps["display"] == "false"
                slides.add(SlideHtml.Slide(sb.toString(), bg, notes, hidden))
            } catch (e: OutOfMemoryError) { throw e } catch (_: Throwable) {
                slides.add(SlideHtml.Slide("<div class=\"err\">This slide couldn't be shown</div>", "background:#fff;", null, false))
            }
        }
        return SlideHtml.Deck(w.toDouble(), h.toDouble(), slides)
    }

    private fun background(p: Map<String, String>): String? = when (p["fill"]) {
        "solid" -> Odf.color(p["fill-color"])?.let { "background:$it;" }
        "gradient" -> gradient(p["fill-gradient-name"])?.let { (a, b, ang) -> "background:linear-gradient(${f(ang + 180)}deg,$a,$b);" }
        "bitmap" -> p["fill-image-name"]?.let { st.extra["fill-image:$it"]?.at("href") }?.let { image(it) }?.let { "background:url('$it') center/cover no-repeat;" }
        else -> null
    }

    private fun gradient(name: String?): Triple<String, String, Float>? {
        val g = name?.let { st.extra["gradient:$it"] } ?: return null
        val a = Odf.color(g.at("start-color")) ?: "#ffffff"
        val b = Odf.color(g.at("end-color")) ?: "#000000"
        val ang = (g.at("angle")?.let { it.removeSuffix("deg").toFloatOrNull()?.let { v -> if (it.endsWith("deg")) v else v / 10f } } ?: 0f)
        return Triple(a, b, ang)
    }

    private fun plain(e: Element): String = e.textContent?.trim() ?: ""

    private fun image(href: String): String? = images.getOrPut(href) {
        if (href.startsWith("http")) return@getOrPut null
        val path = href.removePrefix("./")
        val ext = path.substringAfterLast('.', "").lowercase()
        if (ext !in setOf("png", "jpg", "jpeg", "gif", "bmp", "webp", "svg")) return@getOrPut null
        val bytes = pkg.bytes(path) ?: return@getOrPut null
        val name = "odp${imageCount++}.$ext"
        try { File(outDir, name).writeBytes(bytes); name } catch (_: Throwable) { null }
    }

    // ── shapes ──────────────────────────────────────────────────────────────

    private class Box(val x: Float, val y: Float, val w: Float, val h: Float, val rot: Float)

    private fun box(e: Element): Box? {
        val w = Odf.px(e.at("width")) ?: return null
        val h = Odf.px(e.at("height")) ?: return null
        val tf = e.at("transform")
        if (tf != null) {
            val rot = Regex("rotate\\s*\\(\\s*(-?[0-9.eE+-]+)\\s*\\)").find(tf)?.groupValues?.get(1)?.toFloatOrNull() ?: 0f
            val tr = Regex("translate\\s*\\(\\s*([^ )]+)\\s+([^ )]+)\\s*\\)").find(tf)
            val x = Odf.px(tr?.groupValues?.get(1)) ?: 0f
            val y = Odf.px(tr?.groupValues?.get(2)) ?: 0f
            return Box(x, y, w, h, (-rot * 180f / PI.toFloat()))
        }
        return Box(Odf.px(e.at("x")) ?: 0f, Odf.px(e.at("y")) ?: 0f, w, h, 0f)
    }

    private fun shapes(parent: Element, sb: StringBuilder, master: Boolean) {
        for (k in parent.kids()) {
            try {
                // On master pages, placeholders are only templates.
                if (master && (k.at("placeholder") == "true" || k.at("class") != null)) continue
                when (k.ln) {
                    "frame" -> frame(k, sb)
                    "custom-shape" -> {
                        val type = k.kid("enhanced-geometry")?.at("type") ?: "rectangle"
                        shape(k, sb, PRESET[type] ?: if (type.startsWith("mso-spt") || type.startsWith("ooxml-")) type.removePrefix("ooxml-") else "rect")
                    }
                    "rect" -> shape(k, sb, if ((Odf.px(k.at("corner-radius")) ?: 0f) > 0f) "roundRect" else "rect")
                    "ellipse", "circle" -> shape(k, sb, "ellipse")
                    "line", "connector" -> line(k, sb)
                    "g" -> shapes(k, sb, master)
                    "polygon", "polyline", "path" -> shape(k, sb, "rect", custom = true)
                }
            } catch (e: OutOfMemoryError) { throw e } catch (_: Throwable) { }
        }
    }

    private fun graphic(e: Element): Map<String, String> {
        // presentation placeholders take their look from the presentation style, shapes from the graphic style
        val p = HashMap<String, String>()
        p.putAll(st.resolve(e.at("style-name"), "graphic"))
        e.attributes?.let { a -> for (i in 0 until a.length) { val n = a.item(i); if (n.nodeName == "presentation:style-name") p.putAll(st.resolve(n.nodeValue, "presentation")) } }
        return p
    }

    private fun shape(e: Element, sb: StringBuilder, prst: String, custom: Boolean = false) {
        val b = box(e) ?: return
        val g = graphic(e)
        val fill = g["fill"] ?: "solid"
        val fillColor = Odf.color(g["fill-color"]) ?: "#729fcf"
        val stroke = g["stroke"] ?: "solid"
        val strokeColor = Odf.color(g["stroke-color"]) ?: "#3465a4"
        val sw = (Odf.px(g["stroke-width"]) ?: 0f).coerceAtLeast(1f)
        val d = if (custom) customPath(e, b) else Geom.preset(if (prst == "cust") "rect" else prst, b.w.toDouble(), b.h.toDouble(), emptyMap())
        val defs = StringBuilder()
        val fa = when (fill) {
            "none" -> "fill=\"none\""
            "gradient" -> gradient(g["fill-gradient-name"])?.let { (a, c, ang) ->
                val id = "og${idCount++}"
                val r = Math.toRadians((ang + 90).toDouble())
                defs.append("<linearGradient id=\"$id\" x1=\"${f((0.5 - Math.cos(r) / 2).toFloat())}\" y1=\"${f((0.5 - Math.sin(r) / 2).toFloat())}\" x2=\"${f((0.5 + Math.cos(r) / 2).toFloat())}\" y2=\"${f((0.5 + Math.sin(r) / 2).toFloat())}\"><stop offset=\"0\" stop-color=\"$a\"/><stop offset=\"1\" stop-color=\"$c\"/></linearGradient>")
                "fill=\"url(#$id)\""
            } ?: "fill=\"$fillColor\""
            "bitmap" -> g["fill-image-name"]?.let { st.extra["fill-image:$it"]?.at("href") }?.let { image(it) }?.let {
                val id = "op${idCount++}"
                defs.append("<pattern id=\"$id\" patternUnits=\"userSpaceOnUse\" width=\"${f(b.w)}\" height=\"${f(b.h)}\"><image href=\"$it\" width=\"${f(b.w)}\" height=\"${f(b.h)}\" preserveAspectRatio=\"none\"/></pattern>")
                "fill=\"url(#$id)\""
            } ?: "fill=\"$fillColor\""
            else -> "fill=\"$fillColor\"" + (g["opacity"]?.removeSuffix("%")?.toFloatOrNull()?.let { " fill-opacity=\"${f(it / 100f)}\"" } ?: "")
        }
        val sa = if (stroke == "none") "" else " stroke=\"$strokeColor\" stroke-width=\"${f(sw)}\"" + if (stroke == "dash") " stroke-dasharray=\"${f(sw * 4)},${f(sw * 3)}\"" else ""
        val text = text(e, g)
        if (fill == "none" && stroke == "none" && text == null) return
        sb.append("<div class=\"s\" style=\"left:${f(b.x)}px;top:${f(b.y)}px;width:${f(b.w)}px;height:${f(b.h)}px;${rot(b)}\">")
        if (fill != "none" || stroke != "none") {
            sb.append("<svg viewBox=\"0 0 ${f(maxOf(b.w, 0.01f))} ${f(maxOf(b.h, 0.01f))}\" preserveAspectRatio=\"none\">")
            if (defs.isNotEmpty()) sb.append("<defs>").append(defs).append("</defs>")
            sb.append("<path d=\"$d\" $fa$sa fill-rule=\"evenodd\" vector-effect=\"non-scaling-stroke\"/></svg>")
        }
        if (text != null) sb.append(text)
        sb.append("</div>")
    }

    private fun customPath(e: Element, b: Box): String {
        val vb = e.at("viewBox")?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toFloatOrNull() }
        val vw = vb?.getOrNull(2)?.takeIf { it > 0 } ?: b.w
        val vh = vb?.getOrNull(3)?.takeIf { it > 0 } ?: b.h
        val vx = vb?.getOrNull(0) ?: 0f; val vy = vb?.getOrNull(1) ?: 0f
        val sx = b.w / vw; val sy = b.h / vh
        e.at("points")?.let { pts ->
            val coords = pts.trim().split(Regex("[\\s,]+")).mapNotNull { it.toFloatOrNull() }
            val sbp = StringBuilder()
            var i = 0
            while (i + 1 < coords.size) { sbp.append(if (i == 0) "M" else "L").append(f((coords[i] - vx) * sx)).append(',').append(f((coords[i + 1] - vy) * sy)).append(' '); i += 2 }
            if (e.ln == "polygon") sbp.append("Z")
            return sbp.toString()
        }
        val d = e.at("d") ?: return Geom.preset("rect", b.w.toDouble(), b.h.toDouble(), emptyMap())
        // scale the path with an SVG transform is simpler: emit numbers scaled by sx, sy for absolute commands only
        return d.replace(Regex("(-?[0-9.]+)[ ,]+(-?[0-9.]+)")) { m ->
            val x = m.groupValues[1].toFloatOrNull() ?: 0f; val y = m.groupValues[2].toFloatOrNull() ?: 0f
            "${f((x - vx) * sx)},${f((y - vy) * sy)}"
        }
    }

    private fun line(e: Element, sb: StringBuilder) {
        val x1 = Odf.px(e.at("x1")) ?: return; val y1 = Odf.px(e.at("y1")) ?: return
        val x2 = Odf.px(e.at("x2")) ?: return; val y2 = Odf.px(e.at("y2")) ?: return
        val g = graphic(e)
        if (g["stroke"] == "none") return
        val c = Odf.color(g["stroke-color"]) ?: "#3465a4"
        val sw = (Odf.px(g["stroke-width"]) ?: 0f).coerceAtLeast(1f)
        val l = minOf(x1, x2); val t = minOf(y1, y2)
        val w = maxOf(1f, kotlin.math.abs(x2 - x1)); val h = maxOf(1f, kotlin.math.abs(y2 - y1))
        val marker = if (g["marker-end"] != null || g["marker-start"] != null) {
            val id = "om${idCount++}"
            "<defs><marker id=\"$id\" viewBox=\"0 0 10 10\" refX=\"8\" refY=\"5\" markerWidth=\"5\" markerHeight=\"5\" orient=\"auto-start-reverse\"><path d=\"M0,0 L10,5 L0,10 Z\" fill=\"$c\"/></marker></defs>" to id
        } else null
        sb.append("<div class=\"s\" style=\"left:${f(l)}px;top:${f(t)}px;width:${f(w)}px;height:${f(h)}px\"><svg viewBox=\"0 0 ${f(w)} ${f(h)}\" style=\"overflow:visible\">")
        marker?.let { sb.append(it.first) }
        sb.append("<line x1=\"${f(x1 - l)}\" y1=\"${f(y1 - t)}\" x2=\"${f(x2 - l)}\" y2=\"${f(y2 - t)}\" stroke=\"$c\" stroke-width=\"${f(sw)}\"")
        if (marker != null) { if (g["marker-end"] != null) sb.append(" marker-end=\"url(#${marker.second})\""); if (g["marker-start"] != null) sb.append(" marker-start=\"url(#${marker.second})\"") }
        sb.append("/></svg></div>")
    }

    private fun frame(e: Element, sb: StringBuilder) {
        val b = box(e) ?: return
        val pos = "left:${f(b.x)}px;top:${f(b.y)}px;width:${f(b.w)}px;height:${f(b.h)}px;${rot(b)}"
        val img = e.kid("image")
        if (img != null) {
            val src = img.at("href")?.let { image(it) }
            sb.append("<div class=\"s pic\" style=\"$pos;overflow:hidden\">")
            sb.append(if (src != null) "<img src=\"$src\" loading=\"lazy\" style=\"width:100%;height:100%\">" else "<div class=\"ph\">Picture</div>")
            sb.append("</div>")
            return
        }
        e.kid("table")?.let { t -> sb.append("<div class=\"s\" style=\"$pos\">").append(table(t)).append("</div>"); return }
        if (e.kid("object") != null || e.kid("object-ole") != null) { sb.append("<div class=\"s\" style=\"$pos\"><div class=\"ph\">Chart or object</div></div>"); return }
        val g = graphic(e)
        val text = text(e, g) ?: return
        val fill = if (g["fill"] == "solid") Odf.color(g["fill-color"])?.let { "background:$it;" } ?: "" else ""
        val border = if (g["stroke"] == "solid") "border:${f((Odf.px(g["stroke-width"]) ?: 1f).coerceAtLeast(1f))}px solid ${Odf.color(g["stroke-color"]) ?: "#000"};" else ""
        sb.append("<div class=\"s\" style=\"$pos$fill$border\">").append(text).append("</div>")
    }

    /** Text of a frame's text box, or of a shape itself. */
    private fun text(e: Element, g: Map<String, String>): String? {
        val tb = e.kid("text-box") ?: e
        val paras = StringBuilder()
        val outline = e.at("class") == "outline"
        val presStyle = (0 until (e.attributes?.length ?: 0)).map { e.attributes.item(it) }.firstOrNull { it.nodeName == "presentation:style-name" }?.nodeValue
        render(tb, paras, g, 0, outline, presStyle)
        if (paras.isEmpty()) return null
        val va = when (g["textarea-vertical-align"]) { "middle" -> "center"; "bottom" -> "flex-end"; else -> if (e.ln == "frame") "flex-start" else "center" }
        val pad = listOf("padding-top", "padding-right", "padding-bottom", "padding-left").map { Odf.px(g[it] ?: g["padding"]) ?: 7f }
        return "<div class=\"t\" style=\"padding:${f(pad[0])}px ${f(pad[1])}px ${f(pad[2])}px ${f(pad[3])}px;justify-content:$va\"><div class=\"ti\">$paras</div></div>"
    }

    private fun render(parent: Element, out: StringBuilder, g: Map<String, String>, depth: Int, outline: Boolean, presStyle: String?) {
        for (k in parent.kids()) when (k.ln) {
            "p", "h" -> paragraph(k, out, g, depth, null, outline, presStyle)
            "list" -> list(k, out, g, depth + 1, outline, presStyle)
        }
    }

    private fun list(l: Element, out: StringBuilder, g: Map<String, String>, depth: Int, outline: Boolean, presStyle: String?) {
        val ls = l.at("style-name")?.let { st.listStyles[it] }
        val lvl = ls?.kids()?.firstOrNull { it.at("level") == depth.toString() }
        var n = 0
        for (item in l.kids()) {
            if (item.ln != "list-item" && item.ln != "list-header") continue
            for (c in item.kids()) when (c.ln) {
                "p", "h" -> {
                    n++
                    val bullet = when (lvl?.ln) {
                        "list-level-style-number" -> num(lvl.at("num-format") ?: "1", n) + (lvl.at("num-suffix") ?: ".")
                        "list-level-style-bullet" -> lvl.at("bullet-char") ?: "•"
                        else -> if (outline) "•" else null
                    }
                    paragraph(c, out, g, depth, bullet, outline, presStyle)
                }
                "list" -> list(c, out, g, depth + 1, outline, presStyle)
            }
        }
    }

    private fun num(fmt: String, n: Int): String = when (fmt) {
        "a" -> ('a' + (n - 1) % 26).toString(); "A" -> ('A' + (n - 1) % 26).toString()
        "i" -> roman(n).lowercase(); "I" -> roman(n)
        else -> n.toString()
    }

    private fun roman(nIn: Int): String {
        var n = nIn.coerceIn(1, 3999); val v = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
        val s = arrayOf("M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I"); val sb = StringBuilder()
        for (i in v.indices) while (n >= v[i]) { sb.append(s[i]); n -= v[i] }; return sb.toString()
    }

    private fun paragraph(p: Element, out: StringBuilder, g: Map<String, String>, depth: Int, bullet: String?, outline: Boolean, presStyle: String?) {
        // outline placeholders: level N uses "...outlineN"
        val levelStyle = if (outline && presStyle != null && depth > 1) presStyle.replace(Regex("outline1$"), "outline$depth") else null
        val base = HashMap(g)
        if (levelStyle != null) base.putAll(st.resolve(levelStyle, "presentation"))
        base.putAll(st.resolve(p.at("style-name"), "paragraph").filterKeys { it !in setOf("fill", "fill-color", "stroke") })
        if (!base.containsKey("font-size")) base["font-size"] = "18pt"
        val css = Odf.paraCss(base) + Odf.textCss(base) + "margin:0;line-height:1.2;"
        val indent = if (depth > 1) "padding-left:${(depth - 1) * 28}px;" else ""
        val inner = StringBuilder()
        inline(p, inner)
        val hasText = inner.isNotEmpty()
        val bu = if (hasText && bullet != null) "<span style=\"display:inline-block;min-width:1.2em\">${Odf.esc(bullet)}</span>" else ""
        out.append("<p style=\"$css$indent\">").append(bu).append(if (hasText) inner else "<br>").append("</p>")
    }

    private fun inline(e: Element, out: StringBuilder) {
        var n = e.firstChild
        while (n != null) {
            when (n.nodeType) {
                Node.TEXT_NODE -> out.append(Odf.esc(n.nodeValue ?: ""))
                Node.ELEMENT_NODE -> {
                    val k = n as Element
                    when (k.ln) {
                        "span" -> { out.append("<span style=\"${Odf.textCss(st.resolve(k.at("style-name"), "text"))}\">"); inline(k, out); out.append("</span>") }
                        "a" -> { out.append("<a href=\"${Odf.esc(k.at("href") ?: "")}\">"); inline(k, out); out.append("</a>") }
                        "s" -> repeat((k.at("c")?.toIntOrNull() ?: 1).coerceAtMost(100)) { out.append("&nbsp;") }
                        "tab" -> out.append("&emsp;")
                        "line-break" -> out.append("<br>")
                        "page-number" -> out.append(Odf.esc(k.textContent ?: ""))
                        else -> inline(k, out)
                    }
                }
            }
            n = n.nextSibling
        }
    }

    private fun table(t: Element): String {
        val sb = StringBuilder("<table class=\"tbl\" style=\"width:100%;height:100%\">")
        fun rows(e: Element) {
            for (r in e.kids()) when (r.ln) {
                "table-row" -> {
                    sb.append("<tr>")
                    for (c in r.kids()) {
                        if (c.ln != "table-cell") continue
                        val cp = st.resolve(c.at("style-name"), "table-cell")
                        val css = StringBuilder("padding:4px 8px;vertical-align:top;border:1px solid #fff;")
                        Odf.color(cp["fill-color"] ?: cp["background-color"])?.let { css.append("background:$it;") } ?: css.append("background:#e8eef7;")
                        val inner = StringBuilder(); render(c, inner, emptyMap(), 0, false, null)
                        val cs = c.at("number-columns-spanned")?.toIntOrNull()?.takeIf { it > 1 }?.let { " colspan=\"$it\"" } ?: ""
                        val rs = c.at("number-rows-spanned")?.toIntOrNull()?.takeIf { it > 1 }?.let { " rowspan=\"$it\"" } ?: ""
                        sb.append("<td$cs$rs style=\"$css\"><div class=\"tc\">$inner</div></td>")
                    }
                    sb.append("</tr>")
                }
                "table-header-rows", "table-rows" -> rows(r)
            }
        }
        rows(t)
        return sb.append("</table>").toString()
    }

    private fun rot(b: Box) = if (b.rot != 0f) "transform-origin:0 0;transform:rotate(${f(b.rot)}deg);" else ""
    private fun f(v: Float) = String.format(Locale.US, "%.2f", v)

    companion object {
        private val PRESET = mapOf(
            "rectangle" to "rect", "round-rectangle" to "roundRect", "ellipse" to "ellipse", "circle" to "ellipse",
            "isosceles-triangle" to "triangle", "right-triangle" to "rtTriangle", "diamond" to "diamond", "parallelogram" to "parallelogram",
            "trapezoid" to "trapezoid", "pentagon" to "pentagon", "hexagon" to "hexagon", "octagon" to "octagon",
            "right-arrow" to "rightArrow", "left-arrow" to "leftArrow", "up-arrow" to "upArrow", "down-arrow" to "downArrow",
            "left-right-arrow" to "leftRightArrow", "up-down-arrow" to "upDownArrow", "chevron" to "chevron", "pentagon-right" to "homePlate",
            "star5" to "star5", "star4" to "star4", "star6" to "star6", "star8" to "star8", "heart" to "heart", "cloud" to "cloud",
            "flowchart-process" to "rect", "flowchart-decision" to "diamond", "flowchart-terminator" to "terminator",
            "flowchart-connector" to "ellipse", "flowchart-data" to "parallelogram", "can" to "can", "frame" to "frame", "ring" to "donut",
            "rectangular-callout" to "wedgeRectCallout", "round-rectangular-callout" to "wedgeRoundRectCallout", "round-callout" to "wedgeEllipseCallout",
            "cross" to "plus", "block-arc" to "blockArc",
        )
    }
}
