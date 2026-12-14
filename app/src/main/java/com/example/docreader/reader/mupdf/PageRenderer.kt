package com.example.docreader.reader.mupdf

import android.graphics.Bitmap
import android.util.LruCache
import com.artifex.mupdf.fitz.Cookie
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors

/** A MuPDF cookie that is safe to abort from another thread, and is never used after destroy. */
private class SafeCookie {
    val cookie = Cookie()
    private var finished = false

    @Synchronized
    fun abort() {
        if (!finished) cookie.abort()
    }

    @Synchronized
    fun finish() {
        if (!finished) {
            finished = true
            cookie.destroy()
        }
    }
}

/** Renders pages on one background thread and keeps recent page images in memory. */
class PageRenderer(private val doc: MuPdfDocument) {

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mupdf-render").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val scope = CoroutineScope(SupervisorJob() + executor.asCoroutineDispatcher())

    private val cache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 6).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    /** When true, pages are drawn with "Dark pages" (photos keep their colours). */
    @Volatile
    var night = false

    private fun key(page: Int, width: Int, dark: Boolean) = "$page:$width:${if (dark) 1 else 0}"

    /**
     * Turns a rendered piece of a page into dark mode. The whole page is [totalW] x [totalH]
     * pixels and [bmp] is the part starting at ([patchX], [patchY]).
     */
    private fun darken(bmp: Bitmap?, dark: Boolean, page: Int, totalW: Int, totalH: Int, patchX: Int, patchY: Int): Bitmap? {
        if (bmp == null || !dark) return bmp
        return try {
            val size = doc.pageSize(page)
            val sx = totalW / size[0]
            val sy = totalH / size[1]
            val areas = ArrayList<DarkPage.Area>()
            for (r in doc.imageRects(page)) {
                val left = Math.floor((r.left * sx).toDouble()).toInt() - patchX
                val top = Math.floor((r.top * sy).toDouble()).toInt() - patchY
                val right = Math.ceil((r.right * sx).toDouble()).toInt() - patchX
                val bottom = Math.ceil((r.bottom * sy).toDouble()).toInt() - patchY
                val cl = left.coerceAtLeast(0)
                val ct = top.coerceAtLeast(0)
                val cr = right.coerceAtMost(bmp.width)
                val cb = bottom.coerceAtMost(bmp.height)
                if (cr <= cl || cb <= ct) continue
                // A side cut off by the edge of this piece is not the picture's real edge.
                areas.add(
                    DarkPage.Area(
                        android.graphics.Rect(cl, ct, cr, cb),
                        left == cl, top == ct, right == cr, bottom == cb
                    )
                )
            }
            DarkPage.convert(bmp, areas)
        } catch (_: Throwable) {
            bmp
        }
    }

    fun cached(page: Int, width: Int): Bitmap? = cache.get(key(page, width, night))

    /** Renders a whole page at [w] x [h] and caches it. [onDone] runs on the main thread. */
    fun requestFull(page: Int, w: Int, h: Int, onDone: (Bitmap?) -> Unit): Job {
        val sc = SafeCookie()
        val dark = night
        val job = scope.launch {
            try {
                val bmp = darken(doc.render(page, w, h, 0, 0, w, h, sc.cookie), dark, page, w, h, 0, 0)
                if (bmp != null) cache.put(key(page, w, dark), bmp)
                withContext(Dispatchers.Main) { onDone(bmp) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                withContext(Dispatchers.Main) { onDone(null) }
            } finally {
                sc.finish()
            }
        }
        job.invokeOnCompletion { cause -> if (cause is CancellationException) sc.abort() }
        return job
    }

    /** Renders only a part of a (zoomed) page. Not cached. */
    fun requestPatch(
        page: Int, totalW: Int, totalH: Int,
        patchX: Int, patchY: Int, patchW: Int, patchH: Int,
        onDone: (Bitmap?) -> Unit
    ): Job {
        val sc = SafeCookie()
        val dark = night
        val job = scope.launch {
            try {
                val bmp = darken(doc.render(page, totalW, totalH, patchX, patchY, patchW, patchH, sc.cookie), dark, page, totalW, totalH, patchX, patchY)
                withContext(Dispatchers.Main) { onDone(bmp) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                withContext(Dispatchers.Main) { onDone(null) }
            } finally {
                sc.finish()
            }
        }
        job.invokeOnCompletion { cause -> if (cause is CancellationException) sc.abort() }
        return job
    }

    /** Loads the text positions and links of a page. [onDone] runs on the main thread. */
    fun requestInfo(page: Int, onDone: (PageInfo?) -> Unit): Job = scope.launch {
        try {
            val info = doc.pageInfo(page)
            withContext(Dispatchers.Main) { onDone(info) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            withContext(Dispatchers.Main) { onDone(null) }
        }
    }

    /** Forgets cached images of [page] (after its annotations changed). */
    fun invalidate(page: Int) {
        val prefix = "$page:"
        for (k in cache.snapshot().keys) if (k.startsWith(prefix)) cache.remove(k)
    }

    fun shutdown() {
        scope.cancel()
        executor.shutdown()
        cache.evictAll()
    }
}
