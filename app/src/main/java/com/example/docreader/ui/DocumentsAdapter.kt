package com.example.docreader.ui

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.example.docreader.R

data class DocumentItem(
    val uri: String,
    val name: String,
    val size: String,
    val date: String,
    val mimeType: String,
    val extension: String,       // FileType name, e.g. PDF, WORD
    val isBookmarked: Boolean
)

/** Actions that can be triggered from the file options bottom sheet */
enum class FileAction { SELECT, SHARE, OPEN_WITH, RENAME, DELETE, FILE_INFO }

/** Icon, colour and short label for each document kind. */
object DocStyle {
    data class Style(val icon: Int, val color: Int, val label: String)

    fun of(type: String): Style = when (type.uppercase()) {
        "PDF" -> Style(R.drawable.ic_pdf, R.color.file_pdf, "PDF")
        "WORD", "DOC", "DOCX" -> Style(R.drawable.ic_word, R.color.file_word, "Word")
        "SHEETS", "XLS", "XLSX" -> Style(R.drawable.ic_excel, R.color.file_excel, "Excel")
        "SLIDES", "PPT", "PPTX" -> Style(R.drawable.ic_powerpoint, R.color.file_powerpoint, "PowerPoint")
        "EPUB" -> Style(R.drawable.ic_book, R.color.file_ebook, "E-book")
        "MOBI" -> Style(R.drawable.ic_book, R.color.file_ebook, "MOBI")
        "DJVU" -> Style(R.drawable.ic_book, R.color.file_unknown, "DjVu")
        "CBZ", "CBR" -> Style(R.drawable.ic_image, R.color.file_comic, "Comic")
        "ODT" -> Style(R.drawable.ic_word, R.color.file_odf, "ODT")
        "ODS" -> Style(R.drawable.ic_excel, R.color.file_odf, "ODS")
        "ODP" -> Style(R.drawable.ic_powerpoint, R.color.file_odf, "ODP")
        "MARKDOWN" -> Style(R.drawable.ic_text, R.color.file_text, "Markdown")
        "JSON" -> Style(R.drawable.ic_text, R.color.file_text, "JSON")
        "XML" -> Style(R.drawable.ic_text, R.color.file_text, "XML")
        "RTF" -> Style(R.drawable.ic_text, R.color.file_text, "RTF")
        "HTML" -> Style(R.drawable.ic_text, R.color.file_text, "HTML")
        "TEXT", "TXT" -> Style(R.drawable.ic_text, R.color.file_text, "Text")
        else -> Style(R.drawable.ic_text, R.color.file_unknown, "File")
    }

    /** Paints a file-type tile: soft tinted square with a coloured icon. */
    fun paint(tile: View, icon: ImageView, type: String) {
        val st = of(type)
        val c = ContextCompat.getColor(tile.context, st.color)
        tile.backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(c, 0x2E))
        icon.setImageResource(st.icon)
        icon.imageTintList = ColorStateList.valueOf(c)
    }
}

class DocumentsAdapter(
    private val onItemClick: (DocumentItem) -> Unit,
    private val onMoreClick: (DocumentItem, View) -> Unit = { _, _ -> }
) : ListAdapter<DocumentItem, DocumentsAdapter.DocumentViewHolder>(DiffCallback) {

    var grid = false
        set(value) { if (field != value) { field = value; notifyDataSetChanged() } }

    override fun getItemViewType(position: Int) = if (grid) 1 else 0

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): DocumentViewHolder {
        val layout = if (viewType == 1) R.layout.item_document_grid else R.layout.item_document
        return DocumentViewHolder(LayoutInflater.from(parent.context).inflate(layout, parent, false))
    }

    override fun onBindViewHolder(holder: DocumentViewHolder, position: Int) = holder.bind(getItem(position))

    inner class DocumentViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val row: View = view.findViewById(R.id.content_row)
        private val tile: View = view.findViewById(R.id.icon_background)
        private val icon: ImageView = view.findViewById(R.id.icon_file_type)
        private val name: TextView = view.findViewById(R.id.text_doc_name)
        private val info: TextView = view.findViewById(R.id.text_doc_info)
        private val star: ImageView = view.findViewById(R.id.icon_bookmark)
        private val more: View = view.findViewById(R.id.btn_more)

        fun bind(item: DocumentItem) {
            val st = DocStyle.of(item.extension)
            DocStyle.paint(tile, icon, item.extension)
            name.text = item.name
            info.text = if (grid) "${item.size} · ${st.label}" else "${item.size} · ${item.date} · ${st.label}"
            star.visibility = if (item.isBookmarked) View.VISIBLE else if (grid) View.INVISIBLE else View.GONE
            row.setOnClickListener { onItemClick(item) }
            row.setOnLongClickListener { onMoreClick(item, it); true }
            more.setOnClickListener { onMoreClick(item, it) }
        }
    }

    companion object {
        private val DiffCallback = object : DiffUtil.ItemCallback<DocumentItem>() {
            override fun areItemsTheSame(oldItem: DocumentItem, newItem: DocumentItem) = oldItem.uri == newItem.uri
            override fun areContentsTheSame(oldItem: DocumentItem, newItem: DocumentItem) = oldItem == newItem
        }
    }
}

/** "Continue reading" card plus the section title and sort button above the list. */
class HomeHeaderAdapter(
    private val onContinue: (DocumentItem) -> Unit,
    private val onSort: () -> Unit,
) : RecyclerView.Adapter<HomeHeaderAdapter.Holder>() {

    var state: HomeViewModel.HeaderState? = null
        set(value) { field = value; notifyItemChanged(0) }

    override fun getItemCount() = 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(LayoutInflater.from(parent.context).inflate(R.layout.item_home_header, parent, false))

    override fun onBindViewHolder(h: Holder, position: Int) {
        val s = state ?: return
        val c = s.cont
        h.section.visibility = if (c != null) View.VISIBLE else View.GONE
        if (c != null) {
            DocStyle.paint(h.tile, h.icon, c.item.extension)
            h.name.text = c.item.name
            if (c.total > 0) {
                h.progress.visibility = View.VISIBLE
                h.progress.progress = ((c.page + 1) * 1000L / c.total).toInt().coerceIn(0, 1000)
                h.page.text = "Page ${c.page + 1} of ${c.total}"
            } else {
                h.progress.visibility = View.GONE
                h.page.text = "Continue"
            }
            h.card.setOnClickListener { onContinue(c.item) }
        }
        h.title.text = s.title
        h.sort.visibility = if (s.showSort) View.VISIBLE else View.GONE
        h.sort.text = s.sortLabel
        h.sort.setCompoundDrawablesRelativeWithIntrinsicBounds(if (s.sortDesc) R.drawable.ic_arrow_down else R.drawable.ic_arrow_up, 0, 0, 0)
        h.sort.compoundDrawableTintList = h.sort.textColors
        h.sort.setOnClickListener { onSort() }
    }

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val section: View = v.findViewById(R.id.continueSection)
        val card: View = v.findViewById(R.id.continueCard)
        val tile: View = v.findViewById(R.id.continueTile)
        val icon: ImageView = v.findViewById(R.id.continueIcon)
        val name: TextView = v.findViewById(R.id.continueName)
        val progress: ProgressBar = v.findViewById(R.id.continueProgress)
        val page: TextView = v.findViewById(R.id.continuePage)
        val title: TextView = v.findViewById(R.id.sectionTitle)
        val sort: TextView = v.findViewById(R.id.sortButton)
    }
}
