package com.example.docreader.reader

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.webkit.WebView
import com.example.docreader.data.FileType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.example.docreader.reader.word.PasswordNeededException
import com.example.docreader.reader.word.WordHtml
import com.example.docreader.reader.word.WordLoader
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONTokener
import kotlin.coroutines.resume
import android.app.Activity
import android.content.ContextWrapper
import android.webkit.JavascriptInterface
import android.widget.LinearLayout
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.example.docreader.R
import com.example.docreader.reader.slides.SlideHtml
import com.example.docreader.reader.slides.SlideLoader

class OfficeReaderEngine : ReaderEngine {

    private var webView: WebView? = null
    private var loadJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.Main)
    private var unzippedDir: File? = null
    private var loadingCallback: ((Boolean) -> Unit)? = null
    private var searchCallback: ((Int, Int) -> Unit)? = null
    private var wordDir: File? = null
    private var contentsPill: TextView? = null
    private var uiContext: Context? = null

    override fun load(context: Context, uri: Uri, fileType: FileType, container: ViewGroup) {
        webView = WebView(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.loadWithOverviewMode = true
            settings.useWideViewPort = true
            settings.allowFileAccess = true 
            settings.javaScriptEnabled = true
            settings.textZoom = 100 // Prevent Android user text scaling from breaking absolute positioning
        }
        
        uiContext = context
        webView?.settings?.builtInZoomControls = true
        webView?.setFindListener { active, total, done ->
            if (done) searchCallback?.invoke(if (total == 0) 0 else active, total)
        }
        webView?.webViewClient = makeClient(context)

        // The page plus a "Contents" button that appears when the document has headings.
        val frame = FrameLayout(context)
        frame.addView(webView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val density = context.resources.displayMetrics.density
        val pill = TextView(context).apply {
            text = "Contents"
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding((14 * density).toInt(), (8 * density).toInt(), (14 * density).toInt(), (8 * density).toInt())
            background = GradientDrawable().apply {
                cornerRadius = 20 * density
                setColor(Color.argb(210, 32, 33, 36))
            }
            visibility = View.GONE
            setOnClickListener { showContents(context) }
        }
        contentsPill = pill
        frame.addView(pill, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.START
            val m = (16 * density).toInt()
            setMargins(m, m, m, m)
        })
        container.removeAllViews()
        container.addView(frame)

        loadingCallback?.invoke(true)

        if (fileType == FileType.WORD || fileType == FileType.ODT) {
            loadJob = scope.launch { loadWord(context, uri) }
            return
        }
        if (fileType == FileType.SLIDES || fileType == FileType.ODP) {
            setupSlides(context, frame)
            loadJob = scope.launch { loadSlides(context, uri) }
            return
        }

        // Plain HTML files (everything else has its own viewer)
        loadJob = scope.launch {
            val htmlContent = withContext(Dispatchers.IO) {
                try {
                    context.contentResolver.openInputStream(uri)?.use { it.bufferedReader().readText() }
                        ?: "<html><body>Could not open this file.</body></html>"
                } catch (e: Exception) {
                    "<html><body>Error loading file: ${e.message}</body></html>"
                }
            }
            webView?.loadDataWithBaseURL(null, htmlContent, "text/html", "UTF-8", null)
        }
    }


    // ── Word documents ───────────────────────────────────────────────────────

    private suspend fun loadWord(context: Context, uri: Uri) {
        val dir = File(context.cacheDir, "word_${System.nanoTime()}").apply { mkdirs() }
        wordDir = dir
        var password: String? = null
        var wrong = false
        while (true) {
            try {
                val file = withContext(Dispatchers.IO) { WordLoader.load(context, uri, dir, password) }
                webView?.loadUrl(Uri.fromFile(file).toString())
                return
            } catch (e: PasswordNeededException) {
                loadingCallback?.invoke(false)
                val pw = askPassword(context, wrong) ?: run {
                    showHtml(WordHtml.message("Password required", "This document is password protected."))
                    return
                }
                wrong = true
                password = pw
                loadingCallback?.invoke(true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                showHtml(WordHtml.message("This document is too large", "There isn't enough memory to open it on this phone."))
                return
            } catch (e: Throwable) {
                showHtml(WordHtml.message("This document can't be opened", "The file may be damaged or in a format that isn't supported yet."))
                return
            }
        }
    }


    // ── PowerPoint ───────────────────────────────────────────────────────────

    private var slideDir: File? = null
    private var slideBar: LinearLayout? = null
    private var slideCounter: TextView? = null
    private var exitPill: TextView? = null
    private var presenting = false
    private var thumbsOpen = false
    private var slideCount = 0
    private var currentSlide = 0
    private var backCallback: OnBackPressedCallback? = null
    private val slidePrefs by lazy { uiContext?.getSharedPreferences("slides", Context.MODE_PRIVATE) }

    private fun slideMode(): String = slidePrefs?.getString("mode", "swipe") ?: "swipe"
    private fun slideNotes(): Boolean = slidePrefs?.getBoolean("notes", false) ?: false

    private fun activityOf(context: Context?): Activity? {
        var c = context
        while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
        return null
    }

    private fun pill(context: Context, label: String, onClick: () -> Unit): TextView {
        val d = context.resources.displayMetrics.density
        return TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding((14 * d).toInt(), (8 * d).toInt(), (14 * d).toInt(), (8 * d).toInt())
            background = GradientDrawable().apply { cornerRadius = 20 * d; setColor(Color.argb(215, 32, 33, 36)) }
            setOnClickListener { onClick() }
        }
    }

    inner class SlideBridge {
        @JavascriptInterface
        fun onSlide(index: Int, count: Int) {
            webView?.post {
                currentSlide = index; slideCount = count
                slideCounter?.text = if (count > 0) "${index + 1} / $count" else "0 / 0"
            }
        }

        @JavascriptInterface
        fun onThumbs(a: Int, b: Int) {
            webView?.post { thumbsOpen = false; updateBack() }
        }

        @JavascriptInterface
        fun onTap(a: Int, b: Int) {
            webView?.post {
                if (!presenting && !thumbsOpen) slideBar?.let { it.visibility = if (it.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
            }
        }
    }

    private fun setupSlides(context: Context, frame: FrameLayout) {
        val d = context.resources.displayMetrics.density
        webView?.addJavascriptInterface(SlideBridge(), "DRBridge")
        webView?.settings?.builtInZoomControls = true
        val bar = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        fun gap() = View(context).apply { layoutParams = LinearLayout.LayoutParams((8 * d).toInt(), 1) }
        bar.addView(pill(context, "Slides") { js("DR.thumbs(true)"); thumbsOpen = true; updateBack() })
        bar.addView(gap())
        slideCounter = pill(context, "–") { goToSlideDialog(context) }
        bar.addView(slideCounter)
        bar.addView(gap())
        bar.addView(pill(context, "Present") { setPresenting(true) })
        bar.addView(gap())
        bar.addView(pill(context, "⋮") { slideMenu(context) })
        slideBar = bar
        frame.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            bottomMargin = (16 * d).toInt()
        })
        val exit = pill(context, "✕  Exit") { setPresenting(false) }.apply { visibility = View.GONE; alpha = 0.75f }
        exitPill = exit
        frame.addView(exit, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.END
            val m = (12 * d).toInt(); setMargins(m, m, m, m)
        })
        contentsPill?.visibility = View.GONE

        val act = activityOf(context) as? ComponentActivity
        if (act != null) {
            val cb = object : OnBackPressedCallback(false) {
                override fun handleOnBackPressed() {
                    when {
                        thumbsOpen -> { js("DR.thumbs(false)"); thumbsOpen = false; updateBack() }
                        presenting -> setPresenting(false)
                    }
                }
            }
            act.onBackPressedDispatcher.addCallback(cb)
            backCallback = cb
        }
    }

    private fun updateBack() {
        backCallback?.isEnabled = thumbsOpen || presenting
    }

    private fun js(code: String) {
        webView?.evaluateJavascript("if(window.DR){$code}", null)
    }

    private suspend fun loadSlides(context: Context, uri: Uri) {
        val dir = File(context.cacheDir, "slides_${System.nanoTime()}").apply { mkdirs() }
        slideDir = dir
        var password: String? = null
        var wrong = false
        while (true) {
            try {
                val mode = slideMode(); val notes = slideNotes()
                val file = withContext(Dispatchers.IO) { SlideLoader.load(context, uri, dir, password, mode, notes) }
                webView?.loadUrl(Uri.fromFile(file).toString())
                return
            } catch (e: PasswordNeededException) {
                loadingCallback?.invoke(false)
                val pw = askPassword(context, wrong) ?: run {
                    showHtml(SlideHtml.message("Password required", "This presentation is password protected."))
                    slideBar?.visibility = View.GONE
                    return
                }
                wrong = true
                password = pw
                loadingCallback?.invoke(true)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                showHtml(SlideHtml.message("This presentation is too large", "There isn't enough memory to open it on this phone."))
                slideBar?.visibility = View.GONE
                return
            } catch (e: Throwable) {
                showHtml(SlideHtml.message("This presentation can't be opened", "The file may be damaged or in a format that isn't supported yet."))
                slideBar?.visibility = View.GONE
                return
            }
        }
    }

    private fun setPresenting(on: Boolean) {
        presenting = on
        js(if (on) "DR.setMode('present')" else "DR.setMode('${slideMode()}')")
        slideBar?.visibility = if (on) View.GONE else View.VISIBLE
        exitPill?.visibility = if (on) View.VISIBLE else View.GONE
        webView?.keepScreenOn = on
        val act = activityOf(uiContext)
        val toolbar = act?.findViewById<View>(R.id.readerToolbar)
        (toolbar?.parent as? View)?.visibility = if (on) View.GONE else View.VISIBLE
        act?.window?.let { w ->
            val c = WindowCompat.getInsetsController(w, w.decorView)
            if (on) {
                c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                c.hide(WindowInsetsCompat.Type.systemBars())
            } else c.show(WindowInsetsCompat.Type.systemBars())
        }
        updateBack()
    }

    private fun slideMenu(context: Context) {
        val dialog = BottomSheetDialog(context)
        val d = context.resources.displayMetrics.density
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(0, (8 * d).toInt(), 0, (16 * d).toInt()) }
        fun item(label: String, action: () -> Unit) {
            list.addView(TextView(context).apply {
                text = label
                textSize = 16f
                setPadding((24 * d).toInt(), (14 * d).toInt(), (24 * d).toInt(), (14 * d).toInt())
                setOnClickListener { dialog.dismiss(); action() }
            })
        }
        val scroll = slideMode() == "scroll"
        item(if (scroll) "Swipe one slide at a time" else "Scroll through all slides") {
            val m = if (scroll) "swipe" else "scroll"
            slidePrefs?.edit()?.putString("mode", m)?.apply()
            js("DR.setMode('$m')")
        }
        val notes = slideNotes()
        item(if (notes) "Hide speaker notes" else "Show speaker notes") {
            slidePrefs?.edit()?.putBoolean("notes", !notes)?.apply()
            js("DR.setNotes(${!notes})")
        }
        item("Go to slide…") { goToSlideDialog(context) }
        dialog.setContentView(list)
        dialog.show()
    }

    private fun goToSlideDialog(context: Context) {
        if (slideCount <= 0) return
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "1 – $slideCount"
        }
        MaterialAlertDialogBuilder(context)
            .setTitle("Go to slide")
            .setView(input)
            .setPositiveButton("Go") { _, _ ->
                input.text.toString().toIntOrNull()?.let { n -> js("DR.go(${(n - 1).coerceIn(0, slideCount - 1)})") }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showHtml(html: String) {
        webView?.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
    }

    private suspend fun askPassword(context: Context, wrong: Boolean): String? =
        suspendCancellableCoroutine { cont ->
            val input = EditText(context).apply {
                hint = "Password"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            val dialog = MaterialAlertDialogBuilder(context)
                .setTitle("Password required")
                .setMessage(if (wrong) "Incorrect password. Please try again." else "This document is password protected.")
                .setView(input)
                .setPositiveButton("Open") { _, _ -> if (cont.isActive) cont.resume(input.text.toString()) }
                .setNegativeButton("Cancel") { _, _ -> if (cont.isActive) cont.resume(null) }
                .setOnCancelListener { if (cont.isActive) cont.resume(null) }
                .create()
            cont.invokeOnCancellation { dialog.dismiss() }
            dialog.show()
        }

    // ── Shared page behaviour ────────────────────────────────────────────────

    private fun makeClient(context: Context) = object : android.webkit.WebViewClient() {
        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            loadingCallback?.invoke(false)
            loadOutline()
        }

        /** Web and e-mail links open outside; links inside the document stay here. */
        override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?): Boolean {
            val u = request?.url ?: return false
            val scheme = u.scheme ?: return false
            if (scheme == "http" || scheme == "https" || scheme == "mailto" || scheme == "tel") {
                try {
                    context.startActivity(Intent(Intent.ACTION_VIEW, u))
                } catch (_: Throwable) {
                    Toast.makeText(context, "No app can open this link", Toast.LENGTH_SHORT).show()
                }
                return true
            }
            return false
        }
    }

    private var outline: List<Triple<String, Int, String>> = emptyList()

    /** Collects headings marked with data-outline, for the Contents list. */
    private fun loadOutline() {
        val js = "JSON.stringify(Array.prototype.map.call(document.querySelectorAll('[data-outline]')," +
            "function(e){return [e.id, +e.getAttribute('data-outline'), (e.textContent||'').trim().slice(0,120)];}))"
        webView?.evaluateJavascript(js) { raw ->
            outline = try {
                val str = JSONTokener(raw).nextValue() as? String ?: "[]"
                val arr = JSONArray(str)
                (0 until arr.length()).mapNotNull { i ->
                    val item = arr.getJSONArray(i)
                    val title = item.getString(2)
                    if (title.isBlank()) null else Triple(item.getString(0), item.getInt(1), title)
                }
            } catch (_: Throwable) {
                emptyList()
            }
            contentsPill?.visibility = if (outline.isNotEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun showContents(context: Context) {
        if (outline.isEmpty()) return
        val density = context.resources.displayMetrics.density
        val dialog = BottomSheetDialog(context)
        val list = android.widget.LinearLayout(context).apply { orientation = android.widget.LinearLayout.VERTICAL }
        for ((id, level, title) in outline) {
            list.addView(TextView(context).apply {
                text = title
                textSize = if (level == 0) 16f else 15f
                setPadding(((16 + 16 * level.coerceAtMost(4)) * density).toInt(), (12 * density).toInt(), (16 * density).toInt(), (12 * density).toInt())
                setOnClickListener {
                    webView?.evaluateJavascript("var e=document.getElementById('$id'); if(e) e.scrollIntoView();", null)
                    dialog.dismiss()
                }
            })
        }
        val scroll = android.widget.ScrollView(context).apply { addView(list) }
        dialog.setContentView(scroll)
        dialog.show()
    }

    override fun copyText(): Boolean {
        val ctx = uiContext ?: return false
        webView?.evaluateJavascript("window.getSelection().toString()") { raw ->
            val text = try { JSONTokener(raw).nextValue() as? String } catch (_: Throwable) { null }
            if (text.isNullOrBlank()) {
                Toast.makeText(ctx, "Long-press text to select it first", Toast.LENGTH_SHORT).show()
            } else {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Document text", text))
                Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
            }
        }
        return true
    }

    override fun findNext() {
        webView?.findNext(true)
    }

    override fun findPrevious() {
        webView?.findNext(false)
    }

    override fun setSearchCallback(callback: (current: Int, total: Int) -> Unit) {
        searchCallback = callback
    }

    private fun getFileName(context: Context, uri: Uri): String {
        var name = ""
        val cursor: Cursor? = context.contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            if (it.moveToFirst()) {
                val index = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index != -1) {
                    name = it.getString(index)
                }
            }
        }
        if (name.isEmpty()) {
            name = uri.path ?: ""
        }
        return name
    }

    override fun onDestroy() {
        loadJob?.cancel()
        webView?.destroy()
        webView = null
        
        if (presenting) setPresenting(false)
        backCallback?.remove()
        backCallback = null
        val dirs = listOfNotNull(unzippedDir, wordDir, slideDir)
        Thread { dirs.forEach { it.deleteRecursively() } }.start()
    }

    override fun search(query: String) {
        webView?.findAllAsync(query)
    }

    override fun setOnLoadingStateListener(callback: (Boolean) -> Unit) {
        this.loadingCallback = callback
    }
}