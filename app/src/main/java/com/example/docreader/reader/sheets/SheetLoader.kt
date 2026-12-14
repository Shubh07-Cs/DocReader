package com.example.docreader.reader.sheets

import android.content.Context
import android.net.Uri
import com.example.docreader.reader.word.PasswordNeededException
import org.apache.poi.EncryptedDocumentException
import org.apache.poi.hssf.record.crypto.Biff8EncryptionKey
import org.apache.poi.poifs.crypt.Decryptor
import org.apache.poi.poifs.crypt.EncryptionInfo
import org.apache.poi.poifs.filesystem.POIFSFileSystem
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

class UnsupportedSheetException(message: String) : Exception(message)

/** Opens .xlsx/.xlsm/.xltx, .xls/.xlt, and CSV/TSV. The format is detected from the file's bytes. */
object SheetLoader {

    fun load(context: Context, uri: Uri, outDir: File, password: String?, name: String): WorkbookData {
        val open: () -> InputStream = { context.contentResolver.openInputStream(uri) ?: throw IllegalStateException("Cannot open the file") }
        val head = ByteArray(8)
        val n = open().use { BufferedInputStream(it).read(head) }
        val zip = n >= 2 && head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()
        val ole = n >= 4 && (head[0].toInt() and 0xFF) == 0xD0 && (head[1].toInt() and 0xFF) == 0xCF &&
            (head[2].toInt() and 0xFF) == 0x11 && (head[3].toInt() and 0xFF) == 0xE0
        return when {
            zip -> {
                val tmp = File(outDir, "source.xlsx")
                open().use { i -> tmp.outputStream().use { i.copyTo(it) } }
                try { xlsx(tmp, outDir) } finally { tmp.delete() }
            }
            ole -> ole(open, password, outDir)
            else -> CsvReader.read(open, outDir, name)
        }
    }

    private fun xlsx(file: File, outDir: File): WorkbookData {
        ZipFile(file).use { z ->
            if (z.getEntry("xl/workbook.xml") == null) {
                if (com.example.docreader.reader.odf.OdfCheck.isOdf(z)) {
                    if (com.example.docreader.reader.odf.OdfCheck.encrypted(z)) throw UnsupportedSheetException("Password-protected OpenDocument files aren't supported yet.")
                    return@use
                }
                throw UnsupportedSheetException("It isn't an Excel spreadsheet, or it may be damaged.")
            }
        }
        val isOds = ZipFile(file).use { it.getEntry("xl/workbook.xml") == null }
        if (isOds) return com.example.docreader.reader.odf.OdsReader(file, outDir).read()
        return XlsxReader(file, outDir).read()
    }

    private fun ole(open: () -> InputStream, password: String?, outDir: File): WorkbookData {
        val fs = open().use { POIFSFileSystem(it) }
        fs.use {
            if (fs.root.hasEntry("EncryptionInfo")) {
                val d = Decryptor.getInstance(EncryptionInfo(fs))
                val ok = if (password == null) d.verifyPassword(Decryptor.DEFAULT_PASSWORD) else d.verifyPassword(password)
                if (!ok) throw PasswordNeededException()
                val tmp = File(outDir, "source.xlsx")
                d.getDataStream(fs).use { i -> tmp.outputStream().use { i.copyTo(it) } }
                return try { xlsx(tmp, outDir) } finally { tmp.delete() }
            }
            if (!fs.root.hasEntry("Workbook") && !fs.root.hasEntry("Book")) {
                throw UnsupportedSheetException("It is an Office file, but not an Excel spreadsheet.")
            }
        }
        return try {
            open().use { XlsReader(outDir).read(it) }
        } catch (e: EncryptedDocumentException) {
            if (password == null) throw PasswordNeededException()
            try {
                Biff8EncryptionKey.setCurrentUserPassword(password)
                open().use { XlsReader(outDir).read(it) }
            } catch (_: EncryptedDocumentException) {
                throw PasswordNeededException()
            } finally {
                Biff8EncryptionKey.setCurrentUserPassword(null)
            }
        }
    }
}
