package com.example.docreader.reader.word

import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Draws Word charts (word/charts/chartN.xml) as SVG, using the values Word caches inside the file.
 * Supports column/bar (clustered, stacked, 100%), line, area, pie, doughnut and scatter.
 * 3D variants are drawn flat.
 */
object WordCharts {

    private var palette: List<String> = emptyList()
    private val PALETTE = listOf("4472C4", "ED7D31", "A5A5A5", "FFC000", "5B9BD5", "70AD47",
        "264478", "9E480E", "636363", "997300", "255E91", "43682B")

    private class Series(val name: String, val cats: List<String>, val vals: List<Double?>, val xs: List<Double?>, val color: String?)

    fun unescape(s: String) =
        s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    private fun esc(s: String) = WordHtml.esc(unescape(s))

    private fun points(xml: String?): List<String?> {
        if (xml == null) return emptyList()
        val count = Xml.int(Xml.attr(Xml.tag(xml, "ptCount"), "val")) ?: 0
        val pts = Xml.all(xml, "<(?:[A-Za-z0-9]+:)?pt\\b[^>]*?idx=\"(\\d+)\"[^>]*>.*?<(?:[A-Za-z0-9]+:)?v>([^<]*)</").toList()
        val n = max(count, (pts.maxOfOrNull { it.groupValues[1].toInt() } ?: -1) + 1).coerceAtMost(5000)
        val out = arrayOfNulls<String>(n)
        for (m in pts) { val i = m.groupValues[1].toInt(); if (i < n) out[i] = m.groupValues[2] }
        return out.toList()
    }

    private fun color(spPr: String?): String? {
        if (spPr == null) return null
        val fill = Xml.inner(spPr, "solidFill") ?: return null
        Xml.attr(Xml.tag(fill, "srgbClr"), "val")?.let { return it }
        Xml.attr(Xml.tag(fill, "schemeClr"), "val")?.let { s ->
            Regex("accent(\\d)").find(s)?.let { return palette[(it.groupValues[1].toInt() - 1).coerceIn(0, 5)] }
        }
        return null
    }

    private fun seriesOf(group: String): List<Series> =
        Xml.all(group, "<(?:[A-Za-z0-9]+:)?ser>(.*?)</(?:[A-Za-z0-9]+:)?ser>").map { m ->
            val s = m.groupValues[1]
            val name = points(Xml.inner(s, "tx")).firstOrNull() ?: Xml.inner(s, "tx")?.let { Xml.inner(it, "v") } ?: ""
            val cats = points(Xml.inner(s, "cat") ?: Xml.inner(s, "xVal")).map { it ?: "" }
            val vals = points(Xml.inner(s, "val") ?: Xml.inner(s, "yVal")).map { it?.toDoubleOrNull() }
            val xs = points(Xml.inner(s, "xVal")).map { it?.toDoubleOrNull() }
            // series colour: spPr directly under ser (skip ones inside dPt/marker)
            val own = s.replace(Regex("<(?:[A-Za-z0-9]+:)?(dPt|marker|dLbls)\\b.*?</(?:[A-Za-z0-9]+:)?\\1>", RegexOption.DOT_MATCHES_ALL), "")
            Series(name, cats, vals, xs, color(Xml.inner(own, "spPr")))
        }.toList()

    private fun pointColors(group: String): Map<Int, String> {
        val map = HashMap<Int, String>()
        for (m in Xml.all(group, "<(?:[A-Za-z0-9]+:)?dPt>(.*?)</(?:[A-Za-z0-9]+:)?dPt>")) {
            val i = Xml.int(Xml.attr(Xml.tag(m.groupValues[1], "idx"), "val")) ?: continue
            color(Xml.inner(m.groupValues[1], "spPr"))?.let { map[i] = it }
        }
        return map
    }

