package com.example.docreader.reader.word

/**
 * Small helpers that read Word XML fragments with regular expressions. Working on the raw XML
 * keeps us independent of POI's generated-schema classes, whose methods change between versions.
 */
object Xml {
    private val cache = HashMap<String, Regex>()

    private fun rx(pattern: String): Regex = synchronized(cache) { cache.getOrPut(pattern) { Regex(pattern, RegexOption.DOT_MATCHES_ALL) } }

    /** Attributes of the first element named [name] (any namespace prefix), or null if absent. */
    fun tag(xml: String, name: String): String? =
        rx("<(?:[A-Za-z0-9]+:)?$name(\\s[^>]*?)?/?>").find(xml)?.let { it.groups[1]?.value ?: "" }

    /** Attribute [name] (any prefix) inside an attribute string. */
    fun attr(attrs: String?, name: String): String? =
        if (attrs == null) null else rx("(?:^|\\s)(?:[A-Za-z0-9]+:)?$name=\"([^\"]*)\"").find(attrs)?.groupValues?.get(1)

    /** Inner XML of the first element named [name]. */
    fun inner(xml: String, name: String): String? =
        rx("<(?:[A-Za-z0-9]+:)?$name(?:\\s[^>]*)?>(.*?)</(?:[A-Za-z0-9]+:)?$name>").find(xml)?.groupValues?.get(1)

    /** On/off property: null if absent, otherwise true unless val is 0/false/off. */
    fun flag(xml: String, name: String): Boolean? {
        val a = tag(xml, name) ?: return null
        val v = attr(a, "val") ?: return true
        return v != "0" && v != "false" && v != "off" && v != "none"
    }

    fun int(s: String?): Int? = s?.trim()?.toBigDecimalOrNull()?.toInt()

    fun all(xml: String, pattern: String): Sequence<MatchResult> = rx(pattern).findAll(xml)
}

/** Text (run) formatting. A null field means "not set here" so it can be inherited. */
data class RunProps(
    val bold: Boolean? = null,
    val italic: Boolean? = null,
    val underline: Boolean? = null,
    val strike: Boolean? = null,
    val sizePt: Float? = null,
    val color: String? = null,
    val font: String? = null,
    val highlight: String? = null,
    val shade: String? = null,
    val vert: String? = null,
    val caps: Boolean? = null,
    val smallCaps: Boolean? = null,
    val hidden: Boolean? = null
) {
    /** [over] wins wherever it sets a value. */
    fun merge(over: RunProps?): RunProps {
        if (over == null) return this
        return RunProps(
            over.bold ?: bold, over.italic ?: italic, over.underline ?: underline, over.strike ?: strike,
            over.sizePt ?: sizePt, over.color ?: color, over.font ?: font, over.highlight ?: highlight,
            over.shade ?: shade, over.vert ?: vert, over.caps ?: caps, over.smallCaps ?: smallCaps,
            over.hidden ?: hidden
        )
    }

    fun css(): String {
        val sb = StringBuilder()
        if (bold == true) sb.append("font-weight:bold;")
        if (italic == true) sb.append("font-style:italic;")
        val deco = ArrayList<String>()
        if (underline == true) deco.add("underline")
        if (strike == true) deco.add("line-through")
        if (deco.isNotEmpty()) sb.append("text-decoration:").append(deco.joinToString(" ")).append(';')
        sizePt?.let { sb.append("font-size:").append(it).append("pt;") }
        color?.let { sb.append("color:").append(it).append(';') }
        WordHtml.cssFont(font)?.let { sb.append("font-family:").append(it).append(';') }
        (highlight ?: shade)?.let { sb.append("background:").append(it).append(';') }
        if (caps == true) sb.append("text-transform:uppercase;")
        if (smallCaps == true) sb.append("font-variant:small-caps;")
        return sb.toString()
    }

    companion object {
        private val HIGHLIGHTS = mapOf(
            "yellow" to "#ffff00", "green" to "#00ff00", "cyan" to "#00ffff", "magenta" to "#ff00ff",
            "blue" to "#0000ff", "red" to "#ff0000", "darkBlue" to "#000080", "darkCyan" to "#008080",
            "darkGreen" to "#008000", "darkMagenta" to "#800080", "darkRed" to "#800000",
            "darkYellow" to "#808000", "darkGray" to "#808080", "lightGray" to "#c0c0c0", "black" to "#000000",
            "white" to "#ffffff"
        )

        fun hex(v: String?): String? {
            if (v == null || v == "auto" || v.isBlank()) return null
            return if (v.length == 6 && v.all { it.isLetterOrDigit() }) "#$v" else null
        }

        /** Reads an rPr fragment (the formatting part of a run or style). */
        fun parse(xml: String?): RunProps? {
            if (xml.isNullOrBlank()) return null
            val u = Xml.tag(xml, "u")
            val underline = if (u == null) null else (Xml.attr(u, "val") ?: "single") != "none"
            val size = Xml.int(Xml.attr(Xml.tag(xml, "sz"), "val"))?.let { it / 2f }
            val fonts = Xml.tag(xml, "rFonts")
            val font = Xml.attr(fonts, "ascii") ?: Xml.attr(fonts, "hAnsi") ?: Xml.attr(fonts, "cs")
            val hl = Xml.attr(Xml.tag(xml, "highlight"), "val")?.let { HIGHLIGHTS[it] }
            val shd = hex(Xml.attr(Xml.tag(xml, "shd"), "fill"))
            return RunProps(
                bold = Xml.flag(xml, "b"),
                italic = Xml.flag(xml, "i"),
                underline = underline,
                strike = Xml.flag(xml, "strike") ?: Xml.flag(xml, "dstrike"),
                sizePt = size,
                color = hex(Xml.attr(Xml.tag(xml, "color"), "val")),
                font = font,
                highlight = hl,
                shade = shd,
                vert = Xml.attr(Xml.tag(xml, "vertAlign"), "val"),
                caps = Xml.flag(xml, "caps"),
                smallCaps = Xml.flag(xml, "smallCaps"),
                hidden = Xml.flag(xml, "vanish")
            )
        }
    }
}

