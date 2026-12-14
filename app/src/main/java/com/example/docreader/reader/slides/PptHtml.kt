package com.example.docreader.reader.slides

import com.example.docreader.reader.word.WordHtml
import org.apache.poi.ddf.AbstractEscherOptRecord
import org.apache.poi.ddf.EscherChildAnchorRecord
import org.apache.poi.ddf.EscherClientAnchorRecord
import org.apache.poi.ddf.EscherSimpleProperty
import org.apache.poi.ddf.EscherSpRecord
import org.apache.poi.ddf.EscherSpgrRecord
import org.apache.poi.hslf.usermodel.HSLFGroupShape
import org.apache.poi.hslf.usermodel.HSLFPictureShape
import org.apache.poi.hslf.usermodel.HSLFShape
import org.apache.poi.hslf.usermodel.HSLFSheet
import org.apache.poi.hslf.usermodel.HSLFSimpleShape
import org.apache.poi.hslf.usermodel.HSLFSlide
import org.apache.poi.hslf.usermodel.HSLFSlideShow
import org.apache.poi.hslf.usermodel.HSLFTextShape
import java.io.File
import java.util.Locale
import kotlin.math.max

/**
 * Converts a legacy .ppt (PowerPoint 97–2003) into slides for [SlideHtml].
 * Positions, colours and fills are read straight from the file's drawing records, because
 * Apache POI's own helpers for these need desktop Java graphics classes that Android lacks.
 */
internal class PptHtml(private val show: HSLFSlideShow, private val outDir: File) {

    private var imageCount = 0
    private var idCount = 0
    private val written = HashMap<Int, String?>()

    /** Master units (576 per inch) → CSS px (96 per inch). */
    private fun px(v: Number) = v.toDouble() / 6.0

    private class Xf(val ox: Double, val oy: Double, val sx: Double, val sy: Double) {
        fun x(v: Double) = ox + v * sx
        fun y(v: Double) = oy + v * sy
        companion object { val ID = Xf(0.0, 0.0, 1.0, 1.0) }
    }

    fun convert(): SlideHtml.Deck {
        var w = 960.0; var h = 720.0
        try {
            val atom = show.documentRecord.documentAtom
            w = px(atom.slideSizeX); h = px(atom.slideSizeY)
        } catch (_: Throwable) {}
        val slides = ArrayList<SlideHtml.Slide>()
        for ((i, slide) in show.slides.withIndex()) {
            slides.add(try { renderSlide(slide, i + 1) } catch (e: OutOfMemoryError) { throw e } catch (_: Throwable) {
                SlideHtml.Slide(fallbackText(slide), "background:#fff;", null, false)
            })
        }
        return SlideHtml.Deck(w, h, slides)
    }

    private fun renderSlide(slide: HSLFSlide, number: Int): SlideHtml.Slide {
        val sb = StringBuilder()
        val bgSheet: HSLFSheet = if (safe { slide.followMasterBackground } != false) (slide.masterSheet ?: slide) else slide
        val bg = background(bgSheet, slide) ?: "background:#fff;"
        if (safe { slide.followMasterObjects } != false) {
            slide.masterSheet?.let { m -> for (s in m.shapes) shape(s, slide, sb, Xf.ID, true, number) }
        }
        for (s in slide.shapes) shape(s, slide, sb, Xf.ID, false, number)
        val notes = safe {
            slide.notes?.textParagraphs?.joinToString("\n") { list: List<org.apache.poi.hslf.usermodel.HSLFTextParagraph> ->
                list.joinToString("\n") { p: org.apache.poi.hslf.usermodel.HSLFTextParagraph ->
                    p.textRuns.joinToString("") { it.rawText ?: "" }
                }
            }
        }?.replace("\r", "\n")?.trim()?.takeIf { it.isNotEmpty() }
        val isHidden = safe { slide.javaClass.methods.firstOrNull { it.name == "isHidden" }?.invoke(slide) as? Boolean } == true
        return SlideHtml.Slide(sb.toString(), bg, notes, isHidden)
    }

    private inline fun <T> safe(block: () -> T): T? = try { block() } catch (_: Throwable) { null }

    private fun fallbackText(slide: HSLFSlide): String {
        val text = safe { slide.textParagraphs.joinToString("\n") { l: List<org.apache.poi.hslf.usermodel.HSLFTextParagraph> -> l.joinToString("\n") { p: org.apache.poi.hslf.usermodel.HSLFTextParagraph -> p.textRuns.joinToString("") { it.rawText ?: "" } } } } ?: ""
        return "<div class=\"t\" style=\"padding:40px;font-size:20pt\"><div class=\"ti\">${WordHtml.esc(text).replace("\n", "<br>")}</div></div>"
    }

