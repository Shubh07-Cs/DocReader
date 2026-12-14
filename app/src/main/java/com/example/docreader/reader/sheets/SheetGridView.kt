package com.example.docreader.reader.sheets

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.LruCache
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import kotlin.math.max
import kotlin.math.min

/**
 * Draws a sheet like Excel: column letters, row numbers, frozen rows/columns (four separately
 * clipped areas), merged cells, fills, borders, number alignment and text overflow.
 * Only visible rows are read from the cell store, so sheet size doesn't affect speed.
 */
@SuppressLint("ViewConstructor")
class SheetGridView(context: Context) : View(context) {

    var onSelect: ((row: Int, col: Int) -> Unit)? = null
    var onLongPress: ((row: Int, col: Int) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private var sheet: SheetData? = null
    private var styles: List<CellStyle> = emptyList()
    private var zoom = 1f
    private val s get() = density * zoom

    private var colX = FloatArray(1)   // left edge of each column at 100%, plus one past the end
    private var rowY = FloatArray(1)
    private var nCols = 0
    private var nRows = 0
    private var scrollPX = 0f          // scroll of the non-frozen part, screen px
    private var scrollPY = 0f
    var selRow = 0; private set
    var selCol = 0; private set

    private val headerH get() = 22f * density * min(max(zoom, 0.8f), 1.4f)
    private var headerWBase = 40f
    private val headerW get() = headerWBase * density * min(max(zoom, 0.8f), 1.4f)

    private val grid = Paint().apply { color = 0xFFE2E2E2.toInt(); strokeWidth = 1f }
    private val fill = Paint()
    private val line = Paint().apply { style = Paint.Style.STROKE }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val headPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF555555.toInt(); textAlign = Paint.Align.CENTER }
    private val selPaint = Paint().apply { style = Paint.Style.STROKE; color = 0xFF1E7145.toInt(); strokeWidth = 2.2f * resources.displayMetrics.density }
    private val dash = DashPathEffect(floatArrayOf(4f, 3f), 0f)
    private val dot = DashPathEffect(floatArrayOf(1.5f, 2f), 0f)
    private val faces = HashMap<String, Typeface>()
    private val layouts = LruCache<String, StaticLayout>(300)
    private val scroller = OverScroller(context)

    fun setSheet(data: SheetData, styleList: List<CellStyle>) {
        sheet = data; styles = styleList
        nRows = max(data.maxRow + 1 + 30, max(data.freezeRows + 1, 60)).coerceAtMost(1_048_576)
        nCols = max(data.maxCol + 1 + 6, max(data.freezeCols + 1, 15)).coerceAtMost(16_384)
        colX = FloatArray(nCols + 1); for (c in 0 until nCols) colX[c + 1] = colX[c] + data.colWidth(c)
        rowY = FloatArray(nRows + 1); for (r in 0 until nRows) rowY[r + 1] = rowY[r] + data.rowHeight(r)
        headPaint.textSize = 11f * density
        headerWBase = max(32f, (headPaint.measureText((nRows).toString()) / density) + 14f)
        scrollPX = 0f; scrollPY = 0f; selRow = 0; selCol = 0
        layouts.evictAll()
        scroller.forceFinished(true)
        invalidate()
        onSelect?.invoke(selRow, selCol)
    }

    // ── geometry ────────────────────────────────────────────────────────────

    private val fr get() = sheet?.freezeRows?.coerceIn(0, nRows) ?: 0
    private val fc get() = sheet?.freezeCols?.coerceIn(0, nCols) ?: 0
    private val frozenW get() = colX[fc] * s
    private val frozenH get() = rowY[fr] * s

    private fun maxScrollX() = max(0f, (colX[nCols] - colX[fc]) * s - (width - headerW - frozenW))
    private fun maxScrollY() = max(0f, (rowY[nRows] - rowY[fr]) * s - (height - headerH - frozenH))

    private fun clampScroll() {
        scrollPX = scrollPX.coerceIn(0f, maxScrollX())
        scrollPY = scrollPY.coerceIn(0f, maxScrollY())
    }

    /** Screen x of column [c]'s left edge. */
    private fun xOf(c: Int): Float = if (c < fc) headerW + colX[c] * s else headerW + frozenW + (colX[c] - colX[fc]) * s - scrollPX
    private fun yOf(r: Int): Float = if (r < fr) headerH + rowY[r] * s else headerH + frozenH + (rowY[r] - rowY[fr]) * s - scrollPY

