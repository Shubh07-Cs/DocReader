package com.example.docreader.reader.odf

import java.util.zip.ZipFile

internal object OdfCheck {
    /** True when the OpenDocument package is a ZIP with OpenDocument content. */
    fun isOdf(zip: ZipFile): Boolean = zip.getEntry("content.xml") != null && zip.getEntry("META-INF/manifest.xml") != null

    /** Password-protected OpenDocument files encrypt content.xml; we can't read those yet. */
    fun encrypted(zip: ZipFile): Boolean = try {
        zip.getEntry("META-INF/manifest.xml")?.let { e -> zip.getInputStream(e).use { String(it.readBytes()).contains("encryption-data") } } == true
    } catch (_: Throwable) { false }
}