    // ── records ─────────────────────────────────────────────────────────────

    private fun props(s: HSLFShape): Map<Int, Int> {
        val out = HashMap<Int, Int>()
        val recs = safe { s.spContainer.childRecords } ?: return out
        for (r in recs) if (r is AbstractEscherOptRecord) for (p in r.escherProperties) {
            if (p is EscherSimpleProperty) out[p.propertyNumber.toInt()] = p.propertyValue
        }
        return out
    }

    private fun scheme(sheet: HSLFSheet, idx: Int): Clr? = safe {
        val cs = sheet.colorScheme
        val v = when (idx) {
            0 -> cs.backgroundColourRGB; 1 -> cs.textAndLinesColourRGB; 2 -> cs.shadowsColourRGB; 3 -> cs.titleTextColourRGB
            4 -> cs.fillsColourRGB; 5 -> cs.accentColourRGB; 6 -> cs.accentAndHyperlinkColourRGB; else -> cs.accentAndFollowingHyperlinkColourRGB
        }
        bgr(v)
    }

    private fun bgr(v: Int) = Clr(v and 255, (v shr 8) and 255, (v shr 16) and 255)

    /** Colour from a drawing property value: either a scheme index or 0x00BBGGRR. */
    private fun color(v: Int?, sheet: HSLFSheet, opacity: Int? = null): Clr? {
        if (v == null) return null
        val c = when {
            v and 0x08000000 != 0 -> scheme(sheet, v and 0xFF)
            v and 0x10000000 != 0 -> Clr.BLACK
            else -> bgr(v and 0xFFFFFF)
        } ?: return null
        val a = opacity?.let { (it / 65536.0).coerceIn(0.0, 1.0) } ?: 1.0
        return if (a < 1) c.copy(a = a) else c
    }

    private fun fill(p: Map<Int, Int>, sheet: HSLFSheet): Fill {
        val flags = p[0x1BF]
        val filled = if (flags != null) (flags and 0x10) != 0 || (flags and 0x100000) == 0 && p[0x181] != null else p[0x181] != null
        if (!filled) return Fill.None
        val fg = color(p[0x181], sheet, p[0x182]) ?: Clr.WHITE
        val type = p[0x180] ?: 0
        if (type in 4..7) {
            val bk = color(p[0x183], sheet, p[0x184]) ?: Clr.WHITE
            val ang = (p[0x18B] ?: 0) / 65536.0
            return Fill.Grad(listOf(0.0 to fg, 100.0 to bk), ang + 90, type == 5 || type == 6)
        }
        if (type in 1..3) {
            val idx = p[0x186]
            if (idx != null && idx > 0) picture(idx)?.let { return Fill.Img(it, type == 2, 1.0) }
        }
        return Fill.Solid(fg)
    }

    private fun line(p: Map<Int, Int>, sheet: HSLFSheet): Line? {
        val flags = p[0x1FF]
        val on = if (flags != null) (flags and 0x8) != 0 || (flags and 0x80000) == 0 && p[0x1C0] != null else p[0x1C0] != null
        if (!on) return null
        val c = color(p[0x1C0], sheet, p[0x1C1]) ?: Clr.BLACK
        val w = (p[0x1CB] ?: 9525) / 9525.0
        val dash = when (p[0x1CE] ?: 0) { 0 -> null; 1, 6 -> "dash"; 2, 5 -> "dot"; else -> "dashDot" }
        val head = if ((p[0x1D0] ?: 0) != 0) "arrow" else null
        val tail = if ((p[0x1D1] ?: 0) != 0) "arrow" else null
        return Line(c, max(0.5, w), dash, head, tail)
    }

    private fun picture(idx: Int): String? = written.getOrPut(idx) {
        val pd = safe { show.pictureData.getOrNull(idx - 1) } ?: return@getOrPut null
        writePicture(pd.data, safe { pd.type.extension } ?: "")
    }

    private fun writePicture(bytes: ByteArray?, extIn: String): String? {
        val ext = extIn.trimStart('.').lowercase().let { if (it == "jpeg") "jpg" else it }
        if (bytes == null || ext !in setOf("png", "jpg", "gif", "bmp", "webp")) return null
        val name = "pimg${imageCount++}.$ext"
        return try { File(outDir, name).writeBytes(bytes); name } catch (_: Throwable) { null }
    }

    private fun background(sheet: HSLFSheet, slide: HSLFSlide): String? {
        val b = safe { sheet.background } ?: return null
        val f = fill(props(b), slide)
        return Paint.cssBackground(if (f == Fill.None) null else f)
    }

