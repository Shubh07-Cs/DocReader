package com.example.docreader.reader.slides

import com.example.docreader.reader.word.WordCharts
import com.example.docreader.reader.word.WordHtml
import com.example.docreader.reader.word.WordSmartArt
import org.w3c.dom.Element
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.abs
import kotlin.math.max

/**
 * Converts a .pptx (also .pptm/.ppsx/.potx…) into slides for [SlideHtml].
 * Follows PowerPoint's inheritance: theme → master → layout → slide, for positions,
 * text styles, colours and backgrounds.
 */
internal class PptxHtml(zip: ZipFile, private val outDir: File) {

    private val pkg = Pkg(zip)
    private var imageCount = 0
    private val images = HashMap<String, String?>()
    private var idCount = 0

    // ── text property models ────────────────────────────────────────────────

    private class RP(
        var sz: Double? = null, var b: Boolean? = null, var i: Boolean? = null, var u: Boolean? = null,
        var strike: Boolean? = null, var clr: Clr? = null, var font: String? = null, var baseline: Double? = null,
        var cap: String? = null, var hl: Clr? = null, var spc: Double? = null,
    ) {
        fun over(o: RP?): RP {
            if (o == null) return this
            return RP(o.sz ?: sz, o.b ?: b, o.i ?: i, o.u ?: u, o.strike ?: strike, o.clr ?: clr, o.font ?: font,
                o.baseline ?: baseline, o.cap ?: cap, o.hl ?: hl, o.spc ?: spc)
        }
    }

    private class Spc(val pct: Double?, val pts: Double?)

    private class PP(
        var algn: String? = null, var marL: Double? = null, var indent: Double? = null,
        var bef: Spc? = null, var aft: Spc? = null, var ln: Spc? = null,
        var bu: String? = null /* "none", "char:x", "auto:scheme:start" */, var buClr: Clr? = null,
        var buSz: Double? = null, var buFont: String? = null, var def: RP? = null,
    ) {
        fun over(o: PP?): PP {
            if (o == null) return this
            return PP(o.algn ?: algn, o.marL ?: marL, o.indent ?: indent, o.bef ?: bef, o.aft ?: aft, o.ln ?: ln,
                o.bu ?: bu, o.buClr ?: buClr, o.buSz ?: buSz, o.buFont ?: buFont,
                if (o.def == null) def else (def ?: RP()).over(o.def))
        }
    }

    private class Body(
        var anchor: String? = null, var l: Double? = null, var t: Double? = null, var r: Double? = null, var b: Double? = null,
        var wrap: String? = null, var vert: String? = null, var rot: Double? = null, var anchorCtr: Boolean? = null,
        var fontScale: Double? = null, var lnRed: Double? = null, var norm: Boolean? = null,
    ) {
        fun over(e: Element?): Body {
            if (e == null) return this
            val n = Body(anchor, l, t, r, b, wrap, vert, rot, anchorCtr, fontScale, lnRed, norm)
            e.at("anchor")?.let { n.anchor = it }
            e.num("lIns")?.let { n.l = it / 9525 }; e.num("tIns")?.let { n.t = it / 9525 }
            e.num("rIns")?.let { n.r = it / 9525 }; e.num("bIns")?.let { n.b = it / 9525 }
            e.at("wrap")?.let { n.wrap = it }
            e.at("vert")?.let { n.vert = it }
            e.num("rot")?.let { n.rot = it / 60000 }
            e.at("anchorCtr")?.let { n.anchorCtr = it == "1" || it == "true" }
            e.kid("normAutofit")?.let {
                n.norm = true
                n.fontScale = (it.num("fontScale") ?: 100000.0) / 100000.0
                n.lnRed = (it.num("lnSpcReduction") ?: 0.0) / 100000.0
            }
            if (e.kid("noAutofit") != null || e.kid("spAutoFit") != null) { n.norm = false; n.fontScale = null; n.lnRed = null }
            return n
        }
    }

    /** A master, layout or slide part with its paint context. */
    private inner class Sheet(val path: String, val el: Element, val paint: Paint, val parent: Sheet?) {
        val tree: Element? = el.path("cSld", "spTree")
        fun findPh(type: String?, idx: String?): Element? {
            val all = tree?.deepAll("sp") ?: return null
            val withPh = all.mapNotNull { sp -> sp.path("nvSpPr", "nvPr", "ph")?.let { sp to it } }
            if (idx != null) withPh.firstOrNull { it.second.at("idx") == idx }?.let { return it.first }
            val t = norm(type)
            withPh.firstOrNull { norm(it.second.at("type")) == t }?.let { return it.first }
            return null
        }
    }

    private fun norm(type: String?): String = when (type) {
        "title", "ctrTitle" -> "title"
        "dt", "ftr", "sldNum", "hdr" -> type
        else -> "body"
    }

    private lateinit var theme: Theme
    private var presDefault: Array<PP?> = arrayOfNulls(9)
    private var slideNumberBase = 1
    private val tableStyles = HashMap<String, Element>()

    // ── entry ───────────────────────────────────────────────────────────────

    fun convert(): SlideHtml.Deck {
        val pres = pkg.xml("ppt/presentation.xml") ?: throw IllegalStateException("No presentation part")
        val sz = pres.kid("sldSz")
        val w = (sz?.num("cx") ?: 12192000.0) / 9525
        val h = (sz?.num("cy") ?: 6858000.0) / 9525
        slideNumberBase = pres.at("firstSlideNum")?.toIntOrNull() ?: 1
        presDefault = levels(pres.kid("defaultTextStyle"))
        pkg.xml("ppt/tableStyles.xml")?.kids("tblStyle")?.forEach { s -> s.at("styleId")?.let { tableStyles[it] = s } }

        val ids = pres.kid("sldIdLst")?.kids("sldId") ?: emptyList()
        val slides = ArrayList<SlideHtml.Slide>()
        val paths = ArrayList<String>()
        val masters = HashMap<String, Sheet?>()
        val layouts = HashMap<String, Sheet?>()
        for ((n, sid) in ids.withIndex()) {
            val rel = pkg.rel("ppt/presentation.xml", sid.relAttr("id")) ?: continue
            val path = rel.target
            paths.add(path)
            try {
                val el = pkg.xml(path) ?: continue
                val layoutPath = pkg.relOfType(path, "/slideLayout")?.target
                val layout = layoutPath?.let { lp ->
                    if (layouts.containsKey(lp)) {
                        layouts[lp]
                    } else {
                        val lel = pkg.xml(lp)
                        val mp = pkg.relOfType(lp, "/slideMaster")?.target
                        val master = mp?.let { m ->
                            if (masters.containsKey(m)) masters[m] else {
                                val res = makeMaster(m)
                                masters[m] = res
                                res
                            }
                        }
                        val res = if (lel != null && master != null) Sheet(lp, lel, paintFor(lel, master.paint), master) else null
                        layouts[lp] = res
                        res
                    }
                }
                val master = layout?.parent
                if (layout == null || master == null) { slides.add(SlideHtml.Slide("", "background:#fff;", null, false)); continue }
                val sheet = Sheet(path, el, paintFor(el, layout.paint), layout)
                slides.add(renderSlide(sheet, layout, master, n + slideNumberBase))
            } catch (e: OutOfMemoryError) {
                throw e
            } catch (_: Throwable) {
                slides.add(SlideHtml.Slide("<div class=\"err\">This slide couldn't be shown</div>", "background:#fff;", null, false))
            }
        }
        return SlideHtml.Deck(w, h, slides, paths)
    }

