package com.example.docreader.reader.mupdf

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.docreader.data.FileType
import com.example.docreader.data.room.ReadingProgressRepository
import com.example.docreader.reader.ReaderEngine
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/** PDF reader built on the MuPDF engine. */
class MuPdfReaderEngine(private val fragment: Fragment) : ReaderEngine {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val handler = Handler(Looper.getMainLooper())

    private var appContext: Context? = null
    private var uriString: String? = null
    private var root: FrameLayout? = null
    private var viewer: MuPdfViewer? = null
    private var indicator: TextView? = null
    private var buttonRow: LinearLayout? = null
    private var contentsButton: TextView? = null
    private var modeButton: TextView? = null
    private var selectionBar: LinearLayout? = null
    private var uiContext: Context? = null
    private var currentSelection: String? = null

    private var doc: MuPdfDocument? = null
    private var renderer: PageRenderer? = null
    private var progress: ReadingProgressRepository? = null

    private var loadingCb: ((Boolean) -> Unit)? = null
    private var searchCb: ((Int, Int) -> Unit)? = null
    private var pendingNight = false

    private val matches = ArrayList<Pair<Int, RectF>>()
    private val matchesByPage = HashMap<Int, MutableList<RectF>>()
    private var matchIndex = -1
    private var searchJob: Job? = null

    private var latestPage = 0
    private val saveRunnable = Runnable { saveProgressNow() }