    private fun fmt(v: Double): String {
        val a = abs(v)
        return when {
            a >= 1e9 -> trim(v / 1e9) + "B"
            a >= 1e6 -> trim(v / 1e6) + "M"
            a >= 1e4 -> trim(v / 1e3) + "K"
            v == floor(v) -> v.toLong().toString()
            else -> trim(v)
        }
    }
    private fun trim(v: Double) = String.format(Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')

    private fun niceStep(range: Double): Double {
        if (range <= 0) return 1.0
        val raw = range / 5
        val p = 10.0.pow(floor(log10(raw)))
        val f = raw / p
        return p * when { f <= 1 -> 1.0; f <= 2 -> 2.0; f <= 2.5 -> 2.5; f <= 5 -> 5.0; else -> 10.0 }
    }

    /** Returns an inline SVG for the chart XML, or null if nothing drawable was found. */
    fun svg(xmlRaw: String, wIn: Int?, hIn: Int?, accents: List<String>? = null): String? {
        // Charts take their colours from the document theme when it is known.
        palette = accents?.takeIf { it.size >= 6 }?.let { it + PALETTE.drop(6) } ?: PALETTE
        val xml = xmlRaw.replace(Regex("<(?:[A-Za-z0-9]+:)?extLst\\b.*?</(?:[A-Za-z0-9]+:)?extLst>", RegexOption.DOT_MATCHES_ALL), "")
        val outW = (wIn ?: 480).coerceIn(120, 2400)
        val outH = (hIn ?: 288).coerceIn(90, 2400)
        // Layout is done at about 300px; bigger charts are scaled up so text stays readable.
        val k = (min(outW, outH) / 260.0).coerceIn(1.0, 4.0)
        val w = (outW / k).toInt()
        val h = (outH / k).toInt()
        val plot = Xml.inner(xml, "plotArea") ?: return null
        val title = Xml.inner(xml, "title")?.let { t ->
            Xml.all(t, "<(?:[A-Za-z0-9]+:)?t>([^<]*)</").joinToString("") { it.groupValues[1] }
                .ifEmpty { points(Xml.inner(t, "tx")).firstOrNull() ?: "" }
        }?.takeIf { it.isNotBlank() }
        val hasLegend = Xml.tag(xml, "legend") != null
        val legendBottom = Xml.attr(Xml.tag(Xml.inner(xml, "legend") ?: "", "legendPos"), "val").let { it == "b" || it == "t" }

        val kinds = listOf("barChart", "bar3DChart", "lineChart", "line3DChart", "areaChart", "area3DChart",
            "pieChart", "pie3DChart", "doughnutChart", "ofPieChart", "scatterChart", "radarChart")
        data class Group(val kind: String, val body: String)
        val groups = kinds.mapNotNull { k -> Xml.inner(plot, k)?.let { Group(k, it) } }
        if (groups.isEmpty()) return null

        val sb = StringBuilder()
        sb.append("<svg class=\"chart\" xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 $w $h\" width=\"$outW\" style=\"max-width:100%;height:auto;display:block;margin:4px auto;background:#fff;border:1px solid #ddd\" font-family=\"sans-serif\">")
        var top = 8.0
        if (title != null) {
            sb.append("<text x=\"${w / 2}\" y=\"22\" text-anchor=\"middle\" font-size=\"14\" font-weight=\"bold\" fill=\"#333\">${esc(title)}</text>")
            top = 32.0
        }

        val first = groups.first()
        val allSeries = groups.flatMap { g -> seriesOf(g.body).map { g.kind to it } }
        if (allSeries.isEmpty()) return null
        if (title == null && Xml.flag(xml, "autoTitleDeleted") != true && allSeries.size == 1) {
            val name = unescape(allSeries.first().second.name)
            if (name.isNotBlank()) {
                sb.append("<text x=\"${w / 2}\" y=\"22\" text-anchor=\"middle\" font-size=\"14\" font-weight=\"bold\" fill=\"#333\">${WordHtml.esc(name)}</text>")
                top = 32.0
            }
        }
        val showVal = Regex("<(?:[A-Za-z0-9]+:)?showVal\\s+val=\"1\"").containsMatchIn(plot)
        var ci = 0
        val colorOf = HashMap<Series, String>()
        for ((_, s) in allSeries) colorOf[s] = s.color ?: palette[ci++ % palette.size]

        val isPie = first.kind.contains("pie", true) || first.kind == "doughnutChart" || first.kind == "ofPieChart"
        val legendItems = ArrayList<Pair<String, String>>()
        val legendW = if (hasLegend && !legendBottom) min(160.0, w * 0.3) else 0.0
        val bottom = h - 8.0 - (if (hasLegend && legendBottom) 18.0 else 0.0)

        if (isPie) {
            val s = allSeries.first().second
            val dpt = pointColors(first.body)
            val vals = s.vals.map { max(0.0, it ?: 0.0) }
            val total = vals.sum()
            val cx = (w - legendW) / 2; val cy = (top + bottom) / 2
            val r = min((w - legendW) / 2 - 10, (bottom - top) / 2 - 4).coerceAtLeast(10.0)
            val hole = if (first.kind == "doughnutChart") (Xml.int(Xml.attr(Xml.tag(first.body, "holeSize"), "val")) ?: 50) / 100.0 * r else 0.0
            var a = -PI / 2 + ((Xml.int(Xml.attr(Xml.tag(first.body, "firstSliceAng"), "val")) ?: 0) * PI / 180)
            vals.forEachIndexed { i, v ->
                val col = dpt[i] ?: palette[i % palette.size]
                legendItems.add(col to (s.cats.getOrNull(i) ?: "${i + 1}"))
                if (total <= 0 || v <= 0) return@forEachIndexed
                val sweep = v / total * 2 * PI
                if (sweep >= 2 * PI - 1e-6) {
                    sb.append("<circle cx=\"${f(cx)}\" cy=\"${f(cy)}\" r=\"${f(r)}\" fill=\"#$col\"/>")
                } else {
                    val x1 = cx + r * cos(a); val y1 = cy + r * sin(a)
                    val x2 = cx + r * cos(a + sweep); val y2 = cy + r * sin(a + sweep)
                    val large = if (sweep > PI) 1 else 0
                    sb.append("<path d=\"M${f(cx)},${f(cy)} L${f(x1)},${f(y1)} A${f(r)},${f(r)} 0 $large 1 ${f(x2)},${f(y2)} Z\" fill=\"#$col\" stroke=\"#fff\" stroke-width=\"1\"/>")
                }
                val mid = a + sweep / 2
                val lr = if (hole > 0) (r + hole) / 2 else r * 0.65
                if (sweep > 0.25) sb.append("<text x=\"${f(cx + lr * cos(mid))}\" y=\"${f(cy + lr * sin(mid) + 4)}\" text-anchor=\"middle\" font-size=\"11\" fill=\"#fff\">${(v / total * 100).let { trim(it) }}%</text>")
                a += sweep
            }
            if (hole > 0) sb.append("<circle cx=\"${f(cx)}\" cy=\"${f(cy)}\" r=\"${f(hole)}\" fill=\"#fff\"/>")
        } else {
            val horizontal = groups.any { (it.kind == "barChart" || it.kind == "bar3DChart") && Xml.attr(Xml.tag(it.body, "barDir"), "val") == "bar" }
            val scatter = first.kind == "scatterChart"
            val grouping = Xml.attr(Xml.tag(first.body, "grouping"), "val") ?: "clustered"
            val stacked = grouping == "stacked" || grouping == "percentStacked"
            val percent = grouping == "percentStacked"
            val n = allSeries.maxOf { it.second.vals.size }.coerceAtLeast(1)
            val cats = allSeries.first().second.cats.let { c -> List(n) { c.getOrNull(it)?.let(::unescape) ?: "${it + 1}" } }

            // value range
            var lo = 0.0; var hi = 0.0
            if (stacked) {
                for (i in 0 until n) {
                    var pos = 0.0; var neg = 0.0
                    for ((_, s) in allSeries) { val v = s.vals.getOrNull(i) ?: 0.0; if (v >= 0) pos += v else neg += v }
                    if (percent) { hi = 100.0; lo = if (neg < 0) -100.0 else 0.0 } else { hi = max(hi, pos); lo = min(lo, neg) }
                }
            } else for ((_, s) in allSeries) for (v in s.vals) if (v != null) { hi = max(hi, v); lo = min(lo, v) }
            Xml.inner(plot, "valAx")?.let { ax ->
                Xml.attr(Xml.tag(ax, "max"), "val")?.toDoubleOrNull()?.let { hi = it }
                Xml.attr(Xml.tag(ax, "min"), "val")?.toDoubleOrNull()?.let { lo = it }
            }
            if (hi == lo) hi = lo + 1
            val step = niceStep(hi - lo)
            hi = kotlin.math.ceil(hi / step) * step; lo = floor(lo / step) * step

            var xlo = 0.0; var xhi = n.toDouble()
            if (scatter) {
                val xs = allSeries.flatMap { it.second.xs.filterNotNull() }
                if (xs.isNotEmpty()) { xlo = xs.min(); xhi = xs.max(); if (xhi == xlo) xhi = xlo + 1 }
            }

            val left = 44.0
            val pr = w - 10.0 - legendW
            val pb = bottom - 18.0
            val pt = top + 4
            fun vy(v: Double) = pb - (v - lo) / (hi - lo) * (pb - pt)      // vertical value axis
            fun vx(v: Double) = left + (v - lo) / (hi - lo) * (pr - left)  // horizontal value axis

            // grid + value labels
            var g = lo
            var guard = 0
            while (g <= hi + step / 2 && guard++ < 50) {
                if (horizontal) {
                    val x = vx(g)
                    sb.append("<line x1=\"${f(x)}\" y1=\"${f(pt)}\" x2=\"${f(x)}\" y2=\"${f(pb)}\" stroke=\"#e3e3e3\"/>")
                    sb.append("<text x=\"${f(x)}\" y=\"${f(pb + 13)}\" text-anchor=\"middle\" font-size=\"10\" fill=\"#666\">${fmt(g)}${if (percent) "%" else ""}</text>")
                } else {
                    val y = vy(g)
                    sb.append("<line x1=\"${f(left)}\" y1=\"${f(y)}\" x2=\"${f(pr)}\" y2=\"${f(y)}\" stroke=\"#e3e3e3\"/>")
                    sb.append("<text x=\"${f(left - 4)}\" y=\"${f(y + 3)}\" text-anchor=\"end\" font-size=\"10\" fill=\"#666\">${fmt(g)}${if (percent) "%" else ""}</text>")
                }
                g += step
            }

            // category labels
            val band = if (horizontal) (pb - pt) / n else (pr - left) / n
            val showEvery = max(1, (n * 40 / max(1.0, if (horizontal) (pb - pt) * 2 else (pr - left))).toInt())
            if (!scatter) for (i in 0 until n) {
                if (i % showEvery != 0) continue
                val label = WordHtml.esc(cats[i].let { if (it.length > 14) it.take(13) + "…" else it })
                if (horizontal) sb.append("<text x=\"${f(left - 4)}\" y=\"${f(pt + band * (i + 0.5) + 3)}\" text-anchor=\"end\" font-size=\"10\" fill=\"#444\">$label</text>")
                else sb.append("<text x=\"${f(left + band * (i + 0.5))}\" y=\"${f(pb + 13)}\" text-anchor=\"middle\" font-size=\"10\" fill=\"#444\">$label</text>")
            } else {
                val xstep = niceStep(xhi - xlo)
                var xv = floor(xlo / xstep) * xstep; var gg = 0
                while (xv <= xhi && gg++ < 50) {
                    val x = left + (xv - xlo) / (xhi - xlo) * (pr - left)
                    if (x >= left - 1) sb.append("<text x=\"${f(x)}\" y=\"${f(pb + 13)}\" text-anchor=\"middle\" font-size=\"10\" fill=\"#666\">${fmt(xv)}</text>")
                    xv += xstep
                }
            }

            // bars
            val barSeries = allSeries.filter { it.first.startsWith("bar") }.map { it.second }
            if (barSeries.isNotEmpty()) {
                val gap = (Xml.int(Xml.attr(Xml.tag(first.body, "gapWidth"), "val")) ?: 150) / 100.0
                val slots = if (stacked) 1 else barSeries.size
                val bw = band / (slots + gap)
                for (i in 0 until n) {
                    var pos = 0.0; var neg = 0.0
                    val sum = if (percent) barSeries.sumOf { abs(it.vals.getOrNull(i) ?: 0.0) }.takeIf { it > 0 } ?: 1.0 else 1.0
                    barSeries.forEachIndexed { si, s ->
                        var v = s.vals.getOrNull(i) ?: return@forEachIndexed
                        if (percent) v = v / sum * 100
                        val base: Double
                        if (stacked) { if (v >= 0) { base = pos; pos += v } else { base = neg; neg += v } } else base = 0.0
                        val a = base.coerceIn(lo, hi); val b = (base + v).coerceIn(lo, hi)
                        val off = band * i + bw * gap / 2 + (if (stacked) 0.0 else bw * si)
                        val col = colorOf[s]!!
                        if (horizontal) {
                            val x1 = vx(min(a, b)); val x2 = vx(max(a, b))
                            sb.append("<rect x=\"${f(x1)}\" y=\"${f(pt + off)}\" width=\"${f(x2 - x1)}\" height=\"${f(bw)}\" fill=\"#$col\"/>")
                            if (showVal && !stacked) sb.append("<text x=\"${f(x2 + 3)}\" y=\"${f(pt + off + bw / 2 + 3)}\" font-size=\"9\" fill=\"#333\">${fmt(s.vals[i] ?: 0.0)}</text>")
                        } else {
                            val y1 = vy(max(a, b)); val y2 = vy(min(a, b))
                            sb.append("<rect x=\"${f(left + off)}\" y=\"${f(y1)}\" width=\"${f(bw)}\" height=\"${f(y2 - y1)}\" fill=\"#$col\"/>")
                            if (showVal && !stacked) sb.append("<text x=\"${f(left + off + bw / 2)}\" y=\"${f(y1 - 3)}\" text-anchor=\"middle\" font-size=\"9\" fill=\"#333\">${fmt(s.vals[i] ?: 0.0)}</text>")
                        }
                    }
                }
            }

            // areas, lines, scatter, radar (drawn as lines)
            for ((kind, s) in allSeries) {
                if (kind.startsWith("bar")) continue
                val col = colorOf[s]!!
                val pts = ArrayList<Pair<Double, Double>>()
                s.vals.forEachIndexed { i, v ->
                    if (v == null) return@forEachIndexed
                    val x = if (scatter) left + ((s.xs.getOrNull(i) ?: i.toDouble()) - xlo) / (xhi - xlo) * (pr - left) else left + band * (i + 0.5)
                    pts.add(x to vy(v.coerceIn(lo, hi)))
                }
                if (pts.isEmpty()) continue
                val path = pts.joinToString(" ") { "${f(it.first)},${f(it.second)}" }
                if (kind.startsWith("area")) {
                    sb.append("<polygon points=\"${f(pts.first().first)},${f(vy(max(lo, 0.0)))} $path ${f(pts.last().first)},${f(vy(max(lo, 0.0)))}\" fill=\"#$col\" fill-opacity=\"0.75\"/>")
                } else {
                    val lineOnly = !scatter || Xml.attr(Xml.tag(first.body, "scatterStyle"), "val")?.contains("line", true) == true
                    if (lineOnly) sb.append("<polyline points=\"$path\" fill=\"none\" stroke=\"#$col\" stroke-width=\"2.25\"/>")
                    if (scatter || pts.size <= 30) for ((x, y) in pts) sb.append("<circle cx=\"${f(x)}\" cy=\"${f(y)}\" r=\"3\" fill=\"#$col\"/>")
                    if (showVal && pts.size <= 40) {
                        var j = 0
                        s.vals.forEach { v -> if (v != null) { val (x, y) = pts[j++]; sb.append("<text x=\"${f(x)}\" y=\"${f(y - 6)}\" text-anchor=\"middle\" font-size=\"9\" fill=\"#333\">${fmt(v)}</text>") } }
                    }
                }
            }
            sb.append("<line x1=\"${f(left)}\" y1=\"${f(pb)}\" x2=\"${f(pr)}\" y2=\"${f(pb)}\" stroke=\"#999\"/>")
            for ((_, s) in allSeries) legendItems.add(colorOf[s]!! to unescape(s.name).ifEmpty { "Series ${legendItems.size + 1}" })
        }

        if (hasLegend && legendBottom && legendItems.isNotEmpty()) {
            val items = legendItems.take(12).map { (c, n) -> c to (if (n.length > 16) n.take(15) + "…" else n) }
            val widths = items.map { 18.0 + it.second.length * 5.6 }
            var lx = (w - widths.sum()) / 2.0
            val ly = h - 18.0
            items.forEachIndexed { i, (col, name) ->
                sb.append("<rect x=\"${f(lx)}\" y=\"${f(ly)}\" width=\"10\" height=\"10\" fill=\"#$col\"/>")
                sb.append("<text x=\"${f(lx + 14)}\" y=\"${f(ly + 9)}\" font-size=\"10\" fill=\"#333\">${WordHtml.esc(name)}</text>")
                lx += widths[i]
            }
        } else if (hasLegend && legendItems.isNotEmpty()) {
            val lx = w - legendW + 4
            val rows = min(legendItems.size, ((bottom - top) / 16).toInt().coerceAtLeast(1))
            var ly = (top + bottom) / 2 - rows * 8
            for ((col, name) in legendItems.take(rows)) {
                sb.append("<rect x=\"${f(lx)}\" y=\"${f(ly)}\" width=\"10\" height=\"10\" fill=\"#$col\"/>")
                val label = if (name.length > 20) name.take(19) + "…" else name
                sb.append("<text x=\"${f(lx + 14)}\" y=\"${f(ly + 9)}\" font-size=\"10\" fill=\"#333\">${WordHtml.esc(label)}</text>")
                ly += 16
            }
        }
        sb.append("</svg>")
        return sb.toString()
    }

    private fun f(d: Double) = String.format(Locale.US, "%.1f", d)
}

/**
 * Draws SmartArt. Word saves a ready-laid-out copy of each diagram (word/diagrams/drawingN.xml);
 * we place its shapes and text exactly. If that copy is missing, the diagram's text is shown as boxes.
 */
object WordSmartArt {