    private fun makeMaster(path: String): Sheet? {
        val el = pkg.xml(path) ?: return null
        val themePath = pkg.relOfType(path, "/theme")?.target
        theme = Theme(themePath?.let { pkg.xml(it) })
        val map = HashMap<String, String>()
        el.kid("clrMap")?.let { cm ->
            val attrs = cm.attributes
            for (i in 0 until attrs.length) { val a = attrs.item(i); map[(a.localName ?: a.nodeName).substringAfter(':')] = a.nodeValue }
        }
        return Sheet(path, el, Paint(theme, map), null)
    }

    /** Layouts and slides may override the colour map. */
    private fun paintFor(el: Element, parent: Paint): Paint {
        val ov = el.path("clrMapOvr", "overrideClrMapping") ?: return parent
        val map = HashMap<String, String>()
        val attrs = ov.attributes
        for (i in 0 until attrs.length) { val a = attrs.item(i); map[(a.localName ?: a.nodeName).substringAfter(':')] = a.nodeValue }
        return Paint(parent.theme, map)
    }

    // ── slide ───────────────────────────────────────────────────────────────

    private fun renderSlide(slide: Sheet, layout: Sheet, master: Sheet, number: Int): SlideHtml.Slide {
        val sb = StringBuilder()
        val bg = background(slide) ?: background(layout) ?: background(master) ?: "background:#fff;"
        val showMaster = slide.el.at("showMasterSp") != "0"
        if (showMaster) {
            if (layout.el.at("showMasterSp") != "0") master.tree?.let { renderTree(it, master, sb, Xf.ID, number, true) }
            layout.tree?.let { renderTree(it, layout, sb, Xf.ID, number, true) }
        }
        slide.tree?.let { renderTree(it, slide, sb, Xf.ID, number, false) }
        val notes = notesText(slide.path)
        return SlideHtml.Slide(sb.toString(), bg, notes, slide.el.at("show") == "0")
    }

    private fun background(s: Sheet): String? {
        val bg = s.el.path("cSld", "bg") ?: return null
        val img = { b: Element -> image(s.path, b) }
        val f = bg.kid("bgPr")?.let { s.paint.fill(it, img) } ?: bg.kid("bgRef")?.let { s.paint.styleFill(it, img) }
        return Paint.cssBackground(f)
    }

    private fun notesText(slidePath: String): String? {
        val np = pkg.relOfType(slidePath, "/notesSlide")?.target ?: return null
        val el = pkg.xml(np) ?: return null
        val body = el.path("cSld", "spTree")?.deepAll("sp")?.firstOrNull { sp ->
            sp.path("nvSpPr", "nvPr", "ph")?.at("type") == "body"
        } ?: return null
        val text = body.kid("txBody")?.kids("p")?.joinToString("\n") { p ->
            p.kids().joinToString("") { k -> when (k.ln) { "r", "fld" -> k.kid("t")?.textContent ?: ""; "br" -> "\n"; else -> "" } }
        }?.trim()
        return text?.takeIf { it.isNotEmpty() }
    }

    // ── coordinates ─────────────────────────────────────────────────────────

    /** Maps a group's child coordinates (EMU) to slide coordinates (EMU). */
    private class Xf(val ox: Double, val oy: Double, val sx: Double, val sy: Double) {
        fun x(v: Double) = ox + v * sx
        fun y(v: Double) = oy + v * sy
        companion object { val ID = Xf(0.0, 0.0, 1.0, 1.0) }
    }

    private class Box(val x: Double, val y: Double, val w: Double, val h: Double, val rot: Double, val flipH: Boolean, val flipV: Boolean)

    private fun box(xfrm: Element?, t: Xf): Box? {
        val off = xfrm?.kid("off") ?: return null
        val ext = xfrm.kid("ext") ?: return null
        val x = t.x(off.num("x") ?: 0.0) / 9525
        val y = t.y(off.num("y") ?: 0.0) / 9525
        val w = (ext.num("cx") ?: 0.0) * t.sx / 9525
        val h = (ext.num("cy") ?: 0.0) * t.sy / 9525
        return Box(x, y, w, h, (xfrm.num("rot") ?: 0.0) / 60000, xfrm.at("flipH") == "1", xfrm.at("flipV") == "1")
    }

    // ── shape tree ──────────────────────────────────────────────────────────

    private fun renderTree(tree: Element, s: Sheet, sb: StringBuilder, t: Xf, number: Int, inherited: Boolean) {
        for (k in tree.kids()) {
            try {
                renderElement(k, s, sb, t, number, inherited)
            } catch (e: OutOfMemoryError) { throw e } catch (_: Throwable) { }
        }
    }

    private fun renderElement(k: Element, s: Sheet, sb: StringBuilder, t: Xf, number: Int, inherited: Boolean) {
        when (k.ln) {
            "sp", "cxnSp" -> renderShape(k, s, sb, t, number, inherited)
            "pic" -> if (!inherited || k.path("nvPicPr", "nvPr", "ph") == null) renderPic(k, s, sb, t)
            "grpSp" -> {
                val x = k.path("grpSpPr", "xfrm")
                val g = if (x != null) {
                    val off = x.kid("off"); val ext = x.kid("ext"); val co = x.kid("chOff"); val ce = x.kid("chExt")
                    val cx = ce?.num("cx")?.takeIf { it > 0 } ?: ext?.num("cx") ?: 1.0
                    val cy = ce?.num("cy")?.takeIf { it > 0 } ?: ext?.num("cy") ?: 1.0
                    val sx = (ext?.num("cx") ?: cx) / cx
                    val sy = (ext?.num("cy") ?: cy) / cy
                    val ox = (off?.num("x") ?: 0.0) - (co?.num("x") ?: 0.0) * sx
                    val oy = (off?.num("y") ?: 0.0) - (co?.num("y") ?: 0.0) * sy
                    Xf(t.x(ox), t.y(oy), t.sx * sx, t.sy * sy)
                } else t
                renderTree(k, s, sb, g, number, inherited)
            }
            "graphicFrame" -> if (!inherited || k.path("nvGraphicFramePr", "nvPr", "ph") == null) renderFrame(k, s, sb, t)
            "AlternateContent" -> {
                val pick = k.kid("Fallback") ?: k.kid("Choice")
                pick?.kids()?.forEach { renderElement(it, s, sb, t, number, inherited) }
            }
        }
    }

