package com.example.docreader.reader.slides

import android.content.Context
import android.net.Uri
import com.example.docreader.reader.word.PasswordNeededException
import org.apache.poi.EncryptedDocumentException
import org.apache.poi.hslf.exceptions.EncryptedPowerPointFileException
import org.apache.poi.hssf.record.crypto.Biff8EncryptionKey
import org.apache.poi.poifs.crypt.Decryptor
import org.apache.poi.poifs.crypt.EncryptionInfo
import org.apache.poi.poifs.filesystem.POIFSFileSystem
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * Opens anything that claims to be a PowerPoint file (.pptx/.pptm/.ppsx/.potx, .ppt/.pps/.pot)
 * and writes the slide viewer page into [outDir]. The format is detected from the file's bytes.
 */
object SlideLoader {

    fun load(context: Context, uri: Uri, outDir: File, password: String?, mode: String, notes: Boolean): File {
        val open: () -> InputStream = {
            context.contentResolver.openInputStream(uri) ?: throw IllegalStateException("Cannot open the file")
        }
        val head = ByteArray(8)
        val n = open().use { BufferedInputStream(it).read(head) }
        val zip = n >= 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
        val ole = n >= 4 && (head[0].toInt() and 0xFF) == 0xD0 && (head[1].toInt() and 0xFF) == 0xCF &&
            (head[2].toInt() and 0xFF) == 0x11 && (head[3].toInt() and 0xFF) == 0xE0

        val html = when {
            zip -> {
                val tmp = File(outDir, "source.zip")
                open().use { input -> tmp.outputStream().use { input.copyTo(it) } }
                try { fromZip(tmp, outDir, mode, notes) } finally { tmp.delete() }
            }
            ole -> fromOle(open, password, outDir, mode, notes)
            else -> SlideHtml.message("This file can't be opened", "It doesn't look like a PowerPoint presentation, or it may be damaged.")
        }
        val file = File(outDir, "index.html")
        file.writeText(html, Charsets.UTF_8)
        return file
    }

    private fun fromZip(file: File, outDir: File, mode: String, notes: Boolean): String {
        ZipFile(file).use { zip ->
            if (zip.getEntry("ppt/presentation.xml") == null) {
                if (com.example.docreader.reader.odf.OdfCheck.isOdf(zip)) {
                    if (com.example.docreader.reader.odf.OdfCheck.encrypted(zip))
                        return SlideHtml.message("Password-protected presentation", "Password-protected OpenDocument files aren't supported yet.")
                    return SlideHtml.build(com.example.docreader.reader.odf.OdpHtml(Pkg(zip), outDir).convert(), mode, notes)
                }
                return SlideHtml.message("This file can't be opened", "It isn't a PowerPoint presentation, or it may be damaged.")
            }
            val deck = PptxHtml(zip, outDir).convert()
            return SlideHtml.build(deck, mode, notes)
        }
    }

    private fun fromOle(open: () -> InputStream, password: String?, outDir: File, mode: String, notes: Boolean): String {
        val fs = open().use { POIFSFileSystem(it) }
        fs.use {
            if (fs.root.hasEntry("EncryptionInfo")) {
                // password-protected .pptx stored inside an OLE wrapper
                val info = EncryptionInfo(fs)
                val d = Decryptor.getInstance(info)
                val ok = if (password == null) d.verifyPassword(Decryptor.DEFAULT_PASSWORD) else d.verifyPassword(password)
                if (!ok) throw PasswordNeededException()
                val tmp = File(outDir, "source.zip")
                d.getDataStream(fs).use { input -> tmp.outputStream().use { input.copyTo(it) } }
                return try { fromZip(tmp, outDir, mode, notes) } finally { tmp.delete() }
            }
            if (!fs.root.hasEntry("PowerPoint Document")) {
                return SlideHtml.message("This file can't be opened", "It is an Office file, but not a PowerPoint presentation.")
            }
        }
        return try {
            open().use { SlideHtml.build(PptHtml.open(it, outDir), mode, notes) }
        } catch (e: Throwable) {
            if (e !is EncryptedPowerPointFileException && e !is EncryptedDocumentException) throw e
            if (password == null) throw PasswordNeededException()
            try {
                Biff8EncryptionKey.setCurrentUserPassword(password)
                open().use { SlideHtml.build(PptHtml.open(it, outDir), mode, notes) }
            } catch (_: EncryptedDocumentException) {
                throw PasswordNeededException()
            } finally {
                Biff8EncryptionKey.setCurrentUserPassword(null)
            }
        }
    }
}
