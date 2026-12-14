package com.example.docreader.reader.mupdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.RectF
import android.view.View
import kotlinx.coroutines.Job
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * One page. The page is fitted (and centred) inside this view. It shows a page-wide image and,
 * when zoomed in, a sharp image of just the visible part. It also draws search hits and the
 * text selection, and knows which links are on the page.
 */
class PdfPageView(
    context: Context,
    private val renderer: PageRenderer,
    private val doc: MuPdfDocument
) : View(context) {

    var pageIndex = -1
        private set

    // The page's own rectangle inside this view, in pixels.
    private var pageLeft = 0
    private var pageTop = 0
    private var pageW = 0
    private var pageH = 0
    private var ptsScale = 1f

    private var base: Bitmap? = null
    private var baseJob: Job? = null
    private var patch: Bitmap? = null
    private var patchJob: Job? = null
    private val patchRegion = RectF()

    var info: PageInfo? = null
        private set
    private var infoJob: Job? = null

    private val density = context.resources.displayMetrics.density
    private val dest = RectF()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint()
    private val hlPaint = Paint().apply { color = Color.argb(90, 255, 214, 0) }
    private val currentPaint = Paint().apply { color = Color.argb(130, 255, 112, 0) }
    private val selPaint = Paint().apply { color = Color.argb(90, 33, 150, 243) }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(33, 150, 243) }
    private val handleStem = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(33, 150, 243)
        strokeWidth = 2f * density
    }

    private var highlights: List<RectF> = emptyList()
    private var currentHighlight: RectF? = null
    private var selection: List<RectF> = emptyList()
    private var handleStart: PointF? = null
    private var handleEnd: PointF? = null

    var night = false
        set(value) {
            if (field == value) return
            field = value
            // The page images are drawn differently in dark mode, so draw them again.
            baseJob?.cancel(); baseJob = null
            patchJob?.cancel(); patchJob = null
            base = null
            patch = null
            invalidate()
            ensureBase()
        }

    fun bind(page: Int) {
        release()
        pageIndex = page
        invalidate()
    }

    fun release() {
        baseJob?.cancel(); baseJob = null
        patchJob?.cancel(); patchJob = null
        infoJob?.cancel(); infoJob = null
        base = null
        patch = null
        info = null
        pageIndex = -1
        highlights = emptyList()
        currentHighlight = null
        selection = emptyList()
        handleStart = null
        handleEnd = null
    }

    fun setHighlights(list: List<RectF>?, current: RectF?) {
        highlights = list ?: emptyList()
        currentHighlight = current
        invalidate()
    }

    fun setSelection(rects: List<RectF>?, start: PointF?, end: PointF?) {
        selection = rects ?: emptyList()
        handleStart = start
        handleEnd = end
        invalidate()
    }

    // ── Coordinates ──────────────────────────────────────────────────────────

    /** Converts a position inside this view (pixels) to PDF points. */
    fun toPts(x: Float, y: Float): PointF =
        PointF((x - pageLeft) / ptsScale, (y - pageTop) / ptsScale)

    /** Converts PDF points to a position inside this view (pixels). */
    fun toView(xPts: Float, yPts: Float): PointF =
        PointF(pageLeft + xPts * ptsScale, pageTop + yPts * ptsScale)

    fun linkAt(xPts: Float, yPts: Float): PageLink? {
        val list = info?.links ?: return null
        val slop = 3f
        for (link in list) {
            for (r in link.rects) {
                if (xPts >= r.left - slop && xPts <= r.right + slop &&
                    yPts >= r.top - slop && yPts <= r.bottom + slop
                ) return link
            }
        }
        return null
    }

    // ── Loading ──────────────────────────────────────────────────────────────

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        layoutPage()
        ensureBase()
        ensureInfo()
    }

    private fun layoutPage() {
        if (pageIndex < 0 || width <= 0 || height <= 0) return
        val size = doc.pageSize(pageIndex)
        val fit = min(width / size[0], height / size[1])
        val w = (size[0] * fit).roundToInt().coerceAtLeast(1)
        val h = (size[1] * fit).roundToInt().coerceAtLeast(1)
        if (w != pageW || h != pageH) {
            // Size changed: the old images no longer match.
            baseJob?.cancel(); baseJob = null
            base = null
            patchJob?.cancel(); patchJob = null
            patch = null
        }
        pageW = w
        pageH = h
        pageLeft = (width - w) / 2
        pageTop = (height - h) / 2
        ptsScale = w / size[0]
    }

    private fun ensureBase() {
        val page = pageIndex
        if (pageW <= 0 || pageH <= 0 || page < 0 || base != null || baseJob != null) return
        val hit = renderer.cached(page, pageW)
        if (hit != null) {
            base = hit
            invalidate()
            return
        }
        baseJob = renderer.requestFull(page, pageW, pageH) { bmp ->
            baseJob = null
            if (bmp != null && pageIndex == page) {
                base = bmp
                invalidate()
            }
        }
    }

    /** Draws the page again (after annotations changed). */
    fun redraw() {
        baseJob?.cancel(); baseJob = null
        patchJob?.cancel(); patchJob = null
        base = null
        patch = null
        invalidate()
        ensureBase()
    }

    /** Loads the page's text again (after OCR added text to it). */
    fun reloadInfo() {
        infoJob?.cancel(); infoJob = null
        info = null
        ensureInfo()
    }

    private fun ensureInfo() {
        val page = pageIndex
        if (page < 0 || info != null || infoJob != null) return
        infoJob = renderer.requestInfo(page) { result ->
            infoJob = null
            if (result != null && pageIndex == page) info = result
        }
    }

    /**
     * [visible] is the part of this view currently on screen, in this view's own coordinates.
     * Pass null (or zoom near 1) to drop the sharp patch.
     */
    fun updatePatch(zoom: Float, visible: RectF?) {
        val page = pageIndex
        if (page < 0 || pageW <= 0 || pageH <= 0 || zoom <= 1.05f || visible == null) {
            clearPatch()
            return
        }
        val r = RectF(visible)
        r.offset(-pageLeft.toFloat(), -pageTop.toFloat())
        r.inset(-r.width() * 0.1f, -r.height() * 0.1f)
        if (!r.intersect(0f, 0f, pageW.toFloat(), pageH.toFloat())) {
            clearPatch()
            return
        }
        var z = zoom
        val pixels = r.width() * z * r.height() * z
        if (pixels > MAX_PATCH_PIXELS) z *= sqrt(MAX_PATCH_PIXELS / pixels)

        val patchX = floor(r.left * z).toInt()
        val patchY = floor(r.top * z).toInt()
        val patchW = ceil(r.width() * z).toInt().coerceAtLeast(1)
        val patchH = ceil(r.height() * z).toInt().coerceAtLeast(1)
        val totalW = (pageW * z).roundToInt()
        val totalH = (pageH * z).roundToInt()
        val zz = z

        patchJob?.cancel()
        patchJob = renderer.requestPatch(page, totalW, totalH, patchX, patchY, patchW, patchH) { bmp ->
            patchJob = null
            if (bmp != null && pageIndex == page) {
                patch = bmp
                patchRegion.set(
                    patchX / zz, patchY / zz,
                    (patchX + patchW) / zz, (patchY + patchH) / zz
                )
                invalidate()
            }
        }
    }

    private fun clearPatch() {
        patchJob?.cancel(); patchJob = null
        if (patch != null) {
            patch = null
            invalidate()
        }
    }

    // ── Drawing ──────────────────────────────────────────────────────────────

    override fun onDraw(canvas: Canvas) {
        if (pageW <= 0 || pageH <= 0) return
        canvas.save()
        canvas.translate(pageLeft.toFloat(), pageTop.toFloat())

        fillPaint.color = if (night) DarkPage.BACKGROUND else Color.WHITE
        canvas.drawRect(0f, 0f, pageW.toFloat(), pageH.toFloat(), fillPaint)
        base?.let {
            dest.set(0f, 0f, pageW.toFloat(), pageH.toFloat())
            canvas.drawBitmap(it, null, dest, bitmapPaint)
        }
        patch?.let { canvas.drawBitmap(it, null, patchRegion, bitmapPaint) }

        val s = ptsScale
        for (hl in highlights) {
            if (hl === currentHighlight) continue
            canvas.drawRect(hl.left * s, hl.top * s, hl.right * s, hl.bottom * s, hlPaint)
        }
        currentHighlight?.let {
            canvas.drawRect(it.left * s, it.top * s, it.right * s, it.bottom * s, currentPaint)
        }
        for (r in selection) {
            canvas.drawRect(r.left * s, r.top * s, r.right * s, r.bottom * s, selPaint)
        }
        val radius = 9f * density
        handleStart?.let {
            val x = it.x * s
            val y = it.y * s
            canvas.drawLine(x, y, x, y + radius, handleStem)
            canvas.drawCircle(x, y + radius * 1.6f, radius, handlePaint)
        }
        handleEnd?.let {
            val x = it.x * s
            val y = it.y * s
            canvas.drawLine(x, y, x, y + radius, handleStem)
            canvas.drawCircle(x, y + radius * 1.6f, radius, handlePaint)
        }
        canvas.restore()
    }

    companion object {
        private const val MAX_PATCH_PIXELS = 12_000_000f
    }
}
