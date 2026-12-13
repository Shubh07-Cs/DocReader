package com.example.docreader.reader.mupdf

import android.graphics.RectF

/** A link on a page: either a web/mail address ([uri]) or a jump to another page ([page]). */
class PageLink(val rects: List<RectF>, val uri: String?, val page: Int)

class UrlSpan(val start: Int, val end: Int, val uri: String)

/** Everything found on one page that can be tapped or selected. */
class PageInfo(val text: PageText, val links: List<PageLink>)

/**
 * Every character of a page with its position (in PDF points).
 * Characters are stored in reading order, with the line and block each one belongs to.
 */
class PageText(
    private val rects: FloatArray,
    private val cps: IntArray,
    private val lines: IntArray,
    private val blocks: IntArray
) {
    val count: Int get() = cps.size

    fun rect(i: Int): RectF = RectF(rects[i * 4], rects[i * 4 + 1], rects[i * 4 + 2], rects[i * 4 + 3])

    private fun isSpace(i: Int): Boolean = cps[i] == 0 || Character.isWhitespace(cps[i]) || cps[i] == 0xA0

    /** Index of the character closest to ([x],[y]), or -1 if none is within [maxDist] points. */
    fun nearest(x: Float, y: Float, maxDist: Float): Int {
        var best = -1
        var bestD = Float.MAX_VALUE
        for (i in 0 until count) {
            val l = rects[i * 4]
            val t = rects[i * 4 + 1]
            val r = rects[i * 4 + 2]
            val b = rects[i * 4 + 3]
            val dx = if (x < l) l - x else if (x > r) x - r else 0f
            val dy = if (y < t) t - y else if (y > b) y - b else 0f
            val d = dx * dx + dy * dy * 4f
            if (d < bestD) {
                bestD = d
                best = i
            }
        }
        return if (best >= 0 && bestD <= maxDist * maxDist) best else -1
    }

    /** First and last character of the word around [i]. */
    fun wordRange(i: Int): Pair<Int, Int> {
        var k = i
        if (isSpace(k)) {
            k = when {
                i + 1 < count && lines[i + 1] == lines[i] && !isSpace(i + 1) -> i + 1
                i > 0 && lines[i - 1] == lines[i] && !isSpace(i - 1) -> i - 1
                else -> return Pair(i, i)
            }
        }
        var s = k
        var e = k
        while (s > 0 && lines[s - 1] == lines[k] && !isSpace(s - 1)) s--
        while (e < count - 1 && lines[e + 1] == lines[k] && !isSpace(e + 1)) e++
        return Pair(s, e)
    }

    /** One rectangle per line for characters [s]..[e]. */
    fun selectionRects(s: Int, e: Int): List<RectF> {
        val out = ArrayList<RectF>()
        if (s < 0 || e < s || e >= count) return out
        var cur: RectF? = null
        var curLine = -1
        for (i in s..e) {
            val l = rects[i * 4]
            val t = rects[i * 4 + 1]
            val r = rects[i * 4 + 2]
            val b = rects[i * 4 + 3]
            if (lines[i] != curLine) {
                cur?.let { out.add(it) }
                cur = RectF(l, t, r, b)
                curLine = lines[i]
            } else {
                cur!!.union(l, t, r, b)
            }
        }
        cur?.let { out.add(it) }
        return out
    }

    /** The text of characters [s]..[e], tidied for pasting (line breaks become spaces). */
    fun extract(s: Int, e: Int): String {
        if (s < 0 || e < s || e >= count) return ""
        val sb = StringBuilder()
        for (i in s..e) {
            if (i > s) {
                if (blocks[i] != blocks[i - 1]) {
                    sb.append('\n')
                } else if (lines[i] != lines[i - 1]) {
                    if (sb.isNotEmpty() && sb[sb.length - 1] == '-' && Character.isLowerCase(cps[i])) {
                        sb.setLength(sb.length - 1)
                    } else if (sb.isNotEmpty() && sb[sb.length - 1] != ' ' && sb[sb.length - 1] != '\n') {
                        sb.append(' ')
                    }
                }
            }
            val cp = if (cps[i] == 0) 32 else cps[i]
            if (cp == 32 && sb.isNotEmpty() && (sb[sb.length - 1] == ' ' || sb[sb.length - 1] == '\n')) continue
            sb.appendCodePoint(cp)
        }
        return sb.toString().trim()
    }

    /** Web addresses and e-mail addresses written as plain text on the page. */
    fun findUrls(): List<UrlSpan> {
        if (count == 0) return emptyList()
        val sb = StringBuilder()
        val map = IntArray(count * 3 + 4)
        for (i in 0 until count) {
            if (i > 0 && lines[i] != lines[i - 1]) {
                map[sb.length] = i - 1
                sb.append(' ')
            }
            val before = sb.length
            sb.appendCodePoint(if (cps[i] == 0) 32 else cps[i])
            for (k in before until sb.length) map[k] = i
        }
        val result = ArrayList<UrlSpan>()
        for (m in URL_REGEX.findAll(sb)) {
            val first = m.range.first
            var last = m.range.last
            while (last > first && TRAILING.indexOf(sb[last]) >= 0) last--
            val text = sb.substring(first, last + 1)
            val uri = when {
                text.startsWith("http", ignoreCase = true) -> text
                text.startsWith("www.", ignoreCase = true) -> "https://$text"
                text.contains('@') -> "mailto:$text"
                else -> continue
            }
            result.add(UrlSpan(map[first], map[last], uri))
        }
        return result
    }

    companion object {
        val EMPTY = PageText(FloatArray(0), IntArray(0), IntArray(0), IntArray(0))
        private val URL_REGEX =
            Regex("(?i)(https?://[^\\s<>\"]+|www\\.[^\\s<>\"]+|[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,})")
        private const val TRAILING = ".,;:!?)]}'\""
    }
}
