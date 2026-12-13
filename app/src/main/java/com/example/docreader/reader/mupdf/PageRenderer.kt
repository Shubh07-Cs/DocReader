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

    fun cached(page: Int, width: Int): Bitmap? = cache.get("$page:$width")

    /** Renders a whole page at [w] x [h] and caches it. [onDone] runs on the main thread. */
    fun requestFull(page: Int, w: Int, h: Int, onDone: (Bitmap?) -> Unit): Job {
        val sc = SafeCookie()
        val job = scope.launch {
            try {
                val bmp = doc.render(page, w, h, 0, 0, w, h, sc.cookie)
                if (bmp != null) cache.put("$page:$w", bmp)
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
        val job = scope.launch {
            try {
                val bmp = doc.render(page, totalW, totalH, patchX, patchY, patchW, patchH, sc.cookie)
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

    fun shutdown() {
        scope.cancel()
        executor.shutdown()
        cache.evictAll()
    }
}
