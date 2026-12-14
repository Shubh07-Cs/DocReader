package com.example.docreader.reader.sheets

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.database.Cursor
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.example.docreader.data.FileType
import com.example.docreader.reader.ReaderEngine
import com.example.docreader.reader.word.PasswordNeededException
import com.example.docreader.reader.word.WordCharts
import com.example.docreader.reader.word.WordHtml
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

/** Spreadsheet reader: Excel-style grid, cell bar, sheet tabs, charts, search and copy. */
class SheetReaderEngine : ReaderEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var loadJob: Job? = null
    private var searchJob: Job? = null
    private var loadingCallback: ((Boolean) -> Unit)? = null
    private var searchCallback: ((Int, Int) -> Unit)? = null

    private var ctx: Context? = null
    private var dir: File? = null
    private var book: WorkbookData? = null
    private var current = 0
    private var grid: SheetGridView? = null
    private var address: TextView? = null
    private var value: TextView? = null
    private var tabs: LinearLayout? = null
    private var chartsBtn: TextView? = null
    private var message: TextView? = null

    private var matches: List<Triple<Int, Int, Int>> = emptyList()
    private var matchAt = -1

    private fun dp(v: Float) = (v * (ctx?.resources?.displayMetrics?.density ?: 1f)).toInt()

    override fun load(context: Context, uri: Uri, fileType: FileType, container: ViewGroup) {
        ctx = context
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }

        // cell bar: address + content of the selected cell
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8f), 0, dp(8f), 0); setBackgroundColor(0xFFF8F9FA.toInt())
        }
        address = TextView(context).apply { textSize = 13f; setTypeface(typeface, Typeface.BOLD); setTextColor(0xFF1E7145.toInt()); minWidth = dp(56f) }
        value = TextView(context).apply {
            textSize = 14f; setTextColor(0xFF202124.toInt()); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8f), 0, 0, 0)
            setOnClickListener { showCellDialog() }
        }
        bar.addView(address, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38f)).apply { }.also { address?.gravity = Gravity.CENTER_VERTICAL })
        bar.addView(View(context).apply { setBackgroundColor(0xFFDADCE0.toInt()) }, LinearLayout.LayoutParams(dp(1f), dp(22f)))
        bar.addView(value, LinearLayout.LayoutParams(0, dp(38f), 1f).also { value?.gravity = Gravity.CENTER_VERTICAL })
        root.addView(bar)
        root.addView(View(context).apply { setBackgroundColor(0xFFDADCE0.toInt()) }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f)))

        val gridBox = FrameLayout(context)
        val g = SheetGridView(context)
        g.onSelect = { r, c -> showCell(r, c) }
        g.onLongPress = { r, c -> copyCell(r, c) }
        grid = g
        gridBox.addView(g, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        message = TextView(context).apply { textSize = 15f; setTextColor(0xFF5F6368.toInt()); gravity = Gravity.CENTER; setPadding(dp(24f), 0, dp(24f), 0); visibility = View.GONE }
        gridBox.addView(message, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(gridBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // sheet tabs + charts button
        val bottom = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; setBackgroundColor(0xFFF1F3F4.toInt()); gravity = Gravity.CENTER_VERTICAL }
        val scroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        tabs = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        scroll.addView(tabs)
        bottom.addView(scroll, LinearLayout.LayoutParams(0, dp(42f), 1f))
        chartsBtn = TextView(context).apply {
            text = "Charts"; textSize = 14f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            setPadding(dp(14f), 0, dp(14f), 0)
            background = GradientDrawable().apply { cornerRadius = dp(16f).toFloat(); setColor(0xFF1E7145.toInt()) }
            visibility = View.GONE
            setOnClickListener { showCharts() }
        }
        bottom.addView(chartsBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32f)).apply { marginEnd = dp(8f); marginStart = dp(6f) })
        root.addView(bottom)

        container.removeAllViews()
        container.addView(root)
        loadingCallback?.invoke(true)
        loadJob = scope.launch { open(context, uri) }
    }

    private suspend fun open(context: Context, uri: Uri) {
        val d = File(context.cacheDir, "sheets_${System.nanoTime()}").apply { mkdirs() }
        dir = d
        val name = fileName(context, uri)
        var password: String? = null
        var wrong = false
        while (true) {
            try {
                val wb = withContext(Dispatchers.IO) { SheetLoader.load(context, uri, d, password, name) }
                book = wb
                loadingCallback?.invoke(false)
                if (wb.sheets.isEmpty()) { showMessage("This workbook has no visible sheets."); return }
                buildTabs()
                showSheet(wb.active.coerceIn(0, wb.sheets.size - 1))
                return
            } catch (e: PasswordNeededException) {
                loadingCallback?.invoke(false)
                val pw = askPassword(context, wrong) ?: run { showMessage("This spreadsheet is password protected."); return }
                wrong = true; password = pw
                loadingCallback?.invoke(true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: UnsupportedSheetException) {
                loadingCallback?.invoke(false); showMessage(e.message ?: "This file can't be opened."); return
            } catch (e: OutOfMemoryError) {
                loadingCallback?.invoke(false); showMessage("This spreadsheet is too large for the memory on this phone."); return
            } catch (e: Throwable) {
                loadingCallback?.invoke(false); showMessage("This spreadsheet can't be opened. The file may be damaged."); return
            }
        }
    }

    private fun showMessage(text: String) {
        message?.text = text; message?.visibility = View.VISIBLE
        grid?.visibility = View.GONE
    }

    private fun buildTabs() {
        val c = ctx ?: return
        val wb = book ?: return
        tabs?.removeAllViews()
        for ((i, s) in wb.sheets.withIndex()) {
            tabs?.addView(TextView(c).apply {
                text = s.name; textSize = 14f; gravity = Gravity.CENTER
                setPadding(dp(16f), 0, dp(16f), 0)
                setOnClickListener { showSheet(i) }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    private fun showSheet(i: Int) {
        val wb = book ?: return
        current = i
        val sh = wb.sheets[i]
        for (k in 0 until (tabs?.childCount ?: 0)) {
            val t = tabs?.getChildAt(k) as? TextView ?: continue
            val on = k == i
            t.setTextColor(if (on) 0xFF1E7145.toInt() else 0xFF5F6368.toInt())
            t.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
            t.setBackgroundColor(if (on) Color.WHITE else Color.TRANSPARENT)
        }
        chartsBtn?.visibility = if (sh.charts.isNotEmpty()) View.VISIBLE else View.GONE
        chartsBtn?.text = if (sh.charts.size > 1) "Charts (${sh.charts.size})" else "Chart"
        message?.visibility = View.GONE
        grid?.visibility = View.VISIBLE
        grid?.setSheet(sh, wb.styles)
        if (sh.maxRow < 0 && sh.charts.isNotEmpty()) showCharts()
    }

    private fun showCell(r: Int, c: Int) {
        address?.text = "${colName(c)}${r + 1}"
        val sh = book?.sheets?.getOrNull(current)
        value?.text = sh?.cell(r, c)?.text ?: ""
    }

    private fun showCellDialog() {
        val c = ctx ?: return
        val g = grid ?: return
        val text = book?.sheets?.getOrNull(current)?.cell(g.selRow, g.selCol)?.text ?: return
        if (text.isEmpty()) return
        val tv = TextView(c).apply { this.text = text; setTextIsSelectable(true); textSize = 16f; setPadding(dp(24f), dp(12f), dp(24f), 0) }
        MaterialAlertDialogBuilder(c).setTitle("${colName(g.selCol)}${g.selRow + 1}").setView(tv)
            .setPositiveButton("Copy") { _, _ -> copyCell(g.selRow, g.selCol) }
            .setNegativeButton("Close", null).show()
    }

    private fun copyCell(r: Int, col: Int) {
        val c = ctx ?: return
        val text = book?.sheets?.getOrNull(current)?.cell(r, col)?.text
        if (text.isNullOrEmpty()) { Toast.makeText(c, "This cell is empty", Toast.LENGTH_SHORT).show(); return }
        (c.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("cell", text))
        Toast.makeText(c, "Copied", Toast.LENGTH_SHORT).show()
    }

    override fun copyText(): Boolean {
        val g = grid ?: return false
        copyCell(g.selRow, g.selCol)
        return true
    }

    private fun showCharts() {
        val c = ctx ?: return
        val sh = book?.sheets?.getOrNull(current) ?: return
        if (sh.charts.isEmpty()) return
        val dialog = Dialog(c, android.R.style.Theme_Material_Light_NoActionBar_Fullscreen)
        val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
        val head = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16f), 0, dp(8f), 0) }
        head.addView(TextView(c).apply { text = "Charts – ${sh.name}"; textSize = 18f; setTextColor(0xFF202124.toInt()) }, LinearLayout.LayoutParams(0, dp(52f), 1f).also { })
        (head.getChildAt(0) as TextView).gravity = Gravity.CENTER_VERTICAL
        head.addView(TextView(c).apply {
            text = "Close"; textSize = 15f; setTextColor(0xFF1E7145.toInt()); gravity = Gravity.CENTER
            setPadding(dp(12f), 0, dp(12f), 0); setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(52f)))
        box.addView(head)
        val web = WebView(c)
        web.settings.builtInZoomControls = true
        web.settings.displayZoomControls = false
        box.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        dialog.setContentView(box)
        dialog.setOnDismissListener { web.destroy() }
        dialog.show()
        scope.launch {
            val html = withContext(Dispatchers.Default) {
                val sb = StringBuilder("<!DOCTYPE html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
                    "<style>body{margin:0;padding:12px;background:#f1f3f4;font-family:sans-serif}.c{background:#fff;margin:0 0 14px;border-radius:8px;overflow:hidden;box-shadow:0 1px 3px rgba(0,0,0,.2)}" +
                    ".c svg{width:100%!important;height:auto!important;border:0!important;margin:0!important}.ph{padding:40px;text-align:center;color:#777}</style></head><body>")
                for (xml in sh.charts) {
                    val svg = try { WordCharts.svg(xml, 720, 440, sh.chartAccents) } catch (_: Throwable) { null }
                    sb.append("<div class=\"c\">").append(svg ?: "<div class=\"ph\">This chart type can't be shown yet</div>").append("</div>")
                }
                sb.append("</body></html>").toString()
            }
            web.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
        }
    }

    // ── search ──────────────────────────────────────────────────────────────

    override fun search(query: String) {
        searchJob?.cancel()
        matches = emptyList(); matchAt = -1
        val q = query.trim()
        if (q.isEmpty()) { searchCallback?.invoke(0, 0); return }
        val wb = book ?: return
        val order = listOf(current) + wb.sheets.indices.filter { it != current }
        searchJob = scope.launch {
            val found = withContext(Dispatchers.IO) {
                val out = ArrayList<Triple<Int, Int, Int>>()
                for (si in order) {
                    val sh = wb.sheets[si]
                    val rd = try { sh.reader() } catch (_: Throwable) { continue }
                    try {
                        for (i in 0 until sh.rowCount) {
                            val r = sh.storedRowAt(i)
                            val row = rd.row(r) ?: continue
                            for (cell in row.cells) if (cell.text.contains(q, ignoreCase = true)) out.add(Triple(si, r, cell.col))
                            if (out.size >= 50_000) break
                        }
                    } finally { rd.close() }
                    if (out.size >= 50_000) break
                }
                out
            }
            matches = found
            if (found.isEmpty()) { searchCallback?.invoke(0, 0); return@launch }
            matchAt = 0; jump()
        }
    }

    private fun jump() {
        val (si, r, c) = matches.getOrNull(matchAt) ?: return
        if (si != current) showSheet(si)
        grid?.post { grid?.select(r, c, true) }
        searchCallback?.invoke(matchAt + 1, matches.size)
    }

    override fun findNext() { if (matches.isNotEmpty()) { matchAt = (matchAt + 1) % matches.size; jump() } }
    override fun findPrevious() { if (matches.isNotEmpty()) { matchAt = (matchAt - 1 + matches.size) % matches.size; jump() } }
    override fun setSearchCallback(callback: (current: Int, total: Int) -> Unit) { searchCallback = callback }
    override fun setOnLoadingStateListener(callback: (isLoading: Boolean) -> Unit) { loadingCallback = callback }

    // ── helpers ─────────────────────────────────────────────────────────────

    private suspend fun askPassword(context: Context, wrong: Boolean): String? = suspendCancellableCoroutine { cont ->
        val input = EditText(context).apply { hint = "Password"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val dialog = MaterialAlertDialogBuilder(context)
            .setTitle("Password required")
            .setMessage(if (wrong) "Incorrect password. Please try again." else "This spreadsheet is password protected.")
            .setView(input)
            .setPositiveButton("Open") { _, _ -> if (cont.isActive) cont.resume(input.text.toString()) }
            .setNegativeButton("Cancel") { _, _ -> if (cont.isActive) cont.resume(null) }
            .setOnCancelListener { if (cont.isActive) cont.resume(null) }
            .create()
        cont.invokeOnCancellation { dialog.dismiss() }
        dialog.show()
    }

    private fun fileName(context: Context, uri: Uri): String {
        var name = ""
        try {
            val c: Cursor? = context.contentResolver.query(uri, null, null, null, null)
            c?.use { if (it.moveToFirst()) { val i = it.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (i >= 0) name = it.getString(i) ?: "" } }
        } catch (_: Throwable) {}
        return name.ifEmpty { uri.lastPathSegment ?: "Sheet" }
    }

    override fun onDestroy() {
        loadJob?.cancel(); searchJob?.cancel()
        scope.cancel()
        val wb = book; val d = dir
        book = null; grid = null
        Thread {
            wb?.sheets?.forEach { it.close() }
            d?.deleteRecursively()
        }.start()
    }
}
