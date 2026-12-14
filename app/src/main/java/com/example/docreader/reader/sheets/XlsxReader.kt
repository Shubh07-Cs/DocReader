package com.example.docreader.reader.sheets

import com.example.docreader.reader.slides.Pkg
import com.example.docreader.reader.slides.Theme
import com.example.docreader.reader.slides.at
import com.example.docreader.reader.slides.kid
import com.example.docreader.reader.slides.kids
import com.example.docreader.reader.slides.relAttr
import org.apache.poi.openxml4j.opc.OPCPackage
import org.apache.poi.openxml4j.opc.PackageAccess
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.BuiltinFormats
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.HorizontalAlignment
import org.apache.poi.ss.usermodel.VerticalAlignment
import org.apache.poi.xssf.eventusermodel.ReadOnlySharedStringsTable
import org.apache.poi.xssf.eventusermodel.XSSFReader
import org.apache.poi.xssf.model.StylesTable
import org.apache.poi.xssf.usermodel.XSSFColor
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.File
import java.math.BigDecimal
import java.util.Locale
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory
import kotlin.math.abs
import kotlin.math.floor

/**
 * Reads .xlsx/.xlsm/.xltx row by row (SAX), never holding a whole sheet in memory.
 * Number formats go through POI's DataFormatter; cached formula results are used.
 */
internal class XlsxReader(private val file: File, private val outDir: File) {

    private val formatter = DataFormatter(Locale.getDefault())
    private val pool = StylePool()
    private var date1904 = false

    private class StyleInfo(val id: Int, val fmtIdx: Int, val fmt: String)
    private val styleCache = HashMap<Int, StyleInfo>()

    fun read(): WorkbookData {
        ZipFile(file).use { zip ->
            val pkg = Pkg(zip)
            val wbPath = "xl/workbook.xml"
            val wb = pkg.xml(wbPath) ?: throw IllegalStateException("No workbook part")
            date1904 = wb.kid("workbookPr")?.at("date1904").let { it == "1" || it == "true" }
            val accents = pkg.relOfType(wbPath, "/theme")?.let { pkg.xml(it.target) }?.let { el ->
                val t = Theme(el); (1..6).mapNotNull { n -> t.colors["accent$n"]?.hex() }
            }
            val opc = OPCPackage.open(file.path, PackageAccess.READ)
            try {
                val reader = XSSFReader(opc)
                val styles = try { reader.stylesTable } catch (_: Throwable) { null }
                val sst = try { ReadOnlySharedStringsTable(opc) } catch (_: Throwable) { null }
                val sheets = ArrayList<SheetData>()
                val all = wb.kid("sheets")?.kids("sheet") ?: emptyList()
                val activeAll = wb.kid("bookViews")?.kid("workbookView")?.at("activeTab")?.toIntOrNull() ?: 0
                var active = 0
                for ((i, sh) in all.withIndex()) {
                    val state = sh.at("state")
                    if (state == "hidden" || state == "veryHidden") continue
                    val rel = pkg.rel(wbPath, sh.relAttr("id")) ?: continue
                    val name = sh.at("name") ?: "Sheet${i + 1}"
                    val data = SheetData(name, File(outDir, "sheet${sheets.size}.bin"))
                    data.chartAccents = accents
                    try {
                        if (rel.type.endsWith("/chartsheet")) {
                            data.charts.addAll(charts(pkg, rel.target))
                        } else {
                            zip.getEntry(rel.target)?.let { e -> zip.getInputStream(e).use { parse(it, data, styles, sst) } }
                            data.charts.addAll(charts(pkg, rel.target))
                        }
                    } catch (e: OutOfMemoryError) { throw e } catch (_: Throwable) { }
                    data.finish()
                    if (i == activeAll) active = sheets.size
                    sheets.add(data)
                }
                return WorkbookData(sheets, pool.list, active)
            } finally {
                try { opc.revert() } catch (_: Throwable) {}
            }
        }
    }

    /** Chart parts reached through the sheet's drawing. */
    private fun charts(pkg: Pkg, sheetPath: String): List<String> {
        val out = ArrayList<String>()
        for (d in pkg.rels(sheetPath).values.filter { it.type.endsWith("/drawing") }) {
            for (c in pkg.rels(d.target).values.filter { it.type.endsWith("/chart") }) pkg.text(c.target)?.let { out.add(it) }
        }
        return out
    }

    // ── styles ──────────────────────────────────────────────────────────────

    private fun argb(c: XSSFColor?): Int? {
        if (c == null) return null
        return try {
            if (c.isAuto) return null
            val b = c.rgbWithTint ?: c.rgb ?: return null
            val o = if (b.size == 4) 1 else 0
            (0xFF shl 24) or ((b[o].toInt() and 255) shl 16) or ((b[o + 1].toInt() and 255) shl 8) or (b[o + 2].toInt() and 255)
        } catch (_: Throwable) { null }
    }

