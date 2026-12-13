package com.example.docreader.reader.mupdf

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.roundToInt

/** Scrollable, zoomable list of PDF pages. */
class MuPdfViewer(context: Context) : FrameLayout(context) {

    private val rv = RecyclerView(context)
    private val zoom = ZoomLayout(context, rv)
    private val lm = LinearLayoutManager(context)
    private val density = context.resources.displayMetrics.density

    private var doc: MuPdfDocument? = null
    private var renderer: PageRenderer? = null
    private var night = false
    private var highlights: Map<Int, List<RectF>> = emptyMap()
    private var current: Pair<Int, RectF>? = null
    private var startPage = 0
    private var lastReported = -1

    var onPageChanged: ((Int) -> Unit)? = null

    val currentPage: Int
        get() {
            val first = lm.findFirstVisibleItemPosition()
            if (first < 0) return 0
            val v = lm.findViewByPosition(first)
            val visibleHeight = height / zoom.scale
            val count = doc?.pageCount ?: return 0
            return if (v != null && v.bottom < visibleHeight * 0.4f && first + 1 < count) first + 1 else first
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
                outRect.set(0, 0, 0, gap)
            }
        })
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                reportPage()
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) refreshPatches()
            }
        })
        zoom.addView(rv, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        addView(zoom, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        zoom.onZoomSettled = { refreshPatches() }
    }

    fun setDocument(doc: MuPdfDocument, renderer: PageRenderer, startPage: Int) {
        this.doc = doc
        this.renderer = renderer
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
        } else if (w != oldw) {
            val page = currentPage
            rv.adapter?.notifyDataSetChanged()
            rv.post { goToPage(page) }
        }
    }

    fun goToPage(page: Int) {
        val count = doc?.pageCount ?: return
        lm.scrollToPositionWithOffset(page.coerceIn(0, count - 1), 0)
    }

    /** Scrolls so that [yInPage] (a pixel offset inside the page) is near the top of the screen. */
    fun goToPageOffset(page: Int, yInPage: Int) {
        val count = doc?.pageCount ?: return
        val offset = -(yInPage - (120 * density).toInt())
        lm.scrollToPositionWithOffset(page.coerceIn(0, count - 1), offset.coerceAtMost(0))
    }

    /** Converts a y position in PDF points to pixels at the current page width. */
    fun pointsToPx(page: Int, points: Float): Int {
        val d = doc ?: return 0
        return (points * width / d.pageSize(page)[0]).roundToInt()
    }

    fun setNight(enabled: Boolean) {
        night = enabled
        setBackgroundColor(if (enabled) BG_DARK else BG_LIGHT)
        forEachPageView { it.night = enabled }
    }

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
            val h = (width * size[1] / size[0]).roundToInt().coerceAtLeast(1)
            val lp = holder.page.layoutParams
            if (lp.height != h) lp.height = h
            holder.page.night = night
            holder.page.bind(position)
            applyHighlights(holder.page)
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