    // ── shapes ──────────────────────────────────────────────────────────────

    private class Box(val x: Double, val y: Double, val w: Double, val h: Double)

    private fun anchor(s: HSLFShape, t: Xf): Box? {
        val recs = safe { s.spContainer.childRecords } ?: return null
        recs.filterIsInstance<EscherChildAnchorRecord>().firstOrNull()?.let { a ->
            val x1 = t.x(a.dx1.toDouble()); val y1 = t.y(a.dy1.toDouble())
            val x2 = t.x(a.dx2.toDouble()); val y2 = t.y(a.dy2.toDouble())
            return Box(px(x1), px(y1), px(x2 - x1), px(y2 - y1))
        }
        recs.filterIsInstance<EscherClientAnchorRecord>().firstOrNull()?.let { a ->
            val x1 = t.x(a.col1.toDouble()); val y1 = t.y(a.flag.toDouble())
            val x2 = t.x(a.dx1.toDouble()); val y2 = t.y(a.row1.toDouble())
            return Box(px(x1), px(y1), px(x2 - x1), px(y2 - y1))
        }
        return null
    }

    private fun shape(s: HSLFShape, sheet: HSLFSlide, sb: StringBuilder, t: Xf, master: Boolean, number: Int) {
        try {
            if (master && (s as? HSLFSimpleShape)?.let { safe { it.isPlaceholder } } == true) return
            when (s) {
                is HSLFGroupShape -> group(s, sheet, sb, t, master, number)
                is HSLFPictureShape -> pic(s, sheet, sb, t)
                is HSLFSimpleShape -> simple(s, sheet, sb, t)
            }
        } catch (e: OutOfMemoryError) { throw e } catch (_: Throwable) { }
    }

    private fun group(g: HSLFGroupShape, sheet: HSLFSlide, sb: StringBuilder, t: Xf, master: Boolean, number: Int) {
        // A group keeps its own position and child coordinate system in its first container.
        val info = safe { g.spContainer.childContainers.firstOrNull()?.childRecords } ?: emptyList()
        val outer = info.filterIsInstance<EscherChildAnchorRecord>().firstOrNull()?.let { doubleArrayOf(it.dx1.toDouble(), it.dy1.toDouble(), it.dx2.toDouble(), it.dy2.toDouble()) }
            ?: info.filterIsInstance<EscherClientAnchorRecord>().firstOrNull()?.let { doubleArrayOf(it.col1.toDouble(), it.flag.toDouble(), it.dx1.toDouble(), it.row1.toDouble()) }
        val spgr = info.filterIsInstance<EscherSpgrRecord>().firstOrNull()
        val child = if (outer != null && spgr != null) {
            val cw = (spgr.rectX2 - spgr.rectX1).toDouble().takeIf { it != 0.0 } ?: 1.0
            val ch = (spgr.rectY2 - spgr.rectY1).toDouble().takeIf { it != 0.0 } ?: 1.0
            val sx = (outer[2] - outer[0]) / cw; val sy = (outer[3] - outer[1]) / ch
            val ox = outer[0] - spgr.rectX1 * sx; val oy = outer[1] - spgr.rectY1 * sy
            Xf(t.x(ox), t.y(oy), t.sx * sx, t.sy * sy)
        } else t
        for (c in g.shapes) shape(c, sheet, sb, child, master, number)
    }