    override fun load(context: Context, uri: Uri, fileType: FileType, container: ViewGroup) {
        appContext = context.applicationContext
        uiContext = context
        uriString = uri.toString()
        progress = ReadingProgressRepository(context)

        val v = MuPdfViewer(context)
        v.setNight(pendingNight)
        val pager = prefs(context).getBoolean(PREF_PAGER, false)
        v.setPagerMode(pager)
        v.onSelectionChanged = { text -> showSelectionBar(text) }
        v.onOpenLink = { uri -> openLink(uri) }
        viewer = v
        val frame = FrameLayout(context)
        frame.addView(v, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root = frame
        buildOverlays(context, frame)
        container.removeAllViews()
        container.addView(frame, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        loadingCb?.invoke(true)
        scope.launch {
            val opened = try {
                withContext(Dispatchers.IO) { MuPdfDocument.open(context, uri) }
            } catch (t: Throwable) {
                loadingCb?.invoke(false)
                showMessage(context, "This PDF could not be opened. The file may be damaged or not a valid PDF.")
                return@launch
            }

            var wrong = false
            while (withContext(Dispatchers.IO) { opened.needsPassword() }) {
                loadingCb?.invoke(false)
                val password = askPassword(context, wrong)
                if (password == null) {
                    withContext(Dispatchers.IO) { opened.close() }
                    showMessage(context, "A password is needed to open this PDF.")
                    return@launch
                }
                loadingCb?.invoke(true)
                wrong = !withContext(Dispatchers.IO) { opened.authenticate(password) }
            }

            withContext(Dispatchers.IO) { opened.preloadSizes() }
            if (opened.pageCount == 0) {
                loadingCb?.invoke(false)
                withContext(Dispatchers.IO) { opened.close() }
                showMessage(context, "This PDF has no pages.")
                return@launch
            }

            val start = try {
                progress?.lastPage(uri.toString()) ?: 0
            } catch (_: Throwable) {
                0
            }
            val outlineAvailable = withContext(Dispatchers.IO) { opened.outline().isNotEmpty() }

            doc = opened
            val r = PageRenderer(opened)
            renderer = r
            v.onPageChanged = { page -> onPageChanged(page) }
            v.setDocument(opened, r, start)
            contentsButton?.visibility = if (outlineAvailable) View.VISIBLE else View.GONE
            buttonRow?.visibility = View.VISIBLE
            indicator?.visibility = View.VISIBLE
            updateIndicator(start)
            loadingCb?.invoke(false)
        }
    }

    // ── UI pieces ────────────────────────────────────────────────────────────

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    private fun pill(context: Context, text: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(context, 14), dp(context, 8), dp(context, 14), dp(context, 8))
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 20).toFloat()
                setColor(Color.argb(210, 32, 33, 36))
            }
            setOnClickListener { onClick() }
        }

    private fun buildOverlays(context: Context, frame: FrameLayout) {
        val margin = dp(context, 16)

        val ind = pill(context, "") { showGoToPage(context) }
        ind.visibility = View.GONE
        indicator = ind
        frame.addView(
            ind,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.END
                setMargins(margin, margin, margin, margin)
            }
        )

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        val pagesBtn = pill(context, "Pages") { showThumbnails(context) }
        val contents = pill(context, "Contents") { showOutline(context) }
        val mode = pill(context, "") { togglePagerMode(context) }
        modeButton = mode
        contents.visibility = View.GONE
        contentsButton = contents
        row.addView(pagesBtn)
        row.addView(
            mode,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(context, 8)
            }
        )
        row.addView(
            contents,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(context, 8)
            }
        )
        buttonRow = row
        updateModeLabel()
        frame.addView(
            row,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                setMargins(margin, margin, margin, margin)
            }
        )
    }

    private fun prefs(context: Context) = context.getSharedPreferences("reader_prefs", Context.MODE_PRIVATE)

    private fun updateModeLabel() {
        val pager = viewer?.isPagerMode() ?: false
        modeButton?.text = if (pager) "Scroll" else "Swipe"
    }

    private fun togglePagerMode(context: Context) {
        val v = viewer ?: return
        val enable = !v.isPagerMode()
        v.setPagerMode(enable)
        prefs(context).edit().putBoolean(PREF_PAGER, enable).apply()
        updateModeLabel()
    }

    private fun openLink(uri: String) {
        val ctx = uiContext ?: return
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(uri)))
        } catch (_: Throwable) {
            Toast.makeText(ctx, "No app can open this link", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showSelectionBar(text: String?) {
        currentSelection = text
        val ctx = uiContext ?: return
        val frame = root ?: return
        selectionBar?.let { frame.removeView(it) }
        selectionBar = null
        if (text == null) return
        val bar = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(pill(ctx, "Copy") { copySelection(); viewer?.clearSelection() })
        bar.addView(
            pill(ctx, "Share") {
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                ctx.startActivity(Intent.createChooser(send, "Share text"))
                viewer?.clearSelection()
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(ctx, 8)
            }
        )
        bar.addView(
            pill(ctx, "Close") { viewer?.clearSelection() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(ctx, 8)
            }
        )
        selectionBar = bar
        frame.addView(
            bar,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                topMargin = dp(ctx, 16)
            }
        )
    }

    private fun copySelection(): Boolean {
        val text = currentSelection ?: viewer?.selectedText() ?: return false
        val ctx = uiContext ?: return false
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("PDF text", text))
        Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
        return true
    }

    private fun showMessage(context: Context, text: String) {
        val tv = TextView(context).apply {
            this.text = text
            gravity = Gravity.CENTER
            textSize = 16f
            setPadding(dp(context, 32), dp(context, 32), dp(context, 32), dp(context, 32))
            setTextColor(Color.GRAY)
        }
        root?.addView(tv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private suspend fun askPassword(context: Context, wrong: Boolean): String? =
        suspendCancellableCoroutine { cont ->
            val input = EditText(context).apply {
                hint = "Password"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val dialog = AlertDialog.Builder(context)
                .setTitle("Password required")
                .setMessage(if (wrong) "Incorrect password. Please try again." else "This PDF is password protected.")
                .setView(input)
                .setPositiveButton("Open") { _, _ -> if (cont.isActive) cont.resume(input.text.toString()) }
                .setNegativeButton("Cancel") { _, _ -> if (cont.isActive) cont.resume(null) }
                .setOnCancelListener { if (cont.isActive) cont.resume(null) }
                .create()
            cont.invokeOnCancellation { dialog.dismiss() }
            dialog.show()
        }

    private fun showGoToPage(context: Context) {
        val d = doc ?: return
        val input = EditText(context).apply {
            hint = "1 – ${d.pageCount}"
            inputType = InputType.TYPE_CLASS_NUMBER
        }
        AlertDialog.Builder(context)
            .setTitle("Go to page")
            .setView(input)
            .setPositiveButton("Go") { _, _ ->
                val n = input.text.toString().toIntOrNull()
                if (n != null) viewer?.goToPage(n.coerceIn(1, d.pageCount) - 1)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private class ThumbHolder(val root: LinearLayout, val image: ImageView, val label: TextView) :
        RecyclerView.ViewHolder(root) {
        var job: Job? = null
    }

    private fun showThumbnails(context: Context) {
        val d = doc ?: return
        val r = renderer ?: return
        val dialog = BottomSheetDialog(context)
        val screen = context.resources.displayMetrics
        val thumbW = screen.widthPixels / 3 - dp(context, 16)

        val grid = RecyclerView(context).apply {
            layoutManager = GridLayoutManager(context, 3)
            setPadding(dp(context, 8), dp(context, 8), dp(context, 8), dp(context, 8))
            clipToPadding = false
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (screen.heightPixels * 0.7f).toInt())
        }
        grid.adapter = object : RecyclerView.Adapter<ThumbHolder>() {
            override fun getItemCount() = d.pageCount

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ThumbHolder {
                val col = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(context, 4), dp(context, 4), dp(context, 4), dp(context, 8))
                }
                val img = ImageView(context).apply { setBackgroundColor(Color.WHITE) }
                val label = TextView(context).apply { gravity = Gravity.CENTER; textSize = 12f }
                col.addView(img)
                col.addView(label)
                return ThumbHolder(col, img, label)
            }

            override fun onBindViewHolder(holder: ThumbHolder, position: Int) {
                val size = d.pageSize(position)
                val h = (thumbW * size[1] / size[0]).toInt().coerceAtLeast(1)
                holder.image.layoutParams = LinearLayout.LayoutParams(thumbW, h)
                holder.image.setImageBitmap(null)
                holder.label.text = (position + 1).toString()
                holder.job?.cancel()
                val cached = r.cached(position, thumbW)
                if (cached != null) {
                    holder.image.setImageBitmap(cached)
                } else {
                    holder.job = r.requestFull(position, thumbW, h) { bmp ->
                        if (bmp != null && holder.adapterPosition == position) holder.image.setImageBitmap(bmp)
                    }
                }
                holder.root.setOnClickListener {
                    viewer?.goToPage(position)
                    dialog.dismiss()
                }
            }

            override fun onViewRecycled(holder: ThumbHolder) {
                holder.job?.cancel()
            }
        }
        grid.scrollToPosition(viewer?.currentPage ?: 0)
        dialog.setContentView(grid)
        dialog.show()
    }

    private fun showOutline(context: Context) {
        val d = doc ?: return
        scope.launch {
            val items = withContext(Dispatchers.IO) { d.outline() }
            if (items.isEmpty()) {
                Toast.makeText(context, "This PDF has no contents list", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val dialog = BottomSheetDialog(context)
            val screen = context.resources.displayMetrics
            val list = RecyclerView(context).apply {
                layoutManager = LinearLayoutManager(context)
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (screen.heightPixels * 0.7f).toInt())
            }
            list.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun getItemCount() = items.size

                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                    val tv = TextView(context).apply {
                        textSize = 15f
                        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    }
                    return object : RecyclerView.ViewHolder(tv) {}
                }

                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                    val item = items[position]
                    val tv = holder.itemView as TextView
                    tv.text = "${item.title}   ·   ${item.page + 1}"
                    tv.setPadding(dp(context, 16 + 16 * item.level), dp(context, 12), dp(context, 16), dp(context, 12))
                    tv.setOnClickListener {
                        viewer?.goToPage(item.page)
                        dialog.dismiss()
                    }
                }
            }
            dialog.setContentView(list)
            dialog.show()
        }
    }

    // ── Progress ─────────────────────────────────────────────────────────────

    private fun onPageChanged(page: Int) {
        latestPage = page
        updateIndicator(page)
        handler.removeCallbacks(saveRunnable)
        handler.postDelayed(saveRunnable, 800)
    }

    private fun updateIndicator(page: Int) {
        val count = doc?.pageCount ?: return
        indicator?.text = "${page + 1} / $count"
    }

    private fun saveProgressNow() {
        val u = uriString ?: return
        if (doc == null) return
        progress?.save(u, latestPage)
    }

    // ── ReaderEngine ─────────────────────────────────────────────────────────

    override fun onDestroy() {
        handler.removeCallbacks(saveRunnable)
        saveProgressNow()
        searchJob?.cancel()
        scope.cancel()
        viewer?.release()
        renderer?.shutdown()
        val d = doc
        doc = null
        renderer = null
        viewer = null
        if (d != null) Thread { d.close() }.start()
    }

    override fun search(query: String) {
        searchJob?.cancel()
        matches.clear()
        matchesByPage.clear()
        matchIndex = -1
        viewer?.setHighlights(emptyMap(), null)
        val d = doc
        if (query.isBlank() || d == null) {
            searchCb?.invoke(0, 0)
            return
        }
        searchCb?.invoke(0, 0)
        searchJob = scope.launch {
            for (page in 0 until d.pageCount) {
                ensureActive()
                val hits = withContext(Dispatchers.IO) { d.search(page, query) }
                if (hits.isEmpty()) continue
                if (matches.size >= MAX_MATCHES) break
                matchesByPage.getOrPut(page) { ArrayList() }.addAll(hits)
                hits.forEach { matches.add(page to it) }
                if (matchIndex == -1) {
                    matchIndex = 0
                    showCurrentMatch(jump = true)
                } else {
                    showCurrentMatch(jump = false)
                }
            }
        }
    }

    private fun showCurrentMatch(jump: Boolean) {
        val v = viewer ?: return
        if (matchIndex !in matches.indices) return
        val match = matches[matchIndex]
        v.setHighlights(matchesByPage, match)
        searchCb?.invoke(matchIndex, matches.size)
        if (jump) v.goToPageOffset(match.first, v.pointsToPx(match.first, match.second.top))
    }

    override fun findNext() {
        if (matches.isEmpty()) return
        matchIndex = (matchIndex + 1) % matches.size
        showCurrentMatch(jump = true)
    }

    override fun findPrevious() {
        if (matches.isEmpty()) return
        matchIndex = (matchIndex - 1 + matches.size) % matches.size
        showCurrentMatch(jump = true)
    }

    override fun copyText(): Boolean {
        if (copySelection()) return true
        appContext?.let {
            Toast.makeText(it, "Long-press a word to select text", Toast.LENGTH_SHORT).show()
        }
        return false
    }

    override fun setDarkMode(isDarkMode: Boolean) {
        pendingNight = isDarkMode
        viewer?.setNight(isDarkMode)
    }

    override fun setSearchCallback(callback: (current: Int, total: Int) -> Unit) {
        searchCb = callback
    }

    override fun setOnLoadingStateListener(callback: (isLoading: Boolean) -> Unit) {
        loadingCb = callback
    }

    private companion object {
        const val MAX_MATCHES = 5000
        const val PREF_PAGER = "pdf_pager_mode"
    }
}
