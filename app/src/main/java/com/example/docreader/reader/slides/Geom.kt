package com.example.docreader.reader.slides

import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * SVG outlines for PowerPoint's preset shapes (prstGeom) and custom shapes (custGeom).
 * Sizes are in px. Unknown presets fall back to a rectangle.
 */
object Geom {

    private fun f(d: Double) = String.format(Locale.US, "%.2f", d)

    /** True for shapes drawn as a stroke only (no fill area). */
    fun isLine(prst: String) = prst == "line" || prst == "lineInv" || prst.contains("Connector")

    fun preset(prstIn: String, w: Double, h: Double, adj: Map<String, Double>): String {
        val prst = when (prstIn) {
            "flowChartProcess" -> "rect"
            "flowChartDecision" -> "diamond"
            "flowChartTerminator" -> "terminator"
            "flowChartConnector" -> "ellipse"
            "flowChartAlternateProcess" -> "roundRect"
            "flowChartInputOutput" -> "parallelogram"
            "flowChartManualOperation" -> "trapezoidDown"
            "flowChartPreparation" -> "hexagon"
            else -> prstIn
        }
        val ss = min(w, h)
        fun a(name: String, def: Double) = (adj[name] ?: def) / 100000.0
        fun poly(vararg p: Double): String {
            val sb = StringBuilder()
            var i = 0
            while (i + 1 < p.size) { sb.append(if (i == 0) "M" else "L").append(f(p[i])).append(',').append(f(p[i + 1])).append(' '); i += 2 }
            return sb.append("Z").toString()
        }
        return when (prst) {
            "line", "straightConnector1", "lineInv", "bentConnector2", "bentConnector3", "bentConnector4", "bentConnector5",
            "curvedConnector2", "curvedConnector3", "curvedConnector4", "curvedConnector5" ->
                if (prst == "lineInv") "M0,${f(h)} L${f(w)},0" else if (prst.startsWith("bentConnector3"))
                    "M0,0 L${f(w * a("adj1", 50000.0))},0 L${f(w * a("adj1", 50000.0))},${f(h)} L${f(w)},${f(h)}"
                else "M0,0 L${f(w)},${f(h)}"
            "ellipse", "circle" -> ellipse(w / 2, h / 2, w / 2, h / 2)
            "roundRect" -> round(w, h, ss * a("adj", 16667.0))
            "terminator" -> round(w, h, h / 2)
            "round2SameRect" -> {
                val r = ss * a("adj1", 16667.0)
                "M${f(r)},0 L${f(w - r)},0 A${f(r)},${f(r)} 0 0 1 ${f(w)},${f(r)} L${f(w)},${f(h)} L0,${f(h)} L0,${f(r)} A${f(r)},${f(r)} 0 0 1 ${f(r)},0 Z"
            }
            "round1Rect" -> {
                val r = ss * a("adj", 16667.0)
                "M0,0 L${f(w - r)},0 A${f(r)},${f(r)} 0 0 1 ${f(w)},${f(r)} L${f(w)},${f(h)} L0,${f(h)} Z"
            }
            "snip1Rect" -> { val s = ss * a("adj", 16667.0); poly(0.0, 0.0, w - s, 0.0, w, s, w, h, 0.0, h) }
            "snip2SameRect" -> { val s = ss * a("adj1", 16667.0); poly(s, 0.0, w - s, 0.0, w, s, w, h, 0.0, h, 0.0, s) }
            "triangle" -> poly(w * a("adj", 50000.0), 0.0, w, h, 0.0, h)
            "rtTriangle" -> poly(0.0, 0.0, w, h, 0.0, h)
            "diamond" -> poly(w / 2, 0.0, w, h / 2, w / 2, h, 0.0, h / 2)
            "parallelogram" -> { val o = ss * a("adj", 25000.0); poly(o, 0.0, w, 0.0, w - o, h, 0.0, h) }
            "trapezoid" -> { val o = ss * a("adj", 25000.0); poly(o, 0.0, w - o, 0.0, w, h, 0.0, h) }
            "trapezoidDown" -> { val o = w * 0.2; poly(0.0, 0.0, w, 0.0, w - o, h, o, h) }
            "pentagon" -> poly(w / 2, 0.0, w, h * 0.38, w * 0.81, h, w * 0.19, h, 0.0, h * 0.38)
            "hexagon" -> { val o = ss * a("adj", 25000.0); poly(o, 0.0, w - o, 0.0, w, h / 2, w - o, h, o, h, 0.0, h / 2) }
            "heptagon" -> regular(7, w, h)
            "octagon" -> { val o = ss * a("adj", 29289.0); poly(o, 0.0, w - o, 0.0, w, o, w, h - o, w - o, h, o, h, 0.0, h - o, 0.0, o) }
            "decagon" -> regular(10, w, h)
            "dodecagon" -> regular(12, w, h)
            "star4" -> star(4, w, h, 0.38)
            "star5" -> star(5, w, h, 0.38)
            "star6" -> star(6, w, h, 0.5)
            "star7" -> star(7, w, h, 0.5)
            "star8" -> star(8, w, h, 0.55)
            "star10", "star12", "star16", "star24", "star32" -> star(prst.removePrefix("star").toInt(), w, h, 0.75)
            "rightArrow" -> {
                val t = h * a("adj1", 50000.0); val hd = min(w, ss * a("adj2", 50000.0)); val y1 = (h - t) / 2
                poly(0.0, y1, w - hd, y1, w - hd, 0.0, w, h / 2, w - hd, h, w - hd, y1 + t, 0.0, y1 + t)
            }
            "leftArrow" -> {
                val t = h * a("adj1", 50000.0); val hd = min(w, ss * a("adj2", 50000.0)); val y1 = (h - t) / 2
                poly(w, y1, hd, y1, hd, 0.0, 0.0, h / 2, hd, h, hd, y1 + t, w, y1 + t)
            }
            "upArrow" -> {
                val t = w * a("adj1", 50000.0); val hd = min(h, ss * a("adj2", 50000.0)); val x1 = (w - t) / 2
                poly(x1, h, x1, hd, 0.0, hd, w / 2, 0.0, w, hd, x1 + t, hd, x1 + t, h)
            }
            "downArrow" -> {
                val t = w * a("adj1", 50000.0); val hd = min(h, ss * a("adj2", 50000.0)); val x1 = (w - t) / 2
                poly(x1, 0.0, x1 + t, 0.0, x1 + t, h - hd, w, h - hd, w / 2, h, 0.0, h - hd, x1, h - hd)
            }
            "leftRightArrow" -> {
                val t = h * a("adj1", 50000.0); val hd = min(w / 2, ss * a("adj2", 50000.0)); val y1 = (h - t) / 2
                poly(0.0, h / 2, hd, 0.0, hd, y1, w - hd, y1, w - hd, 0.0, w, h / 2, w - hd, h, w - hd, y1 + t, hd, y1 + t, hd, h)
            }
            "upDownArrow" -> {
                val t = w * a("adj1", 50000.0); val hd = min(h / 2, ss * a("adj2", 50000.0)); val x1 = (w - t) / 2
                poly(w / 2, 0.0, w, hd, x1 + t, hd, x1 + t, h - hd, w, h - hd, w / 2, h, 0.0, h - hd, x1, h - hd, x1, hd, 0.0, hd)
            }
            "notchedRightArrow" -> {
                val t = h * a("adj1", 50000.0); val hd = min(w, ss * a("adj2", 50000.0)); val y1 = (h - t) / 2; val n = t / 2 * hd / (h / 2)
                poly(0.0, y1, w - hd, y1, w - hd, 0.0, w, h / 2, w - hd, h, w - hd, y1 + t, 0.0, y1 + t, n, h / 2)
            }
            "chevron" -> { val o = min(w, ss * a("adj", 50000.0)); poly(0.0, 0.0, w - o, 0.0, w, h / 2, w - o, h, 0.0, h, o, h / 2) }
            "homePlate" -> { val o = min(w, ss * a("adj", 50000.0)); poly(0.0, 0.0, w - o, 0.0, w, h / 2, w - o, h, 0.0, h) }
            "plus", "mathPlus" -> {
                val o = ss * a("adj", 25000.0)
                poly(o, 0.0, w - o, 0.0, w - o, o, w, o, w, h - o, w - o, h - o, w - o, h, o, h, o, h - o, 0.0, h - o, 0.0, o, o, o)
            }
            "mathMinus" -> { val t = h * 0.24; poly(w * 0.1, (h - t) / 2, w * 0.9, (h - t) / 2, w * 0.9, (h + t) / 2, w * 0.1, (h + t) / 2) }
            "donut" -> {
                val t = ss * a("adj", 25000.0)
                ellipse(w / 2, h / 2, w / 2, h / 2) + " " + ellipse(w / 2, h / 2, (w / 2 - t).coerceAtLeast(0.0), (h / 2 - t).coerceAtLeast(0.0), true)
            }
            "frame" -> {
                val t = ss * a("adj1", 12500.0)
                "M0,0 L${f(w)},0 L${f(w)},${f(h)} L0,${f(h)} Z M${f(t)},${f(t)} L${f(t)},${f(h - t)} L${f(w - t)},${f(h - t)} L${f(w - t)},${f(t)} Z"
            }
            "can" -> {
                val ry = ss * a("adj", 25000.0) / 2
                "M0,${f(ry)} A${f(w / 2)},${f(ry)} 0 0 1 ${f(w)},${f(ry)} L${f(w)},${f(h - ry)} A${f(w / 2)},${f(ry)} 0 0 1 0,${f(h - ry)} Z " +
                    "M0,${f(ry)} A${f(w / 2)},${f(ry)} 0 0 0 ${f(w)},${f(ry)}"
            }
            "heart" -> "M${f(w / 2)},${f(h * 0.25)} C${f(w / 2)},0 0,0 0,${f(h * 0.3)} C0,${f(h * 0.6)} ${f(w / 2)},${f(h * 0.8)} ${f(w / 2)},${f(h)} " +
                "C${f(w / 2)},${f(h * 0.8)} ${f(w)},${f(h * 0.6)} ${f(w)},${f(h * 0.3)} C${f(w)},0 ${f(w / 2)},0 ${f(w / 2)},${f(h * 0.25)} Z"
            "cloud", "cloudCallout" -> {
                // a soft lumpy outline
                val pts = 9
                val sb = StringBuilder()
                for (i in 0..pts) {
                    val ang = 2 * PI * i / pts
                    val x = w / 2 + w / 2 * 0.85 * cos(ang); val y = h / 2 + h / 2 * 0.8 * sin(ang)
                    if (i == 0) sb.append("M${f(x)},${f(y)} ")
                    else sb.append("A${f(w * 0.18)},${f(h * 0.2)} 0 0 1 ${f(x)},${f(y)} ")
                }
                sb.append("Z").toString()
            }
            "wedgeRectCallout", "wedgeRoundRectCallout", "wedgeEllipseCallout" -> {
                val tx = w * (0.5 + a("adj1", -20833.0)); val ty = h * (0.5 + a("adj2", 62500.0))
                val body = when (prst) {
                    "wedgeEllipseCallout" -> ellipse(w / 2, h / 2, w / 2, h / 2)
                    "wedgeRoundRectCallout" -> round(w, h, ss * 0.16)
                    else -> poly(0.0, 0.0, w, 0.0, w, h, 0.0, h)
                }
                val bx = w / 2; val by = h / 2
                body + " M${f(bx - w * 0.08)},${f(by)} L${f(tx)},${f(ty)} L${f(bx + w * 0.08)},${f(by)} Z"
            }
            "blockArc", "arc", "pie", "chord" -> {
                val st = (adj["adj1"] ?: 10800000.0) / 60000.0 * PI / 180
                val en = (adj["adj2"] ?: 0.0) / 60000.0 * PI / 180
                var sweep = en - st; if (sweep <= 0) sweep += 2 * PI
                val rx = w / 2; val ry = h / 2
                val x1 = rx + rx * cos(st); val y1 = ry + ry * sin(st)
                val x2 = rx + rx * cos(st + sweep); val y2 = ry + ry * sin(st + sweep)
                val large = if (sweep > PI) 1 else 0
                when (prst) {
                    "pie" -> "M${f(rx)},${f(ry)} L${f(x1)},${f(y1)} A${f(rx)},${f(ry)} 0 $large 1 ${f(x2)},${f(y2)} Z"
                    "arc" -> "M${f(x1)},${f(y1)} A${f(rx)},${f(ry)} 0 $large 1 ${f(x2)},${f(y2)}"
                    else -> "M${f(x1)},${f(y1)} A${f(rx)},${f(ry)} 0 $large 1 ${f(x2)},${f(y2)} Z"
                }
            }
            "teardrop" -> "M${f(w / 2)},0 L${f(w)},0 L${f(w)},${f(h / 2)} A${f(w / 2)},${f(h / 2)} 0 1 1 ${f(w / 2)},0 Z"
            "flowChartDocument" -> "M0,0 L${f(w)},0 L${f(w)},${f(h * 0.83)} C${f(w * 0.7)},${f(h * 0.7)} ${f(w * 0.3)},${f(h * 1.05)} 0,${f(h * 0.9)} Z"
            "flowChartPredefinedProcess" -> poly(0.0, 0.0, w, 0.0, w, h, 0.0, h) +
                " M${f(w * 0.125)},0 L${f(w * 0.125)},${f(h)} M${f(w * 0.875)},0 L${f(w * 0.875)},${f(h)}"
            "flowChartManualInput" -> poly(0.0, h * 0.2, w, 0.0, w, h, 0.0, h)
            "flowChartOffpageConnector" -> poly(0.0, 0.0, w, 0.0, w, h * 0.8, w / 2, h, 0.0, h * 0.8)
            "flowChartMerge" -> poly(0.0, 0.0, w, 0.0, w / 2, h)
            "flowChartExtract" -> poly(w / 2, 0.0, w, h, 0.0, h)
            "corner" -> { val t = ss * a("adj1", 50000.0); poly(0.0, 0.0, t, 0.0, t, h - t, w, h - t, w, h, 0.0, h) }
            "halfFrame" -> { val t = ss * 0.33; poly(0.0, 0.0, w, 0.0, w - t, t, t, t, t, h - t, 0.0, h) }
            "bracketPair", "bracePair" -> {
                val r = ss * 0.16
                "M${f(r)},0 A${f(r)},${f(r)} 0 0 0 0,${f(r)} L0,${f(h - r)} A${f(r)},${f(r)} 0 0 0 ${f(r)},${f(h)} " +
                    "M${f(w - r)},0 A${f(r)},${f(r)} 0 0 1 ${f(w)},${f(r)} L${f(w)},${f(h - r)} A${f(r)},${f(r)} 0 0 1 ${f(w - r)},${f(h)}"
            }
            "leftBracket", "leftBrace" -> "M${f(w)},0 A${f(w)},${f(ss * 0.16)} 0 0 0 0,${f(ss * 0.16)} L0,${f(h - ss * 0.16)} A${f(w)},${f(ss * 0.16)} 0 0 0 ${f(w)},${f(h)}"
            "rightBracket", "rightBrace" -> "M0,0 A${f(w)},${f(ss * 0.16)} 0 0 1 ${f(w)},${f(ss * 0.16)} L${f(w)},${f(h - ss * 0.16)} A${f(w)},${f(ss * 0.16)} 0 0 1 0,${f(h)}"
            "noSmoking" -> ellipse(w / 2, h / 2, w / 2, h / 2) + " " + ellipse(w / 2, h / 2, w * 0.36, h * 0.36, true)
            else -> poly(0.0, 0.0, w, 0.0, w, h, 0.0, h)
        }
    }