    // ── shapes and text ─────────────────────────────────────────────────────

    private fun renderShape(sp: Element, s: Sheet, sb: StringBuilder, t: Xf, number: Int, inherited: Boolean) {
        val ph = sp.path("nvSpPr", "nvPr", "ph")
        if (inherited && ph != null) return      // layout/master placeholders are only templates
        val layoutPh: Element?; val masterPh: Element?
        if (ph != null) {
            val type = ph.at("type"); val idx = ph.at("idx")
            when {
                s.parent?.parent != null -> {      // on a slide
                    layoutPh = s.parent!!.findPh(type, idx)
                    val lt = layoutPh?.path("nvSpPr", "nvPr", "ph")?.at("type") ?: type
                    masterPh = s.parent!!.parent!!.findPh(lt, null)
                }
                s.parent != null -> { layoutPh = null; masterPh = s.parent!!.findPh(type, null) }
                else -> { layoutPh = null; masterPh = null }
            }
        } else { layoutPh = null; masterPh = null }

        val spPr = sp.kid("spPr")
        val bx = box(spPr?.kid("xfrm"), t) ?: box(layoutPh?.path("spPr", "xfrm"), Xf.ID) ?: box(masterPh?.path("spPr", "xfrm"), Xf.ID) ?: return
        val style = sp.kid("style")
        val img = { b: Element -> image(s.path, b) }
        val paint = s.paint

        val prst = spPr?.path("prstGeom")?.at("prst") ?: if (spPr?.kid("custGeom") != null) "cust" else "rect"
        val line = sp.ln == "cxnSp" || Geom.isLine(prst)
        val fill = if (line || Geom.isOpen(prst)) Fill.None else
            paint.fill(spPr, img) ?: layoutPh?.kid("spPr")?.let { paint.fill(it, img) } ?: masterPh?.kid("spPr")?.let { paint.fill(it, img) }
            ?: paint.styleFill(style?.kid("fillRef"), img) ?: Fill.None
        val ln = paint.line(spPr?.kid("ln") ?: layoutPh?.path("spPr", "ln") ?: masterPh?.path("spPr", "ln"), style?.kid("lnRef"))

        // text
        val txBody = sp.kid("txBody")
        val category = when (ph?.at("type")) { null -> if (ph != null) "body" else "other"; "title", "ctrTitle" -> "title"; "body", "subTitle", "obj" -> "body"; else -> "other" }
        val text = if (txBody != null) renderText(txBody, s, category, listOfNotNull(masterPh, layoutPh), style, number) else null

        if (fill == Fill.None && ln == null && text == null) return
        sb.append(shapeHtml(bx, prst, spPr, fill, ln, text, sp))
    }

    private fun shapeHtml(bx: Box, prst: String, spPr: Element?, fill: Fill, ln: Line?, text: String?, sp: Element?): String {
        val w = max(bx.w, 0.0); val h = max(bx.h, 0.0)
        val out = StringBuilder()
        val tf = if (bx.rot != 0.0) "transform:rotate(${f(bx.rot)}deg);" else ""
        out.append("<div class=\"s\" style=\"left:${f(bx.x)}px;top:${f(bx.y)}px;width:${f(w)}px;height:${f(h)}px;$tf${shadow(spPr)}\">")
        if (fill != Fill.None || ln != null) {
            val d = path(prst, spPr, w, h)
            val defs = StringBuilder()
            val fillAttr = when (fill) {
                is Fill.Solid -> "fill=\"#${fill.c.hex()}\"" + (if (fill.c.a < 1) " fill-opacity=\"${f(fill.c.a)}\"" else "")
                is Fill.Grad -> { val id = "g${idCount++}"; defs.append(Paint.svgGrad(id, fill)); "fill=\"url(#$id)\"" }
                is Fill.Img -> {
                    val id = "p${idCount++}"
                    defs.append("<pattern id=\"$id\" patternUnits=\"userSpaceOnUse\" width=\"${f(max(w, 1.0))}\" height=\"${f(max(h, 1.0))}\">" +
                        "<image href=\"${fill.src}\" width=\"${f(max(w, 1.0))}\" height=\"${f(max(h, 1.0))}\" preserveAspectRatio=\"none\" opacity=\"${f(fill.alpha)}\"/></pattern>")
                    "fill=\"url(#$id)\""
                }
                else -> "fill=\"none\""
            }
            var strokeAttr = ""
            if (ln?.c != null) {
                strokeAttr = " stroke=\"#${ln.c.hex()}\" stroke-width=\"${f(ln.w)}\"" +
                    (if (ln.c.a < 1) " stroke-opacity=\"${f(ln.c.a)}\"" else "") + dash(ln.dash, ln.w) + " stroke-linejoin=\"round\""
                if (ln.head != null || ln.tail != null) {
                    val id = "m${idCount++}"
                    defs.append("<marker id=\"$id\" viewBox=\"0 0 10 10\" refX=\"8\" refY=\"5\" markerWidth=\"5\" markerHeight=\"5\" orient=\"auto-start-reverse\">" +
                        "<path d=\"M0,0 L10,5 L0,10 Z\" fill=\"#${ln.c.hex()}\"/></marker>")
                    if (ln.tail != null) strokeAttr += " marker-end=\"url(#$id)\""
                    if (ln.head != null) strokeAttr += " marker-start=\"url(#$id)\""
                }
            }
            val flip = if (bx.flipH || bx.flipV) " style=\"transform:scale(${if (bx.flipH) -1 else 1},${if (bx.flipV) -1 else 1})\"" else ""
            out.append("<svg viewBox=\"0 0 ${f(max(w, 0.01))} ${f(max(h, 0.01))}\" preserveAspectRatio=\"none\"$flip>")
            if (defs.isNotEmpty()) out.append("<defs>").append(defs).append("</defs>")
            out.append("<path d=\"$d\" $fillAttr$strokeAttr fill-rule=\"evenodd\" vector-effect=\"non-scaling-stroke\"/></svg>")
        }
        if (text != null) out.append(text)
        out.append("</div>")
        return out.toString()
    }

