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
 * Wraps the page list and adds pinch zoom, double-tap zoom and panning.
 * It also sorts out taps, long-presses and handle dragging for text selection.
 * All positions given to [Host] are in the page list's own coordinates.
 */
class ZoomLayout(context: Context, private val content: RecyclerView) : FrameLayout(context) {

    interface Host {
        fun onTap(cx: Float, cy: Float)

        /** Returns true if a text selection started. */
        fun onLongPress(cx: Float, cy: Float): Boolean
        fun onSelectionDrag(cx: Float, cy: Float)

        /** 0 = none, 1 = start handle, 2 = end handle. */
        fun hitHandle(cx: Float, cy: Float): Int
        fun onHandleDrag(which: Int, cx: Float, cy: Float)
        fun onGestureEnd()

        /** Swipe mode, zoomed in, pulled past the page edge: go to the next (+1) or previous (-1) page. */
        fun onEdgeSwipe(direction: Int)
    }

    var host: Host? = null

    var scale = 1f
        private set
    private var tx = 0f
    private var ty = 0f

    /** True when the page list scrolls up/down (continuous mode). False in swipe-page mode. */
    var panVertical = true

    private var scrollRemainder = 0f
    private var consuming = false
    private var selectionDrag = false
    private var handleDrag = 0
    private var edgePull = 0f
    private var edgeTriggered = false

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

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                host?.onTap(contentX(e.x), contentY(e.y))
                return false
            }

            override fun onLongPress(e: MotionEvent) {
                if (host?.onLongPress(contentX(e.x), contentY(e.y)) == true) {
                    selectionDrag = true
                    consuming = true
                    val cancel = MotionEvent.obtain(e)
                    cancel.action = MotionEvent.ACTION_CANCEL
                    sendToChildren(cancel)
                    cancel.recycle()
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (scale <= 1.001f) return false
                val minTx = width - width * scale
                val newTx = tx - dx
                if (!panVertical) {
                    // Remember how far the user pulls past the left/right edge of the page.
                    if (newTx < minTx) edgePull += minTx - newTx
                    else if (newTx > 0f) edgePull -= newTx
                }
                tx = newTx.coerceIn(minTx, 0f)
                if (panVertical) {
                    scrollRemainder += dy / scale
                    val whole = scrollRemainder.toInt()
                    if (whole != 0) {
                        scrollRemainder -= whole
                        content.scrollBy(0, whole)
                    }
                } else {
                    ty = (ty - dy).coerceIn(height - height * scale, 0f)
                }
                invalidate()
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (scale > 1.001f && !panVertical && !edgeTriggered) {
                    val minTx = width - width * scale
                    val fast = 1500f * resources.displayMetrics.density
                    if (tx <= minTx + 1f && vx < -fast) triggerEdge(1)
                    else if (tx >= -1f && vx > fast) triggerEdge(-1)
                    return true
                }
                if (scale <= 1.001f || !panVertical) return false
                content.fling(0, (-vy / scale).roundToInt())
                return true
            }
        }
    )

    private fun triggerEdge(direction: Int) {
        if (edgeTriggered) return
        edgeTriggered = true
        host?.onEdgeSwipe(direction)
    }

    private fun sendToChildren(ev: MotionEvent): Boolean = super.dispatchTouchEvent(ev)

    private fun contentX(x: Float) = (x - tx) / scale
    private fun contentY(y: Float) = (y - ty) / scale

    /** The part of the page list that is on screen, in the page list's own coordinates. */
    fun viewportInContent(): RectF =
        RectF(-tx / scale, -ty / scale, (width - tx) / scale, (height - ty) / scale)

    fun resetZoom() {
        if (scale != 1f) zoomTo(1f, width / 2f, height / 2f)
    }

    private fun zoomTo(target: Float, fx: Float, fy: Float) {
        val old = scale
        var s = target.coerceIn(1f, MAX_SCALE)
        if (s < 1.02f) s = 1f
        if (s == old) return
        tx = if (s == 1f) 0f else (fx - (fx - tx) * (s / old)).coerceIn(width - width * s, 0f)
        if (panVertical) {
            ty = 0f
            content.scrollBy(0, (fy / old - fy / s).roundToInt())
            val pad = if (s > 1f) ((1f - 1f / s) * height).toInt() else 0
            if (content.paddingBottom != pad) content.setPadding(0, 0, 0, pad)
        } else {
            ty = if (s == 1f) 0f else (fy - (fy - ty) * (s / old)).coerceIn(height - height * s, 0f)
        }
        scale = s
        invalidate()
        scheduleSettle()
    }

    private fun scheduleSettle() {
        removeCallbacks(settle)
        postDelayed(settle, 200)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(ev)
        val action = ev.actionMasked

        if (action == MotionEvent.ACTION_DOWN) {
            consuming = scale > 1.001f
            scrollRemainder = 0f
            selectionDrag = false
            edgePull = 0f
            edgeTriggered = false
            handleDrag = host?.hitHandle(contentX(ev.x), contentY(ev.y)) ?: 0
            if (handleDrag != 0) {
                consuming = true
                parent?.requestDisallowInterceptTouchEvent(true)
            }
        }

        if (handleDrag != 0) {
            when (action) {
                MotionEvent.ACTION_MOVE -> host?.onHandleDrag(handleDrag, contentX(ev.x), contentY(ev.y))
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handleDrag = 0
                    host?.onGestureEnd()
                }
            }
            return true
        }

        if (selectionDrag) {
            when (action) {
                MotionEvent.ACTION_MOVE -> host?.onSelectionDrag(contentX(ev.x), contentY(ev.y))
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    selectionDrag = false
                    host?.onGestureEnd()
                }
            }
            return true
        }

        if (!consuming && (scaleDetector.isInProgress || ev.pointerCount > 1)) {
            consuming = true
            val cancel = MotionEvent.obtain(ev)
            cancel.action = MotionEvent.ACTION_CANCEL
            sendToChildren(cancel)
            cancel.recycle()
        }
        gestures.onTouchEvent(ev)
        if (consuming) {
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                if (action == MotionEvent.ACTION_UP && !panVertical && scale > 1.001f) {
                    val need = width * 0.22f
                    if (edgePull > need) triggerEdge(1) else if (edgePull < -need) triggerEdge(-1)
                }
                scheduleSettle()
            }
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun dispatchDraw(canvas: Canvas) {
        canvas.save()
        canvas.translate(tx, ty)
        canvas.scale(scale, scale)
        super.dispatchDraw(canvas)
        canvas.restore()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        tx = tx.coerceIn(w - w * scale, 0f)
        ty = ty.coerceIn(h - h * scale, 0f)
    }

    companion object {
        private const val MAX_SCALE = 6f
    }
}