    /** Index i with arr[i] <= v < arr[i+1]. */
    private fun find(arr: FloatArray, n: Int, v: Float): Int {
        var lo = 0; var hi = n - 1
        while (lo < hi) { val m = (lo + hi + 1) ushr 1; if (arr[m] <= v) lo = m else hi = m - 1 }
        return lo.coerceIn(0, max(0, n - 1))
    }

    private fun colAt(x: Float): Int {
        val bx = if (x < headerW + frozenW && fc > 0) (x - headerW) / s else colX[fc] + (x - headerW - frozenW + scrollPX) / s
        return find(colX, nCols, bx)
    }

    private fun rowAt(y: Float): Int {
        val by = if (y < headerH + frozenH && fr > 0) (y - headerH) / s else rowY[fr] + (y - headerH - frozenH + scrollPY) / s
        return find(rowY, nRows, by)
    }

    private fun mergeAt(r: Int, c: Int): Merge? = sheet?.merges?.firstOrNull { r in it.r1..it.r2 && c in it.c1..it.c2 }

    // ── drawing ─────────────────────────────────────────────────────────────

    override fun onDraw(canvas: Canvas) {
        val sh = sheet ?: return
        canvas.drawColor(Color.WHITE)
        val hw = headerW; val hh = headerH
        val fx = hw + frozenW; val fy = hh + frozenH
        val bodyC0 = colAt(fx + 0.5f).coerceAtLeast(fc); val bodyC1 = colAt(width.toFloat() - 0.5f)
        val bodyR0 = rowAt(fy + 0.5f).coerceAtLeast(fr); val bodyR1 = rowAt(height.toFloat() - 0.5f)
        // body, then frozen strips on top
        area(canvas, sh, fx, fy, width.toFloat(), height.toFloat(), bodyR0, bodyR1, bodyC0, bodyC1)
        if (fr > 0) area(canvas, sh, fx, hh, width.toFloat(), fy, 0, fr - 1, bodyC0, bodyC1)
        if (fc > 0) area(canvas, sh, hw, fy, fx, height.toFloat(), bodyR0, bodyR1, 0, fc - 1)
        if (fr > 0 && fc > 0) area(canvas, sh, hw, hh, fx, fy, 0, fr - 1, 0, fc - 1)
        headers(canvas, bodyR0, bodyR1, bodyC0, bodyC1)
        // frozen dividers
        fill.color = 0xFFB4B4B4.toInt()
        if (fr > 0) canvas.drawRect(hw, fy - density / 2, width.toFloat(), fy + density / 2, fill)
        if (fc > 0) canvas.drawRect(fx - density / 2, hh, fx + density / 2, height.toFloat(), fill)
    }

