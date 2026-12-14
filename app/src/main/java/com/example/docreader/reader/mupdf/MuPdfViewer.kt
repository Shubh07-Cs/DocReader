package com.example.docreader.reader.mupdf

import android.content.Context
import android.graphics.Color
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.PagerSnapHelper
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.roundToInt

/** Scrollable (or swipeable), zoomable list of PDF pages with text selection and links. */
class MuPdfViewer(context: Context) : FrameLayout(context), ZoomLayout.Host {

    private val rv = RecyclerView(context)
    private val zoom = ZoomLayout(context, rv)
    private val lm = LinearLayoutManager(context)
    private val snap = PagerSnapHelper()
    private val scroller = FastScroller(context)
    private val density = context.resources.displayMetrics.density

    private var doc: MuPdfDocument? = null
    private var renderer: PageRenderer? = null
    private var night = false      // dark area around the pages (old behaviour)
    private var darkPages = false  // "Dark pages" option
    private var pagerMode = false
    private var highlights: Map<Int, List<RectF>> = emptyMap()
    private var current: Pair<Int, RectF>? = null
    private var startPage = 0
    private var lastReported = -1

    // Text selection (one page at a time).
    private var selPage = -1
    private var selText: PageText? = null
    private var selS = -1
    private var selE = -1
    private var anchorS = -1
    private var anchorE = -1
    private var barShown = false

    var onPageChanged: ((Int) -> Unit)? = null

    /** Called with the selected text when a selection is ready, or null when it is gone/changing. */
    var onSelectionChanged: ((String?) -> Unit)? = null

    /** Called when a link to a web or mail address is tapped. */
    var onOpenLink: ((String) -> Unit)? = null

    /** A tap that is not on a link: page index (or -1) and position in PDF points. */
    var onBackgroundTap: ((page: Int, xPts: Float, yPts: Float) -> Unit)? = null

    val currentPage: Int
        get() {
            val count = doc?.pageCount ?: return 0
            val first = lm.findFirstVisibleItemPosition()
            if (first < 0) return 0
            val v = lm.findViewByPosition(first)
            val next = if (pagerMode) {
                v != null && v.right < width * 0.5f
            } else {
                v != null && v.bottom < (height / zoom.scale) * 0.4f
            }
            return if (next && first + 1 < count) first + 1 else first
        }

