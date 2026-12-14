package com.example.docreader.reader.odf

import com.example.docreader.reader.slides.at
import com.example.docreader.reader.slides.kids
import com.example.docreader.reader.slides.ln
import org.w3c.dom.Element

/** Shared pieces for OpenDocument (ODT, ODS, ODP). */
internal object Odf {

    /** "2.5cm", "10pt", "0.5in", "12mm", "3px" → CSS px at 96 dpi. */
    fun px(v: String?): Float? {
        val s = v?.trim() ?: return null
        val m = Regex("^(-?[0-9.]+)\\s*([a-z%]*)$").find(s) ?: return null
        val n = m.groupValues[1].toFloatOrNull() ?: return null
        return when (m.groupValues[2]) {
            "cm" -> n * 96f / 2.54f
            "mm" -> n * 96f / 25.4f
            "in", "inch" -> n * 96f
            "pt" -> n * 4f / 3f
            "pc" -> n * 16f
            "px", "" -> n
            else -> null
        }
    }

    /** "12pt" → 12 (points). */
    fun pt(v: String?): Float? = px(v)?.let { it * 3f / 4f }

    /** "#rrggbb" → itself, "transparent"/invalid → null. */
    fun color(v: String?): String? = v?.trim()?.takeIf { Regex("^#[0-9a-fA-F]{6}$").matches(it) }

    /** "0.06pt solid #000000" → (width px, colour) or null for none. */
    fun border(v: String?): Pair<Float, String>? {
        val s = v?.trim() ?: return null
        if (s == "none" || s.isEmpty()) return null
        val parts = s.split(Regex("\\s+"))
        val w = parts.firstNotNullOfOrNull { px(it) } ?: 1f
        val c = parts.firstNotNullOfOrNull { color(it) } ?: "#000000"
        return maxOf(w, 0.75f) to c
    }

    /**
     * Named styles from one or more XML roots (styles.xml then content.xml). Properties are the
     * attributes of the style's *-properties children, keyed by local name; parents are followed.
     */
    class Styles(roots: List<Element?>) {
        private class Def(val family: String, val parent: String?, val props: Map<String, String>, val el: Element)
        private val defs = HashMap<String, Def>()
        private val defaults = HashMap<String, Map<String, String>>()
        val listStyles = HashMap<String, Element>()
        val extra = HashMap<String, Element>()   // gradients, fill images, page layouts, master pages…

        init {
            for (root in roots) if (root != null) scan(root)
        }

        private fun props(el: Element): Map<String, String> {
            val out = HashMap<String, String>()
            for (k in el.kids()) if (k.ln.endsWith("-properties")) {
                val a = k.attributes
                for (i in 0 until a.length) { val n = a.item(i); out[(n.localName ?: n.nodeName).substringAfter(':')] = n.nodeValue }
            }
            return out
        }

        private fun scan(e: Element) {
            for (k in e.kids()) {
                when (k.ln) {
                    "styles", "automatic-styles", "master-styles" -> scan(k)
                    "style" -> k.at("name")?.let { defs[it] = Def(k.at("family") ?: "", k.at("parent-style-name"), props(k), k) }
                    "default-style" -> defaults[k.at("family") ?: ""] = props(k)
                    "list-style" -> k.at("name")?.let { listStyles[it] = k }
                    "gradient", "fill-image", "page-layout", "master-page", "marker", "stroke-dash" -> k.at("name")?.let { extra["${k.ln}:$it"] = k }
                }
            }
        }

        fun element(name: String?): Element? = name?.let { defs[it]?.el }

        /** All properties of a style with its parents and the family default underneath. */
        fun resolve(name: String?, family: String? = null): Map<String, String> {
            val chain = ArrayList<Def>()
            var n = name; var guard = 0
            while (n != null && guard++ < 20) { val d = defs[n] ?: break; chain.add(d); n = d.parent }
            val fam = family ?: chain.firstOrNull()?.family ?: ""
            val out = HashMap<String, String>()
            defaults[fam]?.let { out.putAll(it) }
            for (d in chain.asReversed()) out.putAll(d.props)
            return out
        }
    }

    /** Text CSS from text properties. */
    fun textCss(p: Map<String, String>, scale: Float = 1f): String {
        val sb = StringBuilder()
        pt(p["font-size"])?.let { sb.append("font-size:${fmt(it * scale)}pt;") }
        if (p["font-weight"]?.let { it == "bold" || (it.toIntOrNull() ?: 400) >= 600 } == true) sb.append("font-weight:bold;")
        if (p["font-style"] == "italic" || p["font-style"] == "oblique") sb.append("font-style:italic;")
        val deco = ArrayList<String>()
        if (p["text-underline-style"].let { it != null && it != "none" }) deco.add("underline")
        if (p["text-line-through-style"].let { it != null && it != "none" }) deco.add("line-through")
        if (deco.isNotEmpty()) sb.append("text-decoration:${deco.joinToString(" ")};")
        color(p["color"])?.let { sb.append("color:$it;") }
        color(p["background-color"])?.let { sb.append("background:$it;") }
        (p["font-name"] ?: p["font-family"])?.trim('\'', '"')?.let { f ->
            com.example.docreader.reader.word.WordHtml.cssFont(f)?.let { sb.append("font-family:${it.replace("\"", "'")};") }
        }
        p["text-position"]?.let { tp ->
            val first = tp.trim().split(' ').firstOrNull() ?: ""
            if (first.startsWith("super") || (first.removeSuffix("%").toFloatOrNull() ?: 0f) > 0) sb.append("vertical-align:super;font-size:70%;")
            else if (first.startsWith("sub") || (first.removeSuffix("%").toFloatOrNull() ?: 0f) < 0) sb.append("vertical-align:sub;font-size:70%;")
        }
        if (p["text-transform"] == "uppercase") sb.append("text-transform:uppercase;")
        if (p["font-variant"] == "small-caps") sb.append("font-variant:small-caps;")
        return sb.toString()
    }

    /** Paragraph CSS from paragraph properties. */
    fun paraCss(p: Map<String, String>): String {
        val sb = StringBuilder()
        when (p["text-align"]) { "center" -> sb.append("text-align:center;"); "end", "right" -> sb.append("text-align:right;"); "justify" -> sb.append("text-align:justify;") }
        px(p["margin-left"])?.let { if (it != 0f) sb.append("margin-left:${fmt(it)}px;") }
        px(p["margin-right"])?.let { if (it != 0f) sb.append("margin-right:${fmt(it)}px;") }
        px(p["margin-top"])?.let { sb.append("margin-top:${fmt(it)}px;") }
        px(p["margin-bottom"])?.let { sb.append("margin-bottom:${fmt(it)}px;") }
        px(p["text-indent"])?.let { if (it != 0f) sb.append("text-indent:${fmt(it)}px;") }
        p["line-height"]?.let { lh -> if (lh.endsWith("%")) lh.removeSuffix("%").toFloatOrNull()?.let { sb.append("line-height:${fmt(it / 100f * 1.15f)};") } else px(lh)?.let { sb.append("line-height:${fmt(it)}px;") } }
        color(p["background-color"])?.let { sb.append("background:$it;") }
        return sb.toString()
    }

    fun fmt(f: Float) = String.format(java.util.Locale.US, "%.2f", f)

    fun esc(s: String) = com.example.docreader.reader.word.WordHtml.esc(s)
}
