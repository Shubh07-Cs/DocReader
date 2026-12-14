package com.example.docreader.data

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/**
 * Works out what a file really is for "Open with": first from its name, then from its type,
 * and finally from its first bytes (many file managers send unknown files as
 * application/octet-stream).
 */
object FileTypeDetector {

    private val BY_EXT = mapOf(
        "pdf" to FileType.PDF,
        "doc" to FileType.WORD, "docx" to FileType.WORD, "docm" to FileType.WORD, "dot" to FileType.WORD, "dotx" to FileType.WORD, "dotm" to FileType.WORD,
        "xls" to FileType.SHEETS, "xlsx" to FileType.SHEETS, "xlsm" to FileType.SHEETS, "xlt" to FileType.SHEETS, "xltx" to FileType.SHEETS,
        "xltm" to FileType.SHEETS, "csv" to FileType.SHEETS, "tsv" to FileType.SHEETS,
        "ppt" to FileType.SLIDES, "pptx" to FileType.SLIDES, "pptm" to FileType.SLIDES, "pps" to FileType.SLIDES, "ppsx" to FileType.SLIDES,
        "ppsm" to FileType.SLIDES, "pot" to FileType.SLIDES, "potx" to FileType.SLIDES, "potm" to FileType.SLIDES,
        "odt" to FileType.ODT, "ott" to FileType.ODT, "ods" to FileType.ODS, "ots" to FileType.ODS, "odp" to FileType.ODP, "otp" to FileType.ODP,
        "epub" to FileType.EPUB, "mobi" to FileType.MOBI, "azw" to FileType.MOBI, "azw3" to FileType.MOBI, "prc" to FileType.MOBI,
        "cbz" to FileType.CBZ, "cbr" to FileType.CBR, "djvu" to FileType.DJVU, "djv" to FileType.DJVU,
        "md" to FileType.MARKDOWN, "markdown" to FileType.MARKDOWN, "rtf" to FileType.RTF, "json" to FileType.JSON, "xml" to FileType.XML,
        "html" to FileType.HTML, "htm" to FileType.HTML, "xhtml" to FileType.HTML,
        "txt" to FileType.TEXT, "text" to FileType.TEXT, "log" to FileType.TEXT, "ini" to FileType.TEXT, "yaml" to FileType.TEXT,
        "yml" to FileType.TEXT, "conf" to FileType.TEXT, "properties" to FileType.TEXT,
    )

    private val BY_MIME = listOf(
        "pdf" to FileType.PDF,
        "opendocument.text" to FileType.ODT, "opendocument.spreadsheet" to FileType.ODS, "opendocument.presentation" to FileType.ODP,
        "epub" to FileType.EPUB, "mobipocket" to FileType.MOBI, "amazon.ebook" to FileType.MOBI,
        "comicbook+zip" to FileType.CBZ, "x-cbz" to FileType.CBZ, "comicbook-rar" to FileType.CBR, "x-cbr" to FileType.CBR,
        "djvu" to FileType.DJVU,
        "msword" to FileType.WORD, "wordprocessingml" to FileType.WORD, "ms-word" to FileType.WORD,
        "ms-excel" to FileType.SHEETS, "spreadsheetml" to FileType.SHEETS, "csv" to FileType.SHEETS, "comma-separated" to FileType.SHEETS,
        "tab-separated" to FileType.SHEETS,
        "ms-powerpoint" to FileType.SLIDES, "presentationml" to FileType.SLIDES,
        "markdown" to FileType.MARKDOWN, "rtf" to FileType.RTF, "json" to FileType.JSON, "html" to FileType.HTML, "xml" to FileType.XML,
        "text/" to FileType.TEXT,
    )

    fun detect(context: Context, uri: Uri, name: String?, mime: String?): FileType {
        val ext = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
        BY_EXT[ext]?.let { return it }
        val m = mime?.lowercase().orEmpty()
        if (m.isNotEmpty() && m != "application/octet-stream") BY_MIME.firstOrNull { m.contains(it.first) }?.let { return it.second }
        return try { sniff(context, uri) } catch (_: Throwable) { FileType.UNKNOWN }
    }

