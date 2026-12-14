package com.example.docreader.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.Settings
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.widget.SearchView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.MenuHost
import androidx.core.view.MenuProvider
import androidx.documentfile.provider.DocumentFile
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.docreader.R
import com.example.docreader.data.FileType
import com.example.docreader.databinding.FragmentHomeBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private val viewModel: HomeViewModel by activityViewModels()
    private lateinit var adapter: DocumentsAdapter
    private lateinit var headerAdapter: HomeHeaderAdapter

    private var isDarkModeEnabled = false
    private val prefs by lazy { requireContext().getSharedPreferences("home_prefs", android.content.Context.MODE_PRIVATE) }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted: Boolean ->
        if (isGranted) viewModel.loadDocuments()
        else Toast.makeText(context, "Permission denied.", Toast.LENGTH_SHORT).show()
    }

    private val openMultipleDocumentsLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        if (uris.isNotEmpty()) viewModel.importDocuments(uris)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val currentNightMode = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        isDarkModeEnabled = currentNightMode == android.content.res.Configuration.UI_MODE_NIGHT_YES

        setupRecyclerView()
        setupFilters()
        setupSearch()
        setupTopButtons()
        setupBottomNav()
        binding.fabImport.setOnClickListener { openMultipleDocumentsLauncher.launch(arrayOf("*/*")) }
        observeViewModel()
        checkPermissionAndLoad(force = false)
    }

    // ── top bar ─────────────────────────────────────────────────────────────

    private fun setupSearch() {
        binding.searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val q = s?.toString() ?: ""
                binding.btnClearSearch.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                viewModel.searchDocuments(q)
            }
        })
        binding.searchInput.setOnEditorActionListener { v, _, _ ->
            (requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(v.windowToken, 0)
            v.clearFocus(); true
        }
        binding.btnClearSearch.setOnClickListener { binding.searchInput.setText("") }
    }

    private fun setupTopButtons() {
        applyViewMode(prefs.getBoolean("grid", false))
        binding.btnViewMode.setOnClickListener {
            val grid = !adapter.grid
            prefs.edit().putBoolean("grid", grid).apply()
            applyViewMode(grid)
        }
        binding.btnMenu.setOnClickListener { v ->
            val popup = android.widget.PopupMenu(requireContext(), v)
            popup.menuInflater.inflate(R.menu.home_menu, popup.menu)
            popup.menu.findItem(R.id.action_dark_mode)?.title = if (isDarkModeEnabled) "Light mode" else "Dark mode"
            popup.menu.findItem(R.id.action_add_file)?.title = "Import file"
            popup.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.action_refresh -> { checkPermissionAndLoad(); Toast.makeText(context, "Refreshing…", Toast.LENGTH_SHORT).show() }
                    R.id.action_add_file -> openMultipleDocumentsLauncher.launch(arrayOf("*/*"))
                    R.id.action_sort -> showSortDialog()
                    R.id.action_about -> findNavController().navigate(R.id.action_homeFragment_to_aboutFragment)
                    R.id.action_dark_mode -> {
                        isDarkModeEnabled = !isDarkModeEnabled
                        AppCompatDelegate.setDefaultNightMode(if (isDarkModeEnabled) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO)
                    }
                }
                true
            }
            popup.show()
        }
    }

    private fun applyViewMode(grid: Boolean) {
        adapter.grid = grid
        binding.btnViewMode.setImageResource(if (grid) R.drawable.ic_list else R.drawable.ic_grid)
        val rv = binding.recyclerViewDocuments
        if (grid) {
            val glm = androidx.recyclerview.widget.GridLayoutManager(requireContext(), 2)
            glm.spanSizeLookup = object : androidx.recyclerview.widget.GridLayoutManager.SpanSizeLookup() {
                override fun getSpanSize(position: Int) = if (position == 0) 2 else 1
            }
            rv.layoutManager = glm
            rv.setPadding(dp(10), 0, dp(10), dp(88))
        } else {
            rv.layoutManager = LinearLayoutManager(requireContext())
            rv.setPadding(0, 0, 0, dp(88))
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun setupBottomNav() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            viewModel.setTab(when (item.itemId) {
                R.id.nav_recent -> HomeViewModel.Tab.RECENT
                R.id.nav_bookmarks -> HomeViewModel.Tab.BOOKMARKS
                else -> HomeViewModel.Tab.FILES
            })
            binding.recyclerViewDocuments.scrollToPosition(0)
            true
        }
    }

    private fun showSortDialog() {
        val options = arrayOf("Date modified · newest first", "Date modified · oldest first", "Name · A to Z", "Name · Z to A", "Size · largest first", "Size · smallest first")
        val f = viewModel.getCurrentSortField(); val d = viewModel.getCurrentSortDirection()
        val current = when (f) {
            HomeViewModel.SortField.DATE -> if (d == HomeViewModel.SortDirection.DESC) 0 else 1
            HomeViewModel.SortField.NAME -> if (d == HomeViewModel.SortDirection.ASC) 2 else 3
            HomeViewModel.SortField.SIZE -> if (d == HomeViewModel.SortDirection.DESC) 4 else 5
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Sort by")
            .setSingleChoiceItems(options, current) { dialog, which ->
                viewModel.setSortField(when (which / 2) { 0 -> HomeViewModel.SortField.DATE; 1 -> HomeViewModel.SortField.NAME; else -> HomeViewModel.SortField.SIZE })
                val desc = when (which) { 0, 3, 4 -> true; else -> false }
                viewModel.setSortDirection(if (desc) HomeViewModel.SortDirection.DESC else HomeViewModel.SortDirection.ASC)
                dialog.dismiss()
            }
            .show()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshRecent()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) viewModel.loadDocuments(force = false)
    }

    private fun checkPermissionAndLoad(force: Boolean = true) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) viewModel.loadDocuments(force) else showPermissionChoiceDialog()
        } else {
            if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) viewModel.loadDocuments(force)
            else showPermissionChoiceDialog()
        }
    }

    private fun showPermissionChoiceDialog() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Find your documents")
            .setMessage("Allow DocReader to see the documents on this phone, so they all appear here automatically. Or pick files yourself, one at a time.")
            .setPositiveButton("Allow access") { _, _ ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                        intent.addCategory("android.intent.category.DEFAULT")
                        intent.data = Uri.parse("package:${requireContext().packageName}")
                        startActivity(intent)
                    } catch (e: Exception) {
                        startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                    }
                } else {
                    requestPermissionLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
                }
            }
            .setNegativeButton("Pick files") { _, _ -> openMultipleDocumentsLauncher.launch(arrayOf("*/*")) }
            .setNeutralButton("Not now", null)
            .show()
    }

    // ── list ────────────────────────────────────────────────────────────────

    private fun observeViewModel() {
        viewModel.uiState.observe(viewLifecycleOwner) { documents ->
            adapter.submitList(documents)
            updateEmptyState(documents.isEmpty())
        }
        viewModel.header.observe(viewLifecycleOwner) { headerAdapter.state = it }
    }

    private fun updateEmptyState(empty: Boolean) {
        binding.emptyStateView.visibility = if (empty) View.VISIBLE else View.GONE
        if (!empty) return
        val (icon, title, text) = when {
            viewModel.hasQueryOrFilter() -> Triple(R.drawable.ic_search_24dp, "No matching documents", "Try another name or filter")
            viewModel.currentTab() == HomeViewModel.Tab.RECENT -> Triple(R.drawable.ic_history, "Nothing opened yet", "Documents you open will appear here")
            viewModel.currentTab() == HomeViewModel.Tab.BOOKMARKS -> Triple(R.drawable.ic_star_border, "No bookmarks yet", "Tap ⋮ on a file and choose Bookmark")
            else -> Triple(R.drawable.ic_folder, "No documents yet", "Tap Import file to open a document")
        }
        binding.emptyIcon.setImageResource(icon)
        binding.emptyTitle.text = title
        binding.emptyText.text = text
    }

    private fun setupFilters() {
        val chips = mapOf(
            R.id.chip_pdf to R.color.file_pdf, R.id.chip_word to R.color.file_word, R.id.chip_slides to R.color.file_powerpoint,
            R.id.chip_sheets to R.color.file_excel, R.id.chip_text to R.color.file_text, R.id.chip_ebooks to R.color.file_ebook,
            R.id.chip_odf to R.color.file_odf,
        )
        for ((id, color) in chips) {
            binding.root.findViewById<com.google.android.material.chip.Chip>(id)?.apply {
                chipIcon = ContextCompat.getDrawable(requireContext(), R.drawable.bg_dot)
                chipIconTint = android.content.res.ColorStateList.valueOf(ContextCompat.getColor(requireContext(), color))
            }
        }
        binding.chipGroupFilters.setOnCheckedStateChangeListener { _, ids ->
            viewModel.toggleBookmarkFilter(false)
            viewModel.setFilterTypes(when (ids.firstOrNull()) {
                R.id.chip_pdf -> setOf(FileType.PDF)
                R.id.chip_word -> setOf(FileType.WORD)
                R.id.chip_slides -> setOf(FileType.SLIDES)
                R.id.chip_sheets -> setOf(FileType.SHEETS)
                R.id.chip_text -> setOf(FileType.TEXT, FileType.MARKDOWN, FileType.JSON, FileType.XML, FileType.RTF, FileType.HTML)
                R.id.chip_ebooks -> setOf(FileType.EPUB, FileType.MOBI, FileType.CBZ, FileType.CBR, FileType.DJVU)
                R.id.chip_odf -> setOf(FileType.ODT, FileType.ODS, FileType.ODP)
                else -> null
            })
        }
    }

    private fun openDocument(item: DocumentItem) {
        val bundle = Bundle().apply {
            putString("documentUri", item.uri)
            putString("documentName", item.name)
            putString("documentType", item.extension)
            putBoolean("isBookmarked", item.isBookmarked)
        }
        findNavController().navigate(R.id.action_homeFragment_to_readerFragment, bundle)
    }

    private fun setupRecyclerView() {
        adapter = DocumentsAdapter(
            onItemClick = { openDocument(it) },
            onMoreClick = { item, _ -> showFileOptionsSheet(item) }
        )
        headerAdapter = HomeHeaderAdapter(onContinue = { openDocument(it) }, onSort = { showSortDialog() })
        binding.recyclerViewDocuments.adapter = ConcatAdapter(
            ConcatAdapter.Config.Builder().setIsolateViewTypes(true).build(),
            headerAdapter, adapter
        )
        binding.recyclerViewDocuments.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerViewDocuments.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                if (dy > 6 && binding.fabImport.isExtended) binding.fabImport.shrink()
                else if (dy < -6 && !binding.fabImport.isExtended) binding.fabImport.extend()
            }
        })
    }

    private fun showFileOptionsSheet(item: DocumentItem) {
        val dialog = BottomSheetDialog(requireContext())
        val sheetView = layoutInflater.inflate(R.layout.bottom_sheet_file_options, null)

        sheetView.findViewById<TextView>(R.id.sheet_file_name).text = item.name
        (sheetView.findViewById<ViewGroup>(R.id.option_select)).let { g ->
            for (i in 0 until g.childCount) (g.getChildAt(i) as? TextView)?.text = if (item.isBookmarked) "Remove bookmark" else "Bookmark"
        }

        sheetView.findViewById<View>(R.id.option_select).setOnClickListener {
            dialog.dismiss()
            viewModel.toggleBookmarkStatus(item.uri)
            Toast.makeText(context, if (item.isBookmarked) "Bookmark removed" else "Bookmarked", Toast.LENGTH_SHORT).show()
        }

        sheetView.findViewById<View>(R.id.option_share).setOnClickListener {
            dialog.dismiss()
            shareFile(item)
        }

        sheetView.findViewById<View>(R.id.option_open_with).setOnClickListener {
            dialog.dismiss()
            openWithExternalApp(item)
        }

        sheetView.findViewById<View>(R.id.option_rename).setOnClickListener {
            dialog.dismiss()
            showRenameDialog(item)
        }

        sheetView.findViewById<View>(R.id.option_delete).setOnClickListener {
            dialog.dismiss()
            confirmAndDelete(item)
        }

        sheetView.findViewById<View>(R.id.option_file_info).setOnClickListener {
            dialog.dismiss()
            showFileInfoDialog(item)
        }

        dialog.setContentView(sheetView)
        dialog.show()
    }

    private fun shareFile(item: DocumentItem) {
        try {
            val uri = Uri.parse(item.uri)
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = requireContext().contentResolver.getType(uri) ?: "*/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(shareIntent, "Share \"${item.name}\""))
        } catch (e: Exception) {
            Toast.makeText(context, "Unable to share file", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openWithExternalApp(item: DocumentItem) {
        try {
            val uri = Uri.parse(item.uri)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, requireContext().contentResolver.getType(uri) ?: "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Open with"))
        } catch (e: Exception) {
            Toast.makeText(context, "No app found to open this file", Toast.LENGTH_SHORT).show()
        }
    }

    /** Returns true if the URI is a MediaStore content:// URI */
    private fun isMediaStoreUri(uri: Uri): Boolean {
        return uri.authority == "media" || uri.authority == MediaStore.AUTHORITY
    }

    private fun showRenameDialog(item: DocumentItem) {
        val input = EditText(requireContext()).apply {
            setText(item.name)
            // Position cursor before extension
            val dotIndex = item.name.lastIndexOf('.')
            if (dotIndex > 0) setSelection(0, dotIndex) else selectAll()
        }

        val container = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(64, 32, 64, 0)
            addView(input)
        }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Rename")
            .setView(container)
            .setPositiveButton("Rename") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty() && newName != item.name) {
                    performRename(item, newName)
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun performRename(item: DocumentItem, newName: String) {
        try {
            val uri = Uri.parse(item.uri)
            if (isMediaStoreUri(uri)) {
                // MediaStore rename via ContentResolver.update()
                val values = android.content.ContentValues().apply {
                    put(MediaStore.Files.FileColumns.DISPLAY_NAME, newName)
                }
                val updated = requireContext().contentResolver.update(uri, values, null, null)
                if (updated > 0) {
                    Toast.makeText(context, "Renamed to $newName", Toast.LENGTH_SHORT).show()
                    viewModel.loadDocuments()
                } else {
                    Toast.makeText(context, "Rename failed", Toast.LENGTH_SHORT).show()
                }
            } else {
                // SAF URI rename via DocumentFile
                val docFile = DocumentFile.fromSingleUri(requireContext(), uri)
                if (docFile?.renameTo(newName) == true) {
                    Toast.makeText(context, "Renamed to $newName", Toast.LENGTH_SHORT).show()
                    viewModel.loadDocuments()
                } else {
                    Toast.makeText(context, "Rename failed", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: SecurityException) {
            // On Android 10+ (API 30+), modifying others' files requires user consent
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val sender = (e as? android.app.RecoverableSecurityException)
                        ?.userAction?.actionIntent
                    if (sender != null) {
                        startIntentSenderForResult(sender.intentSender, 0, null, 0, 0, 0, null)
                    } else {
                        Toast.makeText(context, "Permission denied for rename", Toast.LENGTH_SHORT).show()
                    }
                } catch (_: Exception) {
                    Toast.makeText(context, "Permission denied for rename", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(context, "Cannot rename: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(context, "Cannot rename: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmAndDelete(item: DocumentItem) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("Delete file")
            .setMessage("Are you sure you want to delete \"${item.name}\"? This action cannot be undone.")
            .setPositiveButton("Delete") { _, _ ->
                performDelete(item)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun performDelete(item: DocumentItem) {
        try {
            val uri = Uri.parse(item.uri)
            if (isMediaStoreUri(uri)) {
                // MediaStore delete via ContentResolver.delete()
                val deleted = requireContext().contentResolver.delete(uri, null, null)
                if (deleted > 0) {
                    Toast.makeText(context, "Deleted", Toast.LENGTH_SHORT).show()
                    viewModel.removeDocument(item.uri)
                } else {
                    Toast.makeText(context, "Delete failed", Toast.LENGTH_SHORT).show()
                }
            } else {
                // SAF URI delete via DocumentFile
                val docFile = DocumentFile.fromSingleUri(requireContext(), uri)
                if (docFile?.delete() == true) {
                    Toast.makeText(context, "Deleted", Toast.LENGTH_SHORT).show()
                    viewModel.removeDocument(item.uri)
                } else {
                    Toast.makeText(context, "Delete failed", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val sender = (e as? android.app.RecoverableSecurityException)
                        ?.userAction?.actionIntent
                    if (sender != null) {
                        startIntentSenderForResult(sender.intentSender, 0, null, 0, 0, 0, null)
                    } else {
                        Toast.makeText(context, "Permission denied for delete", Toast.LENGTH_SHORT).show()
                    }
                } catch (_: Exception) {
                    Toast.makeText(context, "Permission denied for delete", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(context, "Cannot delete: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        } catch (e: Exception) {
            Toast.makeText(context, "Cannot delete: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showFileInfoDialog(item: DocumentItem) {
        val info = buildString {
            append("Name:  ${item.name}\n")
            append("Size:  ${item.size}\n")
            append("Date:  ${item.date}\n")
            append("Type:  ${item.extension.uppercase()}\n")
            append("URI:   ${item.uri}")
        }

        MaterialAlertDialogBuilder(requireContext())
            .setTitle("File info")
            .setMessage(info)
            .setPositiveButton("OK", null)
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}