    private fun weight(b: BorderStyle?): Int = when (b) {
        null, BorderStyle.NONE -> 0
        BorderStyle.THIN, BorderStyle.HAIR -> 1
        BorderStyle.MEDIUM -> 2
        BorderStyle.THICK -> 3
        BorderStyle.DOUBLE -> 6
        BorderStyle.DOTTED -> 5
        else -> 4
    }

    private fun style(styles: StylesTable?, idx: Int): StyleInfo = styleCache.getOrPut(idx) {
        val st = try { styles?.getStyleAt(idx) } catch (_: Throwable) { null }
            ?: return@getOrPut StyleInfo(0, 0, "General")
        val font = try { st.font } catch (_: Throwable) { null }
        val fill = try { if (st.fillPattern != FillPatternType.NO_FILL) argb(st.fillForegroundXSSFColor) else null } catch (_: Throwable) { null }
        val black = 0xFF000000.toInt()
        val cs = CellStyle(
            fill = fill ?: 0,
            color = font?.let { argb(it.xssfColor) } ?: black,
            bold = font?.bold == true,
            italic = font?.italic == true,
            underline = (font?.underline?.toInt() ?: 0) != 0,
            strike = font?.strikeout == true,
            size = font?.let { it.fontHeight / 20f } ?: 11f,
            font = font?.fontName,
            hAlign = when (st.alignment) {
                HorizontalAlignment.LEFT -> 1; HorizontalAlignment.CENTER -> 2; HorizontalAlignment.RIGHT -> 3
                HorizontalAlignment.FILL -> 4; HorizontalAlignment.JUSTIFY, HorizontalAlignment.DISTRIBUTED -> 5
                HorizontalAlignment.CENTER_SELECTION -> 6; else -> 0
            },
            vAlign = when (st.verticalAlignment) { VerticalAlignment.TOP -> 0; VerticalAlignment.CENTER -> 1; else -> 2 },
            wrap = st.wrapText,
            indent = st.indention.toInt(),
            bTop = CellStyle.border(weight(st.borderTop), argb(st.topBorderXSSFColor) ?: black),
            bBottom = CellStyle.border(weight(st.borderBottom), argb(st.bottomBorderXSSFColor) ?: black),
            bLeft = CellStyle.border(weight(st.borderLeft), argb(st.leftBorderXSSFColor) ?: black),
            bRight = CellStyle.border(weight(st.borderRight), argb(st.rightBorderXSSFColor) ?: black),
        )
        val fi = st.dataFormat.toInt()
        StyleInfo(pool.id(cs), fi, st.dataFormatString ?: BuiltinFormats.getBuiltinFormat(fi) ?: "General")
    }

    // ── sheet XML ───────────────────────────────────────────────────────────

