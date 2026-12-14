package com.example.docreader.reader.mupdf

import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.devanagari.DevanagariTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Reads text from a page image with Google ML Kit (on the phone, no upload).
 * Runs only when the user asks for it. The recognition model is supplied by Google Play
 * services and downloaded the first time it is used, so it does not make the app bigger.
 */
object PageOcr {

    enum class Script { LATIN, DEVANAGARI }

    /** Recognises the text in [bitmap]. [pointsPerPixel] converts bitmap pixels to PDF points. */
    suspend fun recognise(bitmap: Bitmap, script: Script, pointsPerPixel: Float): PageText {
        val recognizer = when (script) {
            Script.LATIN -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            Script.DEVANAGARI -> TextRecognition.getClient(DevanagariTextRecognizerOptions.Builder().build())
        }
        try {
            val result: Text = suspendCancellableCoroutine { cont ->
                recognizer.process(InputImage.fromBitmap(bitmap, 0))
                    .addOnSuccessListener { if (cont.isActive) cont.resume(it) }
                    .addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) }
            }
            return toPageText(result, pointsPerPixel)
        } finally {
            recognizer.close()
        }
    }

    /**
     * ML Kit gives words with boxes. Selection works per character, so each word's box is
     * split evenly between its characters, and a space is added between words.
     */
    private fun toPageText(result: Text, s: Float): PageText {
        val rects = ArrayList<Float>()
        val cps = ArrayList<Int>()
        val lines = ArrayList<Int>()
        val blocks = ArrayList<Int>()
        var lineId = 0
        var blockId = 0

        fun add(l: Float, t: Float, r: Float, b: Float, cp: Int) {
            rects.add(l); rects.add(t); rects.add(r); rects.add(b)
            cps.add(cp)
            lines.add(lineId)
            blocks.add(blockId)
        }

        for (block in result.textBlocks) {
            for (line in block.lines) {
                var prevRight = Float.NaN
                for (element in line.elements) {
                    val box = element.boundingBox ?: continue
                    val l = box.left * s
                    val t = box.top * s
                    val r = box.right * s
                    val b = box.bottom * s
                    if (!prevRight.isNaN() && l > prevRight) add(prevRight, t, l, b, ' '.code)
                    val codePoints = element.text.codePoints().toArray()
                    if (codePoints.isEmpty()) continue
                    val step = (r - l) / codePoints.size
                    for ((i, cp) in codePoints.withIndex()) {
                        add(l + step * i, t, l + step * (i + 1), b, cp)
                    }
                    prevRight = r
                }
                lineId++
            }
            blockId++
        }
        return PageText(rects.toFloatArray(), cps.toIntArray(), lines.toIntArray(), blocks.toIntArray())
    }
}