    private fun area(cv: Canvas, sh: SheetData, l: Float, t: Float, r: Float, b: Float, r0: Int, r1: Int, c0: Int, c1: Int) {
        if (r1 < r0 || c1 < c0 || r <= l || b <= t) return
        cv.save()
        cv.clipRect(l, t, r, b)
        // grid lines
        if (sh.gridLines) {
            for (c in c0..c1 + 1) { if (c <= nCols) { val x = xOf(c); cv.drawLine(x, t, x, b, grid) } }
            for (row in r0..r1 + 1) { if (row <= nRows) { val y = yOf(row); cv.drawLine(l, y, r, y, grid) } }
        }
        // merged areas touching this view
        val merges = sh.merges.filter { it.r2 >= r0 && it.r1 <= r1 && it.c2 >= c0 && it.c1 <= c1 }
        for (m in merges) {
            val cell = sh.cell(m.r1, m.c1)
            val st = styles.getOrNull(cell?.style ?: 0) ?: CellStyle()
            val rect = RectF(xOf(m.c1), yOf(m.r1), xOf(m.c2 + 1), yOf(m.r2 + 1))
            fill.color = if (st.fill != 0) st.fill else Color.WHITE
            cv.drawRect(rect.left + 0.5f, rect.top + 0.5f, rect.right - 0.5f, rect.bottom - 0.5f, fill)
            if (cell != null && cell.text.isNotEmpty()) drawText(cv, cell, st, rect, rect.right, true)
            borders(cv, st, rect)
        }
        // cells
        for (row in r0..r1) {
            if (rowY[row + 1] <= rowY[row]) continue
            val data = sh.row(row) ?: continue
            val cells = data.cells
            var i = data.indexFrom(c0)
            // a long text in a cell just left of the view may run into it
            if (i > 0) { val p = cells[i - 1]; if (p.text.isNotEmpty() && p.col >= c0 - 8) i-- }
            while (i < cells.size && cells[i].col <= c1) {
                val cell = cells[i]
                i++
                if (merges.isNotEmpty() && merges.any { row in it.r1..it.r2 && cell.col in it.c1..it.c2 }) continue
                if (colX[cell.col + 1] <= colX[cell.col]) continue
                val st = styles.getOrNull(cell.style) ?: CellStyle()
                val rect = RectF(xOf(cell.col), yOf(row), xOf(cell.col + 1), yOf(row + 1))
                if (st.fill != 0) { fill.color = st.fill; cv.drawRect(rect, fill) }
                if (cell.text.isNotEmpty()) {
                    // overflow to the right until the next filled cell
                    var limit = rect.right
                    if (!st.wrap && cell.type == CellStyle.T_TEXT && align(cell, st) == 1) {
                        val next = cells.drop(i).firstOrNull { it.text.isNotEmpty() || (styles.getOrNull(it.style)?.fill ?: 0) != 0 }
                        limit = if (next != null) xOf(next.col) else r
                    }
                    drawText(cv, cell, st, rect, limit, false)
                }
                borders(cv, st, rect)
            }
        }
        // selection
        if (selRow in r0..r1 || mergeAt(selRow, selCol)?.let { it.r2 >= r0 && it.r1 <= r1 } == true) {
            val m = mergeAt(selRow, selCol)
            val rect = if (m != null) RectF(xOf(m.c1), yOf(m.r1), xOf(m.c2 + 1), yOf(m.r2 + 1))
                else RectF(xOf(selCol), yOf(selRow), xOf(selCol + 1), yOf(selRow + 1))
            if ((m?.c1 ?: selCol) <= c1 && (m?.c2 ?: selCol) >= c0) cv.drawRect(rect, selPaint)
        }
        cv.restore()
    }

    /** 1 left, 2 centre, 3 right. */
    private fun align(cell: Cell, st: CellStyle): Int = when (st.hAlign) {
        1, 4, 5 -> 1; 2, 6 -> 2; 3 -> 3
        else -> when (cell.type) { CellStyle.T_NUMBER -> 3; CellStyle.T_OTHER -> 2; else -> 1 }
    }

    private fun face(st: CellStyle): Typeface {
        val key = "${st.font}|${st.bold}|${st.italic}"
        return faces.getOrPut(key) {
            val n = st.font?.lowercase() ?: ""
            val fam = when {
                n.contains("courier") || n.contains("consolas") || n.contains("mono") -> "monospace"
                n.contains("times") || n.contains("cambria") || n.contains("georgia") || n.contains("garamond") || n.contains("serif") && !n.contains("sans") -> "serif"
                else -> "sans-serif"
            }
            val style = when { st.bold && st.italic -> Typeface.BOLD_ITALIC; st.bold -> Typeface.BOLD; st.italic -> Typeface.ITALIC; else -> Typeface.NORMAL }
            Typeface.create(fam, style)
        }
    }

    private fun drawText(cv: Canvas, cell: Cell, st: CellStyle, rect: RectF, limit: Float, merged: Boolean) {
        text.color = st.color or 0xFF000000.toInt()
        text.textSize = st.size * 4f / 3f * s
        text.typeface = face(st)
        text.isUnderlineText = st.underline
        text.isStrikeThruText = st.strike
        val pad = 3f * s
        val indent = st.indent * 9f * s
        val w = rect.width() - 2 * pad - indent
        if (w <= 1f || rect.height() < 2f) return
        val a = align(cell, st)
        if (st.wrap || cell.text.indexOf('\n') >= 0) {
            val key = "${cell.text.hashCode()}|${w.toInt()}|${text.textSize}|${st.hashCode()}"
            val lay = layouts.get(key) ?: StaticLayout.Builder.obtain(cell.text, 0, cell.text.length, text, w.toInt())
                .setAlignment(when (a) { 2 -> Layout.Alignment.ALIGN_CENTER; 3 -> Layout.Alignment.ALIGN_OPPOSITE; else -> Layout.Alignment.ALIGN_NORMAL })
                .setIncludePad(false).build().also { layouts.put(key, it) }
            val y = when (st.vAlign) { 0 -> rect.top + pad; 1 -> rect.centerY() - lay.height / 2f; else -> rect.bottom - pad - lay.height }
            cv.save()
            cv.clipRect(rect)
            cv.translate(rect.left + pad + indent, max(rect.top + pad, y).let { if (st.vAlign == 2 && lay.height > rect.height()) rect.top + pad else it })
            lay.draw(cv)
            cv.restore()
            return
        }
        var str = cell.text
        var tw = text.measureText(str)
        if (cell.type == CellStyle.T_NUMBER && tw > w && !merged) {
            // like Excel: a number that doesn't fit becomes ###
            val hw = text.measureText("#")
            str = "#".repeat(max(1, (w / hw).toInt())); tw = text.measureText(str)
        }
        val fm = text.fontMetrics
        val y = when (st.vAlign) {
            0 -> rect.top + pad - fm.ascent
            1 -> rect.centerY() - (fm.ascent + fm.descent) / 2
            else -> rect.bottom - pad - fm.descent
        }
        val x = when (a) {
            2 -> rect.centerX() - tw / 2
            3 -> rect.right - pad - tw - indent
            else -> rect.left + pad + indent
        }
        cv.save()
        val right = if (a == 1) max(rect.right, limit) else rect.right
        cv.clipRect(if (a == 2 && tw > rect.width()) rect.left - tw else rect.left, rect.top, right, rect.bottom)
        cv.drawText(str, x, y, text)
        cv.restore()
    }