    private val ACCENTS = listOf("4472C4", "ED7D31", "A5A5A5", "FFC000", "5B9BD5", "70AD47")

    private fun color(xml: String?): String? {
        if (xml == null) return null
        Xml.attr(Xml.tag(xml, "srgbClr"), "val")?.let { return it }
        val s = Xml.attr(Xml.tag(xml, "schemeClr"), "val") ?: return null
        Regex("accent(\\d)").find(s)?.let { return ACCENTS[(it.groupValues[1].toInt() - 1).coerceIn(0, 5)] }
        return when (s) { "lt1", "bg1" -> "FFFFFF"; "dk1", "tx1" -> "000000"; "dk2", "tx2" -> "44546A"; "lt2", "bg2" -> "E7E6E6"; else -> null }
    }

    private fun dark(hex: String): Boolean {
        val v = hex.toLongOrNull(16) ?: return false
        val r = (v shr 16) and 255; val g = (v shr 8) and 255; val b = v and 255
        return r * 0.299 + g * 0.587 + b * 0.114 < 150
    }

    private val CLIPS = mapOf(
        "rightArrow" to "polygon(0 25%,65% 25%,65% 0,100% 50%,65% 100%,65% 75%,0 75%)",
        "leftArrow" to "polygon(100% 25%,35% 25%,35% 0,0 50%,35% 100%,35% 75%,100% 75%)",
        "upArrow" to "polygon(25% 100%,25% 35%,0 35%,50% 0,100% 35%,75% 35%,75% 100%)",
        "downArrow" to "polygon(25% 0,25% 65%,0 65%,50% 100%,100% 65%,75% 65%,75% 0)",
        "chevron" to "polygon(0 0,75% 0,100% 50%,75% 100%,0 100%,25% 50%)",
        "homePlate" to "polygon(0 0,80% 0,100% 50%,80% 100%,0 100%)",
        "triangle" to "polygon(50% 0,100% 100%,0 100%)",
        "diamond" to "polygon(50% 0,100% 50%,50% 100%,0 50%)",
        "hexagon" to "polygon(25% 0,75% 0,100% 50%,75% 100%,25% 100%,0 50%)",
        "pentagon" to "polygon(50% 0,100% 38%,82% 100%,18% 100%,0 38%)",
        "trapezoid" to "polygon(20% 0,80% 0,100% 100%,0 100%)",
    )

