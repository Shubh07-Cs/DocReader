package com.example.docreader.reader

import android.content.Context
import android.net.Uri
import android.view.ViewGroup
import android.widget.TextView
import com.example.docreader.data.FileType

class UnsupportedReaderEngine : ReaderEngine {
    override fun load(context: Context, uri: Uri, fileType: FileType, container: ViewGroup) {
        val textView = TextView(context).apply {
            text = if (fileType == FileType.DJVU) {
                "DjVu files aren't supported yet\n\nDjVu needs a separate decoding library that isn't in this version of the app. Support is planned. Until then, you can convert the file to PDF with a free online converter and open the PDF here."
            } else {
                "Unsupported file format."
            }
            textSize = 16f
            setPadding(32, 32, 32, 32)
        }
        container.removeAllViews()
        container.addView(textView)
    }

    override fun onDestroy() { }

    override fun search(query: String) { }

    override fun setOnLoadingStateListener(callback: (isLoading: Boolean) -> Unit) {
        callback(false)
    }
}