    /** True when a preset is an open outline (no fill), e.g. arcs and brackets. */
    fun isOpen(prst: String) = prst in setOf("arc", "leftBracket", "rightBracket", "leftBrace", "rightBrace", "bracketPair", "bracePair") || isLine(prst)

    private fun round(w: Double, h: Double, rIn: Double): String {
        val r = rIn.coerceIn(0.0, min(w, h) / 2)
        if (r <= 0.01) return "M0,0 L${f(w)},0 L${f(w)},${f(h)} L0,${f(h)} Z"
        return "M${f(r)},0 L${f(w - r)},0 A${f(r)},${f(r)} 0 0 1 ${f(w)},${f(r)} L${f(w)},${f(h - r)} A${f(r)},${f(r)} 0 0 1 ${f(w - r)},${f(h)} " +
            "L${f(r)},${f(h)} A${f(r)},${f(r)} 0 0 1 0,${f(h - r)} L0,${f(r)} A${f(r)},${f(r)} 0 0 1 ${f(r)},0 Z"
    }

    private fun ellipse(cx: Double, cy: Double, rx: Double, ry: Double, reverse: Boolean = false): String {
        val s = if (reverse) 0 else 1
        return "M${f(cx - rx)},${f(cy)} A${f(rx)},${f(ry)} 0 1 $s ${f(cx + rx)},${f(cy)} A${f(rx)},${f(ry)} 0 1 $s ${f(cx - rx)},${f(cy)} Z"
    }

