package com.example.docreader.reader.mupdf

import android.graphics.RectF
import com.artifex.mupdf.fitz.ColorSpace
import com.artifex.mupdf.fitz.DefaultColorSpaces
import com.artifex.mupdf.fitz.Device
import com.artifex.mupdf.fitz.Image
import com.artifex.mupdf.fitz.Matrix
import com.artifex.mupdf.fitz.Path
import com.artifex.mupdf.fitz.Rect
import com.artifex.mupdf.fitz.Shade
import com.artifex.mupdf.fitz.StrokeState
import com.artifex.mupdf.fitz.Text

/**
 * A MuPDF "device" that draws nothing. It only writes down where every picture on the page
 * is placed (in PDF points), so dark mode can keep those areas in their original colours.
 */
class ImageBoundsDevice : Device() {
    val rects = ArrayList<RectF>()

    override fun fillImage(image: Image?, ctm: Matrix?, alpha: Float, cp: Int) {
        if (ctm == null) return
        // A picture is always drawn into the unit square, moved into place by ctm.
        val r = Rect(0f, 0f, 1f, 1f).transform(ctm)
        if (r.x1 > r.x0 && r.y1 > r.y0) rects.add(RectF(r.x0, r.y0, r.x1, r.y1))
    }

    override fun close() {}
    override fun fillPath(path: Path?, evenOdd: Boolean, ctm: Matrix?, colorspace: ColorSpace?, color: FloatArray?, alpha: Float, colorParams: Int) {}
    override fun strokePath(path: Path?, stroke: StrokeState?, ctm: Matrix?, colorspace: ColorSpace?, color: FloatArray?, alpha: Float, colorParams: Int) {}
    override fun clipPath(path: Path?, evenOdd: Boolean, ctm: Matrix?) {}
    override fun clipStrokePath(path: Path?, stroke: StrokeState?, ctm: Matrix?) {}
    override fun fillText(text: Text?, ctm: Matrix?, colorspace: ColorSpace?, color: FloatArray?, alpha: Float, colorParams: Int) {}
    override fun strokeText(text: Text?, stroke: StrokeState?, ctm: Matrix?, colorspace: ColorSpace?, color: FloatArray?, alpha: Float, colorParams: Int) {}
    override fun clipText(text: Text?, ctm: Matrix?) {}
    override fun clipStrokeText(text: Text?, stroke: StrokeState?, ctm: Matrix?) {}
    override fun ignoreText(text: Text?, ctm: Matrix?) {}
    override fun fillShade(shade: Shade?, ctm: Matrix?, alpha: Float, colorParams: Int) {}
    override fun fillImageMask(image: Image?, ctm: Matrix?, colorspace: ColorSpace?, color: FloatArray?, alpha: Float, colorParams: Int) {}
    override fun clipImageMask(image: Image?, ctm: Matrix?) {}
    override fun popClip() {}
    override fun beginMask(area: Rect?, luminosity: Boolean, colorspace: ColorSpace?, bc: FloatArray?, colorParams: Int) {}
    override fun endMask() {}
    override fun beginGroup(area: Rect?, cs: ColorSpace?, isolated: Boolean, knockout: Boolean, blendmode: Int, alpha: Float) {}
    override fun endGroup() {}
    override fun beginTile(area: Rect?, view: Rect?, xstep: Float, ystep: Float, ctm: Matrix?, id: Int, colorParams: Int): Int = 0
    override fun endTile() {}
    override fun renderFlags(set: Int, clear: Int) {}
    override fun setDefaultColorSpaces(defaultColorSpaces: DefaultColorSpaces?) {}
    override fun beginLayer(name: String?) {}
    override fun endLayer() {}
    override fun beginStructure(structType: Int, mcid: String?, mcidNum: Int) {}
    override fun endStructure() {}
    override fun beginMetatext(type: Int, name: String?) {}
    override fun endMetatext() {}
}