    private fun parse(input: java.io.InputStream, data: SheetData, styles: StylesTable?, sst: ReadOnlySharedStringsTable?) {
        val f = SAXParserFactory.newInstance()
        f.isNamespaceAware = true
        try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) } catch (_: Throwable) {}
        var contentRow = -1; var contentCol = -1

        val handler = object : DefaultHandler() {
            var row = -1
            val cells = ArrayList<Cell>()
            var nextCol = 0
            var cRef: String? = null; var cStyle = 0; var cType: String? = null
            val text = StringBuilder()
            var inV = false; var inT = false; var inIs = false
            var value: String? = null

            fun ln(local: String?, q: String) = if (!local.isNullOrEmpty()) local else q.substringAfter(':')

            override fun startElement(uri: String?, localName: String?, qName: String, a: Attributes) {
                when (ln(localName, qName)) {
                    "row" -> {
                        row = a.getValue("r")?.toIntOrNull()?.minus(1) ?: (row + 1)
                        nextCol = 0
                        cells.clear()
                        a.getValue("ht")?.toFloatOrNull()?.let { if (yes(a.getValue("customHeight")) || it != 15f) data.rowH[row] = it * 4f / 3f }
                        if (yes(a.getValue("hidden"))) data.hiddenRows.add(row)
                    }
                    "c" -> {
                        cRef = a.getValue("r"); cStyle = a.getValue("s")?.toIntOrNull() ?: 0; cType = a.getValue("t")
                        value = null
                    }
                    "v" -> { inV = true; text.setLength(0) }
                    "is" -> { inIs = true; text.setLength(0) }
                    "t" -> if (inIs) inT = true
                    "col" -> {
                        val mn = (a.getValue("min")?.toIntOrNull() ?: 1) - 1
                        val mx = ((a.getValue("max")?.toIntOrNull() ?: 1) - 1).coerceAtMost(mn + 16383).coerceAtMost(16383)
                        val w = a.getValue("width")?.toFloatOrNull()
                        val hidden = yes(a.getValue("hidden"))
                        for (c in mn..mx) {
                            if (w != null) data.colW[c] = charsToPx(w)
                            if (hidden) data.hiddenCols.add(c)
                        }
                    }
                    "sheetFormatPr" -> {
                        a.getValue("defaultRowHeight")?.toFloatOrNull()?.let { data.defaultRowH = it * 4f / 3f }
                        a.getValue("defaultColWidth")?.toFloatOrNull()?.let { data.defaultColW = charsToPx(it) }
                            ?: a.getValue("baseColWidth")?.toFloatOrNull()?.let { data.defaultColW = charsToPx(it + 0.71f) }
                    }
                    "sheetView" -> if (no(a.getValue("showGridLines"))) data.gridLines = false
                    "pane" -> {
                        val st = a.getValue("state")
                        if (st == "frozen" || st == "frozenSplit") {
                            data.freezeCols = a.getValue("xSplit")?.toDoubleOrNull()?.toInt() ?: 0
                            data.freezeRows = a.getValue("ySplit")?.toDoubleOrNull()?.toInt() ?: 0
                        }
                    }
                    "mergeCell" -> a.getValue("ref")?.let { ref ->
                        val p = ref.split(':')
                        val s = parseRef(p[0]); val e = parseRef(p.getOrElse(1) { p[0] })
                        if (s != null && e != null) {
                            data.merges.add(Merge(s.first, s.second, e.first, e.second))
                            if (e.first > contentRow) contentRow = e.first
                            if (e.second > contentCol) contentCol = e.second
                        }
                    }
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (inV || inT) text.append(ch, start, length)
            }

            override fun endElement(uri: String?, localName: String?, qName: String) {
                when (ln(localName, qName)) {
                    "v" -> { inV = false; value = text.toString() }
                    "t" -> inT = false
                    "is" -> { inIs = false; value = text.toString() }
                    "c" -> {
                        val col = cRef?.let { parseRef(it)?.second } ?: nextCol
                        nextCol = col + 1
                        val info = style(styles, cStyle)
                        val v = value
                        var type = CellStyle.T_TEXT
                        val shown: String = if (v == null) "" else when (cType) {
                            "s" -> try { sst?.getItemAt(v.trim().toInt())?.string ?: "" } catch (_: Throwable) { "" }
                            "inlineStr", "str" -> v
                            "b" -> { type = CellStyle.T_OTHER; if (v.trim() == "1") "TRUE" else "FALSE" }
                            "e" -> { type = CellStyle.T_OTHER; v }
                            "d" -> { type = CellStyle.T_NUMBER; v }
                            else -> {
                                val d = v.trim().toDoubleOrNull()
                                if (d == null) v else { type = CellStyle.T_NUMBER; number(d, info) }
                            }
                        }
                        val st = pool.list[info.id]
                        if (shown.isNotEmpty() || st.fill != 0 || st.hasBorder) {
                            cells.add(Cell(col, info.id, type, shown))
                            if (shown.isNotEmpty() || st.fill != 0) {
                                if (row > contentRow) contentRow = row
                                if (col > contentCol) contentCol = col
                            }
                        }
                    }
                    "row" -> { if (cells.isNotEmpty()) data.writeRow(row, ArrayList(cells)); cells.clear() }
                }
            }
        }
        f.newSAXParser().parse(input, handler)
        // Ignore formatting that runs far past the real content (e.g. a fill on whole columns).
        data.maxRow = minOf(data.maxRow, contentRow + 30).coerceAtLeast(contentRow)
        data.maxCol = minOf(data.maxCol, contentCol + 5).coerceAtLeast(contentCol)
        data.freezeRows = data.freezeRows.coerceAtMost(maxOf(0, data.maxRow + 1))
        data.freezeCols = data.freezeCols.coerceAtMost(maxOf(0, data.maxCol + 1))
    }

    private fun number(d: Double, info: StyleInfo): String {
        val general = info.fmtIdx == 0 || info.fmt.equals("General", true)
        if (general && d == floor(d) && abs(d) >= 1e11 && abs(d) < 1e15) return BigDecimal(d).toPlainString()
        return try { formatter.formatRawCellContents(d, info.fmtIdx, info.fmt, date1904) } catch (_: Throwable) {
            if (d == floor(d) && abs(d) < 1e15) d.toLong().toString() else d.toString()
        }
    }

    companion object {
        fun yes(v: String?) = v == "1" || v.equals("true", true) || v.equals("on", true)
        fun no(v: String?) = v == "0" || v.equals("false", true) || v.equals("off", true)

        /** Excel column width (characters of the default font) → px. */
        fun charsToPx(chars: Float): Float = if (chars <= 0f) 0f else (chars * 7f + 5f)
    }
}