    init {
        setBackgroundColor(BG_LIGHT)
        rv.layoutManager = lm
        rv.clipToPadding = false
        rv.itemAnimator = null
        rv.setItemViewCacheSize(2)
        rv.overScrollMode = View.OVER_SCROLL_NEVER
        val gap = (6 * density).toInt()
        rv.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                if (pagerMode) outRect.set(0, 0, 0, 0) else outRect.set(0, 0, 0, gap)
            }
        })
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                reportPage()
                if (dy != 0) scroller.onScrolled()
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) refreshPatches()
            }
        })
        zoom.addView(rv, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(zoom, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        zoom.onZoomSettled = { refreshPatches() }
        zoom.host = this

        addView(scroller, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        scroller.pageCountProvider = { doc?.pageCount ?: 0 }
        scroller.progressProvider = {
            val range = rv.computeVerticalScrollRange() - rv.computeVerticalScrollExtent()
            if (range <= 0) 0f else rv.computeVerticalScrollOffset().toFloat() / range
        }
        scroller.onDragToPage = { page -> goToPage(page) }
    }

    fun setDocument(doc: MuPdfDocument, renderer: PageRenderer, startPage: Int) {
        this.doc = doc
        this.renderer = renderer
        renderer.night = darkPages
        this.startPage = startPage.coerceIn(0, (doc.pageCount - 1).coerceAtLeast(0))
        if (width > 0) install()
    }

    private fun install() {
        rv.adapter = PageAdapter()
        val target = startPage
        rv.post {
            goToPage(target)
            reportPage(force = true)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || doc == null) return
        if (rv.adapter == null) {
            install()
        } else if (w != oldw || (pagerMode && h != oldh)) {
            val page = currentPage
            rv.adapter?.notifyDataSetChanged()
            rv.post { goToPage(page) }
        }
    }

    // ── Modes and navigation ─────────────────────────────────────────────────

    /** true = swipe one page at a time, false = continuous scrolling. */
    fun setPagerMode(enabled: Boolean) {
        if (enabled == pagerMode) return
        val page = if (doc != null && rv.adapter != null) currentPage else startPage
        pagerMode = enabled
        clearSelection()
        zoom.resetZoom()
        zoom.panVertical = !enabled
        lm.orientation = if (enabled) RecyclerView.HORIZONTAL else RecyclerView.VERTICAL
        snap.attachToRecyclerView(if (enabled) rv else null)
        scroller.enabledForMode = !enabled
        rv.invalidateItemDecorations()
        if (doc != null && rv.adapter != null) {
            rv.adapter?.notifyDataSetChanged()
            rv.post {
                goToPage(page)
                reportPage(force = true)
            }
        } else {
            startPage = page
        }
    }

    fun isPagerMode(): Boolean = pagerMode

    fun goToPage(page: Int) {
        val count = doc?.pageCount ?: return
        lm.scrollToPositionWithOffset(page.coerceIn(0, count - 1), 0)
    }

    /** Scrolls so that [yInPage] (a pixel offset inside the page) is near the top of the screen. */
    fun goToPageOffset(page: Int, yInPage: Int) {
        val count = doc?.pageCount ?: return
        if (pagerMode) {
            goToPage(page)
            return
        }
        val offset = -(yInPage - (120 * density).toInt())
        lm.scrollToPositionWithOffset(page.coerceIn(0, count - 1), offset.coerceAtMost(0))
    }

    /** Converts a y position in PDF points to pixels at the current page width. */
    fun pointsToPx(page: Int, points: Float): Int {
        val d = doc ?: return 0
        return (points * width / d.pageSize(page)[0]).roundToInt()
    }

    /** Dark mode: only the area around the pages goes dark; pages stay exactly as in the PDF. */
    fun setNight(enabled: Boolean) {
        night = enabled
        updateBackground()
    }

    /** "Dark pages": the pages themselves go dark, photos keep their colours. */
    fun setDarkPages(enabled: Boolean) {
        if (darkPages == enabled) return
        darkPages = enabled
        renderer?.night = enabled
        updateBackground()
        forEachPageView { it.night = enabled }
    }

    fun isDarkPages(): Boolean = darkPages

    private fun updateBackground() {
        setBackgroundColor(if (night || darkPages) BG_DARK else BG_LIGHT)
    }

    /** Reloads the text of a page (after OCR). */
    fun reloadPageText(page: Int) {
        pageViewFor(page)?.reloadInfo()
    }

    // ── Search highlights ────────────────────────────────────────────────────

    fun setHighlights(map: Map<Int, List<RectF>>, currentMatch: Pair<Int, RectF>?) {
        highlights = map
        current = currentMatch
        forEachPageView { applyHighlights(it) }
    }

    private fun applyHighlights(v: PdfPageView) {
        val p = v.pageIndex
        val cur = current?.takeIf { it.first == p }?.second
        v.setHighlights(highlights[p], cur)
    }

    // ── Text selection ───────────────────────────────────────────────────────

    fun hasSelection(): Boolean = selPage >= 0 && selS >= 0

    fun selectedText(): String? {
        val t = selText ?: return null
        if (selS < 0 || selE < selS) return null
        return t.extract(selS, selE).ifBlank { null }
    }

    fun clearSelection() {
        if (selPage < 0) return
        val old = selPage
        selPage = -1
        selText = null
        selS = -1
        selE = -1
        forEachPageView { if (it.pageIndex == old) it.setSelection(null, null, null) }
        barShown = false
        onSelectionChanged?.invoke(null)
    }

    private fun pageViewFor(page: Int): PdfPageView? {
        for (i in 0 until rv.childCount) {
            val v = rv.getChildAt(i) as? PdfPageView ?: continue
            if (v.pageIndex == page) return v
        }
        return null
    }

    private fun pageViewAt(cx: Float, cy: Float): PdfPageView? =
        rv.findChildViewUnder(cx, cy) as? PdfPageView

    private fun applySelection(v: PdfPageView) {
        val t = selText
        if (v.pageIndex != selPage || t == null || selS < 0) {
            v.setSelection(null, null, null)
            return
        }
        val rects = t.selectionRects(selS, selE)
        val first = t.rect(selS)
        val last = t.rect(selE)
        v.setSelection(rects, PointF(first.left, first.bottom), PointF(last.right, last.bottom))
    }

    private fun refreshSelection() {
        pageViewFor(selPage)?.let { applySelection(it) }
    }

    private fun hideBarWhileChanging() {
        if (barShown) {
            barShown = false
            onSelectionChanged?.invoke(null)
        }
    }

    /** Character under a position in the page list, on the selected page (clamped to the page). */
    private fun charAt(cx: Float, cy: Float): Int {
        val pv = pageViewFor(selPage) ?: return -1
        val t = selText ?: return -1
        val p = pv.toPts(cx - pv.left, cy - pv.top)
        return t.nearest(p.x, p.y, Float.MAX_VALUE)
    }

    override fun onLongPress(cx: Float, cy: Float): Boolean {
        val pv = pageViewAt(cx, cy) ?: return false
        val text = pv.info?.text ?: return false
        if (text.count == 0) return false
        val p = pv.toPts(cx - pv.left, cy - pv.top)
        val idx = text.nearest(p.x, p.y, 30f)
        if (idx < 0) return false
        clearSelection()
        val (ws, we) = text.wordRange(idx)
        selPage = pv.pageIndex
        selText = text
        anchorS = ws
        anchorE = we
        selS = ws
        selE = we
        applySelection(pv)
        return true
    }

    override fun onSelectionDrag(cx: Float, cy: Float) {
        val t = selText ?: return
        val idx = charAt(cx, cy)
        if (idx < 0) return
        hideBarWhileChanging()
        if (idx >= anchorE) {
            selS = anchorS
            selE = t.wordRange(idx).second
        } else if (idx <= anchorS) {
            selS = t.wordRange(idx).first
            selE = anchorE
        } else {
            selS = anchorS
            selE = anchorE
        }
        refreshSelection()
    }

    override fun hitHandle(cx: Float, cy: Float): Int {
        val t = selText ?: return 0
        if (selPage < 0 || selS < 0) return 0
        val pv = pageViewFor(selPage) ?: return 0
        val first = t.rect(selS)
        val last = t.rect(selE)
        val a = pv.toView(first.left, first.bottom)
        val b = pv.toView(last.right, last.bottom)
        val reach = 30f * density / zoomScale()
        val handleDrop = 14f * density
        val da = dist(cx, cy, pv.left + a.x, pv.top + a.y + handleDrop)
        val db = dist(cx, cy, pv.left + b.x, pv.top + b.y + handleDrop)
        return when {
            da <= reach && da <= db -> 1
            db <= reach -> 2
            else -> 0
        }
    }

    private fun zoomScale(): Float = zoom.scale

    private fun dist(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x1 - x2
        val dy = y1 - y2
        return Math.sqrt((dx * dx + dy * dy).toDouble()).toFloat()
    }

    override fun onHandleDrag(which: Int, cx: Float, cy: Float) {
        val idx = charAt(cx, cy)
        if (idx < 0) return
        hideBarWhileChanging()
        if (which == 1) selS = minOf(idx, selE) else selE = maxOf(idx, selS)
        refreshSelection()
    }

    override fun onGestureEnd() {
        val text = selectedText()
        if (text != null) {
            barShown = true
            onSelectionChanged?.invoke(text)
        }
    }

    override fun onTap(cx: Float, cy: Float) {
        if (hasSelection()) {
            clearSelection()
            return
        }
        val pv = pageViewAt(cx, cy)
        if (pv == null) {
            onBackgroundTap?.invoke(-1, 0f, 0f)
            return
        }
        val p = pv.toPts(cx - pv.left, cy - pv.top)
        val link = pv.linkAt(p.x, p.y)
        if (link == null) {
            onBackgroundTap?.invoke(pv.pageIndex, p.x, p.y)
            return
        }
        val uri = link.uri
        if (uri != null) onOpenLink?.invoke(uri) else if (link.page >= 0) goToPage(link.page)
    }

    override fun onEdgeSwipe(direction: Int) {
        val count = doc?.pageCount ?: return
        val target = (currentPage + direction).coerceIn(0, count - 1)
        if (target == currentPage) return
        clearSelection()
        zoom.resetZoom()
        rv.post { rv.smoothScrollToPosition(target) }
    }

    /** Selected text's page and line rectangles (PDF points), for highlighting. */
    fun selectionForMarkup(): Pair<Int, List<RectF>>? {
        val t = selText ?: return null
        if (selPage < 0 || selS < 0 || selE < selS) return null
        return selPage to t.selectionRects(selS, selE)
    }

    /** Top-left of the selection in PDF points (where a note icon goes). */
    fun selectionStart(): Pair<Int, PointF>? {
        val t = selText ?: return null
        if (selPage < 0 || selS < 0) return null
        val r = t.rect(selS)
        return selPage to PointF(r.left, (r.top - 22f).coerceAtLeast(0f))
    }

    /** Draws a page again (after its annotations changed). */
    fun redrawPage(page: Int) {
        renderer?.invalidate(page)
        pageViewFor(page)?.redraw()
    }

    // ── Internals ────────────────────────────────────────────────────────────

    private fun forEachPageView(block: (PdfPageView) -> Unit) {
        for (i in 0 until rv.childCount) (rv.getChildAt(i) as? PdfPageView)?.let(block)
    }

    private fun reportPage(force: Boolean = false) {
        val p = currentPage
        if (force || p != lastReported) {
            lastReported = p
            onPageChanged?.invoke(p)
        }
    }

    private fun refreshPatches() {
        val s = zoom.scale
        val vp = zoom.viewportInContent()
        forEachPageView { v ->
            if (s <= 1.05f) {
                v.updatePatch(1f, null)
            } else {
                v.updatePatch(s, RectF(vp.left - v.left, vp.top - v.top, vp.right - v.left, vp.bottom - v.top))
            }
        }
    }

    fun release() {
        snap.attachToRecyclerView(null)
        rv.adapter = null
        doc = null
        renderer = null
    }

    private inner class PageAdapter : RecyclerView.Adapter<PageAdapter.Holder>() {
        inner class Holder(val page: PdfPageView) : RecyclerView.ViewHolder(page)

        override fun getItemCount(): Int = doc?.pageCount ?: 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = PdfPageView(parent.context, renderer!!, doc!!)
            view.layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val d = doc ?: return
            val size = d.pageSize(position)
            val h = if (pagerMode) height else (width * size[1] / size[0]).roundToInt()
            val lp = holder.page.layoutParams
            lp.height = h.coerceAtLeast(1)
            holder.page.night = darkPages
            holder.page.bind(position)
            applyHighlights(holder.page)
            applySelection(holder.page)
            if (zoom.scale > 1.05f) holder.page.post { refreshPatches() }
        }

        override fun onViewRecycled(holder: Holder) {
            holder.page.release()
        }
    }

    companion object {
        private val BG_LIGHT = Color.rgb(0xCF, 0xD2, 0xD6)
        private val BG_DARK = Color.rgb(0x12, 0x12, 0x12)
    }
}