    private fun regular(n: Int, w: Double, h: Double): String {
        val sb = StringBuilder()
        for (i in 0 until n) {
            val ang = -PI / 2 + 2 * PI * i / n
            sb.append(if (i == 0) "M" else "L").append(f(w / 2 + w / 2 * cos(ang))).append(',').append(f(h / 2 + h / 2 * sin(ang))).append(' ')
        }
        return sb.append("Z").toString()
    }

    private fun star(n: Int, w: Double, h: Double, inner: Double): String {
        val sb = StringBuilder()
        for (i in 0 until n * 2) {
            val r = if (i % 2 == 0) 1.0 else inner
            val ang = -PI / 2 + PI * i / n
            sb.append(if (i == 0) "M" else "L").append(f(w / 2 + w / 2 * r * cos(ang))).append(',').append(f(h / 2 + h / 2 * r * sin(ang))).append(' ')
        }
        return sb.append("Z").toString()
    }

    /** One <a:path> of a custom shape, already parsed into commands. */
    class Cmd(val op: String, val pts: DoubleArray)

    /**
     * Builds SVG from custom-geometry paths. Each path has its own coordinate space (pw x ph)
     * which is stretched to the shape size.
     */
    fun custom(paths: List<Triple<Double, Double, List<Cmd>>>, w: Double, h: Double): String {
        val sb = StringBuilder()
        for ((pw, ph, cmds) in paths) {
            val sx = if (pw > 0) w / pw else 1.0
            val sy = if (ph > 0) h / ph else 1.0
            var cx = 0.0; var cy = 0.0
            for (c in cmds) {
                val p = c.pts
                when (c.op) {
                    "moveTo" -> { cx = p[0] * sx; cy = p[1] * sy; sb.append("M${f(cx)},${f(cy)} ") }
                    "lnTo" -> { cx = p[0] * sx; cy = p[1] * sy; sb.append("L${f(cx)},${f(cy)} ") }
                    "cubicBezTo" -> if (p.size >= 6) {
                        sb.append("C${f(p[0] * sx)},${f(p[1] * sy)} ${f(p[2] * sx)},${f(p[3] * sy)} ${f(p[4] * sx)},${f(p[5] * sy)} ")
                        cx = p[4] * sx; cy = p[5] * sy
                    }
                    "quadBezTo" -> if (p.size >= 4) {
                        sb.append("Q${f(p[0] * sx)},${f(p[1] * sy)} ${f(p[2] * sx)},${f(p[3] * sy)} ")
                        cx = p[2] * sx; cy = p[3] * sy
                    }
                    "arcTo" -> if (p.size >= 4) {
                        val wr = p[0] * sx; val hr = p[1] * sy
                        val st = p[2] / 60000.0 * PI / 180; val sw = p[3] / 60000.0 * PI / 180
                        val ox = cx - wr * cos(st); val oy = cy - hr * sin(st)
                        val ex = ox + wr * cos(st + sw); val ey = oy + hr * sin(st + sw)
                        val large = if (kotlin.math.abs(sw) > PI) 1 else 0
                        val sweep = if (sw > 0) 1 else 0
                        sb.append("A${f(wr)},${f(hr)} 0 $large $sweep ${f(ex)},${f(ey)} ")
                        cx = ex; cy = ey
                    }
                    "close" -> sb.append("Z ")
                }
            }
        }
        return sb.toString().trim()
    }
}
