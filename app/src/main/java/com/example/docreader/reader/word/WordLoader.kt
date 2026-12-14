package com.example.docreader.reader.word

import android.content.Context
import android.net.Uri
import org.apache.poi.EncryptedDocumentException
import org.apache.poi.hssf.record.crypto.Biff8EncryptionKey
import org.apache.poi.hwpf.HWPFDocument
import org.apache.poi.hwpf.OldWordFileFormatException
import org.apache.poi.poifs.crypt.Decryptor
import org.apache.poi.poifs.crypt.EncryptionInfo
import org.apache.poi.poifs.filesystem.POIFSFileSystem
import org.apache.poi.xwpf.usermodel.XWPFDocument
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream

/** Thrown when the file needs a password (or the one given was wrong). */
class PasswordNeededException : Exception()

/**
 * Opens anything that claims to be a Word file and turns it into a paged HTML file.
 * The real format is detected from the file's first bytes, not its name.
 */
object WordLoader {

    private enum class Kind { ZIP, OLE, RTF, HTML, UNKNOWN }

    /**
     * Converts the file and writes `index.html` (plus pictures) into [outDir].
     * Returns the HTML file. Throws [PasswordNeededException] when a password is required.
     */
    fun load(context: Context, uri: Uri, outDir: File, password: String?): File {
        val open: () -> InputStream = {
            context.contentResolver.openInputStream(uri) ?: throw IllegalStateException("Cannot open the file")
        }
        val html: String = when (sniff(open)) {
            Kind.ZIP -> zipDoc(open, outDir)
            Kind.OLE -> ole(open, password, outDir)
            Kind.RTF -> WordHtml.plainText(RtfText.toText(open().use { String(it.readBytes(), Charsets.ISO_8859_1) }))
            Kind.HTML -> open().use { String(it.readBytes(), Charsets.UTF_8) }
            Kind.UNKNOWN -> WordHtml.message(
                "This file can't be opened",
                "It doesn't look like a Word document, or it may be damaged."
            )
        }
        val file = File(outDir, "index.html")
        file.writeText(html, Charsets.UTF_8)
        return file
    }

    private fun sniff(open: () -> InputStream): Kind {
        val head = ByteArray(8)
        val n = open().use { s -> BufferedInputStream(s).read(head) }
        if (n < 4) return Kind.UNKNOWN
        if (head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()) return Kind.ZIP
        if ((head[0].toInt() and 0xFF) == 0xD0 && (head[1].toInt() and 0xFF) == 0xCF &&
            (head[2].toInt() and 0xFF) == 0x11 && (head[3].toInt() and 0xFF) == 0xE0
        ) return Kind.OLE
        val text = String(head, 0, n, Charsets.ISO_8859_1).trimStart('﻿', 'ï', '»', '¿', ' ', '\r', '\n', '\t')
        if (text.startsWith("{\\rtf")) return Kind.RTF
        if (text.startsWith("<")) return Kind.HTML
        return Kind.UNKNOWN
    }

    /** .docx family, or an OpenDocument text (.odt/.ott). */
    private fun zipDoc(open: () -> InputStream, outDir: File): String {
        val tmp = File(outDir, "source.zip")
        open().use { i -> tmp.outputStream().use { i.copyTo(it) } }
        try {
            java.util.zip.ZipFile(tmp).use { z ->
                if (z.getEntry("word/document.xml") == null && com.example.docreader.reader.odf.OdfCheck.isOdf(z)) {
                    if (com.example.docreader.reader.odf.OdfCheck.encrypted(z))
                        return WordHtml.message("Password-protected document", "Password-protected OpenDocument files aren't supported yet.")
                    return try {
                        com.example.docreader.reader.odf.OdtHtml(com.example.docreader.reader.slides.Pkg(z), outDir).convert()
                    } catch (e: OutOfMemoryError) { throw e } catch (_: Throwable) {
                        WordHtml.message("This document can't be opened", "The file may be damaged.")
                    }
                }
            }
        } finally { tmp.delete() }
        return docx(open, outDir)
    }

