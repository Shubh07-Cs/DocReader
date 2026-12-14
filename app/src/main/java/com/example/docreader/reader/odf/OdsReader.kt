package com.example.docreader.reader.odf

import com.example.docreader.reader.sheets.Cell
import com.example.docreader.reader.sheets.CellStyle
import com.example.docreader.reader.sheets.Merge
import com.example.docreader.reader.sheets.SheetData
import com.example.docreader.reader.sheets.StylePool
import com.example.docreader.reader.sheets.WorkbookData
import com.example.docreader.reader.slides.Pkg
import com.example.docreader.reader.slides.at
import com.example.docreader.reader.slides.deepAll
import com.example.docreader.reader.slides.kids
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import javax.xml.parsers.SAXParserFactory

/**
 * OpenDocument spreadsheets (.ods/.ots), streamed row by row into the spreadsheet grid.
 * Cells keep the text LibreOffice saved for them, so number and date formats look as in the file.
 */
internal class OdsReader(private val file: File, private val outDir: File) {

    private class StyleDef(val family: String, val parent: String?, val props: HashMap<String, String>)
    private val defs = HashMap<String, StyleDef>()
    private val defaults = HashMap<String, Map<String, String>>()
    private val pool = StylePool()
    private val cellStyleIds = HashMap<String?, Int>()

    fun read(): WorkbookData {
        ZipFile(file).use { zip ->
            val pkg = Pkg(zip)
            zip.getEntry("styles.xml")?.let { e -> zip.getInputStream(e).use { parse(it, null) } }
            val freeze = freezes(pkg)
            val sheets = ArrayList<SheetData>()
            val entry = zip.getEntry("content.xml") ?: throw IllegalStateException("No content")
            zip.getInputStream(entry).use { parse(it, Body(sheets, freeze)) }
            return WorkbookData(sheets, pool.list, 0)
        }
    }

    /** Frozen rows/columns per sheet, from settings.xml. */
    private fun freezes(pkg: Pkg): Map<String, Pair<Int, Int>> {
        val out = HashMap<String, Pair<Int, Int>>()
        val root = pkg.xml("settings.xml") ?: return out
        val tables = root.deepAll("config-item-map-named").firstOrNull { it.at("name") == "Tables" } ?: return out
        for (entry in tables.kids()) {
            val name = entry.at("name") ?: continue
            val items = entry.kids().filter { it.at("name") != null }.associate { it.at("name")!! to (it.textContent ?: "") }
            val cols = if (items["HorizontalSplitMode"] == "2") items["HorizontalSplitPosition"]?.toIntOrNull() ?: 0 else 0
            val rows = if (items["VerticalSplitMode"] == "2") items["VerticalSplitPosition"]?.toIntOrNull() ?: 0 else 0
            if (cols > 0 || rows > 0) out[name] = rows to cols
        }
        return out
    }

    private fun resolve(name: String?, family: String): Map<String, String> {
        val chain = ArrayList<StyleDef>()
        var n = name; var g = 0
        while (n != null && g++ < 20) { val d = defs[n] ?: break; chain.add(d); n = d.parent }
        val out = HashMap<String, String>()
        defaults[family]?.let { out.putAll(it) }
        defs["Default"]?.takeIf { it.family == family && chain.none { c -> c === it } }?.let { out.putAll(it.props) }
        for (d in chain.asReversed()) out.putAll(d.props)
        return out
    }

