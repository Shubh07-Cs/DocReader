package com.example.docreader.reader.slides

import org.w3c.dom.Element
import java.util.Locale
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** A colour with transparency. */
internal data class Clr(val r: Int, val g: Int, val b: Int, val a: Double = 1.0) {
    fun css(): String = if (a >= 0.999) String.format("#%02x%02x%02x", r, g, b)
        else String.format(Locale.US, "rgba(%d,%d,%d,%.3f)", r, g, b, a)
    fun hex(): String = String.format("%02X%02X%02X", r, g, b)
    fun dark(): Boolean = r * 0.299 + g * 0.587 + b * 0.114 < 140

    companion object {
        fun hex(h: String?): Clr? {
            val s = h?.trim()?.removePrefix("#") ?: return null
            if (s.length != 6) return null
            val v = s.toLongOrNull(16) ?: return null
            return Clr(((v shr 16) and 255).toInt(), ((v shr 8) and 255).toInt(), (v and 255).toInt())
        }
        val BLACK = Clr(0, 0, 0)
        val WHITE = Clr(255, 255, 255)
    }
}

internal sealed class Fill {
    object None : Fill()
    data class Solid(val c: Clr) : Fill()
    data class Grad(val stops: List<Pair<Double, Clr>>, val angle: Double, val radial: Boolean) : Fill()
    data class Img(val src: String, val tile: Boolean, val alpha: Double) : Fill()
}

internal class Line(val c: Clr?, val w: Double, val dash: String?, val head: String?, val tail: String?)

internal class Theme(el: Element?) {
    val colors = HashMap<String, Clr>()
    var major = "Calibri Light"
    var minor = "Calibri"
    val fills = ArrayList<Element>()
    val bgFills = ArrayList<Element>()
    val lines = ArrayList<Element>()

    init {
        val te = el?.kid("themeElements")
        te?.kid("clrScheme")?.kids()?.forEach { c ->
            val v = c.kid("srgbClr")?.at("val") ?: c.kid("sysClr")?.let { it.at("lastClr") ?: if (it.at("val") == "window") "FFFFFF" else "000000" }
            Clr.hex(v)?.let { colors[c.ln] = it }
        }
        te?.kid("fontScheme")?.let { fs ->
            fs.path("majorFont", "latin")?.at("typeface")?.takeIf { it.isNotBlank() }?.let { major = it }
            fs.path("minorFont", "latin")?.at("typeface")?.takeIf { it.isNotBlank() }?.let { minor = it }
        }
        te?.kid("fmtScheme")?.let { fm ->
            fm.kid("fillStyleLst")?.kids()?.let { fills.addAll(it) }
            fm.kid("bgFillStyleLst")?.kids()?.let { bgFills.addAll(it) }
            fm.kid("lnStyleLst")?.kids()?.let { lines.addAll(it) }
        }
        if (colors.isEmpty()) {
            val def = mapOf("dk1" to "000000", "lt1" to "FFFFFF", "dk2" to "44546A", "lt2" to "E7E6E6", "accent1" to "4472C4",
                "accent2" to "ED7D31", "accent3" to "A5A5A5", "accent4" to "FFC000", "accent5" to "5B9BD5", "accent6" to "70AD47",
                "hlink" to "0563C1", "folHlink" to "954F72")
            def.forEach { (k, v) -> colors[k] = Clr.hex(v)!! }
        }
    }

    fun font(name: String?): String? = when {
        name == null -> null
        name.startsWith("+mj") -> major
        name.startsWith("+mn") -> minor
        else -> name
    }
}

/** Colour/fill/line reading for one slide (theme + colour map). */
internal class Paint(val theme: Theme, val clrMap: Map<String, String>) {

    private val COLOR_TAGS = setOf("srgbClr", "schemeClr", "sysClr", "prstClr", "scrgbClr", "hslClr")

    /** Reads the colour inside [e] (or [e] itself if it is a colour element). */
    fun color(e: Element?, ph: Clr? = null): Clr? {
        if (e == null) return null
        val c = if (e.ln in COLOR_TAGS) e else e.kids().firstOrNull { it.ln in COLOR_TAGS } ?: return null
        var base: Clr = when (c.ln) {
            "srgbClr" -> Clr.hex(c.at("val"))
            "sysClr" -> Clr.hex(c.at("lastClr")) ?: if (c.at("val") == "window") Clr.WHITE else Clr.BLACK
            "schemeClr" -> scheme(c.at("val"), ph)
            "prstClr" -> PRESET[c.at("val")]?.let { Clr.hex(it) }
            "scrgbClr" -> Clr(pct(c.num("r")), pct(c.num("g")), pct(c.num("b")))
            "hslClr" -> hsl((c.num("hue") ?: 0.0) / 60000.0, (c.num("sat") ?: 0.0) / 100000.0, (c.num("lum") ?: 0.0) / 100000.0, 1.0)
            else -> null
        } ?: return null
        return mods(base, c)
    }

    private fun pct(v: Double?) = ((v ?: 0.0) / 100000.0 * 255).toInt().coerceIn(0, 255)