    private fun sniff(context: Context, uri: Uri): FileType {
        val head = context.contentResolver.openInputStream(uri)?.use { s ->
            val b = ByteArray(4096); var n = 0
            while (n < b.size) { val r = s.read(b, n, b.size - n); if (r < 0) break; n += r }
            b.copyOf(n)
        } ?: return FileType.UNKNOWN
        if (head.isEmpty()) return FileType.UNKNOWN
        val ascii = String(head, 0, minOf(head.size, 1024), Charsets.ISO_8859_1)
        fun at(i: Int, s: String) = head.size >= i + s.length && String(head, i, s.length, Charsets.ISO_8859_1) == s
        return when {
            at(0, "%PDF") || ascii.take(1024).contains("%PDF-") -> FileType.PDF
            at(0, "AT&TFORM") -> FileType.DJVU
            at(0, "Rar!") -> FileType.CBR
            at(60, "BOOKMOBI") || at(60, "TEXtREAd") -> FileType.MOBI
            at(0, "{\\rtf") -> FileType.RTF
            at(0, "PK") -> zip(context, uri)
            head.size >= 4 && (head[0].toInt() and 0xFF) == 0xD0 && (head[1].toInt() and 0xFF) == 0xCF -> ole(context, uri)
            else -> text(head)
        }
    }

    /** Looks inside a ZIP to see which kind of document it is. */
    private fun zip(context: Context, uri: Uri): FileType {
        var hasImages = false; var other = false
        var mimetype: String? = null
        context.contentResolver.openInputStream(uri)?.use { s ->
            ZipInputStream(s).use { z ->
                var e = z.nextEntry; var count = 0
                while (e != null && count++ < 400) {
                    val n = e.name
                    when {
                        n == "mimetype" -> mimetype = z.readBytes().toString(Charsets.US_ASCII).trim()
                        n == "word/document.xml" -> return FileType.WORD
                        n == "xl/workbook.xml" -> return FileType.SHEETS
                        n == "ppt/presentation.xml" -> return FileType.SLIDES
                        n.lowercase().let { it.endsWith(".jpg") || it.endsWith(".jpeg") || it.endsWith(".png") || it.endsWith(".webp") || it.endsWith(".gif") } -> hasImages = true
                        !e.isDirectory && !n.endsWith(".xml") && !n.endsWith(".txt") -> other = true
                    }
                    if (mimetype != null) break
                    e = z.nextEntry
                }
            }
        }
        val mt = mimetype ?: ""
        return when {
            mt.contains("epub") -> FileType.EPUB
            mt.contains("opendocument.text") -> FileType.ODT
            mt.contains("opendocument.spreadsheet") -> FileType.ODS
            mt.contains("opendocument.presentation") -> FileType.ODP
            hasImages && !other -> FileType.CBZ
            else -> FileType.UNKNOWN
        }
    }

    private fun ole(context: Context, uri: Uri): FileType {
        val tmp = File(context.cacheDir, "sniff_${System.nanoTime()}.bin")
        try {
            context.contentResolver.openInputStream(uri)?.use { i -> tmp.outputStream().use { i.copyTo(it) } } ?: return FileType.UNKNOWN
            org.apache.poi.poifs.filesystem.POIFSFileSystem(tmp, true).use { fs ->
                val r = fs.root
                return when {
                    r.hasEntry("WordDocument") -> FileType.WORD
                    r.hasEntry("Workbook") || r.hasEntry("Book") -> FileType.SHEETS
                    r.hasEntry("PowerPoint Document") -> FileType.SLIDES
                    r.hasEntry("EncryptionInfo") -> FileType.WORD   // encrypted Office file: the Word loader handles all three kinds' passwords
                    else -> FileType.UNKNOWN
                }
            }
        } finally { tmp.delete() }
    }

    /** Mostly printable text → plain text (or JSON/XML/Markdown by its start). */
    private fun text(head: ByteArray): FileType {
        var bad = 0
        for (b in head) { val c = b.toInt() and 0xFF; if (c < 9 || (c in 14..31)) bad++ }
        if (bad > head.size / 50) return FileType.UNKNOWN
        val t = String(head, Charsets.UTF_8).trimStart('﻿', ' ', '\n', '\r', '\t')
        return when {
            t.startsWith("<?xml") -> FileType.XML
            t.startsWith("<!DOCTYPE html", true) || t.startsWith("<html", true) -> FileType.HTML
            t.startsWith("{") || t.startsWith("[") -> FileType.JSON
            t.startsWith("# ") -> FileType.MARKDOWN
            else -> FileType.TEXT
        }
    }
}