    private fun borders(cv: Canvas, st: CellStyle, rect: RectF) {
        if (!st.hasBorder) return
        side(cv, st.bTop, rect.left, rect.top, rect.right, rect.top)
        side(cv, st.bBottom, rect.left, rect.bottom, rect.right, rect.bottom)
        side(cv, st.bLeft, rect.left, rect.top, rect.left, rect.bottom)
        side(cv, st.bRight, rect.right, rect.top, rect.right, rect.bottom)
    }

    private fun side(cv: Canvas, b: Int, x1: Float, y1: Float, x2: Float, y2: Float) {
        if (b == 0) return
        val weight = b ushr 24
        line.color = 0xFF000000.toInt() or (b and 0xFFFFFF)
        line.pathEffect = when (weight) { 4 -> dash; 5 -> dot; else -> null }
        line.strokeWidth = density * when (weight) { 2 -> 1.6f; 3 -> 2.4f; else -> 0.9f }
        if (weight == 6) {
            val o = density
            val vert = x1 == x2
            cv.drawLine(x1 - if (vert) o else 0f, y1 - if (vert) 0f else o, x2 - if (vert) o else 0f, y2 - if (vert) 0f else o, line)
            cv.drawLine(x1 + if (vert) o else 0f, y1 + if (vert) 0f else o, x2 + if (vert) o else 0f, y2 + if (vert) 0f else o, line)
        } else cv.drawLine(x1, y1, x2, y2, line)
    }

    private fun headers(cv: Canvas, r0: Int, r1: Int, c0: Int, c1: Int) {
        val hw = headerW; val hh = headerH
        headPaint.textSize = 11f * density * min(max(zoom, 0.8f), 1.4f)
        fill.color = 0xFFF3F3F3.toInt()
        cv.drawRect(0f, 0f, width.toFloat(), hh, fill)
        cv.drawRect(0f, 0f, hw, height.toFloat(), fill)
        val fx = hw + frozenW; val fy = hh + frozenH
        val sel = mergeAt(selRow, selCol)
        val sr0 = sel?.r1 ?: selRow; val sr1 = sel?.r2 ?: selRow
        val sc0 = sel?.c1 ?: selCol; val sc1 = sel?.c2 ?: selCol
        fun colHead(c: Int, clipL: Float) {
            val x1 = xOf(c); val x2 = xOf(c + 1)
            if (x2 <= clipL || x2 - x1 < 1f) return
            if (c in sc0..sc1) { fill.color = 0xFFD3E9DA.toInt(); cv.drawRect(max(x1, clipL), 0f, x2, hh, fill) }
            cv.drawLine(x2, 0f, x2, hh, grid)
            headPaint.color = if (c in sc0..sc1) 0xFF1E7145.toInt() else 0xFF555555.toInt()
            if (x2 - x1 > headPaint.textSize) cv.drawText(colName(c), (x1 + x2) / 2, hh / 2 - (headPaint.ascent() + headPaint.descent()) / 2, headPaint)
        }
        fun rowHead(r: Int, clipT: Float) {
            val y1 = yOf(r); val y2 = yOf(r + 1)
            if (y2 <= clipT || y2 - y1 < 1f) return
            if (r in sr0..sr1) { fill.color = 0xFFD3E9DA.toInt(); cv.drawRect(0f, max(y1, clipT), hw, y2, fill) }
            cv.drawLine(0f, y2, hw, y2, grid)
            headPaint.color = if (r in sr0..sr1) 0xFF1E7145.toInt() else 0xFF555555.toInt()
            if (y2 - y1 > headPaint.textSize * 0.9f) cv.drawText((r + 1).toString(), hw / 2, (y1 + y2) / 2 - (headPaint.ascent() + headPaint.descent()) / 2, headPaint)
        }
        cv.save(); cv.clipRect(fx, 0f, width.toFloat(), hh); for (c in c0..c1) colHead(c, fx); cv.restore()
        if (fc > 0) { cv.save(); cv.clipRect(hw, 0f, fx, hh); for (c in 0 until fc) colHead(c, hw); cv.restore() }
        cv.save(); cv.clipRect(0f, fy, hw, height.toFloat()); for (r in r0..r1) rowHead(r, fy); cv.restore()
        if (fr > 0) { cv.save(); cv.clipRect(0f, hh, hw, fy); for (r in 0 until fr) rowHead(r, hh); cv.restore() }
        fill.color = 0xFFDADADA.toInt()
        cv.drawRect(0f, hh - density / 2, width.toFloat(), hh + density / 2, fill)
        cv.drawRect(hw - density / 2, 0f, hw + density / 2, height.toFloat(), fill)
        fill.color = 0xFFE8E8E8.toInt(); cv.drawRect(0f, 0f, hw - density / 2, hh - density / 2, fill)
    }