    fun scheme(name: String?, ph: Clr? = null): Clr? {
        if (name == null) return null
        if (name == "phClr") return ph ?: theme.colors["accent1"]
        val mapped = clrMap[name] ?: when (name) { "bg1" -> "lt1"; "tx1" -> "dk1"; "bg2" -> "lt2"; "tx2" -> "dk2"; else -> name }
        return theme.colors[mapped]
    }

    private fun mods(base: Clr, c: Element): Clr {
        var r = base.r / 255.0; var g = base.g / 255.0; var b = base.b / 255.0; var a = base.a
        for (m in c.kids()) {
            val v = (m.num("val") ?: continue) / 100000.0
            when (m.ln) {
                "alpha" -> a = v
                "alphaMod" -> a *= v
                "tint" -> { r = 1 - (1 - r) * v; g = 1 - (1 - g) * v; b = 1 - (1 - b) * v }
                "shade" -> { r *= v; g *= v; b *= v }
                "lumMod", "lumOff", "satMod", "satOff", "hueOff", "hueMod" -> {
                    val (h, s, l) = toHsl(r, g, b)
                    var hh = h; var ss = s; var ll = l
                    when (m.ln) {
                        "lumMod" -> ll *= v
                        "lumOff" -> ll += v
                        "satMod" -> ss *= v
                        "satOff" -> ss += v
                        "hueOff" -> hh += (m.num("val") ?: 0.0) / 60000.0
                        "hueMod" -> hh *= v
                    }
                    val o = hsl(((hh % 360) + 360) % 360, ss.coerceIn(0.0, 1.0), ll.coerceIn(0.0, 1.0), a)
                    r = o.r / 255.0; g = o.g / 255.0; b = o.b / 255.0
                }
                "gray" -> { val y = r * 0.299 + g * 0.587 + b * 0.114; r = y; g = y; b = y }
                "inv" -> { r = 1 - r; g = 1 - g; b = 1 - b }
            }
        }
        fun c8(x: Double) = (x.coerceIn(0.0, 1.0) * 255 + 0.5).toInt()
        return Clr(c8(r), c8(g), c8(b), a.coerceIn(0.0, 1.0))
    }

    private fun toHsl(r: Double, g: Double, b: Double): Triple<Double, Double, Double> {
        val mx = max(r, max(g, b)); val mn = min(r, min(g, b)); val l = (mx + mn) / 2
        if (mx == mn) return Triple(0.0, 0.0, l)
        val d = mx - mn
        val s = if (l > 0.5) d / (2 - mx - mn) else d / (mx + mn)
        val h = when (mx) { r -> (g - b) / d + (if (g < b) 6 else 0); g -> (b - r) / d + 2; else -> (r - g) / d + 4 } * 60
        return Triple(h, s, l)
    }

    private fun hsl(h: Double, s: Double, l: Double, a: Double): Clr {
        if (s == 0.0) { val v = (l * 255 + 0.5).toInt(); return Clr(v, v, v, a) }
        val q = if (l < 0.5) l * (1 + s) else l + s - l * s
        val p = 2 * l - q
        fun hue(tIn: Double): Double { var t = tIn; if (t < 0) t += 1; if (t > 1) t -= 1
            return when { t < 1.0 / 6 -> p + (q - p) * 6 * t; t < 0.5 -> q; t < 2.0 / 3 -> p + (q - p) * (2.0 / 3 - t) * 6; else -> p } }
        val hh = h / 360
        return Clr((hue(hh + 1.0 / 3) * 255 + 0.5).toInt(), (hue(hh) * 255 + 0.5).toInt(), (hue(hh - 1.0 / 3) * 255 + 0.5).toInt(), a)
    }

    /**
     * Fill from an spPr-like element. Returns null when nothing is specified (so a style or
     * inherited fill applies), [Fill.None] for an explicit noFill.
     */
    fun fill(parent: Element?, img: (Element) -> String?, ph: Clr? = null): Fill? {
        if (parent == null) return null
        for (k in parent.kids()) when (k.ln) {
            "noFill" -> return Fill.None
            "solidFill" -> return color(k, ph)?.let { Fill.Solid(it) } ?: Fill.None
            "gradFill" -> {
                val stops = k.kid("gsLst")?.kids("gs")?.mapNotNull { gs ->
                    color(gs, ph)?.let { ((gs.num("pos") ?: 0.0) / 1000.0) to it }
                }?.sortedBy { it.first } ?: emptyList()
                if (stops.isEmpty()) return Fill.None
                val radial = k.kid("path") != null
                val ang = (k.kid("lin")?.num("ang") ?: 0.0) / 60000.0
                return Fill.Grad(stops, ang, radial)
            }
            "blipFill" -> {
                val blip = k.kid("blip") ?: return Fill.None
                val src = img(blip) ?: return Fill.None
                val alpha = (blip.kid("alphaModFix")?.num("amt") ?: 100000.0) / 100000.0
                return Fill.Img(src, k.kid("tile") != null, alpha)
            }
            "pattFill" -> return color(k.kid("fgClr"), ph)?.let { fg ->
                val bg = color(k.kid("bgClr"), ph)
                // a pattern is shown as the average of its two colours
                if (bg == null) Fill.Solid(fg) else Fill.Solid(Clr((fg.r + bg.r) / 2, (fg.g + bg.g) / 2, (fg.b + bg.b) / 2, fg.a))
            } ?: Fill.None
            "grpFill" -> return null
        }
        return null
    }

