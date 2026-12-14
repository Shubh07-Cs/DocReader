package com.example.docreader.reader

import android.graphics.Color
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.AlignmentSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.UnderlineSpan
import java.nio.charset.Charset

/**
 * RTF to styled text: bold, italic, underline, strike, sizes, colours, super/subscript,
 * paragraph alignment, tabs and Unicode. Pictures, tables and fonts are not kept.
 */
object RtfSpans {

    private class State(
        var bold: Boolean = false, var italic: Boolean = false, var underline: Boolean = false, var strike: Boolean = false,
        var size: Int = 24, var color: Int = 0, var sup: Int = 0, var skip: Boolean = false, var uc: Int = 1,
    ) { fun copy() = State(bold, italic, underline, strike, size, color, sup, skip, uc) }

    private val SKIP = setOf("fonttbl", "colortbl", "stylesheet", "info", "pict", "header", "footer", "headerl", "headerr",
        "headerf", "footerl", "footerr", "footerf", "listtable", "listoverridetable", "themedata", "colorschememapping",
        "datastore", "latentstyles", "rsidtbl", "generator", "xmlnstbl", "mmathPr", "object", "fldinst", "filetbl",
        "revtbl", "pgdsctbl", "bkmkstart", "bkmkend", "nonshppict", "shp", "listtext", "pntext", "pntxtb", "pntxta")

    fun convert(rtf: String, scale: Float = 1f): Spanned {
        val out = SpannableStringBuilder()
        val colors = ArrayList<Int>()
        // colour table first
        Regex("\\{\\\\colortbl;?(.*?)\\}", RegexOption.DOT_MATCHES_ALL).find(rtf)?.let { m ->
            colors.add(0)
            for (entry in m.groupValues[1].split(';')) {
                if (entry.isBlank()) continue
                val r = Regex("\\\\red(\\d+)").find(entry)?.groupValues?.get(1)?.toInt() ?: 0
                val g = Regex("\\\\green(\\d+)").find(entry)?.groupValues?.get(1)?.toInt() ?: 0
                val b = Regex("\\\\blue(\\d+)").find(entry)?.groupValues?.get(1)?.toInt() ?: 0
                colors.add(Color.rgb(r, g, b))
            }
        }
        val cp = Charset.forName("windows-1252")
        val stack = ArrayList<State>()
        var st = State()
        var align = 0
        var paraStart = 0
        var pendingSkipChars = 0
        var i = 0
        val n = rtf.length

        fun emit(text: String) {
            if (st.skip || text.isEmpty()) return
            if (pendingSkipChars > 0) {
                val drop = minOf(pendingSkipChars, text.length); pendingSkipChars -= drop
                if (drop == text.length) return
                return emit(text.substring(drop))
            }
            val start = out.length
            out.append(text)
            val end = out.length
            fun span(o: Any) = out.setSpan(o, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (st.bold && st.italic) span(StyleSpan(Typeface.BOLD_ITALIC)) else if (st.bold) span(StyleSpan(Typeface.BOLD)) else if (st.italic) span(StyleSpan(Typeface.ITALIC))
            if (st.underline) span(UnderlineSpan())
            if (st.strike) span(StrikethroughSpan())
            if (st.size != 24) span(AbsoluteSizeSpan((st.size / 2f * 4f / 3f * scale).toInt(), true))
            if (st.color > 0 && st.color < colors.size) span(ForegroundColorSpan(colors[st.color]))
            if (st.sup > 0) span(SuperscriptSpan()) else if (st.sup < 0) span(SubscriptSpan())
        }
        fun endPara() {
            if (st.skip) return
            out.append('\n')
            if (align != 0 && out.length > paraStart) {
                val a = when (align) { 1 -> Layout.Alignment.ALIGN_CENTER; 2 -> Layout.Alignment.ALIGN_OPPOSITE; else -> Layout.Alignment.ALIGN_NORMAL }
                out.setSpan(AlignmentSpan.Standard(a), paraStart, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            paraStart = out.length
        }

        val text = StringBuilder()
        fun flush() { if (text.isNotEmpty()) { emit(text.toString()); text.setLength(0) } }

        while (i < n) {
            val c = rtf[i]
            when (c) {
                '{' -> { flush(); stack.add(st.copy()); i++
                    // {\* ...} destinations we don't understand are skipped
                    if (rtf.startsWith("\\*", i)) st.skip = true
                }
                '}' -> { flush(); if (stack.isNotEmpty()) st = stack.removeAt(stack.size - 1); i++ }
                '\\' -> {
                    i++
                    if (i >= n) break
                    val ch = rtf[i]
                    when {
                        ch == '\\' || ch == '{' || ch == '}' -> { text.append(ch); i++ }
                        ch == '\'' -> {
                            val hex = rtf.substring(i + 1, minOf(n, i + 3))
                            hex.toIntOrNull(16)?.let { text.append(String(byteArrayOf(it.toByte()), cp)) }
                            i += 3
                        }
                        ch == '~' -> { text.append(' '); i++ }
                        ch == '-' || ch == '_' -> { if (ch == '_') text.append('-'); i++ }
                        ch == '*' -> { st.skip = true; i++ }
                        ch == '\n' || ch == '\r' -> { flush(); endPara(); i++ }
                        ch.isLetter() -> {
                            val s0 = i
                            while (i < n && rtf[i].isLetter()) i++
                            val word = rtf.substring(s0, i)
                            val ns = i
                            if (i < n && (rtf[i] == '-' || rtf[i].isDigit())) { i++; while (i < n && rtf[i].isDigit()) i++ }
                            val num = rtf.substring(ns, i).toIntOrNull()
                            if (i < n && rtf[i] == ' ') i++
                            flush()
                            when (word) {
                                "par", "sect" -> endPara()
                                "line" -> if (!st.skip) out.append('\n')
                                "tab" -> text.append('\t')
                                "cell" -> text.append('\t')
                                "row" -> endPara()
                                "pard" -> align = 0
                                "qc" -> align = 1
                                "qr" -> align = 2
                                "ql", "qj" -> align = 0
                                "b" -> st.bold = num != 0
                                "i" -> st.italic = num != 0
                                "ul" -> st.underline = num != 0
                                "ulnone" -> st.underline = false
                                "strike" -> st.strike = num != 0
                                "fs" -> st.size = num ?: 24
                                "cf" -> st.color = num ?: 0
                                "super" -> st.sup = 1
                                "sub" -> st.sup = -1
                                "nosupersub" -> st.sup = 0
                                "plain" -> { st.bold = false; st.italic = false; st.underline = false; st.strike = false; st.size = 24; st.sup = 0; st.color = 0 }
                                "uc" -> st.uc = num ?: 1
                                "u" -> if (num != null) { text.append((if (num < 0) num + 65536 else num).toChar()); flush(); pendingSkipChars = st.uc }
                                "emdash" -> text.append('—'); "endash" -> text.append('–'); "bullet" -> text.append('•')
                                "lquote" -> text.append('‘'); "rquote" -> text.append('’'); "ldblquote" -> text.append('“'); "rdblquote" -> text.append('”')
                                else -> if (word in SKIP) st.skip = true
                            }
                        }
                        else -> i++
                    }
                }
                '\r', '\n' -> i++
                else -> {
                    if (pendingSkipChars > 0 && !st.skip) { pendingSkipChars--; i++ } else { text.append(c); i++ }
                }
            }
        }
        flush()
        return out
    }
}