    private fun simple(s: HSLFSimpleShape, sheet: HSLFSlide, sb: StringBuilder, t: Xf) {
        val bx = anchor(s, t) ?: return
        val p = props(s)
        val type = safe { s.shapeType?.ooxmlName } ?: "rect"
        val isLine = Geom.isLine(type) || type == "line"
        val fill = if (isLine) Fill.None else fill(p, sheet)
        val ln = line(p, sheet)
        val text = (s as? HSLFTextShape)?.let { text(it, sheet) }
        if (fill == Fill.None && ln == null && text == null) return
        val sp = safe { s.spContainer.childRecords.filterIsInstance<EscherSpRecord>().firstOrNull() }
        val flipH = sp != null && (sp.flags and 0x40) != 0
        val flipV = sp != null && (sp.flags and 0x80) != 0
        val rot = (p[0x0004] ?: 0) / 65536.0
        val w = max(bx.w, 0.0); val h = max(bx.h, 0.0)
        val out = StringBuilder()
        out.append("<div class=\"s\" style=\"left:${f(bx.x)}px;top:${f(bx.y)}px;width:${f(w)}px;height:${f(h)}px;")
        if (rot != 0.0) out.append("transform:rotate(${f(rot)}deg);")
        out.append("\">")
        if (fill != Fill.None || ln != null) {
            val d = Geom.preset(type, w, h, emptyMap())
            var defs = ""
            val fa = when (fill) {
                is Fill.Solid -> "fill=\"#${fill.c.hex()}\"" + if (fill.c.a < 1) " fill-opacity=\"${f(fill.c.a)}\"" else ""
                is Fill.Grad -> { val id = "lg${idCount++}"; defs = Paint.svgGrad(id, fill); "fill=\"url(#$id)\"" }
                is Fill.Img -> {
                    val id = "lp${idCount++}"
                    defs = "<pattern id=\"$id\" patternUnits=\"userSpaceOnUse\" width=\"${f(max(w, 1.0))}\" height=\"${f(max(h, 1.0))}\"><image href=\"${fill.src}\" width=\"${f(max(w, 1.0))}\" height=\"${f(max(h, 1.0))}\" preserveAspectRatio=\"none\"/></pattern>"
                    "fill=\"url(#$id)\""
                }
                else -> "fill=\"none\""
            }
            var sa = ""
            if (ln?.c != null) {
                sa = " stroke=\"#${ln.c.hex()}\" stroke-width=\"${f(ln.w)}\"" + if (ln.dash != null) " stroke-dasharray=\"${f(ln.w * 4)},${f(ln.w * 3)}\"" else ""
                if (ln.head != null || ln.tail != null) {
                    val id = "lm${idCount++}"
                    defs += "<marker id=\"$id\" viewBox=\"0 0 10 10\" refX=\"8\" refY=\"5\" markerWidth=\"5\" markerHeight=\"5\" orient=\"auto-start-reverse\"><path d=\"M0,0 L10,5 L0,10 Z\" fill=\"#${ln.c.hex()}\"/></marker>"
                    if (ln.tail != null) sa += " marker-end=\"url(#$id)\""
                    if (ln.head != null) sa += " marker-start=\"url(#$id)\""
                }
            }
            val flip = if (flipH || flipV) " style=\"transform:scale(${if (flipH) -1 else 1},${if (flipV) -1 else 1})\"" else ""
            out.append("<svg viewBox=\"0 0 ${f(max(w, 0.01))} ${f(max(h, 0.01))}\" preserveAspectRatio=\"none\"$flip>")
            if (defs.isNotEmpty()) out.append("<defs>$defs</defs>")
            out.append("<path d=\"$d\" $fa$sa fill-rule=\"evenodd\" vector-effect=\"non-scaling-stroke\"/></svg>")
        }
        if (text != null) out.append(text)
        out.append("</div>")
        sb.append(out)
    }

    private fun pic(s: HSLFPictureShape, sheet: HSLFSlide, sb: StringBuilder, t: Xf) {
        val bx = anchor(s, t) ?: return
        val pd = safe { s.pictureData }
        val src = pd?.let { writePicture(safe { it.data }, safe { it.type.extension } ?: "") }
        sb.append("<div class=\"s pic\" style=\"left:${f(bx.x)}px;top:${f(bx.y)}px;width:${f(bx.w)}px;height:${f(bx.h)}px;overflow:hidden\">")
        if (src != null) sb.append("<img src=\"$src\" loading=\"lazy\" style=\"width:100%;height:100%\">")
        else sb.append("<div class=\"ph\">Picture</div>")
        line(props(s), sheet)?.let { ln -> sb.append("<div style=\"position:absolute;inset:0;border:${f(ln.w)}px solid ${ln.c?.css()}\"></div>") }
        sb.append("</div>")
    }

    // ── text ────────────────────────────────────────────────────────────────