    // ── touch ───────────────────────────────────────────────────────────────

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean { scroller.forceFinished(true); return true }
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            scrollPX += dx; scrollPY += dy; clampScroll(); invalidate(); return true
        }
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            scroller.fling(scrollPX.toInt(), scrollPY.toInt(), -vx.toInt(), -vy.toInt(), 0, maxScrollX().toInt(), 0, maxScrollY().toInt())
            postInvalidateOnAnimation(); return true
        }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (e.x < headerW || e.y < headerH) return false
            select(rowAt(e.y), colAt(e.x), false); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomTo(if (zoom < 1.4f) 2f else 1f, e.x, e.y); return true
        }
        override fun onLongPress(e: MotionEvent) {
            if (e.x < headerW || e.y < headerH) return
            select(rowAt(e.y), colAt(e.x), false)
            onLongPress?.invoke(selRow, selCol)
        }
    })

    private val scale = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean { zoomTo(zoom * d.scaleFactor, d.focusX, d.focusY); return true }
    })

    private fun zoomTo(z: Float, fx: Float, fy: Float) {
        val nz = z.coerceIn(0.3f, 4f)
        if (nz == zoom) return
        val px = fx - headerW - frozenW; val py = fy - headerH - frozenH
        val k = nz / zoom
        zoom = nz
        scrollPX = (scrollPX + px) * k - px
        scrollPY = (scrollPY + py) * k - py
        clampScroll(); layouts.evictAll(); invalidate()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scale.onTouchEvent(event)
        if (!scale.isInProgress) gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            scrollPX = scroller.currX.toFloat(); scrollPY = scroller.currY.toFloat()
            clampScroll(); postInvalidateOnAnimation()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { clampScroll() }

    /** Selects a cell; scrolls it into view when [reveal] is true. */
    fun select(r: Int, c: Int, reveal: Boolean) {
        if (nRows == 0) return
        val m = mergeAt(r, c)
        selRow = (m?.r1 ?: r).coerceIn(0, nRows - 1); selCol = (m?.c1 ?: c).coerceIn(0, nCols - 1)
        if (reveal) {
            if (selCol >= fc) {
                val x = (colX[selCol] - colX[fc]) * s; val w = (colX[selCol + 1] - colX[selCol]) * s
                val view = width - headerW - frozenW
                if (x < scrollPX) scrollPX = x else if (x + w > scrollPX + view) scrollPX = x + w - view + 8 * density
            }
            if (selRow >= fr) {
                val y = (rowY[selRow] - rowY[fr]) * s; val h = (rowY[selRow + 1] - rowY[selRow]) * s
                val view = height - headerH - frozenH
                if (y < scrollPY) scrollPY = y - 8 * density else if (y + h > scrollPY + view) scrollPY = y + h - view + 8 * density
            }
            clampScroll()
        }
        invalidate()
        onSelect?.invoke(selRow, selCol)
    }
}
