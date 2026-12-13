package com.example.docreader.reader

import androidx.fragment.app.Fragment
import com.example.docreader.data.FileType
import com.example.docreader.reader.mupdf.MuPdfReaderEngine

object ReaderManager {

    /** Set to false to go back to the old PDF reader (AndroidPdfViewer + PdfBox). */
    private const val USE_MUPDF_FOR_PDF = true

    fun getEngine(fileType: FileType, parentFragment: Fragment): ReaderEngine {
        return when (fileType) {
            FileType.TEXT, FileType.MARKDOWN, FileType.JSON, FileType.XML, FileType.RTF, FileType.ODT, FileType.ODP -> TextReaderEngine()
            FileType.PDF -> if (USE_MUPDF_FOR_PDF) MuPdfReaderEngine(parentFragment) else PdfReaderEngine(parentFragment)
            FileType.WORD, FileType.SLIDES, FileType.SHEETS, FileType.HTML, FileType.ODS, FileType.EPUB, FileType.MOBI -> OfficeReaderEngine()
            FileType.CBZ, FileType.CBR -> ComicReaderEngine()
            else -> UnsupportedReaderEngine()
        }
    }
}