    private fun cellStyle(name: String?): Int = cellStyleIds.getOrPut(name) {
        val p = resolve(name, "table-cell")
        fun argb(v: String?): Int? = Odf.color(v)?.let { (0xFF shl 24) or it.removePrefix("#").toInt(16) }
        fun border(v: String?): Int = Odf.border(v)?.let { (w, c) -> CellStyle.border(if (w >= 2.4f) 3 else if (w >= 1.4f) 2 else 1, c.removePrefix("#").toInt(16)) } ?: 0
        pool.id(CellStyle(
            fill = argb(p["background-color"]) ?: 0,
            color = argb(p["color"]) ?: 0xFF000000.toInt(),
            bold = p["font-weight"] == "bold",
            italic = p["font-style"] == "italic",
            underline = p["text-underline-style"].let { it != null && it != "none" },
            strike = p["text-line-through-style"].let { it != null && it != "none" },
            size = Odf.pt(p["font-size"]) ?: 10f,
            font = (p["font-name"] ?: p["font-family"])?.trim('\'', '"'),
            hAlign = when (p["text-align"]) { "start", "left" -> 1; "center" -> 2; "end", "right" -> 3; "justify" -> 5; else -> 0 },
            vAlign = when (p["vertical-align"]) { "top" -> 0; "middle" -> 1; else -> 2 },
            wrap = p["wrap-option"] == "wrap",
            bTop = border(p["border-top"] ?: p["border"]),
            bBottom = border(p["border-bottom"] ?: p["border"]),
            bLeft = border(p["border-left"] ?: p["border"]),
            bRight = border(p["border-right"] ?: p["border"]),
        ))
    }

    /** Body state while streaming content.xml. */
    private inner class Body(val sheets: ArrayList<SheetData>, val freeze: Map<String, Pair<Int, Int>>) {
        var sheet: SheetData? = null
        var row = 0; var col = 0
        var rowRepeat = 1
        val cells = ArrayList<Cell>()
        val colDefaultStyle = ArrayList<String?>()
        var contentRow = -1; var contentCol = -1
        // current cell
        var inCell = false; var cellStyleName: String? = null; var cellRepeat = 1; var valueType: String? = null
        val text = StringBuilder(); var pCount = 0; var inP = 0

        fun startTable(a: Attributes) {
            val name = a.getValue("table:name") ?: "Sheet${sheets.size + 1}"
            val hidden = resolve(a.getValue("table:style-name"), "table")["display"] == "false"
            val s = SheetData(name, File(outDir, "sheet${sheets.size}.bin"))
            freeze[name]?.let { (r, c) -> s.freezeRows = r; s.freezeCols = c }
            sheet = s; row = 0; colDefaultStyle.clear(); contentRow = -1; contentCol = -1
            if (!hidden) sheets.add(s)
        }

        fun endTable() {
            val s = sheet ?: return
            s.maxRow = minOf(s.maxRow, contentRow + 30).coerceAtLeast(contentRow)
            s.maxCol = minOf(s.maxCol, contentCol + 5).coerceAtLeast(contentCol)
            s.finish(); sheet = null
        }

        fun column(a: Attributes) {
            val s = sheet ?: return
            val n = (a.getValue("table:number-columns-repeated")?.toIntOrNull() ?: 1)
            val w = Odf.px(resolve(a.getValue("table:style-name"), "table-column")["column-width"])
            val hidden = a.getValue("table:visibility") == "collapse"
            val def = a.getValue("table:default-cell-style-name")
            for (i in 0 until minOf(n, 1024)) {
                val c = colDefaultStyle.size
                if (c > 16383) break
                if (w != null) s.colW[c] = w
                if (hidden) s.hiddenCols.add(c)
                colDefaultStyle.add(def)
            }
        }

        fun startRow(a: Attributes) {
            val s = sheet ?: return
            col = 0; cells.clear()
            rowRepeat = (a.getValue("table:number-rows-repeated")?.toIntOrNull() ?: 1).coerceAtLeast(1)
            val h = Odf.px(resolve(a.getValue("table:style-name"), "table-row")["row-height"])
            if (h != null && rowRepeat < 1000) for (k in 0 until rowRepeat) s.rowH[row + k] = h
            if (a.getValue("table:visibility") == "collapse" && rowRepeat < 1000) for (k in 0 until rowRepeat) s.hiddenRows.add(row + k)
        }

        fun endRow() {
            val s = sheet ?: return
            if (cells.isEmpty()) { row += rowRepeat; return }
            val copies = minOf(rowRepeat, 1000)
            for (k in 0 until copies) s.writeRow(row + k, ArrayList(cells))
            if (cells.any { it.text.isNotEmpty() || pool.list[it.style].fill != 0 }) contentRow = maxOf(contentRow, row + copies - 1)
            row += rowRepeat
        }

        fun startCell(a: Attributes, covered: Boolean) {
            inCell = true; text.setLength(0); pCount = 0
            cellRepeat = (a.getValue("table:number-columns-repeated")?.toIntOrNull() ?: 1).coerceAtLeast(1)
            cellStyleName = a.getValue("table:style-name") ?: colDefaultStyle.getOrNull(col)
            valueType = a.getValue("office:value-type")
            if (covered) cellStyleName = null
            val cs = a.getValue("table:number-columns-spanned")?.toIntOrNull() ?: 1
            val rs = a.getValue("table:number-rows-spanned")?.toIntOrNull() ?: 1
            if ((cs > 1 || rs > 1) && !covered) sheet?.merges?.add(Merge(row, col, row + rs - 1, col + cs - 1))
        }

        fun endCell() {
            inCell = false
            val t = text.toString()
            val sid = if (cellStyleName == null) 0 else cellStyle(cellStyleName)
            val st = pool.list[sid]
            val type = when (valueType) {
                "float", "percentage", "currency", "date", "time" -> CellStyle.T_NUMBER
                "boolean" -> CellStyle.T_OTHER
                else -> CellStyle.T_TEXT
            }
            val keep = t.isNotEmpty() || st.fill != 0 || st.hasBorder
            if (keep) {
                val n = if (t.isEmpty()) minOf(cellRepeat, 64) else minOf(cellRepeat, 1024)
                for (k in 0 until n) if (col + k <= 16383) cells.add(Cell(col + k, sid, type, t))
                if (t.isNotEmpty() || st.fill != 0) contentCol = maxOf(contentCol, col + n - 1)
            }
            col += cellRepeat
        }
    }

