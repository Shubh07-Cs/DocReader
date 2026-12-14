package com.example.docreader.reader

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.docreader.data.FileType
import com.example.docreader.data.room.ReadingProgressRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Text, Markdown, RTF, JSON and XML. Content is shown in blocks inside a list, so even very
 * large files open quickly: plain text is read from disk block by block as you scroll.
 */
class TextReaderEngine : ReaderEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loadJob: Job? = null
    private var searchJob: Job? = null
    private var loadingCallback: ((Boolean) -> Unit)? = null
    private var searchCallback: ((Int, Int) -> Unit)? = null

    private var ctx: Context? = null
    private var rv: RecyclerView? = null
    private var source: Source? = null
    private var mono = false
    private var dark = false
    private var sizeSp = 16f
    private var uriString: String? = null
    private var progress: ReadingProgressRepository? = null
    private var tmpFile: File? = null

    private var matches: List<Pair<Int, Int>> = emptyList()
    private var matchLen = 0
    private var matchAt = -1

    /** The document as numbered blocks of text. */
    private interface Source { val count: Int; fun block(i: Int): CharSequence; fun close() {} }

    private class SpannedSource(private val blocks: List<CharSequence>) : Source {
        override val count get() = blocks.size
        override fun block(i: Int) = blocks[i]
    }

    /** Plain text kept on disk (UTF-8) with an index of block starts. */
    private class FileSource(private val file: File, private val starts: LongArray, private val end: Long) : Source {
        private val raf = RandomAccessFile(file, "r")
        private val cache = LruCache<Int, String>(24)
        override val count get() = starts.size
        @Synchronized override fun block(i: Int): String {
            cache.get(i)?.let { return it }
            val a = starts[i]; val b = if (i + 1 < starts.size) starts[i + 1] else end
            val buf = ByteArray((b - a).toInt())
            raf.seek(a); raf.readFully(buf)
            val s = String(buf, Charsets.UTF_8).removeSuffix("\n")
            cache.put(i, s)
            return s
        }
        override fun close() { try { raf.close() } catch (_: Throwable) {} }
    }

    override fun load(context: Context, uri: Uri, fileType: FileType, container: ViewGroup) {
        ctx = context
        uriString = uri.toString()
        progress = ReadingProgressRepository(context)
        sizeSp = prefs(context).getFloat(PREF_SIZE, 16f)
        mono = fileType == FileType.JSON || fileType == FileType.XML

        val frame = FrameLayout(context)
        val list = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            setItemViewCacheSize(4)
            clipToPadding = false
            val p = dp(12f); setPadding(p, p, p, dp(72f))
        }
        rv = list
        frame.addView(list, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(pill(context, "A−") { setSize(sizeSp - 2f) })
        row.addView(android.view.View(context), LinearLayout.LayoutParams(dp(8f), 1))
        row.addView(pill(context, "A+") { setSize(sizeSp + 2f) })
        frame.addView(row, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.END; val m = dp(16f); setMargins(m, m, m, m)
        })
        container.removeAllViews()
        container.addView(frame)
        applyColors()

        loadingCallback?.invoke(true)
        loadJob = scope.launch {
            val src = try {
                withContext(Dispatchers.IO) { open(context, uri, fileType) }
            } catch (e: OutOfMemoryError) {
                SpannedSource(listOf("This file is too large to show on this phone."))
            } catch (e: Throwable) {
                SpannedSource(listOf("This file couldn't be opened. It may be damaged."))
            }
            source = src
            list.adapter = Adapter()
            val start = try { progress?.lastPage(uri.toString()) ?: 0 } catch (_: Throwable) { 0 }
            if (start in 1 until src.count) (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(start, 0)
            loadingCallback?.invoke(false)
        }
    }

    // ── reading ─────────────────────────────────────────────────────────────

    private fun open(context: Context, uri: Uri, type: FileType): Source {
        val openIn: () -> InputStream = { context.contentResolver.openInputStream(uri) ?: throw IllegalStateException("Cannot open") }
        val head = openIn().use { s -> val b = ByteArray(65536); var n = 0; while (n < b.size) { val r = s.read(b, n, b.size - n); if (r < 0) break; n += r }; b.copyOf(n) }
        val (cs, bom) = encoding(head)
        if (type == FileType.TEXT) return textFile(context, openIn, cs, bom)

        val text = openIn().use { s -> s.skip(bom.toLong()); String(s.readBytes(), cs) }
        val styled: CharSequence = when (type) {
            FileType.MARKDOWN -> try {
                io.noties.markwon.Markwon.builder(context)
                    .usePlugin(io.noties.markwon.ext.tables.TablePlugin.create(context))
                    .usePlugin(io.noties.markwon.ext.strikethrough.StrikethroughPlugin.create())
                    .usePlugin(io.noties.markwon.ext.tasklist.TaskListPlugin.create(context))
                    .build().toMarkdown(text)
            } catch (_: Throwable) { text }
            FileType.RTF -> try { RtfSpans.convert(text) } catch (_: Throwable) { text }
            FileType.JSON -> json(text)
            FileType.XML -> xml(text)
            else -> text
        }
        return SpannedSource(split(styled))
    }

    /** Copies plain text to a UTF-8 cache file and indexes blocks of ~200 lines. */
    private fun textFile(context: Context, openIn: () -> InputStream, cs: Charset, bom: Int): Source {
        val f = File(context.cacheDir, "text_${System.nanoTime()}.txt")
        tmpFile = f
        val starts = ArrayList<Long>().apply { add(0L) }
        var pos = 0L; var lines = 0; var blockBytes = 0
        openIn().use { s ->
            s.skip(bom.toLong())
            val reader = s.reader(cs).buffered(1 shl 16)
            f.outputStream().buffered(1 shl 16).use { out ->
                val buf = CharArray(8192)
                while (true) {
                    val n = reader.read(buf); if (n < 0) break
                    var from = 0
                    for (k in 0 until n) {
                        val c = buf[k]
                        if (c == '\n' || (blockBytes > 32768 && Character.isWhitespace(c)) || blockBytes > 65536) {
                            val chunk = String(buf, from, k - from + 1).toByteArray(Charsets.UTF_8)
                            out.write(chunk); pos += chunk.size; blockBytes += chunk.size; from = k + 1
                            if (c == '\n') lines++
                            if (lines >= 200 || blockBytes > 32768) { starts.add(pos); lines = 0; blockBytes = 0 }
                        }
                    }
                    if (from < n) { val chunk = String(buf, from, n - from).toByteArray(Charsets.UTF_8); out.write(chunk); pos += chunk.size; blockBytes += chunk.size }
                }
            }
        }
        if (starts.size > 1 && starts.last() == pos) starts.removeAt(starts.size - 1)
        return FileSource(f, starts.toLongArray(), pos)
    }

    /** Splits styled text into blocks at line ends, keeping the styling. */
    private fun split(t: CharSequence): List<CharSequence> {
        val out = ArrayList<CharSequence>()
        var start = 0; var lines = 0; var i = 0
        while (i < t.length) {
            if (t[i] == '\n') {
                lines++
                if (lines >= 150 || i - start > 16000) { out.add(t.subSequence(start, i)); start = i + 1; lines = 0 }
            }
            i++
        }
        if (start < t.length || out.isEmpty()) out.add(t.subSequence(start, t.length))
        return out
    }

    private fun encoding(b: ByteArray): Pair<Charset, Int> {
        if (b.size >= 3 && b[0] == 0xEF.toByte() && b[1] == 0xBB.toByte() && b[2] == 0xBF.toByte()) return Charsets.UTF_8 to 3
        if (b.size >= 2 && b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) return Charsets.UTF_16LE to 2
        if (b.size >= 2 && b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()) return Charsets.UTF_16BE to 2
        val dec = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        return try { dec.decode(ByteBuffer.wrap(b, 0, maxOf(0, b.size - 4))); Charsets.UTF_8 to 0 }
        catch (_: Throwable) { Charset.forName("windows-1252") to 0 }
    }

    // ── JSON / XML colouring ────────────────────────────────────────────────

    private val cKey = 0xFF1A73E8.toInt(); private val cStr = 0xFF188038.toInt()
    private val cNum = 0xFFE37400.toInt(); private val cLit = 0xFF9334E6.toInt(); private val cMuted = 0xFF80868B.toInt()

    /** Re-indents JSON (without needing it to be valid) and colours keys, strings, numbers. */
    private fun json(src: String): CharSequence {
        val color = src.length <= 3_000_000
        val sb = SpannableStringBuilder()
        var depth = 0; var i = 0; val n = src.length
        fun nl() { sb.append('\n'); repeat(depth) { sb.append("  ") } }
        while (i < n) {
            val c = src[i]
            when {
                c == '"' -> {
                    val s0 = i; i++
                    while (i < n && src[i] != '"') { if (src[i] == '\\') i++; i++ }
                    i++
                    val str = src.substring(s0, minOf(i, n))
                    var j = i; while (j < n && src[j].isWhitespace()) j++
                    val isKey = j < n && src[j] == ':'
                    val a = sb.length; sb.append(str)
                    if (color) sb.setSpan(ForegroundColorSpan(if (isKey) cKey else cStr), a, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    continue
                }
                c == '{' || c == '[' -> {
                    var j = i + 1; while (j < n && src[j].isWhitespace()) j++
                    if (j < n && (src[j] == '}' || src[j] == ']')) { sb.append(c).append(src[j]); i = j + 1; continue }
                    sb.append(c); depth++; nl()
                }
                c == '}' || c == ']' -> { depth = maxOf(0, depth - 1); nl(); sb.append(c) }
                c == ',' -> { sb.append(','); nl() }
                c == ':' -> sb.append(": ")
                c.isWhitespace() -> {}
                else -> {
                    val s0 = i
                    while (i < n && !src[i].isWhitespace() && src[i] !in ",:]}") i++
                    val word = src.substring(s0, i)
                    val a = sb.length; sb.append(word)
                    if (color) sb.setSpan(ForegroundColorSpan(if (word == "true" || word == "false" || word == "null") cLit else cNum), a, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    continue
                }
            }
            i++
        }
        return sb
    }

    /** Colours tags, attributes, values and comments; re-indents XML that is all on one line. */
    private fun xml(srcIn: String): CharSequence {
        var src = srcIn
        if (src.count { it == '\n' } < 3 && src.length > 2000) {
            val sb = StringBuilder(); var depth = 0
            val parts = src.replace(Regex(">\\s*<"), ">\u0000<").split('\u0000')
            for (p in parts) {
                val closing = p.startsWith("</")
                val selfClose = p.endsWith("/>") || p.startsWith("<?") || p.startsWith("<!")
                if (closing) depth = maxOf(0, depth - 1)
                repeat(depth) { sb.append("  ") }
                sb.append(p).append('\n')
                if (!closing && !selfClose && p.startsWith("<") && !p.contains("</")) depth++
            }
            src = sb.toString()
        }
        val out = SpannableStringBuilder(src)
        if (src.length > 3_000_000) return out
        fun paint(r: Regex, color: Int, group: Int = 0) {
            for (m in r.findAll(src)) { val g = m.groups[group] ?: continue
                out.setSpan(ForegroundColorSpan(color), g.range.first, g.range.last + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE) }
        }
        paint(Regex("</?[A-Za-z_][\\w:.-]*|/?>"), cKey)
        paint(Regex("\\s([A-Za-z_][\\w:.-]*)="), cLit, 1)
        paint(Regex("\"[^\"]*\"|'[^']*'"), cStr)
        paint(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), cMuted)
        return out
    }

    // ── list ────────────────────────────────────────────────────────────────

    private inner class Holder(val tv: TextView) : RecyclerView.ViewHolder(tv)

    private inner class Adapter : RecyclerView.Adapter<Holder>() {
        override fun getItemCount() = source?.count ?: 0
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val tv = TextView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setTextIsSelectable(true)
                if (mono) typeface = Typeface.MONOSPACE
                setLineSpacing(0f, 1.15f)
            }
            return Holder(tv)
        }
        override fun onBindViewHolder(h: Holder, position: Int) {
            val src = source ?: return
            h.tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (mono) sizeSp - 2 else sizeSp)
            h.tv.setTextColor(if (dark) 0xFFE3E3E3.toInt() else 0xFF202124.toInt())
            val text = src.block(position)
            val here = matches.filter { it.first == position }
            if (here.isEmpty()) { h.tv.text = text; return }
            val sp = SpannableString(text)
            for ((_, off) in here) {
                val cur = matches.getOrNull(matchAt)?.let { it.first == position && it.second == off } == true
                if (off + matchLen <= sp.length) sp.setSpan(BackgroundColorSpan(if (cur) 0xFFFF9800.toInt() else 0xFFFFEB3B.toInt()), off, off + matchLen, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            h.tv.text = sp
        }
    }

    // ── actions ─────────────────────────────────────────────────────────────

    private fun setSize(v: Float) {
        sizeSp = v.coerceIn(10f, 36f)
        ctx?.let { prefs(it).edit().putFloat(PREF_SIZE, sizeSp).apply() }
        rv?.adapter?.notifyDataSetChanged()
    }

    private fun applyColors() { rv?.setBackgroundColor(if (dark) 0xFF121212.toInt() else Color.WHITE) }

    override fun setDarkMode(isDarkMode: Boolean) { dark = isDarkMode; applyColors(); rv?.adapter?.notifyDataSetChanged() }

    override fun search(query: String) {
        searchJob?.cancel()
        val q = query.trim()
        matches = emptyList(); matchAt = -1; matchLen = q.length
        rv?.adapter?.notifyDataSetChanged()
        val src = source ?: return
        if (q.isEmpty()) { searchCallback?.invoke(0, 0); return }
        searchJob = scope.launch {
            val found = withContext(Dispatchers.IO) {
                val out = ArrayList<Pair<Int, Int>>()
                for (b in 0 until src.count) {
                    val t = src.block(b).toString()
                    var k = t.indexOf(q, ignoreCase = true)
                    while (k >= 0 && out.size < 20000) { out.add(b to k); k = t.indexOf(q, k + q.length, ignoreCase = true) }
                    if (out.size >= 20000) break
                }
                out
            }
            matches = found
            if (found.isEmpty()) { searchCallback?.invoke(0, 0); return@launch }
            matchAt = 0; jump()
        }
    }

    private fun jump() {
        val list = rv ?: return
        val (b, off) = matches.getOrNull(matchAt) ?: return
        list.adapter?.notifyDataSetChanged()
        val lm = list.layoutManager as LinearLayoutManager
        lm.scrollToPositionWithOffset(b, 0)
        list.post {
            val tv = lm.findViewByPosition(b) as? TextView ?: return@post
            val layout = tv.layout ?: return@post
            val y = layout.getLineTop(layout.getLineForOffset(off.coerceAtMost(tv.text.length)))
            lm.scrollToPositionWithOffset(b, -(y - list.height / 3).coerceAtLeast(0))
        }
        searchCallback?.invoke(matchAt + 1, matches.size)
    }

    override fun findNext() { if (matches.isNotEmpty()) { matchAt = (matchAt + 1) % matches.size; jump() } }
    override fun findPrevious() { if (matches.isNotEmpty()) { matchAt = (matchAt - 1 + matches.size) % matches.size; jump() } }

    override fun copyText(): Boolean {
        val c = ctx ?: return false
        val list = rv ?: return false
        for (k in 0 until list.childCount) {
            val tv = list.getChildAt(k) as? TextView ?: continue
            if (tv.hasSelection()) {
                val s = tv.text.subSequence(minOf(tv.selectionStart, tv.selectionEnd), maxOf(tv.selectionStart, tv.selectionEnd)).toString()
                (c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("text", s))
                Toast.makeText(c, "Copied", Toast.LENGTH_SHORT).show()
                return true
            }
        }
        Toast.makeText(c, "Long-press the text to select it first", Toast.LENGTH_SHORT).show()
        return true
    }

    override fun setSearchCallback(callback: (current: Int, total: Int) -> Unit) { searchCallback = callback }
    override fun setOnLoadingStateListener(callback: (Boolean) -> Unit) { loadingCallback = callback }

    override fun onDestroy() {
        val lm = rv?.layoutManager as? LinearLayoutManager
        val pos = lm?.findFirstVisibleItemPosition() ?: -1
        val u = uriString
        if (pos >= 0 && u != null) try { progress?.save(u, pos) } catch (_: Throwable) {}
        loadJob?.cancel(); searchJob?.cancel(); scope.cancel()
        val src = source; val f = tmpFile
        source = null; rv = null
        Thread { src?.close(); f?.delete() }.start()
    }

    private fun prefs(c: Context) = c.getSharedPreferences("reader_prefs", Context.MODE_PRIVATE)
    private fun dp(v: Float) = (v * (ctx?.resources?.displayMetrics?.density ?: 1f)).toInt()
    private fun pill(c: Context, label: String, onClick: () -> Unit) = TextView(c).apply {
        text = label; textSize = 15f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        setPadding(dp(16f), dp(8f), dp(16f), dp(8f))
        background = GradientDrawable().apply { cornerRadius = dp(20f).toFloat(); setColor(Color.argb(215, 32, 33, 36)) }
        setOnClickListener { onClick() }
    }

    companion object { private const val PREF_SIZE = "text_size_sp" }
}
