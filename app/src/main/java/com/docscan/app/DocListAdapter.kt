package com.docscan.app

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One row of a document list: the document plus its first-page thumbnail file (Coil loads it). */
data class DocItem(val doc: ScannedDocument, val thumbFile: File?)

/**
 * Shared document-row adapter for Home and the Documents tab (list + grid).
 * DiffUtil means a reload only rebinds rows that actually changed, and Coil's
 * memory cache means thumbnails are decoded once and reused across reloads
 * and grid/list toggles instead of being re-decoded from disk every time
 * (U-17/U-19, P-01/P-02).
 */
class DocListAdapter(
    private val grid: Boolean,
    private val onOpen: (ScannedDocument) -> Unit,
    private val onLongPress: (ScannedDocument) -> Unit,
) : ListAdapter<DocItem, DocListAdapter.Holder>(DIFF) {

    /** Selection state (Phase 4 Push 3): owned by DocumentsFragment,
     *  shown as a check badge on selected rows. Home reuses this adapter
     *  without selection — it never calls [setSelection], so the badge
     *  stays hidden there. Selection is visual only: it is NOT part of
     *  [DocItem], so [setSelection] refreshes with notifyDataSetChanged
     *  instead of going through DiffUtil. */
    var selectionMode: Boolean = false
        private set
    var selectedIds: Set<String> = emptySet()
        private set

    fun setSelection(mode: Boolean, ids: Set<String>) {
        if (selectionMode == mode && selectedIds == ids) return
        selectionMode = mode
        selectedIds = ids
        notifyDataSetChanged()
    }

    class Holder(view: View) : RecyclerView.ViewHolder(view) {
        val thumb: ImageView = view.findViewById(R.id.doc_thumb)
        val name: TextView = view.findViewById(R.id.doc_name)
        val meta: TextView = view.findViewById(R.id.doc_meta)
        val star: ImageView = view.findViewById(R.id.doc_star)
        val folder: TextView = view.findViewById(R.id.doc_folder)
        val trashBadge: TextView = view.findViewById(R.id.doc_trash_badge)
        val selected: ImageView = view.findViewById(R.id.doc_selected)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val layout = if (grid) R.layout.item_document_grid else R.layout.item_document
        val view = LayoutInflater.from(parent.context).inflate(layout, parent, false)
        return Holder(view)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = getItem(position)
        val doc = item.doc
        val thumbFile = item.thumbFile
        if (thumbFile != null && thumbFile.exists()) {
            holder.thumb.load(thumbFile) {
                // Same path, new content (e.g. a replaced page) must not
                // reuse the old cached bitmap.
                memoryCacheKey(thumbFile.absolutePath + "|" + thumbFile.lastModified())
            }
        } else {
            holder.thumb.setImageDrawable(null)
        }
        holder.name.text = doc.name
        val date = SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault())
            .format(Date(doc.updatedAt))
        holder.meta.text = holder.itemView.context.getString(
            R.string.doc_meta, doc.pages.size, date,
        )
        holder.star.visibility = if (doc.favorite) View.VISIBLE else View.GONE
        if (doc.folder.isNotBlank()) {
            holder.folder.visibility = View.VISIBLE
            holder.folder.text = doc.folder
        } else {
            holder.folder.visibility = View.GONE
        }
        holder.trashBadge.visibility = if (doc.trashed) View.VISIBLE else View.GONE
        // Trashed rows are visually distinct (U-18): dimmed + "Trash" badge.
        holder.itemView.alpha = if (doc.trashed) 0.55f else 1f
        // Selection badge (Phase 4 Push 3): only in selection mode and
        // only on selected rows; GONE everywhere else.
        holder.selected.visibility =
            if (selectionMode && selectedIds.contains(doc.id)) View.VISIBLE else View.GONE
        holder.itemView.setOnClickListener { onOpen(doc) }
        holder.itemView.setOnLongClickListener {
            onLongPress(doc)
            true
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<DocItem>() {
            override fun areItemsTheSame(oldItem: DocItem, newItem: DocItem): Boolean =
                oldItem.doc.id == newItem.doc.id

            override fun areContentsTheSame(oldItem: DocItem, newItem: DocItem): Boolean {
                if (oldItem.doc != newItem.doc) return false
                val oldFile = oldItem.thumbFile
                val newFile = newItem.thumbFile
                if (oldFile == null || newFile == null) return oldFile == newFile
                return oldFile.absolutePath == newFile.absolutePath &&
                    oldFile.lastModified() == newFile.lastModified()
            }
        }
    }
}
