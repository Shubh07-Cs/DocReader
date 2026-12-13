package com.example.docreader.reader.mupdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import kotlinx.coroutines.Job
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * One page. Shows a page-wide image, and when zoomed in, a sharp image of just the visible part.
 */
class PdfPageView(
    context: Context,
    private val renderer: PageRenderer,
    private val doc: MuPdfDocument
) : View(context) {

    var pageIndex = -1
        private set

    private var base: Bitmap? = null
    private var baseJob: Job? = null
    private var patch: Bitmap? = null
    private var patchJob: Job? = null
    private val patchRegion = RectF()

    private val dest = RectF()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val hlPaint = Paint().apply { color = Color.argb(90, 255, 214, 0) }
    private val currentPaint = Paint().apply { color = Color.argb(130, 255, 112, 0) }
    private var highlights: List<RectF> = emptyList()
    private var currentHighlight: RectF? = null

    var night = false
        set(value) {
            field = value
            bitmapPaint.colorFilter = if (value) ColorMatrixColorFilter(INVERT) else null
            invalidate()
        }

    fun bind(page: Int) {
        release()
        pageIndex = page
        invalidate()
    }

    fun release() {
        baseJob?.cancel(); baseJob = null
        patchJob?.cancel(); patchJob = null
        base = null
        patch = null
        pageIndex = -1
        highlights = emptyList()
        currentHighlight = null
    }

    fun setHighlights(list: List<RectF>?, current: RectF?) {
        highlights = list ?: emptyList()
        currentHighlight = current
        invalidate()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        ensureBase()
    }

    private fun ensureBase() {
        val w = width
        val h = height
        val page = pageIndex
        if (w <= 0 || h <= 0 || page < 0 || base != null || baseJob != null) return
        val hit = renderer.cached(page, w)
        if (hit != null) {
            base = hit
            invalidate()
            return
        }
        baseJob = renderer.requestFull(page, w, h) { bmp ->
            baseJob = null
            if (bmp != null && pageIndex == page) {
                base = bmp
                invalidate()
            }
        }
    }

    /**
     * [visible] is the part of this page currently on screen, in this view's own coordinates.
     * Pass null (or zoom near 1) to drop the sharp patch.
     */
    fun updatePatch(zoom: Float, visible: RectF?) {
        val page = pageIndex
        val w = width
        val h = height
        if (page < 0 || w <= 0 || h <= 0 || zoom <= 1.05f || visible == null) {
            patchJob?.cancel(); patchJob = null
            if (patch != null) {
                patch = null
                invalidate()
            }
            return
        }
        val r = RectF(visible)
        r.inset(-r.width() * 0.1f, -r.height() * 0.1f)
        if (!r.intersect(0f, 0f, w.toFloat(), h.toFloat())) {
            patchJob?.cancel(); patchJob = null
            if (patch != null) {
                patch = null
                invalidate()
            }
            return
        }
        var z = zoom
        val pixels = r.width() * z * r.height() * z
        if (pixels > MAX_PATCH_PIXELS) z *= sqrt(MAX_PATCH_PIXELS / pixels)

        val patchX = floor(r.left * z).toInt()
        val patchY = floor(r.top * z).toInt()
        val patchW = ceil(r.width() * z).toInt().coerceAtLeast(1)
        val patchH = ceil(r.height() * z).toInt().coerceAtLeast(1)
        val totalW = Math.round(w * z)
        val totalH = Math.round(h * z)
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

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(if (night) Color.BLACK else Color.WHITE)
        base?.let {
            dest.set(0f, 0f, width.toFloat(), height.toFloat())
            canvas.drawBitmap(it, null, dest, bitmapPaint)
        }
        patch?.let { canvas.drawBitmap(it, null, patchRegion, bitmapPaint) }

        if (pageIndex >= 0 && (highlights.isNotEmpty() || currentHighlight != null)) {
            val pw = doc.pageSize(pageIndex)[0]
            val s = width / pw
            for (hl in highlights) {
                if (hl === currentHighlight) continue
                canvas.drawRect(hl.left * s, hl.top * s, hl.right * s, hl.bottom * s, hlPaint)
            }
            currentHighlight?.let {
                canvas.drawRect(it.left * s, it.top * s, it.right * s, it.bottom * s, currentPaint)
            }
        }
    }

    companion object {
        private const val MAX_PATCH_PIXELS = 12_000_000f
        private val INVERT = ColorMatrix(
            floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f
            )
        )
    }
}
