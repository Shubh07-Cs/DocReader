package com.example.docreader.reader.sheets

import android.util.LruCache
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/** How a cell looks. Shared by many cells; cells point to it by index. */
data class CellStyle(
    val fill: Int = 0,               // ARGB, 0 = none
    val color: Int = 0xFF000000.toInt(),
    val bold: Boolean = false,
    val italic: Boolean = false,
    val underline: Boolean = false,
    val strike: Boolean = false,
    val size: Float = 11f,           // points
    val font: String? = null,
    val hAlign: Int = 0,             // 0 general, 1 left, 2 center, 3 right, 4 fill, 5 justify, 6 center across
    val vAlign: Int = 2,             // 0 top, 1 center, 2 bottom
    val wrap: Boolean = false,
    val indent: Int = 0,
    val bTop: Int = 0,               // border: (weight << 24) | RGB, weight 0 = none
    val bBottom: Int = 0,
    val bLeft: Int = 0,
    val bRight: Int = 0,
) {
    val hasBorder get() = bTop != 0 || bBottom != 0 || bLeft != 0 || bRight != 0

    companion object {
        const val T_TEXT = 0
        const val T_NUMBER = 1
        const val T_OTHER = 2       // booleans and errors (centred)

        /** Border value from a weight (1 thin, 2 medium, 3 thick, 4 dashed, 5 dotted, 6 double) and RGB. */
        fun border(weight: Int, rgb: Int) = if (weight == 0) 0 else (weight shl 24) or (rgb and 0xFFFFFF)
    }
}

class Cell(val col: Int, val style: Int, val type: Int, val text: String)

class Row(val cells: Array<Cell>) {
    fun get(col: Int): Cell? {
        var lo = 0; var hi = cells.size - 1
        while (lo <= hi) {
            val m = (lo + hi) ushr 1
            val c = cells[m].col
            if (c < col) lo = m + 1 else if (c > col) hi = m - 1 else return cells[m]
        }
        return null
    }
    /** First cell at or after [col]. */
    fun indexFrom(col: Int): Int {
        var lo = 0; var hi = cells.size
        while (lo < hi) { val m = (lo + hi) ushr 1; if (cells[m].col < col) lo = m + 1 else hi = m }
        return lo
    }
}

/** A merged area (inclusive). */
class Merge(val r1: Int, val c1: Int, val r2: Int, val c2: Int)

/**
 * One sheet: its layout in memory, its cells on disk. Rows are written in order once, then
 * read back on demand with a small cache, so a sheet with a million rows needs little memory.
 */
class SheetData(val name: String, private val file: File) {
    // layout (sizes in px at 100%, like Excel at 96 dpi)
    var defaultColW = 64f
    var defaultRowH = 20f
    val colW = HashMap<Int, Float>()
    val rowH = HashMap<Int, Float>()
    val hiddenCols = HashSet<Int>()
    val hiddenRows = HashSet<Int>()
    val merges = ArrayList<Merge>()
    var freezeRows = 0
    var freezeCols = 0
    var gridLines = true
    var maxRow = -1
    var maxCol = -1
    val charts = ArrayList<String>()   // chart part XML, drawn on request
    var chartAccents: List<String>? = null

    // ── writing ─────────────────────────────────────────────────────────────
    private var out: DataOutputStream? = DataOutputStream(BufferedOutputStream(FileOutputStream(file), 1 shl 16))
    private var written = 0L
    private var rowIdx = IntArray(1024)
    private var rowOff = LongArray(1024)
    var rowCount = 0
        private set

    fun writeRow(row: Int, cells: List<Cell>) {
        val o = out ?: return
        if (cells.isEmpty()) return
        if (rowCount == rowIdx.size) { rowIdx = rowIdx.copyOf(rowCount * 2); rowOff = rowOff.copyOf(rowCount * 2) }
        if (rowCount > 0 && row <= rowIdx[rowCount - 1]) return     // rows must come in order
        rowIdx[rowCount] = row; rowOff[rowCount] = written; rowCount++
        val sorted = cells.sortedBy { it.col }
        var bytes = 4L
        o.writeInt(sorted.size)
        for (c in sorted) {
            o.writeInt(c.col); o.writeInt(c.style); o.writeByte(c.type)
            val b = c.text.toByteArray(Charsets.UTF_8)
            o.writeInt(b.size); o.write(b)
            bytes += 13 + b.size
        }
        written += bytes
        if (row > maxRow) maxRow = row
        val last = sorted.last().col
        if (last > maxCol) maxCol = last
    }