    private fun text(s: HSLFTextShape, sheet: HSLFSlide): String? {
        val paras = safe { s.textParagraphs } ?: return null
        if (paras.none { p -> p.textRuns.any { !it.rawText.isNullOrBlank() } }) return null
        val runType = safe { s.runType } ?: -1
        val title = runType == 0 || runType == 6
        val defColor = scheme(sheet, if (title) 3 else 1) ?: Clr.BLACK
        val sb = StringBuilder()
        val counters = IntArray(10)
        for (p in paras) {
            val runs = StringBuilder()
            var size: Double? = null
            var firstColor: Clr? = null
            for (r in p.textRuns) {
                val raw = (r.rawText ?: "").replace("\r", "").replace('\u000B', '\n')
                if (raw.isEmpty()) continue
                val sz = safe { r.fontSize } ?: 18.0
                if (size == null) size = sz
                val css = StringBuilder("font-size:calc(${f(sz)}pt*var(--k,1));")
                if (safe { r.isBold } == true) css.append("font-weight:bold;")
                if (safe { r.isItalic } == true) css.append("font-style:italic;")
                val deco = listOfNotNull(if (safe { r.isUnderlined } == true) "underline" else null, if (safe { r.isStrikethrough } == true) "line-through" else null)
                if (deco.isNotEmpty()) css.append("text-decoration:${deco.joinToString(" ")};")
                val cv: Int? = safe { r.characterStyle?.findByName<org.apache.poi.hslf.model.textproperties.TextProp>("font.color")?.value }
                val c = cv?.let { v ->
                    val idx = v ushr 24
                    when { idx in 0..7 -> scheme(sheet, idx); idx == 0xFE -> bgr(v and 0xFFFFFF); else -> null }
                } ?: defColor
                if (firstColor == null) firstColor = c
                css.append("color:${c.css()};")
                safe { r.fontFamily }?.let { WordHtml.cssFont(it) }?.let { css.append("font-family:${it.replace("\"", "'")};") }
                val sup = safe { r.superscript } ?: 0
                if (sup != 0) css.append("vertical-align:${if (sup > 0) "super" else "sub"};font-size:calc(${f(sz * 0.7)}pt*var(--k,1));")
                runs.append("<span style=\"$css\">${WordHtml.esc(raw).replace("\n", "<br>")}</span>")
            }
            val sz = size ?: 18.0
            val pcss = StringBuilder("font-size:calc(${f(sz)}pt*var(--k,1));line-height:1.2;")
            when (safe { p.textAlign?.name }) { "CENTER" -> pcss.append("text-align:center;"); "RIGHT" -> pcss.append("text-align:right;"); "JUSTIFY", "DIST" -> pcss.append("text-align:justify;") }
            val left = safe { p.leftMargin } ?: 0.0
            val ind = safe { p.indent } ?: 0.0
            if (left != 0.0) pcss.append("padding-left:${f(left * 4 / 3)}px;")
            val hang = left - ind
            safe { p.spaceBefore }?.let { v -> if (v > 0) pcss.append("margin-top:${f(v / 100 * sz * 1.2)}pt;") else if (v < 0) pcss.append("margin-top:${f(-v / 8)}pt;") }
            safe { p.lineSpacing }?.let { v -> if (v > 0) pcss.append("line-height:${f(v / 100 * 1.2)};") }
            var bullet = ""
            if (runs.isNotEmpty() && safe { p.isBullet } == true) {
                val lvl = (safe { p.indentLevel } ?: 0).coerceIn(0, 9)
                val ch = safe { p.bulletChar }?.toString()?.let { c -> if (c.isBlank() || c[0].code in 0xF000..0xF0FF) "•" else c } ?: "•"
                val scheme = safe { p.autoNumberingScheme }
                val label = if (scheme != null) {
                    val n = (safe { p.autoNumberingStartAt } ?: 1) + counters[lvl]++
                    scheme.format(n).trim()
                } else ch
                val bc = firstColor?.css() ?: defColor.css()
                val minW = if (hang > 0) "display:inline-block;min-width:${f(hang * 4 / 3)}px;" else "margin-right:.4em;"
                if (hang > 0) pcss.append("text-indent:-${f(hang * 4 / 3)}px;")
                bullet = "<span style=\"color:$bc;font-family:sans-serif;$minW\">${WordHtml.esc(label)}</span>"
            }
            sb.append("<p style=\"$pcss\">$bullet${if (runs.isEmpty()) "<br>" else runs}</p>")
        }
        val va = when (safe { s.verticalAlignment?.name }) { "MIDDLE" -> "center"; "BOTTOM" -> "flex-end"; else -> "flex-start" }
        val l = (safe { s.leftInset } ?: 7.2) * 4 / 3; val r = (safe { s.rightInset } ?: 7.2) * 4 / 3
        val tp = (safe { s.topInset } ?: 3.6) * 4 / 3; val bt = (safe { s.bottomInset } ?: 3.6) * 4 / 3
        val wrap = if (safe { s.wordWrap } == false) "white-space:nowrap;" else ""
        return "<div class=\"t\" style=\"padding:${f(tp)}px ${f(r)}px ${f(bt)}px ${f(l)}px;justify-content:$va;$wrap\"><div class=\"ti\">$sb</div></div>"
    }

    private fun f(d: Double) = String.format(Locale.US, "%.2f", d)

    companion object {
        fun open(input: java.io.InputStream, outDir: File): SlideHtml.Deck {
            val show = HSLFSlideShow(input)
            try { return PptHtml(show, outDir).convert() } finally { try { show.close() } catch (_: Throwable) {} }
        }
    }
}
