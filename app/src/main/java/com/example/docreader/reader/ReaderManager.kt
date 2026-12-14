package com.example.docreader.reader

import androidx.fragment.app.Fragment
import com.example.docreader.data.FileType
import com.example.docreader.reader.mupdf.MuPdfReaderEngine
import com.example.docreader.reader.sheets.SheetReaderEngine

object ReaderManager {

    /** Set to false to go back to the old PDF reader (AndroidPdfViewer + PdfBox). */

    fun getEngine(fileType: FileType, parentFragment: Fragment): ReaderEngine {
        return when (fileType) {
            FileType.TEXT, FileType.MARKDOWN, FileType.JSON, FileType.XML, FileType.RTF -> TextReaderEngine()
            FileType.PDF -> MuPdfReaderEngine(parentFragment)
            FileType.EPUB, FileType.MOBI, FileType.CBZ -> MuPdfReaderEngine(parentFragment)
            FileType.SHEETS, FileType.ODS -> SheetReaderEngine()
            FileType.WORD, FileType.ODT, FileType.SLIDES, FileType.ODP, FileType.HTML -> OfficeReaderEngine()
            FileType.CBR -> ComicReaderEngine()
            else -> UnsupportedReaderEngine()
        }
    }
}