package com.example.docreader.reader.mupdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.LruCache
import com.artifex.mupdf.fitz.Cookie
import com.artifex.mupdf.fitz.Document
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.Outline
import com.artifex.mupdf.fitz.Page
import com.artifex.mupdf.fitz.SeekableInputStream
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

data class OutlineItem(val title: String, val page: Int, val level: Int)

/** Random-access stream over a file channel, as MuPDF needs. */
private class ChannelInputStream(private val channel: FileChannel) : SeekableInputStream {
    override fun seek(offset: Long, whence: Int): Long {
        val target = when (whence) {
            SeekableInputStream.SEEK_SET -> offset
            SeekableInputStream.SEEK_CUR -> channel.position() + offset
            SeekableInputStream.SEEK_END -> channel.size() + offset
            else -> offset
        }
        channel.position(target)
        return target
    }

    override fun position(): Long = channel.position()

    override fun read(buf: ByteArray): Int = channel.read(ByteBuffer.wrap(buf))
}

/**
 * Thread-safe wrapper around a MuPDF Document. MuPDF documents are not thread-safe,
 * so every native call goes through this class and is synchronized.
 */
class MuPdfDocument private constructor(
    private val doc: Document,
    private val pfd: ParcelFileDescriptor?,
    private val input: FileInputStream?,
    private val tempFile: File?
) {
    @Volatile
    var pageCount: Int = 0
        private set

    @Volatile
    private var sizes: Array<FloatArray> = emptyArray()

    init {
        pageCount = if (doc.needsPassword()) 0 else doc.countPages()
    }

    @Synchronized
    fun needsPassword(): Boolean = doc.needsPassword()

    @Synchronized
    fun authenticate(password: String): Boolean {
        val ok = doc.authenticatePassword(password)
        if (ok) pageCount = doc.countPages()
        return ok
    }

    /** Reads every page size once, so the UI never has to wait on the native lock. */
    fun preloadSizes() {
        val n = pageCount
        val result = Array(n) { floatArrayOf(DEFAULT_W, DEFAULT_H) }
        for (i in 0 until n) {
            synchronized(this) {
                try {
                    val page = doc.loadPage(i)
                    try {
                        val b = page.bounds
                        val w = b.x1 - b.x0
                        val h = b.y1 - b.y0
                        if (w > 1f && h > 1f) result[i] = floatArrayOf(w, h)
                    } finally {
                        page.destroy()
                    }
                } catch (_: Throwable) {
                    // keep default size for a broken page
                }
            }
        }
        sizes = result
    }

    /** Page size in PDF points: [width, height]. */
    fun pageSize(page: Int): FloatArray =
        sizes.getOrNull(page) ?: floatArrayOf(DEFAULT_W, DEFAULT_H)

    /**
     * Draws part of a page. The whole page is [totalW] x [totalH] pixels;
     * only the rectangle starting at ([patchX],[patchY]) of size [patchW] x [patchH] is drawn.
     */
    fun render(
        page: Int, totalW: Int, totalH: Int,
        patchX: Int, patchY: Int, patchW: Int, patchH: Int,
        cookie: Cookie
    ): Bitmap? {
        if (patchW <= 0 || patchH <= 0) return null
        val bmp = try {
            Bitmap.createBitmap(patchW, patchH, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            return null
        }
        bmp.eraseColor(Color.WHITE)
        synchronized(this) {
            val p = doc.loadPage(page)
            try {
                val b = p.bounds
                val ctm = Matrix(totalW / (b.x1 - b.x0), totalH / (b.y1 - b.y0))
                val dev = AndroidDrawDevice(bmp, patchX, patchY)
                try {
                    p.run(dev, ctm, cookie)
                    dev.close()
                } finally {
                    dev.destroy()
                }
            } finally {
                p.destroy()
            }
        }
        return bmp
    }

    /** Finds [text] on one page. Each hit is returned as a rectangle in PDF points. */
    @Synchronized
    fun search(page: Int, text: String): List<RectF> {
        val p = doc.loadPage(page)
        try {
            val hits = p.search(text) ?: return emptyList()
            return hits.map { quads ->
                var l = Float.MAX_VALUE
                var t = Float.MAX_VALUE
                var r = -Float.MAX_VALUE
                var b = -Float.MAX_VALUE
                for (q in quads) {
                    l = minOf(l, q.ul_x, q.ll_x)
                    r = maxOf(r, q.ur_x, q.lr_x)
                    t = minOf(t, q.ul_y, q.ur_y)
                    b = maxOf(b, q.ll_y, q.lr_y)
                }
                RectF(l, t, r, b)
            }
        } finally {
            p.destroy()
        }
    }

    private val infoCache = LruCache<Int, PageInfo>(8)

    /** Text positions and links of one page (cached). */
    @Synchronized
    fun pageInfo(page: Int): PageInfo {
        infoCache.get(page)?.let { return it }
        val p = doc.loadPage(page)
        try {
            val text = extractText(p)
            val links = ArrayList<PageLink>()
            try {
                val raw = p.links
                if (raw != null) {
                    for (l in raw) {
                        val b = l.bounds ?: continue
                        val rect = RectF(b.x0, b.y0, b.x1, b.y1)
                        val uri: String? = l.uri
                        if (uri != null && EXTERNAL.containsMatchIn(uri)) {
                            links.add(PageLink(listOf(rect), uri, -1))
                        } else {
                            val target = try {
                                doc.pageNumberFromLocation(doc.resolveLink(l))
                            } catch (_: Throwable) {
                                -1
                            }
                            if (target >= 0) links.add(PageLink(listOf(rect), null, target))
                        }
                    }
                }
            } catch (_: Throwable) {
                // links are optional
            }
            val annotationCount = links.size
            for (span in text.findUrls()) {
                val rects = text.selectionRects(span.start, span.end)
                if (rects.isEmpty()) continue
                val cx = rects[0].centerX()
                val cy = rects[0].centerY()
                var covered = false
                for (i in 0 until annotationCount) {
                    if (links[i].rects[0].contains(cx, cy)) {
                        covered = true
                        break
                    }
                }
                if (!covered) links.add(PageLink(rects, span.uri, -1))
            }
            val info = PageInfo(text, links)
            infoCache.put(page, info)
            return info
        } finally {
            p.destroy()
        }
    }

    private fun extractText(p: Page): PageText {
        val st = try {
            p.toStructuredText()
        } catch (_: Throwable) {
            return PageText.EMPTY
        }
        try {
            val blocks = st.blocks ?: return PageText.EMPTY
            var n = 0
            for (b in blocks) {
                val ls = b.lines ?: continue
                for (ln in ls) n += (ln.chars ?: continue).size
            }
            val rects = FloatArray(n * 4)
            val cps = IntArray(n)
            val lines = IntArray(n)
            val blks = IntArray(n)
            var k = 0
            var lineId = 0
            var blockId = 0
            for (b in blocks) {
                val ls = b.lines ?: continue
                for (ln in ls) {
                    val cs = ln.chars ?: continue
                    for (ch in cs) {
                        val q = ch.quad
                        rects[k * 4] = minOf(q.ul_x, q.ur_x, q.ll_x, q.lr_x)
                        rects[k * 4 + 1] = minOf(q.ul_y, q.ur_y, q.ll_y, q.lr_y)
                        rects[k * 4 + 2] = maxOf(q.ul_x, q.ur_x, q.ll_x, q.lr_x)
                        rects[k * 4 + 3] = maxOf(q.ul_y, q.ur_y, q.ll_y, q.lr_y)
                        cps[k] = ch.c
                        lines[k] = lineId
                        blks[k] = blockId
                        k++
                    }
                    lineId++
                }
                blockId++
            }
            return PageText(rects, cps, lines, blks)
        } finally {
            try { st.destroy() } catch (_: Throwable) {}
        }
    }

    @Synchronized
    fun outline(): List<OutlineItem> {
        val result = ArrayList<OutlineItem>()
        val root: Array<Outline>? = try {
            doc.loadOutline()
        } catch (_: Throwable) {
            null
        }
        if (root != null) flatten(root, 0, result)
        return result
    }

    private fun flatten(nodes: Array<Outline>, level: Int, out: MutableList<OutlineItem>) {
        for (node in nodes) {
            if (out.size >= MAX_OUTLINE_ITEMS) return
            if (node.title != null) {
                val page = try {
                    doc.pageNumberFromLocation(doc.resolveLink(node))
                } catch (_: Throwable) {
                    -1
                }
                if (page >= 0) out.add(OutlineItem(node.title, page, level))
            }
            val down = node.down
            if (down != null && level < MAX_OUTLINE_DEPTH) flatten(down, level + 1, out)
        }
    }

    @Synchronized
    fun close() {
        try { doc.destroy() } catch (_: Throwable) {}
        try { input?.close() } catch (_: Throwable) {}
        try { pfd?.close() } catch (_: Throwable) {}
        tempFile?.delete()
    }

    companion object {
        private const val DEFAULT_W = 595f
        private const val DEFAULT_H = 842f
        private const val MAX_OUTLINE_ITEMS = 2000
        private const val MAX_OUTLINE_DEPTH = 6
        private val EXTERNAL = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

        fun open(context: Context, uri: Uri, magic: String = "application/pdf"): MuPdfDocument {
            // Preferred path: read straight from the file descriptor (no copy).
            try {
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    val input = FileInputStream(pfd.fileDescriptor)
                    try {
                        val doc = Document.openDocument(ChannelInputStream(input.channel), magic)
                        return MuPdfDocument(doc, pfd, input, null)
                    } catch (t: Throwable) {
                        try { input.close() } catch (_: Throwable) {}
                        try { pfd.close() } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {
                // fall through to the copy path
            }

            // Fallback: copy to cache (for providers that are not seekable).
            val temp = File(context.cacheDir, "mupdf_${System.nanoTime()}.tmp")
            try {
                (context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open file")).use { src ->
                    temp.outputStream().use { dst -> src.copyTo(dst) }
                }
                val doc = Document.openDocument(temp.absolutePath)
                return MuPdfDocument(doc, null, null, temp)
            } catch (t: Throwable) {
                temp.delete()
                throw t
            }
        }
    }
}
