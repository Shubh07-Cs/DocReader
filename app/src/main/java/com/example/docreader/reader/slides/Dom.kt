package com.example.docreader.reader.slides

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

/** Small helpers for reading Office XML with the platform DOM parser (prefix-agnostic). */
internal val Element.ln: String get() = (localName ?: nodeName).substringAfter(':')

internal fun Element.kids(): List<Element> {
    val out = ArrayList<Element>()
    var n = firstChild
    while (n != null) { if (n.nodeType == Node.ELEMENT_NODE) out.add(n as Element); n = n.nextSibling }
    return out
}

internal fun Element.kids(name: String): List<Element> = kids().filter { it.ln == name }
internal fun Element.kid(name: String): Element? {
    var n = firstChild
    while (n != null) { if (n.nodeType == Node.ELEMENT_NODE && (n as Element).ln == name) return n; n = n.nextSibling }
    return null
}
internal fun Element.path(vararg names: String): Element? {
    var e: Element? = this
    for (n in names) e = e?.kid(n) ?: return null
    return e
}

/** Attribute by local name, ignoring any prefix. */
internal fun Element.at(name: String): String? {
    val attrs = attributes ?: return null
    for (i in 0 until attrs.length) {
        val a = attrs.item(i)
        val l = (a.localName ?: a.nodeName).substringAfter(':')
        if (l == name && !a.nodeName.startsWith("xmlns")) return a.nodeValue
    }
    return null
}
internal fun Element.num(name: String): Double? = at(name)?.toDoubleOrNull()

private val REL_NS = setOf(
    "http://schemas.openxmlformats.org/officeDocument/2006/relationships",
    "http://purl.oclc.org/ooxml/officeDocument/relationships",
)

/**
 * A relationship attribute such as r:id or r:embed. Elements like <p:sldId id="256" r:id="rId2"/>
 * also have a plain attribute with the same name, so this reads only the relationship one.
 */
internal fun Element.relAttr(name: String): String? {
    val attrs = attributes ?: return null
    for (i in 0 until attrs.length) {
        val a = attrs.item(i)
        val l = (a.localName ?: a.nodeName).substringAfter(':')
        if (l != name) continue
        if (a.namespaceURI in REL_NS || a.nodeName.startsWith("r:")) return a.nodeValue
    }
    return null
}

/** First descendant with this local name. */
internal fun Element.deep(name: String): Element? {
    for (k in kids()) { if (k.ln == name) return k; k.deep(name)?.let { return it } }
    return null
}
internal fun Element.deepAll(name: String, out: MutableList<Element> = ArrayList()): List<Element> {
    for (k in kids()) { if (k.ln == name) out.add(k); k.deepAll(name, out) }
    return out
}

/** All text of <a:t> descendants. */
internal fun Element.allText(): String = deepAll("t").joinToString("") { it.textContent ?: "" }

internal class Rel(val type: String, val target: String, val external: Boolean)

/** Reads parts of an Office (zip) package on demand. */
internal class Pkg(private val zip: ZipFile) {
    private val xmlCache = HashMap<String, Element?>()
    private val relCache = HashMap<String, Map<String, Rel>>()

    private val factory: DocumentBuilderFactory = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        try { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) } catch (_: Throwable) {}
        try { isExpandEntityReferences = false } catch (_: Throwable) {}
    }

    fun has(path: String) = zip.getEntry(path) != null

    fun bytes(path: String): ByteArray? = try {
        zip.getEntry(path)?.let { e -> zip.getInputStream(e).use { it.readBytes() } }
    } catch (_: Throwable) { null }

    fun text(path: String): String? = bytes(path)?.toString(Charsets.UTF_8)

    fun xml(path: String): Element? = xmlCache.getOrPut(path) {
        try {
            val b = bytes(path) ?: return@getOrPut null
            factory.newDocumentBuilder().parse(ByteArrayInputStream(b)).documentElement
        } catch (_: Throwable) { null }
    }

    fun rels(part: String): Map<String, Rel> = relCache.getOrPut(part) {
        val dir = part.substringBeforeLast('/', "")
        val name = part.substringAfterLast('/')
        val relPath = (if (dir.isEmpty()) "" else "$dir/") + "_rels/$name.rels"
        val root = xml(relPath) ?: return@getOrPut emptyMap()
        val out = HashMap<String, Rel>()
        for (r in root.kids("Relationship")) {
            val id = r.at("Id") ?: continue
            val target = r.at("Target") ?: continue
            val ext = r.at("TargetMode") == "External"
            out[id] = Rel(r.at("Type") ?: "", if (ext) target else resolve(dir, target), ext)
        }
        out
    }

    fun rel(part: String, id: String?): Rel? = id?.let { rels(part)[it] }
    fun relOfType(part: String, suffix: String): Rel? = rels(part).values.firstOrNull { it.type.endsWith(suffix) }

    companion object {
        fun resolve(dir: String, target: String): String {
            if (target.startsWith("/")) return target.trimStart('/')
            val parts = ArrayList<String>()
            if (dir.isNotEmpty()) parts.addAll(dir.split('/'))
            for (seg in target.split('/')) {
                when (seg) { ".." -> if (parts.isNotEmpty()) parts.removeAt(parts.size - 1); ".", "" -> {}; else -> parts.add(seg) }
            }
            return parts.joinToString("/")
        }
    }
}