    private fun parse(input: InputStream, body: Body?) {
        val f = SAXParserFactory.newInstance()
        f.isNamespaceAware = false
        try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) } catch (_: Throwable) {}
        var cur: StyleDef? = null
        var curName: String? = null
        var defaultFamily: String? = null
        val handler = object : DefaultHandler() {
            override fun startElement(uri: String?, localName: String?, q: String, a: Attributes) {
                when (q) {
                    "style:style" -> {
                        curName = a.getValue("style:name")
                        cur = StyleDef(a.getValue("style:family") ?: "", a.getValue("style:parent-style-name"), HashMap())
                    }
                    "style:default-style" -> { defaultFamily = a.getValue("style:family"); cur = StyleDef(defaultFamily ?: "", null, HashMap()) }
                    "style:table-cell-properties", "style:text-properties", "style:paragraph-properties",
                    "style:table-column-properties", "style:table-row-properties", "style:table-properties" -> cur?.let { d ->
                        for (i in 0 until a.length) d.props[a.getQName(i).substringAfter(':')] = a.getValue(i)
                    }
                    "table:table" -> body?.startTable(a)
                    "table:table-column" -> body?.column(a)
                    "table:table-row" -> body?.startRow(a)
                    "table:table-cell" -> body?.startCell(a, false)
                    "table:covered-table-cell" -> body?.startCell(a, true)
                    "text:p" -> if (body?.inCell == true) { if (body.pCount++ > 0) body.text.append('\n'); body.inP++ }
                    "text:s" -> if (body?.inCell == true && body.inP > 0) repeat((a.getValue("text:c")?.toIntOrNull() ?: 1).coerceAtMost(100)) { body.text.append(' ') }
                    "text:tab" -> if (body?.inCell == true && body.inP > 0) body.text.append('\t')
                    "text:line-break" -> if (body?.inCell == true && body.inP > 0) body.text.append('\n')
                }
            }

            override fun endElement(uri: String?, localName: String?, q: String) {
                when (q) {
                    "style:style" -> { val d = cur; val n = curName; if (d != null && n != null) defs[n] = d; cur = null }
                    "style:default-style" -> { cur?.let { defaults[defaultFamily ?: ""] = it.props }; cur = null }
                    "table:table" -> body?.endTable()
                    "table:table-row" -> body?.endRow()
                    "table:table-cell", "table:covered-table-cell" -> body?.endCell()
                    "text:p" -> if (body?.inCell == true) body.inP--
                }
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (body != null && body.inCell && body.inP > 0) body.text.append(ch, start, length)
            }
        }
        f.newSAXParser().parse(input, handler)
    }
}
