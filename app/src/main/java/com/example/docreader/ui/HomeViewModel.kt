package com.example.docreader.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.viewModelScope
import com.example.docreader.data.DocumentEntity
import com.example.docreader.data.DocumentRepository
import com.example.docreader.data.FileType
import com.example.docreader.data.room.ReadingProgressEntity
import com.example.docreader.data.room.ReadingProgressRepository
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HomeViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = DocumentRepository(application)
    
    private val allDocuments = mutableListOf<DocumentEntity>()
    private val _uiState = MutableLiveData<List<DocumentItem>>()
    val uiState: LiveData<List<DocumentItem>> = _uiState

    private var currentFilter: Set<FileType>? = null
    private val progressRepo = ReadingProgressRepository(application)
    private var recent: List<ReadingProgressEntity> = emptyList()

    enum class Tab { FILES, RECENT, BOOKMARKS }
    private var tab = Tab.FILES

    data class ContinueItem(val item: DocumentItem, val page: Int, val total: Int)
    data class HeaderState(val cont: ContinueItem?, val title: String, val sortLabel: String, val sortDesc: Boolean, val showSort: Boolean)
    private val _header = MutableLiveData<HeaderState>()
    val header: LiveData<HeaderState> = _header

    fun setTab(t: Tab) { tab = t; applyFilters() }
    fun currentTab() = tab
    fun hasQueryOrFilter() = currentSearchQuery.isNotEmpty() || currentFilter != null

    /** Reloads "recently opened" (call when coming back from a document). */
    fun refreshRecent() {
        viewModelScope.launch {
            recent = try { progressRepo.recent() } catch (_: Throwable) { emptyList() }
            applyFilters()
        }
    }

    fun setFilterTypes(types: Set<FileType>?) {
        currentFilter = types
        applyFilters()
    }
    private var currentSearchQuery: String = ""
    private var showOnlyBookmarked: Boolean = false

    private var loadJob: kotlinx.coroutines.Job? = null

    private var lastLoadAt = 0L
    @Volatile private var storageChanged = true

    // Android tells us when files are added, removed or renamed, so we only rescan when something really changed.
    private val storageObserver = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) { storageChanged = true }
    }

    init {
        try {
            application.contentResolver.registerContentObserver(
                android.provider.MediaStore.Files.getContentUri("external"), true, storageObserver
            )
        } catch (_: Throwable) {}
    }

    override fun onCleared() {
        try { getApplication<Application>().contentResolver.unregisterContentObserver(storageObserver) } catch (_: Throwable) {}
        super.onCleared()
    }

    /** Scans storage. Without [force], it scans only if nothing is loaded yet or storage changed since the last scan. */
    fun loadDocuments(force: Boolean = true) {
        val fresh = allDocuments.isNotEmpty() && !storageChanged && System.currentTimeMillis() - lastLoadAt < 600_000L
        if (!force && (fresh || loadJob?.isActive == true)) return
        storageChanged = false
        // Cancel any previous load to prevent race-condition duplicates
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val docs = repository.getAllDocuments()
            recent = try { progressRepo.recent() } catch (_: Throwable) { emptyList() }
            allDocuments.clear()
            // Final safety-net dedup by name+size
            val seen = mutableSetOf<String>()
            docs.forEach { doc ->
                val key = "${doc.name}_${doc.size}"
                if (seen.add(key)) {
                    allDocuments.add(doc)
                }
            }
            lastLoadAt = System.currentTimeMillis()
            applyFilters()
        }
    }
    
    fun importDocuments(uris: List<Uri>) {
        viewModelScope.launch {
            uris.forEach { uri ->
                // Check by URI and also by name+size to prevent the same file appearing twice
                val uriStr = uri.toString()
                if (allDocuments.none { it.uri == uriStr }) {
                    repository.addDocument(uri)?.let { newDoc ->
                        // Also check if a doc with same name+size already exists (e.g. from MediaStore)
                        val duplicate = allDocuments.find { it.name == newDoc.name && it.size == newDoc.size }
                        if (duplicate == null) {
                            allDocuments.add(0, newDoc)
                        }
                    }
                }
            }
            applyFilters()
        }
    }

    fun setFilter(filter: FileType?) {
        currentFilter = filter?.let { setOf(it) }
        applyFilters()
    }

    fun searchDocuments(query: String) {
        currentSearchQuery = query
        applyFilters()
    }
    
    fun toggleBookmarkFilter(showOnly: Boolean) {
        showOnlyBookmarked = showOnly
        applyFilters()
    }
    
    fun toggleBookmarkStatus(uri: String) {
        val doc = allDocuments.find { it.uri == uri }
        doc?.let {
            it.isBookmarked = !it.isBookmarked
            viewModelScope.launch {
                repository.setBookmarkStatus(uri, it.isBookmarked)
                applyFilters() // Refresh list dynamically after DB update
            }
        }
    }

    /** Remove a document from the in-memory list (after successful delete) and refresh UI */
    fun removeDocument(uri: String) {
        allDocuments.removeAll { it.uri == uri }
        applyFilters()
    }

    // ── Sorting ──────────────────────────────────────────────────────────────

    enum class SortField  { DATE, NAME, SIZE }
    enum class SortDirection { ASC, DESC }

    private var currentSortField: SortField = SortField.DATE
    private var currentSortDirection: SortDirection = SortDirection.DESC

    fun setSortField(field: SortField) {
        currentSortField = field
        applyFilters()
    }

    fun setSortDirection(direction: SortDirection) {
        currentSortDirection = direction
        applyFilters()
    }

    fun getCurrentSortField(): SortField = currentSortField
    fun getCurrentSortDirection(): SortDirection = currentSortDirection

    // ─────────────────────────────────────────────────────────────────────────

    private fun applyFilters() {
        var result = allDocuments.toList()
        val order = HashMap<String, Int>()
        recent.forEachIndexed { i, r -> if (!order.containsKey(r.uri)) order[r.uri] = i }

        when (tab) {
            Tab.BOOKMARKS -> result = result.filter { it.isBookmarked }
            Tab.RECENT -> result = result.filter { order.containsKey(it.uri) }
            Tab.FILES -> {}
        }
        if (showOnlyBookmarked) result = result.filter { it.isBookmarked }
        currentFilter?.let { types -> result = result.filter { it.type in types } }
        if (currentSearchQuery.isNotEmpty()) result = result.filter { it.name.contains(currentSearchQuery, ignoreCase = true) }

        result = if (tab == Tab.RECENT) result.sortedBy { order[it.uri] ?: Int.MAX_VALUE } else when (currentSortField) {
            SortField.DATE -> if (currentSortDirection == SortDirection.DESC) result.sortedByDescending { it.dateModified } else result.sortedBy { it.dateModified }
            SortField.NAME -> if (currentSortDirection == SortDirection.ASC) result.sortedBy { it.name.lowercase() } else result.sortedByDescending { it.name.lowercase() }
            SortField.SIZE -> if (currentSortDirection == SortDirection.DESC) result.sortedByDescending { it.size } else result.sortedBy { it.size }
        }

        // "Continue reading": the last document opened that still exists
        val cont = if (tab == Tab.FILES && !hasQueryOrFilter()) {
            recent.firstNotNullOfOrNull { r -> allDocuments.firstOrNull { it.uri == r.uri }?.let { ContinueItem(it.toUiItem(), r.page, r.total) } }
        } else null
        val title = when (tab) { Tab.FILES -> "Files"; Tab.RECENT -> "Recently opened"; Tab.BOOKMARKS -> "Bookmarks" }
        val sortLabel = when (currentSortField) { SortField.DATE -> "Date modified"; SortField.NAME -> "Name"; SortField.SIZE -> "Size" }
        _header.value = HeaderState(cont, title, sortLabel, currentSortDirection == SortDirection.DESC, tab != Tab.RECENT)
        _uiState.value = result.map { it.toUiItem() }
    }

    private fun DocumentEntity.toUiItem(): DocumentItem {
        return DocumentItem(
            uri = this.uri,
            name = this.name,
            size = formatSize(this.size),
            date = formatDate(this.dateModified),
            mimeType = "", 
            extension = this.type.name,
            isBookmarked = this.isBookmarked
        )
    }

    private fun formatSize(size: Long): String {
        if (size <= 0) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        val digitGroups = (Math.log10(size.toDouble()) / Math.log10(1024.0)).toInt()
        return String.format(Locale.getDefault(), "%.1f %s", size / Math.pow(1024.0, digitGroups.toDouble()), units[digitGroups])
    }

    private fun formatDate(timestamp: Long): String {
        val cal = java.util.Calendar.getInstance()
        val year = cal.get(java.util.Calendar.YEAR)
        cal.timeInMillis = timestamp
        val pattern = if (cal.get(java.util.Calendar.YEAR) == year) "dd MMM" else "dd MMM yyyy"
        return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(timestamp))
    }
}