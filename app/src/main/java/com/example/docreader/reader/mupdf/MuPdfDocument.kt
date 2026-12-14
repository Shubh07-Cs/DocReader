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
import com.artifex.mupdf.fitz.PDFAnnotation
import com.artifex.mupdf.fitz.PDFDocument
import com.artifex.mupdf.fitz.PDFPage
import com.artifex.mupdf.fitz.Quad
import com.artifex.mupdf.fitz.Rect
import com.artifex.mupdf.fitz.Page
import com.artifex.mupdf.fitz.SeekableInputStream
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

data class OutlineItem(val title: String, val page: Int, val level: Int)

/** An annotation the user tapped: its position in the page's list, its kind and its note text. */
class AnnotationHit(val index: Int, val type: Int, val contents: String)

enum class Markup { HIGHLIGHT, UNDERLINE, STRIKEOUT }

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
    /** True for e-books (EPUB, MOBI, FB2…) whose text can be re-flowed to any page size. */
    val reflowable: Boolean
        get() = try { synchronized(this) { doc.isReflowable } } catch (_: Throwable) { false }

    /**
     * Lays a reflowable document out again for a page of [w] x [h] points with text size [em],
     * and returns the new page number of what was on [page]. Call [preloadSizes] afterwards.
     */
    @Synchronized
    fun relayout(w: Float, h: Float, em: Float, page: Int): Int {
        val mark = try {
            if (pageCount > 0) doc.makeBookmark(doc.locationFromPageNumber(page.coerceIn(0, pageCount - 1))) else -1L
        } catch (_: Throwable) { -1L }
        doc.layout(w, h, em)
        pageCount = doc.countPages()
        sizes = emptyArray()
        infoCache.evictAll()
        imageCache.evictAll()
        ocrTexts.clear()
        return try {
            if (mark >= 0) doc.pageNumberFromLocation(doc.findBookmark(mark)).coerceIn(0, maxOf(0, pageCount - 1)) else 0
        } catch (_: Throwable) { 0 }
    }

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
    private val ocrTexts = HashMap<Int, PageText>()

    /** Text found by OCR for a page; it replaces the (missing) text of that page. */
    @Synchronized
    fun setOcrText(page: Int, text: PageText) {
        ocrTexts[page] = text
        infoCache.remove(page)
    }

    /** True when the page has text that can be selected (from the PDF itself or from OCR). */
    fun hasText(page: Int): Boolean = pageInfo(page).text.count > 0

    /** Paper with dark ink and almost no colour = scanned page. Colourful = photo. */
    private fun isScanLike(px: IntArray, stride: Int, left: Int, top: Int, right: Int, bottom: Int): Boolean {
        val stepX = maxOf(1, (right - left) / 48)
        val stepY = maxOf(1, (bottom - top) / 48)
        var total = 0
        var paper = 0
        var ink = 0
        var colour = 0
        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                val p = px[y * stride + x]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val bl = p and 0xFF
                val mx = maxOf(r, maxOf(g, bl))
                val mn = minOf(r, minOf(g, bl))
                if (mx - mn > 28) {
                    colour++
                } else {
                    val luma = (r * 54 + g * 183 + bl * 19) ushr 8
                    if (luma >= 175) paper++ else if (luma <= 95) ink++
                }
                total++
                x += stepX
            }
            y += stepY
        }
        if (total == 0) return false
        return colour <= total * 0.12f && paper >= total * 0.42f && ink >= total * 0.01f
    }
    private val imageCache = LruCache<Int, List<RectF>>(32)

    /**
     * Where the pictures on a page are, in PDF points. Scanned pages (a big picture that looks
     * like paper with ink) are left out, so they still go dark in "Dark pages" mode.
     */
    @Synchronized
    fun imageRects(page: Int): List<RectF> {
        imageCache.get(page)?.let { return it }
        val result = ArrayList<RectF>()
        try {
            val p = doc.loadPage(page)
            try {
                val b = p.bounds
                val pw = b.x1 - b.x0
                val ph = b.y1 - b.y0
                val dev = ImageBoundsDevice()
                try {
                    p.run(dev, Matrix(), null)
                    dev.close()
                } finally {
                    dev.destroy()
                }
                val pageArea = pw * ph
                var thumb: IntArray? = null
                var thumbW = 0
                var thumbH = 0
                var thumbScale = 1f
                for (r in dev.rects) {
                    // Keep only the part on the page.
                    val clipped = RectF(r)
                    if (!clipped.intersect(b.x0, b.y0, b.x1, b.y1)) continue
                    if (clipped.width() * clipped.height() >= pageArea * BIG_IMAGE_FRACTION) {
                        // A big picture: decide from its colours whether it is a scanned page
                        // (paper + ink, which should go dark) or a real photo (kept original).
                        if (thumb == null) {
                            thumbW = THUMB_WIDTH
                            thumbScale = thumbW / pw
                            thumbH = (ph * thumbScale).toInt().coerceAtLeast(1)
                            val cookie = Cookie()
                            val bmp = try {
                                render(page, thumbW, thumbH, 0, 0, thumbW, thumbH, cookie)
                            } finally {
                                cookie.destroy()
                            }
                            if (bmp != null) {
                                val px = IntArray(thumbW * thumbH)
                                bmp.getPixels(px, 0, thumbW, 0, 0, thumbW, thumbH)
                                bmp.recycle()
                                thumb = px
                            }
                        }
                        val px = thumb
                        if (px != null) {
                            val l = (clipped.left * thumbScale).toInt().coerceIn(0, thumbW - 1)
                            val t = (clipped.top * thumbScale).toInt().coerceIn(0, thumbH - 1)
                            val rr = (clipped.right * thumbScale).toInt().coerceIn(l + 1, thumbW)
                            val bb = (clipped.bottom * thumbScale).toInt().coerceIn(t + 1, thumbH)
                            if (isScanLike(px, thumbW, l, t, rr, bb)) continue
                        }
                    }
                    result.add(clipped)
                }
            } finally {
                p.destroy()
            }
        } catch (_: Throwable) {
            // no picture info: the whole page is simply darkened
        }
        imageCache.put(page, result)
        return result
    }

    /** Text positions and links of one page (cached). */
    @Synchronized
    fun pageInfo(page: Int): PageInfo {
        infoCache.get(page)?.let { return it }
        val p = doc.loadPage(page)
        try {
            val text = ocrTexts[page] ?: extractText(p)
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

    // ── Annotations (highlight, underline, notes) ───────────────────────────

    /** True once the user has added or removed an annotation that is not saved yet. */
    @Volatile
    var modified = false
        private set

    fun canAnnotate(): Boolean = doc is PDFDocument

    private fun withPdfPage(page: Int, block: (PDFPage) -> Unit) {
        val p = doc.loadPage(page)
        try {
            val pdfPage = p as? PDFPage ?: throw IllegalStateException("Not a PDF page")
            block(pdfPage)
            pdfPage.update()
        } finally {
            p.destroy()
        }
    }

    /** Adds a highlight/underline/strike-out over [rects] (PDF points, one per line). */
    @Synchronized
    fun addMarkup(page: Int, rects: List<RectF>, kind: Markup) {
        if (rects.isEmpty()) return
        withPdfPage(page) { p ->
            val type = when (kind) {
                Markup.HIGHLIGHT -> PDFAnnotation.TYPE_HIGHLIGHT
                Markup.UNDERLINE -> PDFAnnotation.TYPE_UNDERLINE
                Markup.STRIKEOUT -> PDFAnnotation.TYPE_STRIKE_OUT
            }
            val annot = p.createAnnotation(type)
            annot.setQuadPoints(
                rects.map { r -> Quad(r.left, r.top, r.right, r.top, r.left, r.bottom, r.right, r.bottom) }.toTypedArray()
            )
            annot.setColor(
                when (kind) {
                    Markup.HIGHLIGHT -> floatArrayOf(1f, 0.85f, 0f)
                    Markup.UNDERLINE -> floatArrayOf(0.13f, 0.59f, 0.95f)
                    Markup.STRIKEOUT -> floatArrayOf(0.9f, 0.2f, 0.2f)
                }
            )
            annot.update()
        }
        modified = true
    }

    /** Adds a sticky note icon at ([x], [y]) in PDF points. */
    @Synchronized
    fun addNote(page: Int, x: Float, y: Float, text: String) {
        withPdfPage(page) { p ->
            val annot = p.createAnnotation(PDFAnnotation.TYPE_TEXT)
            annot.setRect(Rect(x, y, x + 20f, y + 20f))
            annot.setContents(text)
            annot.setColor(floatArrayOf(1f, 0.85f, 0f))
            annot.update()
        }
        modified = true
    }

    /** The annotation under ([x], [y]) in PDF points, if any (the last one drawn wins). */
    @Synchronized
    fun annotationAt(page: Int, x: Float, y: Float): AnnotationHit? {
        if (doc !is PDFDocument) return null
        val p = doc.loadPage(page)
        try {
            val annots = (p as? PDFPage)?.annotations ?: return null
            for (i in annots.indices.reversed()) {
                val a = annots[i]
                val b = a.bounds
                if (x >= b.x0 - 2 && x <= b.x1 + 2 && y >= b.y0 - 2 && y <= b.y1 + 2) {
                    val type = a.type
                    if (type == PDFAnnotation.TYPE_TEXT || type == PDFAnnotation.TYPE_HIGHLIGHT ||
                        type == PDFAnnotation.TYPE_UNDERLINE || type == PDFAnnotation.TYPE_STRIKE_OUT ||
                        type == PDFAnnotation.TYPE_SQUIGGLY
                    ) {
                        return AnnotationHit(i, type, a.contents ?: "")
                    }
                }
            }
            return null
        } finally {
            p.destroy()
        }
    }

    @Synchronized
    fun deleteAnnotation(page: Int, index: Int) {
        withPdfPage(page) { p ->
            val annots = p.annotations ?: return@withPdfPage
            if (index in annots.indices) p.deleteAnnotation(annots[index])
        }
        modified = true
    }

    @Synchronized
    fun setAnnotationText(page: Int, index: Int, text: String) {
        withPdfPage(page) { p ->
            val annots = p.annotations ?: return@withPdfPage
            if (index in annots.indices) {
                annots[index].setContents(text)
                annots[index].update()
            }
        }
        modified = true
    }

    /**
     * Writes the document (with annotations) to [file]. Tries a quick "incremental" save first
     * (keeps the original file intact and only adds changes), then a full save.
     */
    @Synchronized
    fun saveTo(file: File) {
        val pdf = doc as? PDFDocument ?: throw IllegalStateException("Not a PDF")
        try {
            pdf.save(file.absolutePath, "incremental")
        } catch (_: Throwable) {
            pdf.save(file.absolutePath, "garbage=compact")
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
        private const val BIG_IMAGE_FRACTION = 0.55f
        private const val THUMB_WIDTH = 320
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