    private fun path(prst: String, spPr: Element?, w: Double, h: Double): String {
        if (prst == "cust") {
            val lst = spPr?.path("custGeom", "pathLst")?.kids("path") ?: emptyList()
            val paths = lst.map { p ->
                val cmds = p.kids().map { c ->
                    val pts = c.kids("pt").flatMap { listOf(it.num("x") ?: 0.0, it.num("y") ?: 0.0) }.toMutableList()
                    if (c.ln == "arcTo") { pts.clear(); pts.addAll(listOf(c.num("wR") ?: 0.0, c.num("hR") ?: 0.0, c.num("stAng") ?: 0.0, c.num("swAng") ?: 0.0)) }
                    Geom.Cmd(c.ln, pts.toDoubleArray())
                }
                Triple(p.num("w") ?: w * 9525, p.num("h") ?: h * 9525, cmds)
            }
            if (paths.isNotEmpty()) return Geom.custom(paths, w, h)
        }
        val adj = HashMap<String, Double>()
        spPr?.path("prstGeom", "avLst")?.kids("gd")?.forEach { gd ->
            val v = gd.at("fmla")?.removePrefix("val ")?.trim()?.toDoubleOrNull()
            if (v != null) gd.at("name")?.let { adj[it] = v }
        }
        return Geom.preset(prst, w, h, adj)
    }

    private fun dash(d: String?, w: Double): String = when (d) {
        null, "solid" -> ""
        "dot", "sysDot" -> " stroke-dasharray=\"${f(w)},${f(w * 2)}\""
        "dash", "sysDash" -> " stroke-dasharray=\"${f(w * 4)},${f(w * 3)}\""
        "lgDash" -> " stroke-dasharray=\"${f(w * 8)},${f(w * 3)}\""
        else -> " stroke-dasharray=\"${f(w * 4)},${f(w * 2)},${f(w)},${f(w * 2)}\""
    }

    private fun shadow(spPr: Element?): String {
        val sh = spPr?.path("effectLst", "outerShdw") ?: return ""
        val dist = (sh.num("dist") ?: 0.0) / 9525
        val dir = Math.toRadians((sh.num("dir") ?: 0.0) / 60000)
        val blur = (sh.num("blurRad") ?: 0.0) / 9525
        val c = Paint(theme, emptyMap()).color(sh) ?: Clr(0, 0, 0, 0.35)
        return "filter:drop-shadow(${f(dist * kotlin.math.cos(dir))}px ${f(dist * kotlin.math.sin(dir))}px ${f(blur / 2)}px ${c.css()});"
    }

    // ── text ────────────────────────────────────────────────────────────────

    private fun levels(lst: Element?): Array<PP?> {
        val out = arrayOfNulls<PP>(9)
        if (lst == null) return out
        lst.kid("defPPr")?.let { d -> val p = parsePP(d); for (i in 0 until 9) out[i] = p }
        for (i in 1..9) lst.kid("lvl${i}pPr")?.let { out[i - 1] = (out[i - 1] ?: PP()).over(parsePP(it)) }
        return out
    }

    private fun parsePP(e: Element, paint: Paint? = null): PP {
        val p = PP()
        e.at("algn")?.let { p.algn = it }
        e.num("marL")?.let { p.marL = it / 9525 }
        e.num("indent")?.let { p.indent = it / 9525 }
        fun spc(x: Element?): Spc? = x?.let { Spc(it.kid("spcPct")?.num("val")?.div(100000.0), it.kid("spcPts")?.num("val")?.div(100.0)) }
        spc(e.kid("spcBef"))?.let { p.bef = it }
        spc(e.kid("spcAft"))?.let { p.aft = it }
        spc(e.kid("lnSpc"))?.let { p.ln = it }
        for (k in e.kids()) when (k.ln) {
            "buNone" -> p.bu = "none"
            "buChar" -> p.bu = "char:" + (k.at("char") ?: "•")
            "buAutoNum" -> p.bu = "auto:" + (k.at("type") ?: "arabicPeriod") + ":" + (k.at("startAt") ?: "1")
            "buBlip" -> p.bu = "char:•"
            "buClr" -> p.buClr = (paint ?: currentPaint)?.color(k)
            "buSzPct" -> p.buSz = (k.num("val") ?: 100000.0) / 100000.0
            "buFont" -> p.buFont = k.at("typeface")
            "defRPr" -> p.def = parseRP(k)
        }
        return p
    }

    private var currentPaint: Paint? = null

    private fun parseRP(e: Element): RP {
        val r = RP()
        e.num("sz")?.let { r.sz = it / 100 }
        e.at("b")?.let { r.b = it == "1" || it == "true" }
        e.at("i")?.let { r.i = it == "1" || it == "true" }
        e.at("u")?.let { r.u = it != "none" }
        e.at("strike")?.let { r.strike = it != "noStrike" }
        e.num("baseline")?.let { r.baseline = it / 1000 }
        e.at("cap")?.let { r.cap = it }
        e.num("spc")?.let { r.spc = it / 100 }
        val paint = currentPaint
        if (paint != null) {
            e.kid("solidFill")?.let { r.clr = paint.color(it) }
            e.kid("gradFill")?.let { g -> g.kid("gsLst")?.kids("gs")?.firstOrNull()?.let { r.clr = paint.color(it) } }
            e.kid("highlight")?.let { r.hl = paint.color(it) }
        }
        e.kid("latin")?.at("typeface")?.let { r.font = it }
        return r
    }

