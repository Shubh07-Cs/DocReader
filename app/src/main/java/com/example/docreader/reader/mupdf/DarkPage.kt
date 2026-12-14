package com.example.docreader.reader.mupdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import java.util.BitSet
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * "Dark pages" mode for a rendered page image (only used when the user turns it on).
 *
 * - Plain page and text: soft dark background (#141416) with off-white text (#E4E4E7).
 * - Coloured text, shapes and charts: lightness is flipped but hue and saturation are kept.
 * - Picture areas reported by MuPDF: kept in their original colours.
 * - White margins around a picture (rounded corners, padding) are darkened, but only when a
 *   good part of the picture's edge really is plain white, so bright photos are not eaten into.
 *
 * Colours are converted through a ready-made table (64 levels per channel, about 1 MB, built
 * once on first use), and the image is processed in strips, so memory use stays small.
 */
object DarkPage {

    /** A picture area in bitmap pixels. The flags say which sides are the picture's real edges. */
    class Area(val rect: Rect, val left: Boolean, val top: Boolean, val right: Boolean, val bottom: Boolean)

    val BACKGROUND: Int = Color.rgb(0x14, 0x14, 0x16)
    private val FOREGROUND: Int = Color.rgb(0xE4, 0xE4, 0xE7)
    private const val GAMMA = 0.85f
    private const val MAX_PEEL_PIXELS = 1_500_000

    private class Kept(val rect: Rect, val peeled: BitSet?)

    @Volatile
    private var table: IntArray? = null

    private fun lut(): IntArray {
        table?.let { return it }
        synchronized(this) {
            table?.let { return it }
            val t = buildTable()
            table = t
            return t
        }
    }

    /** Converts [bmp] in place and returns it. */
    fun convert(bmp: Bitmap, areas: List<Area>): Bitmap {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return bmp
        val kept = ArrayList<Kept>(areas.size)
        for (a in areas) {
            if (a.rect.width() < 4 || a.rect.height() < 4) continue
            val peeled = try {
                peel(bmp, a)
            } catch (_: Throwable) {
                null
            }
            kept.add(Kept(a.rect, peeled))
        }

        val t = lut()
        val stripRows = max(1, min(h, 262_144 / w))
        val buf = IntArray(w * stripRows)
        val rowArea = IntArray(w)
        var y0 = 0
        while (y0 < h) {
            val rows = min(stripRows, h - y0)
            bmp.getPixels(buf, 0, w, 0, y0, w, rows)
            for (ry in 0 until rows) {
                val y = y0 + ry
                var anyArea = false
                if (kept.isNotEmpty()) {
                    java.util.Arrays.fill(rowArea, 0)
                    for (k in kept.indices) {
                        val r = kept[k].rect
                        if (y >= r.top && y < r.bottom) {
                            java.util.Arrays.fill(rowArea, r.left, r.right, k + 1)
                            anyArea = true
                        }
                    }
                }
                val base = ry * w
                for (x in 0 until w) {
                    if (anyArea) {
                        val ai = rowArea[x]
                        if (ai != 0) {
                            val kp = kept[ai - 1]
                            val pe = kp.peeled
                            val r = kp.rect
                            if (pe == null || !pe.get((y - r.top) * r.width() + (x - r.left))) continue
                        }
                    }
                    val p = buf[base + x]
                    val idx = (((p ushr 18) and 0x3F) shl 12) or (((p ushr 10) and 0x3F) shl 6) or ((p ushr 2) and 0x3F)
                    buf[base + x] = (p and 0xFF000000.toInt()) or t[idx]
                }
            }
            bmp.setPixels(buf, 0, w, 0, y0, w, rows)
            y0 += rows
        }
        return bmp
    }

    // ── White-margin peeling ─────────────────────────────────────────────────

    private fun isPaperWhite(p: Int): Boolean {
        val r = (p ushr 16) and 0xFF
        val g = (p ushr 8) and 0xFF
        val b = p and 0xFF
        val mn = min(r, min(g, b))
        val mx = max(r, max(g, b))
        return mn >= 235 && mx - mn <= 14
    }

    /** Returns the white pixels (connected to the picture's real edges) to darken, or null. */
    private fun peel(bmp: Bitmap, a: Area): BitSet? {
        val r = a.rect
        val w = r.width()
        val h = r.height()

        // Only peel when at least a quarter of the real edge is plain white.
        val rowBuf = IntArray(max(w, h))
        var total = 0
        var white = 0
        fun countRow(y: Int) {
            bmp.getPixels(rowBuf, 0, w, r.left, y, w, 1)
            for (i in 0 until w) {
                total++
                if (isPaperWhite(rowBuf[i])) white++
            }
        }
        fun countCol(x: Int) {
            bmp.getPixels(rowBuf, 0, 1, x, r.top, 1, h)
            for (i in 0 until h) {
                total++
                if (isPaperWhite(rowBuf[i])) white++
            }
        }
        if (a.top) countRow(r.top)
        if (a.bottom) countRow(r.bottom - 1)
        if (a.left) countCol(r.left)
        if (a.right) countCol(r.right - 1)
        if (total == 0 || white * 4 < total) return null

        val seen = BitSet(w * h)
        var queue = IntArray(4096)
        var head = 0
        var tail = 0
        var visited = 0
        fun push(x: Int, y: Int) {
            val i = (y - r.top) * w + (x - r.left)
            if (seen.get(i)) return
            if (!isPaperWhite(bmp.getPixel(x, y))) return
            seen.set(i)
            if (tail == queue.size) {
                if (head > 0) {
                    System.arraycopy(queue, head, queue, 0, tail - head)
                    tail -= head
                    head = 0
                } else {
                    queue = queue.copyOf(queue.size * 2)
                }
            }
            queue[tail++] = i
        }
        if (a.top) for (x in r.left until r.right) push(x, r.top)
        if (a.bottom) for (x in r.left until r.right) push(x, r.bottom - 1)
        if (a.left) for (y in r.top until r.bottom) push(r.left, y)
        if (a.right) for (y in r.top until r.bottom) push(r.right - 1, y)
        while (head < tail && visited < MAX_PEEL_PIXELS) {
            val i = queue[head++]
            visited++
            val x = r.left + i % w
            val y = r.top + i / w
            if (x > r.left) push(x - 1, y)
            if (x < r.right - 1) push(x + 1, y)
            if (y > r.top) push(x, y - 1)
            if (y < r.bottom - 1) push(x, y + 1)
        }
        return seen
    }

    // ── Colour table ─────────────────────────────────────────────────────────

    private fun buildTable(): IntArray {
        val gammaLut = FloatArray(256) { (it / 255f).pow(GAMMA) }
        val bgR = Color.red(BACKGROUND).toFloat()
        val bgG = Color.green(BACKGROUND).toFloat()
        val bgB = Color.blue(BACKGROUND).toFloat()
        val fgR = Color.red(FOREGROUND).toFloat()
        val fgG = Color.green(FOREGROUND).toFloat()
        val fgB = Color.blue(FOREGROUND).toFloat()
        val bgLuma = (0.2126f * bgR + 0.7152f * bgG + 0.0722f * bgB) / 255f
        val fgLuma = (0.2126f * fgR + 0.7152f * fgG + 0.0722f * fgB) / 255f
        val minL = max(bgLuma + 0.16f, 0.24f)
        val maxL = max(min(fgLuma - 0.16f, 0.68f), minL)

        val t = IntArray(64 * 64 * 64)
        for (r6 in 0 until 64) for (g6 in 0 until 64) for (b6 in 0 until 64) {
            val r = r6 * 255 / 63
            val g = g6 * 255 / 63
            val b = b6 * 255 / 63
            val mx = max(r, max(g, b))
            val mn = min(r, min(g, b))
            val out: Int
            if (mx - mn <= 5) {
                // Grey, black and white: blend between the dark background and the light text colour.
                val luma = (r * 54 + g * 183 + b * 19) ushr 8
                val k = gammaLut[255 - luma]
                out = rgb(bgR + (fgR - bgR) * k, bgG + (fgG - bgG) * k, bgB + (fgB - bgB) * k)
            } else {
                // Coloured: keep hue and saturation, flip lightness.
                val rf = r / 255f
                val gf = g / 255f
                val bf = b / 255f
                val mxf = mx / 255f
                val mnf = mn / 255f
                val d = mxf - mnf
                val l = (mxf + mnf) / 2f
                val s = if (l > 0.5f) d / (2f - mxf - mnf) else d / (mxf + mnf)
                var hue = when (mx) {
                    r -> (gf - bf) / d + (if (g < b) 6f else 0f)
                    g -> (bf - rf) / d + 2f
                    else -> (rf - gf) / d + 4f
                }
                if (hue >= 6f) hue -= 6f
                if (hue < 0f) hue += 6f
                val luma = 0.2126f * rf + 0.7152f * gf + 0.0722f * bf
                val inv = gammaLut[((1f - luma) * 255f).roundToInt().coerceIn(0, 255)]
                val outL = (0.55f * (1f - l) + 0.45f * inv).coerceIn(minL, maxL)
                val c = (1f - abs(2f * outL - 1f)) * s
                val x = c * (1f - abs(hue % 2f - 1f))
                val m = outL - c / 2f
                var cr = 0f
                var cg = 0f
                var cb = 0f
                when (hue.toInt().coerceIn(0, 5)) {
                    0 -> { cr = c; cg = x }
                    1 -> { cr = x; cg = c }
                    2 -> { cg = c; cb = x }
                    3 -> { cg = x; cb = c }
                    4 -> { cr = x; cb = c }
                    else -> { cr = c; cb = x }
                }
                out = rgb((cr + m) * 255f, (cg + m) * 255f, (cb + m) * 255f)
            }
            t[(r6 shl 12) or (g6 shl 6) or b6] = out
        }
        return t
    }

    private fun rgb(r: Float, g: Float, b: Float): Int =
        (r.roundToInt().coerceIn(0, 255) shl 16) or
            (g.roundToInt().coerceIn(0, 255) shl 8) or
            b.roundToInt().coerceIn(0, 255)
}
