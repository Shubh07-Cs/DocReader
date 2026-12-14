package com.example.docreader.reader.mupdf

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.provider.MediaStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/** Writing annotated PDFs back to storage, and printing. */
object PdfSaver {

    /**
     * Copies [saved] over the original file at [uri]. If the original can't be written
     * (e.g. it was opened from another app), saves a copy in Downloads instead.
     * Returns a short message for the user.
     */
    fun writeBack(context: Context, saved: File, uri: Uri, displayName: String): String {
        try {
            val out = context.contentResolver.openOutputStream(uri, "wt")
            if (out != null) {
                out.use { o -> FileInputStream(saved).use { it.copyTo(o) } }
                return "Changes saved"
            }
        } catch (_: Throwable) {
            // fall through to "save a copy"
        }
        val name = displayName.removeSuffix(".pdf").removeSuffix(".PDF") + " (annotated).pdf"
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                }
                val target = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("no target")
                context.contentResolver.openOutputStream(target)!!.use { o -> FileInputStream(saved).use { it.copyTo(o) } }
            } else {
                val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
                FileInputStream(saved).use { i -> FileOutputStream(File(dir, name)).use { i.copyTo(it) } }
            }
            "This file can't be changed, so a copy was saved in Downloads: $name"
        } catch (_: Throwable) {
            "Your highlights and notes could not be saved"
        } finally {
            saved.delete()
        }
    }

    /** Sends a PDF to Android's print screen (which also offers "Save as PDF"). */
    fun print(context: Context, jobName: String, open: () -> java.io.InputStream?) {
        val pm = context.getSystemService(Context.PRINT_SERVICE) as PrintManager
        pm.print(jobName, object : PrintDocumentAdapter() {
            override fun onLayout(
                oldAttributes: PrintAttributes?, newAttributes: PrintAttributes?,
                cancellationSignal: CancellationSignal?, callback: LayoutResultCallback, extras: Bundle?
            ) {
                if (cancellationSignal?.isCanceled == true) {
                    callback.onLayoutCancelled()
                    return
                }
                val info = PrintDocumentInfo.Builder(jobName)
                    .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                    .build()
                callback.onLayoutFinished(info, true)
            }

            override fun onWrite(
                pages: Array<out PageRange>?, destination: ParcelFileDescriptor,
                cancellationSignal: CancellationSignal?, callback: WriteResultCallback
            ) {
                try {
                    val input = open() ?: throw IllegalStateException("cannot open")
                    input.use { i -> FileOutputStream(destination.fileDescriptor).use { i.copyTo(it) } }
                    callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                } catch (t: Throwable) {
                    callback.onWriteFailed(t.message)
                }
            }
        }, null)
    }
}