/** Paragraph formatting (sizes in twips). */
data class ParaProps(
    val align: String? = null,
    val left: Int? = null,
    val right: Int? = null,
    val firstLine: Int? = null,   // negative = hanging
    val before: Int? = null,
    val after: Int? = null,
    val line: Int? = null,
    val lineRule: String? = null,
    val numId: Int? = null,
    val ilvl: Int? = null,
    val outline: Int? = null,
    val pageBreakBefore: Boolean? = null,
    val contextual: Boolean? = null,
    val shade: String? = null
) {
    fun merge(over: ParaProps?): ParaProps {
        if (over == null) return this
        return ParaProps(
            over.align ?: align, over.left ?: left, over.right ?: right, over.firstLine ?: firstLine,
            over.before ?: before, over.after ?: after, over.line ?: line, over.lineRule ?: lineRule,
            over.numId ?: numId, over.ilvl ?: ilvl, over.outline ?: outline,
            over.pageBreakBefore ?: pageBreakBefore, over.contextual ?: contextual, over.shade ?: shade
        )
    }

    companion object {
        /** Reads a pPr fragment. The paragraph mark's own rPr inside it is ignored. */
        fun parse(raw: String?): ParaProps? {
            if (raw.isNullOrBlank()) return null
            val xml = raw.replace(Regex("<(?:[A-Za-z0-9]+:)?rPr\\b.*?</(?:[A-Za-z0-9]+:)?rPr>", RegexOption.DOT_MATCHES_ALL), "")
                .replace(Regex("<(?:[A-Za-z0-9]+:)?sectPr\\b.*?</(?:[A-Za-z0-9]+:)?sectPr>", RegexOption.DOT_MATCHES_ALL), "")
            val ind = Xml.tag(xml, "ind")
            val first = Xml.int(Xml.attr(ind, "firstLine"))
            val hanging = Xml.int(Xml.attr(ind, "hanging"))
            val sp = Xml.tag(xml, "spacing")
            val numPr = Xml.inner(xml, "numPr") ?: ""
            val align = when (Xml.attr(Xml.tag(xml, "jc"), "val")) {
                "center" -> "center"
                "right", "end" -> "right"
                "both", "distribute", "thaiDistribute" -> "justify"
                "left", "start" -> "left"
                else -> null
            }
            return ParaProps(
                align = align,
                left = Xml.int(Xml.attr(ind, "left") ?: Xml.attr(ind, "start")),
                right = Xml.int(Xml.attr(ind, "right") ?: Xml.attr(ind, "end")),
                firstLine = hanging?.let { -it } ?: first,
                before = Xml.int(Xml.attr(sp, "before")),
                after = Xml.int(Xml.attr(sp, "after")),
                line = Xml.int(Xml.attr(sp, "line")),
                lineRule = Xml.attr(sp, "lineRule"),
                numId = Xml.int(Xml.attr(Xml.tag(numPr, "numId"), "val")),
                ilvl = Xml.int(Xml.attr(Xml.tag(numPr, "ilvl"), "val")),
                outline = Xml.int(Xml.attr(Xml.tag(xml, "outlineLvl"), "val")),
                pageBreakBefore = Xml.flag(xml, "pageBreakBefore"),
                contextual = Xml.flag(xml, "contextualSpacing"),
                shade = RunProps.hex(Xml.attr(Xml.tag(xml, "shd"), "fill"))
            )
        }
    }
}

