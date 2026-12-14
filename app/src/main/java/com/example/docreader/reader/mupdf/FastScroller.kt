package com.example.docreader.reader.mupdf

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import kotlin.math.roundToInt

/**
 * A draggable handle on the right edge for jumping through long documents.
 * It appears while scrolling and fades out shortly after. While dragging, a bubble shows the page.
 */
class FastScroller(context: Context) : View(context) {

    /** Scroll position from 0 (top) to 1 (bottom). */
    var progressProvider: (() -> Float)? = null
    var pageCountProvider: (() -> Int)? = null
    var onDragToPage: ((Int) -> Unit)? = null

    private val density = context.resources.displayMetrics.density
    private val thumbW = 6f * density
    private val thumbH = 52f * density
    private val touchW = 36f * density
    private val margin = 4f * density

    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 90, 90, 96) }
    private val thumbActive = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(33, 150, 243) }
    private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(230, 32, 33, 36) }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 15f * density
        textAlign = Paint.Align.CENTER
    }

    var enabledForMode = true
        set(value) {
            field = value
            if (!value) hideNow()
        }

    private var shown = false
    private var dragging = false
    private var dragFraction = 0f
    private var lastPage = -1
    private val rect = RectF()
    private val hide = Runnable { animate().alpha(0f).setDuration(250).withEndAction { shown = false }.start() }

    init {
        alpha = 0f
    }

    /** Call whenever the page list scrolls. */
    fun onScrolled() {
        if (!enabledForMode || (pageCountProvider?.invoke() ?: 0) < 3) return
        if (!shown) {
            shown = true
            animate().cancel()
            alpha = 1f
        }
        invalidate()
        removeCallbacks(hide)
        if (!dragging) postDelayed(hide, 1500)
    }

    private fun hideNow() {
        removeCallbacks(hide)
        animate().cancel()
        alpha = 0f
        shown = false
        dragging = false
    }

    private fun fraction(): Float =
        if (dragging) dragFraction else (progressProvider?.invoke() ?: 0f).coerceIn(0f, 1f)

    private fun thumbTop(): Float = fraction() * (height - thumbH)

    override fun onDraw(canvas: Canvas) {
        if (!shown) return
        val top = thumbTop()
        rect.set(width - margin - thumbW, top, width - margin, top + thumbH)
        canvas.drawRoundRect(rect, thumbW, thumbW, if (dragging) thumbActive else thumbPaint)
        if (dragging && lastPage >= 0) {
            val label = "${lastPage + 1} / ${pageCountProvider?.invoke() ?: 0}"
            val bw = textPaint.measureText(label) + 28f * density
            val bh = 40f * density
            val cy = top + thumbH / 2
            val right = width - touchW - 8f * density
            rect.set(right - bw, cy - bh / 2, right, cy + bh / 2)
            canvas.drawRoundRect(rect, bh / 2, bh / 2, bubblePaint)
            canvas.drawText(label, rect.centerX(), cy + textPaint.textSize / 3, textPaint)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!shown || alpha < 0.5f || !enabledForMode) return false
                val top = thumbTop()
                if (e.x < width - touchW || e.y < top - 16 * density || e.y > top + thumbH + 16 * density) return false
                dragging = true
                removeCallbacks(hide)
                parent?.requestDisallowInterceptTouchEvent(true)
                drag(e.y)
                return true
            }
            MotionEvent.ACTION_MOVE -> if (dragging) drag(e.y)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (dragging) {
                dragging = false
                lastPage = -1
                invalidate()
                postDelayed(hide, 1500)
            }
        }
        return dragging
    }

    private fun drag(y: Float) {
        dragFraction = ((y - thumbH / 2) / (height - thumbH).coerceAtLeast(1f)).coerceIn(0f, 1f)
        val count = pageCountProvider?.invoke() ?: 0
        if (count > 0) {
            val page = (dragFraction * (count - 1)).roundToInt()
            if (page != lastPage) {
                lastPage = page
                onDragToPage?.invoke(page)
            }
        }
        invalidate()
    }
}
