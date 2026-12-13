package com.example.docreader.reader.mupdf

import android.content.Context
import android.graphics.Canvas
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.FrameLayout
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.roundToInt

/**
 * Wraps the page list and adds pinch zoom, double-tap zoom and sideways panning.
 * Up and down movement while zoomed scrolls the page list itself.
 */
class ZoomLayout(context: Context, private val content: RecyclerView) : FrameLayout(context) {

    var scale = 1f
        private set
    private var tx = 0f
    private var scrollRemainder = 0f
    private var consuming = false

    var onZoomSettled: (() -> Unit)? = null
    private val settle = Runnable { onZoomSettled?.invoke() }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                zoomTo(scale * detector.scaleFactor, detector.focusX, detector.focusY)
                return true
            }
        }
    ).also { it.isQuickScaleEnabled = false }

    private val gestures = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (scale > 1.05f) zoomTo(1f, e.x, e.y) else zoomTo(2.5f, e.x, e.y)
                return true
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (scale <= 1.001f) return false
                tx = (tx - dx).coerceIn(width - width * scale, 0f)
                scrollRemainder += dy / scale
                val whole = scrollRemainder.toInt()
                if (whole != 0) {
                    scrollRemainder -= whole
                    content.scrollBy(0, whole)
                }
                invalidate()
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (scale <= 1.001f) return false
                content.fling(0, (-vy / scale).roundToInt())
                return true
            }
        }
    )

    /** The part of the page list that is on screen, in the page list's own coordinates. */
    fun viewportInContent(): RectF =
        RectF(-tx / scale, 0f, (width - tx) / scale, height / scale)

    fun resetZoom() {
        if (scale != 1f) zoomTo(1f, width / 2f, height / 2f)
    }

    private fun zoomTo(target: Float, fx: Float, fy: Float) {
        val old = scale
        var s = target.coerceIn(1f, MAX_SCALE)
        if (s < 1.02f) s = 1f
        if (s == old) return
        tx = if (s == 1f) 0f else (fx - (fx - tx) * (s / old)).coerceIn(width - width * s, 0f)
        content.scrollBy(0, (fy / old - fy / s).roundToInt())
        scale = s
        val pad = if (s > 1f) ((1f - 1f / s) * height).toInt() else 0
        if (content.paddingBottom != pad) content.setPadding(0, 0, 0, pad)
        invalidate()
        scheduleSettle()
    }

    private fun scheduleSettle() {
        removeCallbacks(settle)
        postDelayed(settle, 200)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            consuming = scale > 1.001f
            scrollRemainder = 0f
        }
        if (!consuming && (scaleDetector.isInProgress || ev.pointerCount > 1)) {
            consuming = true
            val cancel = MotionEvent.obtain(ev)
            cancel.action = MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
        }
        gestures.onTouchEvent(ev)
        if (consuming) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                scheduleSettle()
            }
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchDraw(canvas: Canvas) {
        canvas.save()
        canvas.translate(tx, 0f)
        canvas.scale(scale, scale)
        super.dispatchDraw(canvas)
        canvas.restore()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        tx = tx.coerceIn(w - w * scale, 0f)
    }

    companion object {
        private const val MAX_SCALE = 6f
    }
}
