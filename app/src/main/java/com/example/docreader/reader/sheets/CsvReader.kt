package com.example.docreader.reader.sheets

import java.io.BufferedReader
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Streams a CSV/TSV file into a sheet. Detects the text encoding and the separator
 * (comma, semicolon, tab or pipe). Handles quoted fields with commas and line breaks.
 */
internal object CsvReader {

    private val NUMBER = Regex("^[-+(]?[$€£₹¥]?\\s?[-+]?(\\d{1,3}([,.' ]\\d{3})+|\\d+)?([.,]\\d+)?%?\\)?$")

    fun read(open: () -> InputStream, outDir: File, name: String): WorkbookData {
        val head = open().use { s -> val b = ByteArray(65536); var n = 0; while (n < b.size) { val r = s.read(b, n, b.size - n); if (r < 0) break; n += r }; b.copyOf(n) }
        val (charset, bom) = encoding(head)
        val sample = String(head, bom, head.size - bom, charset)
        val sep = separator(sample, name)
        val pool = StylePool()
        val bold = pool.id(CellStyle())
        val data = SheetData(name.substringBeforeLast('.').ifEmpty { "Sheet1" }, File(outDir, "sheet0.bin"))
        val widths = HashMap<Int, Int>()

        open().use { raw ->
            var skip = bom.toLong(); while (skip > 0) { val s = raw.skip(skip); if (s <= 0) break; skip -= s }
            val rd = BufferedReader(InputStreamReader(raw, charset), 1 shl 16)
            val field = StringBuilder()
            val cells = ArrayList<Cell>()
            var row = 0; var col = 0
            var quoted = false; var wasQuoted = false
            fun endField() {
                val t = field.toString()
                if (t.isNotEmpty()) {
                    val num = !wasQuoted && t.length < 40 && NUMBER.matches(t.trim()) && t.any { it.isDigit() }
                    cells.add(Cell(col, bold, if (num) CellStyle.T_NUMBER else CellStyle.T_TEXT, t))
                    if (row < 500) { val len = t.lineSequence().maxOf { it.length }; if (len > (widths[col] ?: 0)) widths[col] = len }
                }
                field.setLength(0); col++; wasQuoted = false
            }
            fun endRow() { endField(); if (cells.isNotEmpty()) data.writeRow(row, ArrayList(cells)); cells.clear(); row++; col = 0 }
            while (true) {
                val ch = rd.read()
                if (ch < 0) break
                val c = ch.toChar()
                if (quoted) {
                    if (c == '"') {
                        rd.mark(1)
                        val n = rd.read()
                        if (n == '"'.code) field.append('"') else { quoted = false; if (n >= 0) rd.reset() }
                    } else field.append(c)
                } else when (c) {
                    '"' -> if (field.isEmpty()) { quoted = true; wasQuoted = true } else field.append(c)
                    sep -> endField()
                    '\r' -> { rd.mark(1); if (rd.read() != '\n'.code) rd.reset(); endRow() }
                    '\n' -> endRow()
                    else -> field.append(c)
                }
            }
            if (field.isNotEmpty() || cells.isNotEmpty()) endRow()
        }
        for ((c, chars) in widths) data.colW[c] = (chars.coerceIn(4, 60) * 7f + 12f)
        data.finish()
        return WorkbookData(listOf(data), pool.list, 0)
    }

    private fun encoding(b: ByteArray): Pair<Charset, Int> {
        if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) return Charsets.UTF_8 to 3
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return Charsets.UTF_16LE to 2
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return Charsets.UTF_16BE to 2
        // valid UTF-8? (the sample may end mid-character, so allow a short tail)
        val dec = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        return try { dec.decode(ByteBuffer.wrap(b, 0, maxOf(0, b.size - 4))); Charsets.UTF_8 to 0 }
        catch (_: Throwable) { Charset.forName("windows-1252") to 0 }
    }

    private fun separator(sample: String, name: String): Char {
        if (name.lowercase().endsWith(".tsv") || name.lowercase().endsWith(".tab")) return '\t'
        val lines = sample.lineSequence().take(20).toList()
        var best = ','; var bestScore = -1
        for (c in listOf(',', ';', '\t', '|')) {
            val counts = lines.map { l -> var n = 0; var q = false; for (ch in l) { if (ch == '"') q = !q else if (ch == c && !q) n++ }; n }.filter { it > 0 }
            if (counts.isEmpty()) continue
            // consistent counts across lines score higher
            val score = counts.size * 10 + (counts.groupingBy { it }.eachCount().maxOf { it.value }) * 5 + counts.average().toInt()
            if (score > bestScore) { bestScore = score; best = c }
        }
        return best
    }
}