/** The document's styles (word/styles.xml), with inheritance ("based on") worked out. */
class StyleSheet(xml: String?) {
    private class Style(val id: String, val type: String, val name: String, val basedOn: String?, val run: RunProps?, val para: ParaProps?)

    private val styles = HashMap<String, Style>()
    var defaultRun = RunProps(sizePt = 11f)
        private set
    var defaultPara = ParaProps()
        private set
    var defaultParagraphStyle: String? = null
        private set

    init {
        if (xml != null) {
            Xml.inner(xml, "docDefaults")?.let { dd ->
                Xml.inner(dd, "rPrDefault")?.let { defaultRun = defaultRun.merge(RunProps.parse(Xml.inner(it, "rPr"))) }
                Xml.inner(dd, "pPrDefault")?.let { defaultPara = defaultPara.merge(ParaProps.parse(Xml.inner(it, "pPr"))) }
            }
            for (m in Xml.all(xml, "<(?:[A-Za-z0-9]+:)?style\\b([^>]*)>(.*?)</(?:[A-Za-z0-9]+:)?style>")) {
                val attrs = m.groupValues[1]
                val body = m.groupValues[2]
                val id = Xml.attr(attrs, "styleId") ?: continue
                val type = Xml.attr(attrs, "type") ?: "paragraph"
                val s = Style(
                    id, type,
                    Xml.attr(Xml.tag(body, "name"), "val") ?: id,
                    Xml.attr(Xml.tag(body, "basedOn"), "val"),
                    RunProps.parse(Xml.inner(body, "rPr")),
                    ParaProps.parse(Xml.inner(body, "pPr"))
                )
                styles[id] = s
                val isDefault = Xml.attr(attrs, "default").let { it == "1" || it == "true" }
                if (isDefault && type == "paragraph") defaultParagraphStyle = id
            }
        }
    }

    private fun chain(id: String?): List<Style> {
        val list = ArrayList<Style>()
        var cur = id
        var guard = 0
        while (cur != null && guard++ < 12) {
            val s = styles[cur] ?: break
            list.add(s)
            cur = s.basedOn
        }
        return list.asReversed()
    }

    fun name(id: String?): String = id?.let { styles[it]?.name } ?: ""

    fun paraProps(styleId: String?): ParaProps {
        var p = defaultPara
        for (s in chain(styleId ?: defaultParagraphStyle)) p = p.merge(s.para)
        return p
    }

    fun runProps(styleId: String?): RunProps {
        var r = defaultRun
        for (s in chain(styleId ?: defaultParagraphStyle)) r = r.merge(s.run)
        return r
    }

    /** Formatting of a character style (rStyle) only, without defaults. */
    fun charStyle(styleId: String?): RunProps? {
        if (styleId == null) return null
        var r = RunProps()
        for (s in chain(styleId)) r = r.merge(s.run)
        return r
    }

    /** Heading level (0 = Title/Heading 1) if this paragraph style is a heading. */
    fun headingLevel(styleId: String?): Int? {
        val n = name(styleId ?: defaultParagraphStyle).lowercase()
        if (n == "title") return 0
        val m = Regex("^heading\\s*(\\d)$").find(n) ?: return null
        return (m.groupValues[1].toInt() - 1).coerceAtLeast(0)
    }
}

/** List numbering (word/numbering.xml): turns a paragraph's list settings into "1.", "a)", "•" ... */
class Numbering(xml: String?) {
    private class Level(val start: Int, val fmt: String, val text: String, val left: Int?, val hanging: Int?)
    private class Num(val abstractId: Int, val overrides: Map<Int, Int>)

    private val abstracts = HashMap<Int, HashMap<Int, Level>>()
    private val nums = HashMap<Int, Num>()
    private val counters = HashMap<String, IntArray>()

