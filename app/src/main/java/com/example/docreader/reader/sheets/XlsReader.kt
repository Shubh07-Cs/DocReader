package com.example.docreader.reader.sheets

import org.apache.poi.hssf.usermodel.HSSFCell
import org.apache.poi.hssf.usermodel.HSSFCellStyle
import org.apache.poi.hssf.usermodel.HSSFWorkbook
import org.apache.poi.ss.usermodel.BorderStyle
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.DataFormatter
import org.apache.poi.ss.usermodel.FillPatternType
import org.apache.poi.ss.usermodel.HorizontalAlignment
import org.apache.poi.ss.usermodel.VerticalAlignment
import java.io.File
import java.io.InputStream
import java.math.BigDecimal
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor

/**
 * Reads legacy .xls (Excel 97–2003). These files are capped at 65,536 rows × 256 columns, so
 * POI's normal reader is used; colours come from the file's palette record (POI's colour objects
 * need desktop Java classes that Android lacks).
 */
internal class XlsReader(private val outDir: File) {

    private val formatter = DataFormatter(Locale.getDefault())
    private val pool = StylePool()

    fun read(input: InputStream): WorkbookData {
        val wb = HSSFWorkbook(input)
        try {
            val palette = try { wb.internalWorkbook.customPalette } catch (_: Throwable) { null }
            fun rgb(idx: Short): Int? {
                val i = idx.toInt()
                if (i == 0x40 || i == 0x41 || i == 0x7FFF) return null
                val b = try { palette?.getColor(i) } catch (_: Throwable) { null } ?: return when (i) {
                    8 -> 0xFF000000.toInt(); 9 -> 0xFFFFFFFF.toInt(); else -> null
                }
                return (0xFF shl 24) or ((b[0].toInt() and 255) shl 16) or ((b[1].toInt() and 255) shl 8) or (b[2].toInt() and 255)
            }
            val styleIds = HashMap<Short, Int>()
            fun styleId(st: HSSFCellStyle): Int = styleIds.getOrPut(st.index) {
                val font = try { st.getFont(wb) } catch (_: Throwable) { null }
                val black = 0xFF000000.toInt()
                pool.id(CellStyle(
                    fill = if (st.fillPattern != FillPatternType.NO_FILL) rgb(st.fillForegroundColor) ?: 0 else 0,
                    color = font?.let { rgb(it.color) } ?: black,
                    bold = font?.bold == true,
                    italic = font?.italic == true,
                    underline = (font?.underline?.toInt() ?: 0) != 0,
                    strike = font?.strikeout == true,
                    size = font?.let { it.fontHeight / 20f } ?: 10f,
                    font = font?.fontName,
                    hAlign = when (st.alignment) {
                        HorizontalAlignment.LEFT -> 1; HorizontalAlignment.CENTER -> 2; HorizontalAlignment.RIGHT -> 3
                        HorizontalAlignment.FILL -> 4; HorizontalAlignment.JUSTIFY, HorizontalAlignment.DISTRIBUTED -> 5
                        HorizontalAlignment.CENTER_SELECTION -> 6; else -> 0
                    },
                    vAlign = when (st.verticalAlignment) { VerticalAlignment.TOP -> 0; VerticalAlignment.CENTER -> 1; else -> 2 },
                    wrap = st.wrapText,
                    indent = st.indention.toInt(),
                    bTop = CellStyle.border(weight(st.borderTop), rgb(st.topBorderColor) ?: black),
                    bBottom = CellStyle.border(weight(st.borderBottom), rgb(st.bottomBorderColor) ?: black),
                    bLeft = CellStyle.border(weight(st.borderLeft), rgb(st.leftBorderColor) ?: black),
                    bRight = CellStyle.border(weight(st.borderRight), rgb(st.rightBorderColor) ?: black),
                ))
            }

            val sheets = ArrayList<SheetData>()
            var active = 0
            for (i in 0 until wb.numberOfSheets) {
                if (try { wb.isSheetHidden(i) || wb.isSheetVeryHidden(i) } catch (_: Throwable) { false }) continue
                val sh = wb.getSheetAt(i)
                val data = SheetData(wb.getSheetName(i), File(outDir, "sheet${sheets.size}.bin"))
                try {
                    data.defaultColW = XlsxReader.charsToPx(sh.defaultColumnWidth.toFloat() + 0.71f)
                    data.defaultRowH = sh.defaultRowHeightInPoints * 4f / 3f
                    data.gridLines = sh.isDisplayGridlines
                    sh.paneInformation?.let { p -> if (p.isFreezePane) { data.freezeRows = p.horizontalSplitPosition.toInt(); data.freezeCols = p.verticalSplitPosition.toInt() } }
                    for (m in sh.mergedRegions) data.merges.add(Merge(m.firstRow, m.firstColumn, m.lastRow, m.lastColumn))
                    var contentRow = -1; var contentCol = -1
                    var lastCol = 0
                    for (r in sh) {
                        val ri = r.rowNum
                        if (r.zeroHeight) data.hiddenRows.add(ri)
                        else if (r.height.toInt() != sh.defaultRowHeight.toInt()) data.rowH[ri] = r.heightInPoints * 4f / 3f
                        val cells = ArrayList<Cell>()
                        for (c in r) {
                            val ci = c.columnIndex
                            if (ci > lastCol) lastCol = ci
                            val st = (c as HSSFCell).cellStyle
                            val sid = styleId(st)
                            val (text, type) = value(c, st)
                            val cs = pool.list[sid]
                            if (text.isNotEmpty() || cs.fill != 0 || cs.hasBorder) {
                                cells.add(Cell(ci, sid, type, text))
                                if (text.isNotEmpty() || cs.fill != 0) { if (ri > contentRow) contentRow = ri; if (ci > contentCol) contentCol = ci }
                            }
                        }
                        data.writeRow(ri, cells)
                    }
                    for (m in data.merges) { if (m.r2 > contentRow) contentRow = m.r2; if (m.c2 > contentCol) contentCol = m.c2 }
                    for (c in 0..maxOf(lastCol, contentCol)) {
                        if (sh.isColumnHidden(c)) data.hiddenCols.add(c)
                        val w = sh.getColumnWidth(c)
                        if (w != sh.defaultColumnWidth * 256) data.colW[c] = XlsxReader.charsToPx(w / 256f)
                    }
                    data.maxRow = minOf(data.maxRow, contentRow + 30).coerceAtLeast(contentRow)
                    data.maxCol = minOf(data.maxCol, contentCol + 5).coerceAtLeast(contentCol)
                } catch (e: OutOfMemoryError) { throw e } catch (_: Throwable) { }
                data.finish()
                if (i == wb.activeSheetIndex) active = sheets.size
                sheets.add(data)
            }
            return WorkbookData(sheets, pool.list, active)
        } finally {
            try { wb.close() } catch (_: Throwable) {}
        }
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

    private fun value(c: HSSFCell, st: HSSFCellStyle): Pair<String, Int> {
        val type = if (c.cellType == CellType.FORMULA) c.cachedFormulaResultType else c.cellType
        return try {
            when (type) {
                CellType.NUMERIC -> {
                    val d = c.numericCellValue
                    val fmt = st.dataFormatString ?: "General"
                    val general = st.dataFormat.toInt() == 0 || fmt.equals("General", true)
                    (if (general && d == floor(d) && abs(d) >= 1e11 && abs(d) < 1e15) BigDecimal(d).toPlainString()
                    else formatter.formatRawCellContents(d, st.dataFormat.toInt(), fmt)) to CellStyle.T_NUMBER
                }
                CellType.STRING -> (c.richStringCellValue?.string ?: "") to CellStyle.T_TEXT
                CellType.BOOLEAN -> (if (c.booleanCellValue) "TRUE" else "FALSE") to CellStyle.T_OTHER
                CellType.ERROR -> (org.apache.poi.ss.usermodel.FormulaError.forInt(c.errorCellValue.toInt()).string) to CellStyle.T_OTHER
                else -> "" to CellStyle.T_TEXT
            }
        } catch (_: Throwable) { "" to CellStyle.T_TEXT }
    }
}