    private fun docx(open: () -> InputStream, outDir: File): String = open().use { stream ->
        try {
            XWPFDocument(stream).use { DocxHtml(it, outDir).convert() }
        } catch (e: Throwable) {
            val strict = (e.message ?: "").contains("Strict", ignoreCase = true)
            WordHtml.message(
                "This document can't be opened",
                if (strict) "It is saved in \"Strict Open XML\" format, which isn't supported yet. Re-save it in Word as a normal .docx."
                else "The file may be damaged or use features this reader doesn't support yet."
            )
        }
    }

    private fun ole(open: () -> InputStream, password: String?, outDir: File): String {
        // An OLE file is either an old .doc, or a password-protected .docx wrapped in OLE.
        val fs = open().use { POIFSFileSystem(it) }
        fs.use {
            if (fs.root.hasEntry("EncryptionInfo")) {
                val info = EncryptionInfo(fs)
                val d = Decryptor.getInstance(info)
                val ok = if (password == null) d.verifyPassword(Decryptor.DEFAULT_PASSWORD) else d.verifyPassword(password)
                if (!ok) throw PasswordNeededException()
                return d.getDataStream(fs).use { s -> XWPFDocument(s).use { DocxHtml(it, outDir).convert() } }
            }
            if (!fs.root.hasEntry("WordDocument")) {
                return WordHtml.message("This file can't be opened", "It is an Office file, but not a Word document.")
            }
        }
        return try {
            open().use { s -> DocHtml.convert(HWPFDocument(s), outDir) }
        } catch (e: OldWordFileFormatException) {
            open().use { DocHtml.convertWord6(it) }
        } catch (e: EncryptedDocumentException) {
            if (password == null) throw PasswordNeededException()
            try {
                Biff8EncryptionKey.setCurrentUserPassword(password)
                open().use { s -> DocHtml.convert(HWPFDocument(s), outDir) }
            } catch (_: EncryptedDocumentException) {
                throw PasswordNeededException()
            } finally {
                Biff8EncryptionKey.setCurrentUserPassword(null)
            }
        }
    }
}

/** Minimal RTF to plain text (for ".doc" files that are really RTF). */
object RtfText {
    fun toText(rtf: String): String {
        val sb = StringBuilder()
        var depth = 0
        var skipDepth = -1
        var i = 0
        val n = rtf.length
        while (i < n) {
            val c = rtf[i]
            when (c) {
                '{' -> { depth++; i++ }
                '}' -> { if (depth == skipDepth) skipDepth = -1; depth--; i++ }
                '\\' -> {
                    i++
                    if (i >= n) break
                    val d = rtf[i]
                    when {
                        d == '\'' && i + 2 < n -> {
                            val code = rtf.substring(i + 1, i + 3).toIntOrNull(16)
                            if (code != null && skipDepth < 0) sb.append(String(byteArrayOf(code.toByte()), charset("windows-1252")))
                            i += 3
                        }
                        d == '*' -> { if (skipDepth < 0) skipDepth = depth; i++ }
                        d == '\\' || d == '{' || d == '}' -> { if (skipDepth < 0) sb.append(d); i++ }
                        d.isLetter() -> {
                            val start = i
                            while (i < n && rtf[i].isLetter()) i++
                            val word = rtf.substring(start, i)
                            val numStart = i
                            if (i < n && (rtf[i] == '-' || rtf[i].isDigit())) { i++; while (i < n && rtf[i].isDigit()) i++ }
                            val num = rtf.substring(numStart, i).toIntOrNull()
                            if (i < n && rtf[i] == ' ') i++
                            if (word in setOf("fonttbl", "colortbl", "stylesheet", "info", "pict", "header", "footer", "listtable", "listoverridetable", "themedata", "colorschememapping", "datastore", "latentstyles")) {
                                if (skipDepth < 0) skipDepth = depth
                            } else if (skipDepth < 0) {
                                when (word) {
                                    "par", "line", "sect", "page" -> sb.append('\n')
                                    "tab" -> sb.append('\t')
                                    "cell" -> sb.append('\t')
                                    "row" -> sb.append('\n')
                                    "u" -> if (num != null) {
                                        sb.append((if (num < 0) num + 65536 else num).toChar())
                                        if (i < n && rtf[i] == '?') i++
                                    }
                                }
                            }
                        }
                        else -> i++
                    }
                }
                '\r', '\n' -> i++
                else -> { if (skipDepth < 0) sb.append(c); i++ }
            }
        }
        return sb.toString()
    }
}