    /** Text body of a shape or table cell → HTML ("t" div), or null if it has no visible text. */
    private fun renderText(
        txBody: Element, s: Sheet, category: String, phChain: List<Element>, style: Element?, number: Int,
        cell: Boolean = false, cellRP: RP? = null,
    ): String? {
        currentPaint = s.paint
        val paras = txBody.kids("p")
        if (paras.isEmpty()) return null
        if (paras.all { p -> p.kids().none { it.ln == "r" || it.ln == "fld" } } && !cell) return null

        // level styles, lowest priority first
        val master = generateSequence(s) { it.parent }.last()
        val txStyles = master.el.kid("txStyles")
        val catStyle = when (category) { "title" -> txStyles?.kid("titleStyle"); "body" -> txStyles?.kid("bodyStyle"); else -> txStyles?.kid("otherStyle") }
        // PowerPoint order: master text styles < shape style (fontRef) < placeholder/shape lists < paragraph < run
        val low = ArrayList<Array<PP?>>()
        if (category == "other") low.add(presDefault)
        low.add(levels(catStyle))
        val styleRP = style?.kid("fontRef")?.let { fr ->
            RP(clr = s.paint.color(fr), font = when (fr.at("idx")) { "major" -> "+mj-lt"; "minor" -> "+mn-lt"; else -> null })
        }
        val high = ArrayList<Array<PP?>>()
        for (ph in phChain) high.add(levels(ph.path("txBody", "lstStyle")))
        high.add(levels(txBody.kid("lstStyle")))

        var body = Body(l = 9.6, t = 4.8, r = 9.6, b = 4.8)
        for (ph in phChain) body = body.over(ph.path("txBody", "bodyPr"))
        body = body.over(txBody.kid("bodyPr"))
        val scale = if (body.norm == true) (body.fontScale ?: 1.0) else 1.0
        val lnRed = if (body.norm == true) (body.lnRed ?: 0.0) else 0.0

        val out = StringBuilder()
        val counters = IntArray(9)
        val lastAuto = Array<String?>(9) { null }
        for (p in paras) {
            val pPr = p.kid("pPr")
            val lvl = (pPr?.at("lvl")?.toIntOrNull() ?: 0).coerceIn(0, 8)
            var lowPP = PP()
            for (lv in low) lowPP = lowPP.over(lv[lvl])
            var highPP = PP()
            for (lv in high) highPP = highPP.over(lv[lvl])
            val pPrParsed = pPr?.let { parsePP(it, s.paint) }
            if (pPrParsed != null) highPP = highPP.over(pPrParsed)
            val pp = lowPP.over(highPP)
            var baseRP = RP(sz = 18.0, clr = s.paint.scheme("tx1"), font = "+mn-lt")
            if (category == "title") baseRP = baseRP.over(RP(font = "+mj-lt"))
            baseRP = baseRP.over(lowPP.def).over(styleRP).over(cellRP).over(highPP.def)

            val runs = StringBuilder()
            var firstSize: Double? = null
            var firstRP: RP? = null
            for (k in p.kids()) {
                when (k.ln) {
                    "r", "fld" -> {
                        var rp = k.kid("rPr")?.let { baseRP.over(parseRP(it)) } ?: baseRP
                        var raw = k.kid("t")?.textContent ?: ""
                        if (k.ln == "fld" && k.at("type") == "slidenum") raw = number.toString()
                        if (raw.isEmpty()) continue
                        val link = k.kid("rPr")?.kid("hlinkClick")
                        if (link != null && k.path("rPr", "solidFill") == null) rp = rp.over(RP(clr = s.paint.scheme("hlink"), u = true))
                        if (firstSize == null) { firstSize = rp.sz; firstRP = rp }
                        val span = "<span style=\"${runCss(rp, scale)}\">${esc(raw)}</span>"
                        runs.append(linkWrap(link, s, span))
                    }
                    "br" -> runs.append("<br>")
                }
            }
            val endRP = p.kid("endParaRPr")?.let { baseRP.over(parseRP(it)) } ?: baseRP
            val size = (firstSize ?: endRP.sz ?: 18.0) * scale

            // bullet
            var bullet = ""
            val hasText = runs.isNotEmpty()
            val bu = pp.bu
            if (hasText && bu != null && bu != "none") {
                val bc = pp.buClr ?: (firstRP ?: endRP).clr
                val bsz = size * (pp.buSz ?: 1.0)
                val label = if (bu.startsWith("char:")) bulletChar(bu.removePrefix("char:"), pp.buFont) else {
                    val parts = bu.split(':')
                    val scheme = parts.getOrNull(1) ?: "arabicPeriod"
                    val start = parts.getOrNull(2)?.toIntOrNull() ?: 1
                    if (lastAuto[lvl] != scheme) { counters[lvl] = 0; lastAuto[lvl] = scheme }
                    for (j in lvl + 1 until 9) { counters[j] = 0; lastAuto[j] = null }
                    val n = start + counters[lvl]++
                    autoNum(scheme, n)
                }
                val ind = -(pp.indent ?: 0.0)
                val bcss = "font-size:calc(${f(bsz)}pt*var(--k,1));" + (bc?.let { "color:${it.css()};" } ?: "") +
                    (if (bu.startsWith("char:")) "font-family:sans-serif;" else "") +
                    if (ind > 0) "display:inline-block;min-width:${f(ind)}px;text-indent:0;" else "margin-right:.4em;"
                bullet = "<span class=\"bu\" style=\"$bcss\">${esc(label)}</span>"
            } else if (hasText) {
                // a paragraph without bullet resets numbering at its level
                counters[lvl] = 0; lastAuto[lvl] = null
            }

            val pcss = StringBuilder()
            pcss.append("font-size:calc(${f(size)}pt*var(--k,1));")
            when (pp.algn) { "ctr" -> pcss.append("text-align:center;"); "r" -> pcss.append("text-align:right;"); "just", "dist" -> pcss.append("text-align:justify;") }
            val marL = pp.marL ?: 0.0
            val indent = pp.indent ?: 0.0
            if (marL != 0.0) pcss.append("padding-left:${f(marL)}px;")
            if (indent != 0.0) pcss.append("text-indent:${f(indent)}px;")
            val lh = pp.ln?.let { sp -> sp.pct?.let { "line-height:${f(max(0.5, (it - lnRed)) * 1.2)};" } ?: sp.pts?.let { "line-height:${f(it)}pt;" } }
                ?: "line-height:${f((1.0 - lnRed) * 1.2)};"
            pcss.append(lh)
            pp.bef?.let { sp -> spcCss("margin-top", sp, size, out.isEmpty())?.let { pcss.append(it) } }
            pp.aft?.let { sp -> spcCss("margin-bottom", sp, size, false)?.let { pcss.append(it) } }
            out.append("<p style=\"$pcss\">").append(bullet).append(if (hasText) runs else "<br>").append("</p>")
        }

        val css = StringBuilder()
        css.append("padding:${f(body.t ?: 4.8)}px ${f(body.r ?: 9.6)}px ${f(body.b ?: 4.8)}px ${f(body.l ?: 9.6)}px;")
        css.append("justify-content:" + when (body.anchor) { "ctr" -> "center"; "b" -> "flex-end"; else -> "flex-start" } + ";")
        if (body.wrap == "none") css.append("white-space:nowrap;align-items:" + (if (body.anchorCtr == true) "center" else "flex-start") + ";")
        when (body.vert) {
            "vert", "eaVert", "wordArtVertRtl", "mongolianVert" -> css.append("writing-mode:vertical-rl;")
            "vert270" -> css.append("writing-mode:vertical-rl;transform:rotate(180deg);")
            "wordArtVert" -> css.append("writing-mode:vertical-rl;text-orientation:upright;")
        }
        body.rot?.takeIf { it != 0.0 }?.let { css.append("transform:rotate(${f(it)}deg);") }
        val fit = if (body.norm == true) " data-fit=\"1\"" else ""
        return "<div class=\"t\" style=\"$css\"$fit><div class=\"ti\">$out</div></div>"
    }

