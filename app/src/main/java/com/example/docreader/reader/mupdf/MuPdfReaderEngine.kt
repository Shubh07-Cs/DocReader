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
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.docreader.data.FileType
import com.example.docreader.data.room.ReadingProgressRepository
import com.example.docreader.reader.ReaderEngine
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.artifex.mupdf.fitz.Cookie
import com.example.docreader.R
import com.example.docreader.data.room.PageBookmarkRepository
import java.io.File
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
    private var selectionBar: View? = null
    private var uiContext: Context? = null
    private var currentSelection: String? = null

    private var doc: MuPdfDocument? = null
    private var renderer: PageRenderer? = null
    private var progress: ReadingProgressRepository? = null

    private var loadingCb: ((Boolean) -> Unit)? = null
    private var searchCb: ((Int, Int) -> Unit)? = null
    private var pendingNight = false
    private var ocrJob: Job? = null
    private var pageBookmarks: PageBookmarkRepository? = null
    private val bookmarkedPages = HashSet<Int>()
    private var fullScreen = false
    private var displayName = "Document"

    // e-books and comics opened through MuPDF
    private var kind = "pdf"                 // pdf, epub, mobi, cbz
    private val isPdf get() = kind == "pdf"
    private val noun get() = when (kind) { "pdf" -> "PDF"; "cbz" -> "comic"; else -> "book" }
    private val pagerKey get() = if (isPdf) PREF_PAGER else PREF_BOOK_PAGER
    private var layoutW = 0f
    private var layoutH = 0f
    private var bookEm = 16f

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
        pageBookmarks = PageBookmarkRepository(context)
        displayName = queryName(context, uri)
        kind = when (fileType) { FileType.EPUB -> "epub"; FileType.MOBI -> "mobi"; FileType.CBZ -> "cbz"; else -> "pdf" }
        bookEm = prefs(context).getFloat(PREF_BOOK_EM, 16f)
        val magic = when (kind) {
            "epub" -> "application/epub+zip"
            "mobi" -> "application/x-mobipocket-ebook"
            "cbz" -> "application/x-cbz"
            else -> "application/pdf"
        }

        val v = MuPdfViewer(context)
        v.setNight(pendingNight)
        val pager = prefs(context).getBoolean(pagerKey, !isPdf)
        v.setPagerMode(pager)
        v.setDarkPages(prefs(context).getBoolean(PREF_DARK_PAGES, false))
        v.onSelectionChanged = { text -> showSelectionBar(text) }
        v.onOpenLink = { uri -> openLink(uri) }
        v.onBackgroundTap = { page, x, y -> onBackgroundTap(context, page, x, y) }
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
                withContext(Dispatchers.IO) { MuPdfDocument.open(context, uri, magic) }
            } catch (t: Throwable) {
                loadingCb?.invoke(false)
                showMessage(context, when (kind) {
                    "pdf" -> "This PDF could not be opened. The file may be damaged or not a valid PDF."
                    "mobi" -> "This book could not be opened. Newer Kindle formats (AZW3/KFX) and DRM-protected books aren't supported."
                    else -> "This $noun could not be opened. The file may be damaged, or protected with DRM."
                })
                return@launch
            }

            var wrong = false
            while (withContext(Dispatchers.IO) { opened.needsPassword() }) {
                loadingCb?.invoke(false)
                val password = askPassword(context, wrong)
                if (password == null) {
                    withContext(Dispatchers.IO) { opened.close() }
                    showMessage(context, "A password is needed to open this $noun.")
                    return@launch
                }
                loadingCb?.invoke(true)
                wrong = !withContext(Dispatchers.IO) { opened.authenticate(password) }
            }

            // E-books: flow the text to the screen's shape at the chosen text size.
            if (withContext(Dispatchers.IO) { opened.reflowable }) {
                var waited = 0
                while (frame.width == 0 && waited < 60) { kotlinx.coroutines.delay(16); waited++ }
                val dm = context.resources.displayMetrics
                val wPx = if (frame.width > 0) frame.width else dm.widthPixels
                val hPx = if (frame.height > 0) frame.height else dm.heightPixels
                layoutW = wPx / dm.density
                layoutH = hPx / dm.density
                withContext(Dispatchers.IO) { try { opened.relayout(layoutW, layoutH, bookEm, 0) } catch (_: Throwable) { 0 } }
            }
            withContext(Dispatchers.IO) { opened.preloadSizes() }
            if (opened.pageCount == 0) {
                loadingCb?.invoke(false)
                withContext(Dispatchers.IO) { opened.close() }
                showMessage(context, "This $noun has no pages.")
                return@launch
            }

            val start = try {
                progress?.lastPage(uri.toString()) ?: 0
            } catch (_: Throwable) {
                0
            }
            val outlineAvailable = withContext(Dispatchers.IO) { opened.outline().isNotEmpty() }
            try {
                bookmarkedPages.clear()
                bookmarkedPages.addAll(pageBookmarks?.pages(uri.toString()) ?: emptyList())
            } catch (_: Throwable) {
            }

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
        val more = pill(context, "More") { showMoreSheet(context) }
        contents.visibility = View.GONE
        contentsButton = contents
        row.addView(pagesBtn)
        row.addView(
            contents,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(context, 8)
            }
        )
        row.addView(
            more,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(context, 8)
            }
        )
        buttonRow = row
        frame.addView(
            row,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.BOTTOM or Gravity.START
                setMargins(margin, margin, margin, margin)
            }
        )
    }

    private fun prefs(context: Context) = context.getSharedPreferences("reader_prefs", Context.MODE_PRIVATE)

    private fun togglePagerMode(context: Context) {
        val v = viewer ?: return
        val enable = !v.isPagerMode()
        v.setPagerMode(enable)
        prefs(context).edit().putBoolean(pagerKey, enable).apply()
    }

    private fun toggleDarkPages(context: Context) {
        val v = viewer ?: return
        val enable = !v.isDarkPages()
        v.setDarkPages(enable)
        prefs(context).edit().putBoolean(PREF_DARK_PAGES, enable).apply()
    }

    /** E-books: re-flow the text at a new size, keeping the reading position. */
    private fun changeTextSize(context: Context, delta: Float) {
        val d = doc ?: return
        val v = viewer ?: return
        if (layoutW <= 0f) return
        val em = (bookEm + delta).coerceIn(8f, 40f)
        if (em == bookEm) return
        bookEm = em
        prefs(context).edit().putFloat(PREF_BOOK_EM, em).apply()
        loadingCb?.invoke(true)
        searchJob?.cancel()
        matches.clear(); matchesByPage.clear(); matchIndex = -1
        scope.launch {
            val from = v.currentPage
            renderer?.shutdown()
            val page = withContext(Dispatchers.IO) {
                val p = try { d.relayout(layoutW, layoutH, em, from) } catch (_: Throwable) { 0 }
                d.preloadSizes()
                p
            }
            val r = PageRenderer(d)
            renderer = r
            v.setHighlights(emptyMap(), null)
            v.setDocument(d, r, page)
            updateIndicator(page)
            loadingCb?.invoke(false)
        }
    }

    /** The "More" menu: page layout, dark pages, OCR and copying a whole page. */
    private fun showMoreSheet(context: Context) {
        val v = viewer ?: return
        val dialog = BottomSheetDialog(context)
        val list = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(context, 8), 0, dp(context, 16))
        }
        fun item(title: String, subtitle: String, onClick: () -> Unit) {
            val box = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(context, 20), dp(context, 12), dp(context, 20), dp(context, 12))
                isClickable = true
                setOnClickListener {
                    dialog.dismiss()
                    onClick()
                }
            }
            box.addView(TextView(context).apply { text = title; textSize = 16f })
            box.addView(TextView(context).apply { text = subtitle; textSize = 13f; setTextColor(Color.GRAY) })
            list.addView(box)
        }
        if (doc?.reflowable == true) {
            item("Larger text", "Text size ${bookEm.toInt()} → ${(bookEm + 2).toInt()}") { changeTextSize(context, 2f) }
            item("Smaller text", "Text size ${bookEm.toInt()} → ${(bookEm - 2).toInt().coerceAtLeast(8)}") { changeTextSize(context, -2f) }
        }
        item(
            if (v.isPagerMode()) "Scroll pages" else "Swipe pages",
            if (v.isPagerMode()) "Scroll through pages continuously" else "Swipe left/right one page at a time"
        ) { togglePagerMode(context) }
        item(
            if (v.isDarkPages()) "Dark pages: On" else "Dark pages: Off",
            "Makes the pages dark for night reading. Photos keep their colours."
        ) { toggleDarkPages(context) }
        val page = v.currentPage
        item(
            if (page in bookmarkedPages) "Remove bookmark from page ${page + 1}" else "Bookmark this page",
            "Mark this page so you can jump back to it"
        ) { togglePageBookmark(context) }
        item("Bookmarked pages", "Jump to a page you bookmarked") { showPageBookmarks(context) }
        if (isPdf) {
            item("Print", "Print or save as PDF (includes your highlights and notes)") { printDocument(context) }
        }
        if (isPdf || kind == "cbz") {
            item("Recognise text (OCR) – English", "For scanned pages: makes this page's text selectable") {
                runOcr(context, PageOcr.Script.LATIN)
            }
            item("Recognise text (OCR) – Hindi / Devanagari", "Hindi, Marathi, Nepali and English") {
                runOcr(context, PageOcr.Script.DEVANAGARI)
            }
        }
        item("Copy all text on this page", "Copies the whole page's text") { copyPageText(context) }
        dialog.setContentView(list)
        dialog.show()
    }

    private fun runOcr(context: Context, script: PageOcr.Script) {
        val d = doc ?: return
        val v = viewer ?: return
        val page = v.currentPage
        if (ocrJob?.isActive == true) {
            Toast.makeText(context, "Text recognition is already running", Toast.LENGTH_SHORT).show()
            return
        }
        ocrJob = scope.launch {
            val alreadyHasText = withContext(Dispatchers.IO) {
                try { d.hasText(page) } catch (_: Throwable) { false }
            }
            if (alreadyHasText) {
                Toast.makeText(context, "This page already has selectable text. Long-press to select.", Toast.LENGTH_LONG).show()
                return@launch
            }
            loadingCb?.invoke(true)
            try {
                // Render the page at about 2400 px on its long side: sharp enough for OCR.
                val size = d.pageSize(page)
                val scale = OCR_LONG_SIDE / maxOf(size[0], size[1])
                val w = (size[0] * scale).toInt().coerceAtLeast(1)
                val h = (size[1] * scale).toInt().coerceAtLeast(1)
                val bmp = withContext(Dispatchers.IO) {
                    val cookie = Cookie()
                    try {
                        d.render(page, w, h, 0, 0, w, h, cookie)
                    } finally {
                        cookie.destroy()
                    }
                } ?: throw IllegalStateException("render failed")
                val text = try {
                    PageOcr.recognise(bmp, script, 1f / scale)
                } finally {
                    bmp.recycle()
                }
                if (text.count == 0) {
                    Toast.makeText(context, "No text was found on this page", Toast.LENGTH_LONG).show()
                } else {
                    withContext(Dispatchers.IO) { d.setOcrText(page, text) }
                    viewer?.reloadPageText(page)
                    Toast.makeText(context, "Text recognised. Long-press to select.", Toast.LENGTH_LONG).show()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                val msg = if (e is com.google.mlkit.common.MlKitException &&
                    e.errorCode == com.google.mlkit.common.MlKitException.UNAVAILABLE
                ) {
                    "Downloading the text-recognition model. Check your internet and try again in a minute."
                } else {
                    "Text recognition failed on this page."
                }
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            } finally {
                loadingCb?.invoke(false)
            }
        }
    }

    private fun copyPageText(context: Context) {
        val d = doc ?: return
        val page = viewer?.currentPage ?: return
        scope.launch {
            val text = withContext(Dispatchers.IO) {
                try {
                    val t = d.pageInfo(page).text
                    if (t.count == 0) "" else t.extract(0, t.count - 1)
                } catch (_: Throwable) {
                    ""
                }
            }
            if (text.isBlank()) {
                Toast.makeText(context, "No text on this page. For scanned pages, use OCR first.", Toast.LENGTH_LONG).show()
                return@launch
            }
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("PDF page text", text))
            Toast.makeText(context, "Page text copied", Toast.LENGTH_SHORT).show()
        }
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
        val gap = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = dp(ctx, 6)
        }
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
            LinearLayout.LayoutParams(gap)
        )
        if (doc?.canAnnotate() == true) {
            bar.addView(pill(ctx, "Highlight") { addMarkup(ctx, Markup.HIGHLIGHT) }, LinearLayout.LayoutParams(gap))
            bar.addView(pill(ctx, "Underline") { addMarkup(ctx, Markup.UNDERLINE) }, LinearLayout.LayoutParams(gap))
            bar.addView(pill(ctx, "Note") { addNoteAtSelection(ctx) }, LinearLayout.LayoutParams(gap))
        }
        // The buttons may not all fit on a narrow phone, so the bar can scroll sideways.
        val holder = android.widget.HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(ctx, 8), 0, dp(ctx, 8), 0)
            clipToPadding = false
            addView(bar)
        }
        selectionBar = holder
        frame.addView(
            holder,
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

    // ── Annotations ──────────────────────────────────────────────────────────

    private fun addMarkup(context: Context, kind: Markup) {
        val d = doc ?: return
        val v = viewer ?: return
        val (page, rects) = v.selectionForMarkup() ?: return
        v.clearSelection()
        scope.launch {
            try {
                withContext(Dispatchers.IO) { d.addMarkup(page, rects, kind) }
                viewer?.redrawPage(page)
            } catch (_: Throwable) {
                Toast.makeText(context, "Could not add it to this PDF", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun addNoteAtSelection(context: Context) {
        val v = viewer ?: return
        val (page, at) = v.selectionStart() ?: return
        v.clearSelection()
        editNoteDialog(context, "Add note", "") { text ->
            val d = doc ?: return@editNoteDialog
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { d.addNote(page, at.x, at.y, text) }
                    viewer?.redrawPage(page)
                } catch (_: Throwable) {
                    Toast.makeText(context, "Could not add the note", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun editNoteDialog(context: Context, title: String, start: String, onSave: (String) -> Unit) {
        val input = EditText(context).apply {
            setText(start)
            minLines = 3
            gravity = Gravity.TOP or Gravity.START
        }
        MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val t = input.text.toString().trim()
                if (t.isNotEmpty()) onSave(t)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** A tap that wasn't on a link: open an annotation if one is there, else toggle full screen. */
    private fun onBackgroundTap(context: Context, page: Int, x: Float, y: Float) {
        val d = doc
        if (page < 0 || d == null || !d.canAnnotate()) {
            toggleFullScreen()
            return
        }
        scope.launch {
            val hit = withContext(Dispatchers.IO) {
                try { d.annotationAt(page, x, y) } catch (_: Throwable) { null }
            }
            if (hit == null) toggleFullScreen() else showAnnotationDialog(context, page, hit)
        }
    }

    private fun showAnnotationDialog(context: Context, page: Int, hit: AnnotationHit) {
        val d = doc ?: return
        val isNote = hit.type == com.artifex.mupdf.fitz.PDFAnnotation.TYPE_TEXT
        val builder = MaterialAlertDialogBuilder(context)
            .setTitle(if (isNote) "Note" else "Annotation")
            .setNegativeButton("Delete") { _, _ ->
                scope.launch {
                    withContext(Dispatchers.IO) { d.deleteAnnotation(page, hit.index) }
                    viewer?.redrawPage(page)
                }
            }
            .setNeutralButton("Close", null)
        if (hit.contents.isNotBlank()) builder.setMessage(hit.contents)
        builder.setPositiveButton(if (isNote || hit.contents.isNotBlank()) "Edit" else "Add note") { _, _ ->
            editNoteDialog(context, "Note", hit.contents) { text ->
                scope.launch {
                    withContext(Dispatchers.IO) { d.setAnnotationText(page, hit.index, text) }
                    viewer?.redrawPage(page)
                }
            }
        }
        builder.show()
    }

    // ── Full screen ──────────────────────────────────────────────────────────

    private fun toggleFullScreen() {
        setFullScreen(!fullScreen)
    }

    private fun setFullScreen(on: Boolean) {
        fullScreen = on
        val vis = if (on) View.GONE else View.VISIBLE
        if (doc != null) {
            buttonRow?.visibility = vis
            indicator?.visibility = vis
        }
        val toolbar = fragment.view?.findViewById<View>(R.id.readerToolbar)
        (toolbar?.parent as? View)?.visibility = vis
        val window = fragment.activity?.window ?: return
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    // ── Page bookmarks ───────────────────────────────────────────────────────

    private fun togglePageBookmark(context: Context) {
        val u = uriString ?: return
        val page = viewer?.currentPage ?: return
        val repo = pageBookmarks ?: return
        val adding = page !in bookmarkedPages
        if (adding) bookmarkedPages.add(page) else bookmarkedPages.remove(page)
        updateIndicator(page)
        scope.launch {
            try {
                withContext(Dispatchers.IO) { if (adding) repo.add(u, page) else repo.remove(u, page) }
            } catch (_: Throwable) {
            }
        }
        Toast.makeText(
            context,
            if (adding) "Page ${page + 1} bookmarked" else "Bookmark removed from page ${page + 1}",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showPageBookmarks(context: Context) {
        val pages = bookmarkedPages.sorted()
        if (pages.isEmpty()) {
            Toast.makeText(context, "No bookmarked pages yet. Use More → Bookmark this page.", Toast.LENGTH_LONG).show()
            return
        }
        val labels = pages.map { "Page ${it + 1}" }.toTypedArray()
        MaterialAlertDialogBuilder(context)
            .setTitle("Bookmarked pages")
            .setItems(labels) { _, which -> viewer?.goToPage(pages[which]) }
            .setNegativeButton("Close", null)
            .show()
    }

    // ── Print ────────────────────────────────────────────────────────────────

    private fun printDocument(context: Context) {
        val d = doc ?: return
        val u = uriString ?: return
        val activity = fragment.activity ?: return
        scope.launch {
            // Unsaved highlights/notes: print a freshly saved copy so they are included.
            val temp: File? = if (d.modified) {
                withContext(Dispatchers.IO) {
                    try {
                        File(context.cacheDir, "print_${System.nanoTime()}.pdf").also { d.saveTo(it) }
                    } catch (_: Throwable) {
                        null
                    }
                }
            } else {
                null
            }
            val appCtx = context.applicationContext
            try {
                PdfSaver.print(activity, displayName) {
                    if (temp != null) temp.inputStream() else appCtx.contentResolver.openInputStream(Uri.parse(u))
                }
            } catch (_: Throwable) {
                Toast.makeText(context, "Printing is not available on this phone", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun queryName(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { c -> if (c.moveToFirst()) c.getString(0)?.let { return it } }
        } catch (_: Throwable) {
        }
        return uri.lastPathSegment ?: "Document"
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
            val dialog = MaterialAlertDialogBuilder(context)
                .setTitle("Password required")
                .setMessage(if (wrong) "Incorrect password. Please try again." else "This $noun is password protected.")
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
        MaterialAlertDialogBuilder(context)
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
                Toast.makeText(context, "This $noun has no contents list", Toast.LENGTH_SHORT).show()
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
        val mark = if (page in bookmarkedPages) "★ " else ""
        indicator?.text = "$mark${page + 1} / $count"
    }

    private fun saveProgressNow() {
        val u = uriString ?: return
        val d = doc ?: return
        progress?.save(u, latestPage, d.pageCount)
    }

    // ── ReaderEngine ─────────────────────────────────────────────────────────

    override fun onDestroy() {
        handler.removeCallbacks(saveRunnable)
        saveProgressNow()
        if (fullScreen) setFullScreen(false)
        searchJob?.cancel()
        ocrJob?.cancel()
        scope.cancel()
        viewer?.release()
        renderer?.shutdown()
        val d = doc
        doc = null
        renderer = null
        viewer = null
        if (d == null) return
        val ctx = appContext
        val u = uriString
        val name = displayName
        Thread {
            // Save highlights and notes into the PDF, then close it.
            var saved: File? = null
            if (d.modified && ctx != null && u != null) {
                try {
                    saved = File(ctx.cacheDir, "save_${System.nanoTime()}.pdf").also { d.saveTo(it) }
                } catch (_: Throwable) {
                    saved = null
                }
            }
            d.close()
            if (saved != null && ctx != null && u != null) {
                val msg = PdfSaver.writeBack(ctx, saved, Uri.parse(u), name)
                Handler(Looper.getMainLooper()).post { Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show() }
            } else if (d.modified && ctx != null) {
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(ctx, "Your highlights and notes could not be saved", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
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
        const val PREF_DARK_PAGES = "pdf_dark_pages"
        const val PREF_BOOK_PAGER = "book_pager_mode"
        const val PREF_BOOK_EM = "book_text_size"
        const val OCR_LONG_SIDE = 2400f
    }
}