    fun finish() {
        try { out?.close() } catch (_: Throwable) {}
        out = null
    }

    // ── reading ─────────────────────────────────────────────────────────────
    private var raf: RandomAccessFile? = null
    private val cache = object : LruCache<Int, Row>(3000) {}
    private val EMPTY = Row(emptyArray())

    /** Opens a separate reader (for background work such as search). */
    fun reader(): Reader = Reader()

    inner class Reader {
        private val f = RandomAccessFile(file, "r")
        fun row(r: Int): Row? = readRow(f, r)
        fun close() { try { f.close() } catch (_: Throwable) {} }
    }

    @Synchronized
    fun row(r: Int): Row? {
        cache.get(r)?.let { return if (it === EMPTY) null else it }
        val f = raf ?: try { RandomAccessFile(file, "r").also { raf = it } } catch (_: Throwable) { return null }
        val row = readRow(f, r)
        cache.put(r, row ?: EMPTY)
        return row
    }

    fun cell(r: Int, c: Int): Cell? = row(r)?.get(c)

    /** Index of the stored row at or after [r] (rows without cells aren't stored). */
    fun storedRowAt(i: Int): Int = rowIdx[i]

    private fun readRow(f: RandomAccessFile, r: Int): Row? {
        var lo = 0; var hi = rowCount - 1; var at = -1
        while (lo <= hi) { val m = (lo + hi) ushr 1; val v = rowIdx[m]; if (v < r) lo = m + 1 else if (v > r) hi = m - 1 else { at = m; break } }
        if (at < 0) return null
        return try {
            synchronized(f) {
                f.seek(rowOff[at])
                val n = f.readInt()
                Row(Array(n) {
                    val col = f.readInt(); val st = f.readInt(); val tp = f.readByte().toInt()
                    val len = f.readInt(); val b = ByteArray(len); f.readFully(b)
                    Cell(col, st, tp, String(b, Charsets.UTF_8))
                })
            }
        } catch (_: Throwable) { null }
    }

    fun close() {
        finish()
        try { raf?.close() } catch (_: Throwable) {}
        raf = null
    }

    fun colWidth(c: Int): Float = if (c in hiddenCols) 0f else colW[c] ?: defaultColW
    fun rowHeight(r: Int): Float = if (r in hiddenRows) 0f else rowH[r] ?: defaultRowH
}

class WorkbookData(val sheets: List<SheetData>, val styles: List<CellStyle>, val active: Int)

/** Collects distinct styles while reading. */
class StylePool {
    val list = ArrayList<CellStyle>().apply { add(CellStyle()) }
    private val index = HashMap<CellStyle, Int>().apply { put(CellStyle(), 0) }
    fun id(s: CellStyle): Int = index.getOrPut(s) { list.add(s); list.size - 1 }
}

/** Column letters: 0 → A, 26 → AA. */
fun colName(cIn: Int): String {
    var c = cIn + 1
    val sb = StringBuilder()
    while (c > 0) { val m = (c - 1) % 26; sb.insert(0, ('A' + m)); c = (c - 1) / 26 }
    return sb.toString()
}

/** "B12" → (row 11, col 1). */
fun parseRef(ref: String): Pair<Int, Int>? {
    var i = 0; var col = 0
    while (i < ref.length && ref[i].isLetter()) { col = col * 26 + (ref[i].uppercaseChar() - 'A' + 1); i++ }
    var row = 0; var digits = 0
    while (i < ref.length && ref[i].isDigit()) { row = row * 10 + (ref[i] - '0'); i++; digits++ }
    if (col == 0 || digits == 0) return null
    return (row - 1) to (col - 1)
}