    init {
        if (xml != null) {
            for (m in Xml.all(xml, "<(?:[A-Za-z0-9]+:)?abstractNum\\b([^>]*)>(.*?)</(?:[A-Za-z0-9]+:)?abstractNum>")) {
                val id = Xml.int(Xml.attr(m.groupValues[1], "abstractNumId")) ?: continue
                val levels = HashMap<Int, Level>()
                for (l in Xml.all(m.groupValues[2], "<(?:[A-Za-z0-9]+:)?lvl\\b([^>]*)>(.*?)</(?:[A-Za-z0-9]+:)?lvl>")) {
                    val ilvl = Xml.int(Xml.attr(l.groupValues[1], "ilvl")) ?: continue
                    val b = l.groupValues[2]
                    val ind = Xml.tag(Xml.inner(b, "pPr") ?: "", "ind")
                    levels[ilvl] = Level(
                        Xml.int(Xml.attr(Xml.tag(b, "start"), "val")) ?: 1,
                        Xml.attr(Xml.tag(b, "numFmt"), "val") ?: "decimal",
                        Xml.attr(Xml.tag(b, "lvlText"), "val") ?: "",
                        Xml.int(Xml.attr(ind, "left") ?: Xml.attr(ind, "start")),
                        Xml.int(Xml.attr(ind, "hanging"))
                    )
                }
                abstracts[id] = levels
            }
            for (m in Xml.all(xml, "<(?:[A-Za-z0-9]+:)?num\\b([^>]*)>(.*?)</(?:[A-Za-z0-9]+:)?num>")) {
                val id = Xml.int(Xml.attr(m.groupValues[1], "numId")) ?: continue
                val abs = Xml.int(Xml.attr(Xml.tag(m.groupValues[2], "abstractNumId"), "val")) ?: continue
                val ov = HashMap<Int, Int>()
                for (o in Xml.all(m.groupValues[2], "<(?:[A-Za-z0-9]+:)?lvlOverride\\b([^>]*)>(.*?)</(?:[A-Za-z0-9]+:)?lvlOverride>")) {
                    val lvl = Xml.int(Xml.attr(o.groupValues[1], "ilvl")) ?: continue
                    val st = Xml.int(Xml.attr(Xml.tag(o.groupValues[2], "startOverride"), "val")) ?: continue
                    ov[lvl] = st
                }
                nums[id] = Num(abs, ov)
            }
        }
    }

    class Label(val text: String, val left: Int?, val hanging: Int?)

    /** The label for the next item of list [numId] at [ilvl], advancing the counters. */
    fun next(numId: Int, ilvl: Int): Label? {
        if (numId <= 0) return null
        val num = nums[numId] ?: return null
        val levels = abstracts[num.abstractId] ?: return null
        val lvl = levels[ilvl] ?: return null
        val key = if (num.overrides.isNotEmpty()) "n$numId" else "a${num.abstractId}"
        val start = { l: Int -> num.overrides[l] ?: levels[l]?.start ?: 1 }
        val c = counters.getOrPut(key) { IntArray(9) { start(it) - 1 } }
        if (ilvl in 0..8) {
            c[ilvl]++
            for (deeper in ilvl + 1 until 9) c[deeper] = start(deeper) - 1
        }
        val text = when (lvl.fmt) {
            "bullet" -> bullet(lvl.text)
            "none" -> ""
            else -> {
                var t = lvl.text
                for (l in 0..8) {
                    val token = "%${l + 1}"
                    if (t.contains(token)) {
                        val f = levels[l]?.fmt ?: "decimal"
                        t = t.replace(token, format(maxOf(c[l], start(l)), f))
                    }
                }
                t
            }
        }
        return Label(text, lvl.left, lvl.hanging)
    }

    private fun bullet(t: String): String {
        if (t.isEmpty()) return "•"
        val ch = t[0]
        return when (ch.code) {
            0xF0B7, 0x00B7 -> "•"
            0xF0A7 -> "▪"
            0xF0D8 -> "➢"
            0xF076 -> "❖"
            0xF0FC -> "✓"
            0xF0A8 -> "□"
            0xF06E -> "■"
            0xF0E0 -> "➔"
            else -> if (ch.code in 0xF000..0xF0FF) "•" else if (t == "o") "◦" else t
        }
    }

    private fun format(n: Int, fmt: String): String = when (fmt) {
        "lowerLetter" -> letters(n).lowercase()
        "upperLetter" -> letters(n)
        "lowerRoman" -> roman(n).lowercase()
        "upperRoman" -> roman(n)
        "decimalZero" -> if (n < 10) "0$n" else n.toString()
        "ordinal" -> "$n."
        else -> n.toString()
    }

    private fun letters(n: Int): String {
        if (n <= 0) return n.toString()
        val c = ('A' + (n - 1) % 26)
        return c.toString().repeat((n - 1) / 26 + 1)
    }

    private fun roman(n: Int): String {
        if (n <= 0 || n >= 4000) return n.toString()
        val vals = intArrayOf(1000, 900, 500, 400, 100, 90, 50, 40, 10, 9, 5, 4, 1)
        val syms = arrayOf("M", "CM", "D", "CD", "C", "XC", "L", "XL", "X", "IX", "V", "IV", "I")
        var x = n
        val sb = StringBuilder()
        for (i in vals.indices) while (x >= vals[i]) { sb.append(syms[i]); x -= vals[i] }
        return sb.toString()
    }
}