    private fun spcCss(prop: String, sp: Spc, size: Double, first: Boolean): String? {
        if (first && prop == "margin-top") return null
        sp.pts?.let { return "$prop:${f(it)}pt;" }
        sp.pct?.let { return "$prop:calc(${f(it * size * 1.2)}pt*var(--k,1));" }
        return null
    }

    private fun linkWrap(link: Element?, s: Sheet, html: String): String {
        if (link == null) return html
        val action = link.at("action") ?: ""
        val rel = pkg.rel(s.path, link.relAttr("id"))
        return when {
            rel != null && rel.external -> "<a href=\"${esc(rel.target)}\">$html</a>"
            action.contains("hlinksldjump") && rel != null -> "<a href=\"#\" data-slide=\"${esc(rel.target)}\">$html</a>"
            action.contains("nextslide") -> "<a href=\"#\" data-go=\"next\">$html</a>"
            action.contains("previousslide") -> "<a href=\"#\" data-go=\"prev\">$html</a>"
            action.contains("firstslide") -> "<a href=\"#\" data-go=\"first\">$html</a>"
            action.contains("lastslide") -> "<a href=\"#\" data-go=\"last\">$html</a>"
            else -> html
        }
    }

    private fun runCss(r: RP, scale: Double): String {
        val sb = StringBuilder()
        var size = (r.sz ?: 18.0) * scale
        if ((r.baseline ?: 0.0) != 0.0) {
            size *= 0.7
            sb.append("vertical-align:${if (r.baseline!! > 0) "super" else "sub"};")
        }
        sb.append("font-size:calc(${f(size)}pt*var(--k,1));")
        if (r.b == true) sb.append("font-weight:bold;")
        if (r.i == true) sb.append("font-style:italic;")
        val deco = listOfNotNull(if (r.u == true) "underline" else null, if (r.strike == true) "line-through" else null)
        if (deco.isNotEmpty()) sb.append("text-decoration:${deco.joinToString(" ")};")
        r.clr?.let { sb.append("color:${it.css()};") }
        theme.font(r.font)?.let { name -> WordHtml.cssFont(name)?.let { sb.append("font-family:${it.replace("\"", "'")};") } }
        when (r.cap) { "all" -> sb.append("text-transform:uppercase;"); "small" -> sb.append("font-variant:small-caps;") }
        r.hl?.let { sb.append("background:${it.css()};") }
        r.spc?.takeIf { it != 0.0 }?.let { sb.append("letter-spacing:${f(it)}pt;") }
        return sb.toString()
    }

    private fun bulletChar(c: String, font: String?): String {
        val fnt = font?.lowercase() ?: ""
        if (fnt.contains("wingdings")) return WINGDINGS[c] ?: "•"
        if (fnt.contains("symbol")) return when (c) { "·", "" -> "•"; "" -> "▪"; else -> c }
        return when (c) { "" -> "•"; "" -> "▪"; "" -> "➢"; "" -> "✓"; "" -> "❖"; "" -> "■"; else -> c }
    }

    private fun autoNum(scheme: String, n: Int): String {
        val core = when {
            scheme.startsWith("alphaLc") -> alpha(n).lowercase()
            scheme.startsWith("alphaUc") -> alpha(n)
            scheme.startsWith("romanLc") -> roman(n).lowercase()
            scheme.startsWith("romanUc") -> roman(n)
            else -> n.toString()
        }
        return when {
            scheme.endsWith("ParenBoth") -> "($core)"
            scheme.endsWith("ParenR") -> "$core)"
            scheme.endsWith("Period") -> "$core."
            scheme.endsWith("Minus") -> "- $core -"
            else -> core
        }
    }

    private fun alpha(nIn: Int): String { var n = nIn; val sb = StringBuilder(); while (n > 0) { n--; sb.insert(0, ('A' + n % 26)); n /= 26 }; return sb.toString() }
    private fun roman(nIn: Int): String {
        var n = nIn.coerceIn(1, 3999)
        val v = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
        val s = arrayOf("M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I")
        val sb = StringBuilder()
        for (i in v.indices) while (n >= v[i]) { sb.append(s[i]); n -= v[i] }
        return sb.toString()
    }

    // ── pictures ────────────────────────────────────────────────────────────

    private fun renderPic(pic: Element, s: Sheet, sb: StringBuilder, t: Xf) {
        val spPr = pic.kid("spPr")
        var bx = box(spPr?.kid("xfrm"), t)
        if (bx == null) {
            // picture placeholder: take position from the layout
            val ph = pic.path("nvPicPr", "nvPr", "ph")
            val lp = ph?.let { s.parent?.findPh(it.at("type"), it.at("idx")) }
            bx = box(lp?.path("spPr", "xfrm"), Xf.ID) ?: return
        }
        val blipFill = pic.kid("blipFill") ?: return
        val blip = blipFill.kid("blip")
        val src = blip?.let { image(s.path, it) }
        val w = bx.w; val h = bx.h
        val prst = spPr?.path("prstGeom")?.at("prst") ?: "rect"
        val tf = ArrayList<String>()
        if (bx.rot != 0.0) tf.add("rotate(${f(bx.rot)}deg)")
        if (bx.flipH) tf.add("scaleX(-1)")
        if (bx.flipV) tf.add("scaleY(-1)")
        val clip = when (prst) {
            "rect" -> ""
            "ellipse" -> "border-radius:50%;"
            "roundRect" -> "border-radius:${f(minOf(w, h) * 0.1667)}px;"
            else -> "clip-path:path('${path(prst, spPr, w, h)}');"
        }
        val out = StringBuilder()
        out.append("<div class=\"s pic\" style=\"left:${f(bx.x)}px;top:${f(bx.y)}px;width:${f(w)}px;height:${f(h)}px;overflow:hidden;$clip")
        if (tf.isNotEmpty()) out.append("transform:${tf.joinToString(" ")};")
        out.append(shadow(spPr)).append("\">")
        if (src == null) {
            out.append("<div class=\"ph\">Picture</div>")
        } else {
            val sr = blipFill.kid("srcRect")
            val l = (sr?.num("l") ?: 0.0) / 100000; val tp = (sr?.num("t") ?: 0.0) / 100000
            val r = (sr?.num("r") ?: 0.0) / 100000; val b = (sr?.num("b") ?: 0.0) / 100000
            val iw = w / max(0.01, 1 - l - r); val ih = h / max(0.01, 1 - tp - b)
            val alpha = blip.kid("alphaModFix")?.num("amt")?.let { "opacity:${f(it / 100000)};" } ?: ""
            out.append("<img src=\"$src\" loading=\"lazy\" style=\"position:absolute;left:${f(-l * iw)}px;top:${f(-tp * ih)}px;width:${f(iw)}px;height:${f(ih)}px;$alpha\">")
        }
        val ln = s.paint.line(spPr?.kid("ln"), pic.path("style", "lnRef"))
        if (ln?.c != null) out.append("<div style=\"position:absolute;inset:0;border:${f(ln.w)}px solid ${ln.c.css()};$clip\"></div>")
        out.append("</div>")
        sb.append(out)
    }

    /** Writes the picture referenced by a blip next to the HTML; returns its file name. */
    private fun image(part: String, blip: Element): String? {
        // prefer an SVG version when the file has one
        val svgId = blip.deepAll("svgBlip").firstOrNull()?.relAttr("embed")
        val id = svgId ?: blip.relAttr("embed") ?: return null
        val rel = pkg.rel(part, id) ?: return null
        if (rel.external) return null
        return images.getOrPut(rel.target) {
            val ext = rel.target.substringAfterLast('.', "").lowercase()
            if (ext !in setOf("png", "jpg", "jpeg", "gif", "bmp", "webp", "svg")) return@getOrPut null
            val bytes = pkg.bytes(rel.target) ?: return@getOrPut null
            val name = "img${imageCount++}.$ext"
            try { File(outDir, name).writeBytes(bytes); name } catch (_: Throwable) { null }
        }
    }

    // ── tables, charts, SmartArt ────────────────────────────────────────────

    private fun renderFrame(gf: Element, s: Sheet, sb: StringBuilder, t: Xf) {
        val bx = box(gf.kid("xfrm"), t) ?: return
        val gd = gf.path("graphic", "graphicData") ?: return
        val uri = gd.at("uri") ?: ""
        val pos = "left:${f(bx.x)}px;top:${f(bx.y)}px;width:${f(bx.w)}px;height:${f(bx.h)}px;"
        when {
            uri.endsWith("/table") -> gd.kid("tbl")?.let { sb.append("<div class=\"s\" style=\"$pos\">").append(table(it, s, bx.w)).append("</div>") }
            uri.endsWith("/chart") -> {
                val xml = pkg.rel(s.path, gd.kid("chart")?.relAttr("id"))?.let { pkg.text(it.target) }
                val svg = try { xml?.let { WordCharts.svg(it, bx.w.toInt(), bx.h.toInt(), (1..6).mapNotNull { n -> s.paint.scheme("accent$n")?.hex() }) } } catch (_: Throwable) { null }
                sb.append("<div class=\"s chart\" style=\"$pos\">").append(svg ?: "<div class=\"ph\">Chart</div>").append("</div>")
            }
            uri.endsWith("/diagram") -> {
                val ids = gd.kid("relIds")
                val dataPath = pkg.rel(s.path, ids?.relAttr("dm"))?.target
                val data = dataPath?.let { pkg.text(it) }
                val drawId = dataPath?.let { pkg.xml(it) }?.deepAll("dataModelExt")?.firstOrNull()?.at("relId")
                val drawing = pkg.rel(s.path, drawId)?.let { pkg.text(it.target) }
                val html = try { WordSmartArt.html(drawing, data, bx.w.toInt(), bx.h.toInt()) } catch (_: Throwable) { null }
                sb.append("<div class=\"s\" style=\"$pos\">").append(html ?: "<div class=\"ph\">Diagram</div>").append("</div>")
            }
            else -> {
                // OLE objects and others: show their preview picture if any
                val pic = gd.deepAll("pic").firstOrNull()
                if (pic != null) {
                    val blip = pic.path("blipFill", "blip")
                    val src = blip?.let { image(s.path, it) }
                    sb.append("<div class=\"s\" style=\"$pos\">")
                    sb.append(if (src != null) "<img src=\"$src\" style=\"width:100%;height:100%;object-fit:contain\">" else "<div class=\"ph\">Object</div>")
                    sb.append("</div>")
                } else sb.append("<div class=\"s\" style=\"$pos\"><div class=\"ph\">Object</div></div>")
            }
        }
    }

    /** Table style parts: fill, text colour, bold and borders for each region. */
    private class Region(var fill: Clr? = null, var text: Clr? = null, var bold: Boolean? = null, val borders: HashMap<String, Line?> = HashMap())

    private fun styleRegions(id: String?, paint: Paint): Map<String, Region> {
        val out = HashMap<String, Region>()
        val st = id?.let { tableStyles[it] }
        if (st != null) {
            for (part in st.kids()) {
                val r = Region()
                part.kid("tcTxStyle")?.let { tx ->
                    tx.at("b")?.let { r.bold = it == "on" }
                    r.text = paint.color(tx) ?: tx.kid("fontRef")?.let { paint.color(it) }
                }
                part.kid("tcStyle")?.let { tc ->
                    r.fill = tc.kid("fill")?.kid("solidFill")?.let { paint.color(it) }
                        ?: tc.kid("fillRef")?.let { paint.color(it) }
                    tc.kid("tcBdr")?.kids()?.forEach { b ->
                        val ln = b.kid("ln")
                        r.borders[b.ln] = if (ln == null) null else paint.line(ln, null)
                    }
                }
                out[part.ln] = r
            }
            return out
        }
        // Built-in styles aren't stored in the file; draw PowerPoint's default look.
        val accent = BUILTIN[id] ?: if (id == null) null else "accent1"
        if (accent == "grid") {
            val black = Line(Clr.BLACK, 1.0, null, null, null)
            out["wholeTbl"] = Region(borders = hashMapOf<String, Line?>("left" to black, "right" to black, "top" to black, "bottom" to black, "insideH" to black, "insideV" to black))
            return out
        }
        if (accent == null || accent == "none") return out
        val base = paint.scheme(accent) ?: Clr(68, 114, 196)
        fun tint(c: Clr, v: Double) = Clr((255 - (255 - c.r) * v).toInt(), (255 - (255 - c.g) * v).toInt(), (255 - (255 - c.b) * v).toInt())
        val white = Line(Clr.WHITE, 1.0, null, null, null)
        out["wholeTbl"] = Region(fill = tint(base, 0.2), text = paint.scheme("tx1"),
            borders = hashMapOf<String, Line?>("left" to white, "right" to white, "top" to white, "bottom" to white, "insideH" to white, "insideV" to white))
        out["band1H"] = Region(fill = tint(base, 0.4))
        out["band1V"] = Region(fill = tint(base, 0.4))
        out["firstRow"] = Region(fill = base, text = Clr.WHITE, bold = true)
        out["lastRow"] = Region(fill = base, text = Clr.WHITE, bold = true)
        out["firstCol"] = Region(fill = base, text = Clr.WHITE, bold = true)
        out["lastCol"] = Region(fill = base, text = Clr.WHITE, bold = true)
        return out
    }

    private fun table(tbl: Element, s: Sheet, width: Double): String {
        val paint = s.paint
        val tblPr = tbl.kid("tblPr")
        val regions = styleRegions(tblPr?.kid("tableStyleId")?.textContent?.trim(), paint)
        val firstRow = tblPr?.at("firstRow") == "1"; val lastRowOn = tblPr?.at("lastRow") == "1"
        val firstCol = tblPr?.at("firstCol") == "1"; val lastColOn = tblPr?.at("lastCol") == "1"
        val bandRow = tblPr?.at("bandRow") == "1"; val bandCol = tblPr?.at("bandCol") == "1"
        val cols = tbl.kid("tblGrid")?.kids("gridCol")?.map { (it.num("w") ?: 0.0) / 9525 } ?: emptyList()
        val rows = tbl.kids("tr")
        val sb = StringBuilder()
        sb.append("<table class=\"tbl\" style=\"width:${f(if (cols.isNotEmpty()) cols.sum() else width)}px\"><colgroup>")
        cols.forEach { sb.append("<col style=\"width:${f(it)}px\">") }
        sb.append("</colgroup>")
        for ((ri, tr) in rows.withIndex()) {
            sb.append("<tr style=\"height:${f((tr.num("h") ?: 0.0) / 9525)}px\">")
            var ci = 0
            for (tc in tr.kids("tc")) {
                val col = ci
                ci += (tc.at("gridSpan")?.toIntOrNull() ?: 1).coerceAtLeast(1).takeIf { tc.at("hMerge") != "1" } ?: 1
                if (tc.at("hMerge") == "1" || tc.at("vMerge") == "1") continue
                // which style regions apply, in increasing priority
                val keys = ArrayList<String>()
                keys.add("wholeTbl")
                val dataRow = ri - (if (firstRow) 1 else 0)
                if (bandRow && dataRow >= 0 && !(firstRow && ri == 0) && !(lastRowOn && ri == rows.size - 1)) keys.add(if (dataRow % 2 == 0) "band1H" else "band2H")
                val dataCol = col - (if (firstCol) 1 else 0)
                if (bandCol && dataCol >= 0) keys.add(if (dataCol % 2 == 0) "band1V" else "band2V")
                if (lastColOn && col == cols.size - 1) keys.add("lastCol")
                if (firstCol && col == 0) keys.add("firstCol")
                if (lastRowOn && ri == rows.size - 1) keys.add("lastRow")
                if (firstRow && ri == 0) keys.add("firstRow")
                var fill: Clr? = null; var txt: Clr? = null; var bold: Boolean? = null
                val borders = HashMap<String, Line?>()
                for (k in keys) regions[k]?.let { r ->
                    r.fill?.let { fill = it }; r.text?.let { txt = it }; r.bold?.let { bold = it }
                    r.borders.forEach { (side, l) ->
                        val mapped = when (side) {
                            "insideH" -> if (ri > 0) "top" else null
                            "insideV" -> if (col > 0) "left" else null
                            else -> side
                        }
                        if (mapped != null) borders[mapped] = l
                    }
                }
                val tcPr = tc.kid("tcPr")
                val css = StringBuilder()
                val cf = paint.fill(tcPr, { image(s.path, it) })
                when (cf) {
                    null -> fill?.let { css.append("background:${it.css()};") }
                    else -> Paint.cssBackground(cf)?.let { css.append(it) }
                }
                for ((side, tag) in listOf("left" to "lnL", "right" to "lnR", "top" to "lnT", "bottom" to "lnB")) {
                    val el = tcPr?.kid(tag)
                    val l = if (el != null) paint.line(el, null) else borders[side]
                    if (l?.c != null) css.append("border-$side:${f(l.w)}px ${if (l.dash != null && l.dash != "solid") "dashed" else "solid"} ${l.c.css()};")
                }
                css.append("padding:${f((tcPr?.num("marT") ?: 45720.0) / 9525)}px ${f((tcPr?.num("marR") ?: 91440.0) / 9525)}px " +
                    "${f((tcPr?.num("marB") ?: 45720.0) / 9525)}px ${f((tcPr?.num("marL") ?: 91440.0) / 9525)}px;")
                css.append("vertical-align:" + when (tcPr?.at("anchor")) { "ctr" -> "middle"; "b" -> "bottom"; else -> "top" } + ";")
                val span = tc.at("gridSpan")?.toIntOrNull()?.takeIf { it > 1 }?.let { " colspan=\"$it\"" } ?: ""
                val rspan = tc.at("rowSpan")?.toIntOrNull()?.takeIf { it > 1 }?.let { " rowspan=\"$it\"" } ?: ""
                val cellRP = RP(clr = txt, b = bold)
                val text = tc.kid("txBody")?.let { renderText(it, s, "other", emptyList(), null, 0, true, cellRP) }
                    ?.replace("class=\"t\"", "class=\"tc\"") ?: ""
                sb.append("<td$span$rspan style=\"$css\">$text</td>")
            }
            sb.append("</tr>")
        }
        sb.append("</table>")
        return sb.toString()
    }

    private fun esc(s: String) = WordHtml.esc(s)
    private fun f(d: Double) = String.format(Locale.US, "%.2f", d).let { if (abs(d) < 0.005) "0" else it }

    companion object {
        private val BUILTIN = mapOf(
            "{5C22544A-7EE6-4342-B048-85BDC9FD1C3A}" to "accent1", "{21E4AEA4-8DFA-4A89-87EB-49C32662AFE8}" to "accent2",
            "{F5AB1C69-6EDB-4FF4-983F-18BD219EF322}" to "accent3", "{00A15C55-8517-42AA-B614-E9B94910E393}" to "accent4",
            "{7DF18680-E054-41AD-8BC1-D1AEF772440D}" to "accent5", "{93296810-A885-4BE3-A3E7-6D5BEEA58F35}" to "accent6",
            "{073A0DAA-6AF3-43AB-8588-CEC1D06C72B9}" to "dk1",
            "{2D5ABB26-0587-4C30-8999-92F81FD0307C}" to "none", "{5940675A-B579-460E-94D1-54222C63F5DA}" to "grid",
        )
        private val WINGDINGS = mapOf("l" to "●", "n" to "■", "q" to "❑", "u" to "◆", "v" to "❖", "Ø" to "➢", "ü" to "✓",
            "§" to "▪", "w" to "⬥", "o" to "○", "p" to "□", "à" to "➔", "è" to "➜", "Ü" to "✓", "þ" to "☑", "" to "▪",
            "" to "➢", "" to "✓", "" to "❖", "" to "■", "" to "●", "" to "❑")
    }
}