    /** [drawing] = drawingN.xml content, [data] = dataN.xml content (fallback). Sizes in px. */
    fun html(drawing: String?, data: String?, wIn: Int?, hIn: Int?): String? {
        val w = (wIn ?: 480).coerceIn(80, 1400)
        val h = (hIn ?: 280).coerceIn(40, 1400)
        if (drawing != null) {
            val shapes = Xml.all(drawing, "<(?:[A-Za-z0-9]+:)?sp>(.*?)</(?:[A-Za-z0-9]+:)?sp>").toList()
            if (shapes.isNotEmpty()) {
                val boxes = StringBuilder()
                var any = false
                for (m in shapes) {
                    val sp = m.groupValues[1]
                    val spPr = Xml.inner(sp, "spPr") ?: continue
                    val off = Xml.tag(spPr, "off"); val ext = Xml.tag(spPr, "ext")
                    val x = (Xml.attr(off, "x")?.toLongOrNull() ?: continue) / 9525.0
                    val y = (Xml.attr(off, "y")?.toLongOrNull() ?: continue) / 9525.0
                    val cw = (Xml.attr(ext, "cx")?.toLongOrNull() ?: continue) / 9525.0
                    val ch = (Xml.attr(ext, "cy")?.toLongOrNull() ?: continue) / 9525.0
                    if (cw <= 0 || ch <= 0) continue
                    val rot = (Xml.int(Xml.attr(Xml.tag(spPr, "xfrm"), "rot")) ?: 0) / 60000.0
                    val prst = Xml.attr(Xml.tag(spPr, "prstGeom"), "prst") ?: "rect"
                    val noFill = Xml.tag(spPr, "noFill") != null && Xml.inner(spPr, "solidFill") == null
                    val fill = if (noFill) null else color(Xml.inner(spPr, "solidFill")) ?: color(Xml.inner(Xml.inner(sp, "style") ?: "", "fillRef"))
                    val ln = Xml.inner(spPr, "ln")
                    val line = if (ln != null && Xml.tag(ln, "noFill") == null) color(Xml.inner(ln, "solidFill")) else null
                    val body = Xml.inner(sp, "txBody") ?: ""
                    val paras = Xml.all(body, "<(?:[A-Za-z0-9]+:)?p>(.*?)</(?:[A-Za-z0-9]+:)?p>").map { p ->
                        Xml.all(p.groupValues[1], "<(?:[A-Za-z0-9]+:)?t>([^<]*)</").joinToString("") { it.groupValues[1] }
                    }.filter { it.isNotBlank() }.toList()
                    val sz = Xml.int(Xml.attr(Xml.tag(body, "rPr") ?: Xml.tag(body, "defRPr"), "sz"))?.div(100.0)
                    val txtColor = color(Xml.inner(Xml.inner(body, "rPr") ?: "", "solidFill"))
                        ?: if (fill != null && dark(fill)) "FFFFFF" else "222222"
                    if (fill == null && line == null && paras.isEmpty()) continue
                    any = true
                    val st = StringBuilder()
                    st.append("left:${pc(x, w)}%;top:${pc(y, h)}%;width:${pc(cw, w)}%;height:${pc(ch, h)}%;")
                    if (fill != null) st.append("background:#$fill;")
                    if (line != null && CLIPS[prst] == null) st.append("border:1px solid #$line;")
                    when (prst) {
                        "ellipse", "circle", "donut", "flowChartConnector" -> st.append("border-radius:50%;")
                        "roundRect", "round2SameRect", "snipRoundRect" -> st.append("border-radius:${f(min(cw, ch) * 0.16)}px;")
                    }
                    CLIPS[prst]?.let { st.append("clip-path:$it;-webkit-clip-path:$it;") }
                    if (rot != 0.0) st.append("transform:rotate(${f(rot)}deg);")
                    st.append("color:#$txtColor;font-size:${f((sz ?: min(18.0, max(8.0, ch / 4.5))).coerceIn(6.0, 40.0))}pt;")
                    boxes.append("<div class=\"sa-s\" style=\"$st\"><div>")
                    boxes.append(paras.joinToString("<br>") { WordHtml.esc(WordCharts.unescape(it)) })
                    boxes.append("</div></div>")
                }
                if (any) return "<div class=\"sa\" style=\"width:${w}px\"><div class=\"sa-in\" style=\"padding-top:${f(h * 100.0 / w)}%\">$boxes</div></div>"
            }
        }
        // Fallback: list the diagram's text nodes.
        if (data != null) {
            val texts = Xml.all(data, "<(?:[A-Za-z0-9]+:)?pt\\b([^>]*)>(.*?)</(?:[A-Za-z0-9]+:)?pt>").mapNotNull { m ->
                val type = Xml.attr(m.groupValues[1], "type") ?: "node"
                if (type != "node") return@mapNotNull null
                Xml.all(m.groupValues[2], "<(?:[A-Za-z0-9]+:)?t>([^<]*)</").joinToString("") { it.groupValues[1] }.takeIf { it.isNotBlank() }
            }.toList()
            if (texts.isNotEmpty()) {
                return "<div class=\"sa-list\">" + texts.mapIndexed { i, t ->
                    "<span style=\"background:#${ACCENTS[i % ACCENTS.size]}\">${WordHtml.esc(WordCharts.unescape(t))}</span>"
                }.joinToString("") + "</div>"
            }
        }
        return null
    }

    private fun pc(v: Double, total: Int) = f(v * 100.0 / total)
    private fun f(d: Double) = String.format(Locale.US, "%.2f", d)
}