    /** Fill from a theme style reference (fillRef / bgRef). */
    fun styleFill(ref: Element?, img: (Element) -> String?): Fill? {
        val idx = ref?.num("idx")?.toInt() ?: return null
        if (idx == 0) return Fill.None
        val ph = color(ref)
        val list = if (idx >= 1001) theme.bgFills else theme.fills
        val e = list.getOrNull(if (idx >= 1001) idx - 1001 else idx - 1) ?: return ph?.let { Fill.Solid(it) }
        val wrap = e.ownerDocument.createElement("w")
        wrap.appendChild(e.cloneNode(true))
        return fill(wrap, img, ph)
    }

    fun line(ln: Element?, styleRef: Element?): Line? {
        var src = ln
        var ph: Clr? = null
        var base: Element? = null
        styleRef?.num("idx")?.toInt()?.let { idx ->
            if (idx > 0) { base = theme.lines.getOrNull(idx - 1); ph = color(styleRef) }
        }
        fun pick(name: String): Element? = src?.kid(name) ?: base?.kid(name)
        if (src?.kid("noFill") != null) return null
        if (src == null && base == null) return null
        val fillEl = src?.kids()?.firstOrNull { it.ln == "solidFill" || it.ln == "gradFill" }
            ?: base?.kids()?.firstOrNull { it.ln == "solidFill" || it.ln == "gradFill" }
        if (fillEl == null && src != null && base == null) return null
        if (base?.kid("noFill") != null && fillEl == null) return null
        val c = when (fillEl?.ln) {
            "solidFill" -> color(fillEl, ph)
            "gradFill" -> fillEl.kid("gsLst")?.kids("gs")?.firstOrNull()?.let { color(it, ph) }
            else -> null
        } ?: return null
        val w = (src?.num("w") ?: base?.num("w") ?: 9525.0) / 9525.0
        val dash = pick("prstDash")?.at("val")
        val head = pick("headEnd")?.at("type")?.takeIf { it != "none" }
        val tail = pick("tailEnd")?.at("type")?.takeIf { it != "none" }
        return Line(c, max(w, 0.5), dash, head, tail)
    }

    companion object {
        val PRESET = mapOf("black" to "000000", "white" to "FFFFFF", "red" to "FF0000", "green" to "008000", "blue" to "0000FF",
            "yellow" to "FFFF00", "gray" to "808080", "grey" to "808080", "orange" to "FFA500", "purple" to "800080",
            "darkBlue" to "00008B", "darkRed" to "8B0000", "darkGreen" to "006400", "lightGray" to "D3D3D3", "silver" to "C0C0C0",
            "navy" to "000080", "teal" to "008080", "maroon" to "800000", "olive" to "808000", "cyan" to "00FFFF", "magenta" to "FF00FF",
            "pink" to "FFC0CB", "brown" to "A52A2A", "gold" to "FFD700", "lime" to "00FF00", "indigo" to "4B0082")

        fun cssBackground(f: Fill?): String? = when (f) {
            null, Fill.None -> null
            is Fill.Solid -> "background:${f.c.css()};"
            is Fill.Grad -> if (f.radial) "background:radial-gradient(circle at center,${stops(f)});"
                else "background:linear-gradient(${fmt(f.angle + 90)}deg,${stops(f)});"
            is Fill.Img -> "background:url('${f.src}') center/${if (f.tile) "auto" else "100% 100%"} ${if (f.tile) "repeat" else "no-repeat"};"
        }

        private fun stops(f: Fill.Grad) = f.stops.joinToString(",") { "${it.second.css()} ${fmt(it.first)}%" }
        fun fmt(d: Double) = String.format(Locale.US, "%.2f", d)

        /** SVG gradient definition with the given id. */
        fun svgGrad(id: String, f: Fill.Grad): String {
            val st = f.stops.joinToString("") {
                "<stop offset=\"${fmt(it.first)}%\" stop-color=\"#${it.second.hex()}\" stop-opacity=\"${fmt(it.second.a)}\"/>"
            }
            if (f.radial) return "<radialGradient id=\"$id\">$st</radialGradient>"
            val r = Math.toRadians(f.angle)
            val dx = cos(r) / 2; val dy = sin(r) / 2
            return "<linearGradient id=\"$id\" x1=\"${fmt(0.5 - dx)}\" y1=\"${fmt(0.5 - dy)}\" x2=\"${fmt(0.5 + dx)}\" y2=\"${fmt(0.5 + dy)}\">$st</linearGradient>"
        }
    }
}
