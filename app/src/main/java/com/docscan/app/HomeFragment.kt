package com.docscan.app

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Home tab: big Scan button, Import from gallery, and the list of recent
 * documents (newest first). Tap a document to review its pages; long-press
 * to rename or delete it.
 *
 * Hosted by [MainActivity] alongside the other tabs; the fragment instance
 * is added once and shown/hidden, never recreated on tab switches. The list
 * reloads only when [DocumentStore.version] changed since the last load, so
 * switching tabs (or returning from a detail screen with no changes) never
 * re-reads the manifests or re-requests thumbnails.
 */
class HomeFragment : Fragment() {

    private lateinit var recycler: RecyclerView
    private lateinit var emptyState: View
    private lateinit var adapter: DocListAdapter
    private lateinit var favSection: View
    private lateinit var favAdapter: FavoritesAdapter
    private lateinit var recentSection: View
    private lateinit var recentAdapter: RecentToolsAdapter
    /** Warm Home stats row ("N Documents · M Folders", Theme Push 2). */
    private lateinit var statsView: TextView
    /** Skeleton placeholder rows while the first load runs (Phase 7). */
    private lateinit var skeletonView: View

    /** [DocumentStore.version] the list was last loaded at (-1 = never). */
    private var lastLoadedVersion = -1L
    /** Version a load currently in flight started at (null = no load running). */
    private var loadingVersion: Long? = null
    /** Monotonic load id; only the newest load may submit its results. */
    private var loadGen = 0

    /** One gallery pick: the display name shown to the user + the cached
     *  copy (null when the copy failed, so the failure can be reported by
     *  name instead of failing the whole import silently). */
    private data class CopiedImport(val displayName: String, val file: File?)

    /**
     * Gallery import, multi-select. One image keeps the current flow
     * (CropActivity first, then Review); several images become the pages
     * of ONE new document, opened in Review directly, where each page can
     * still be previewed, rotated, resized, retaken or cropped. A file
     * that fails to copy or decode is skipped and named to the user —
     * never the whole import, and never claimed as imported.
     */
    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            val ctx = requireContext()
            // Application context for toasts / IO: this launch uses the
            // fragment scope, which survives a rotation (unlike
            // viewLifecycleOwner), so the activity context may be dead by
            // the time the IO finishes — and every step below re-checks
            // isAdded before touching the fragment or its launchers.
            val appCtx = ctx.applicationContext
            val copied = withContext(Dispatchers.IO) { uris.map { copyUriToCache(appCtx, it) } }
            if (!isAdded) return@launch
            val ok = copied.filter { it.file != null }
            if (ok.isEmpty()) {
                Toast.makeText(appCtx, R.string.error_import_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            if (uris.size == 1) {
                val single = ok[0].file
                if (single == null) {
                    Toast.makeText(appCtx, R.string.error_import_failed, Toast.LENGTH_LONG).show()
                    return@launch
                }
                cropLauncher.launch(CropActivity.intent(requireActivity(), single.absolutePath))
                return@launch
            }
            val failed = copied.filter { it.file == null }.map { it.displayName }.toMutableList()
            val doc = withContext(Dispatchers.IO) {
                var created: ScannedDocument? = null
                for (item in ok) {
                    val file = item.file ?: continue
                    // One page at a time, EXIF rotation honoured, longest
                    // edge capped — the bitmap is recycled after each page
                    // so a 10-photo import never holds 10 full bitmaps.
                    val bmp = Bitmaps.loadForEdit(appCtx, file.absolutePath, 4000)
                    if (bmp == null) {
                        failed.add(item.displayName)
                        continue
                    }
                    try {
                        if (created == null) created = DocumentStore.createDocument(appCtx)
                        DocumentStore.addPage(appCtx, created, bmp)
                    } catch (e: Exception) {
                        failed.add(item.displayName)
                    } finally {
                        bmp.recycle()
                    }
                }
                // Every page failed: do not leave an empty document behind.
                if (created != null && created.pages.isEmpty()) {
                    DocumentStore.deleteDocument(appCtx, created.id)
                    null
                } else {
                    created
                }
            }
            if (doc == null) {
                Toast.makeText(appCtx, R.string.error_import_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            if (!isAdded) return@launch
            if (failed.isNotEmpty()) {
                Toast.makeText(
                    appCtx,
                    getString(
                        R.string.import_multi_partial,
                        doc.pages.size, uris.size, failed.joinToString(", "),
                    ),
                    Toast.LENGTH_LONG,
                ).show()
            } else {
                Toast.makeText(
                    appCtx,
                    getString(R.string.import_multi_done, doc.pages.size),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            startActivity(ReviewActivity.intent(requireActivity(), doc.id))
        }
    }

    /** Copy one gallery Uri into cache, keeping its display name for error
     *  reports. Same pattern as ConvertActivity/BatchActivity. */
    private fun copyUriToCache(ctx: Context, uri: Uri): CopiedImport {
        var displayName = "image"
        var ext = ".jpg"
        return try {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIdx >= 0) {
                    val name = cursor.getString(nameIdx) ?: ""
                    if (name.isNotEmpty()) displayName = name
                    if (name.contains(".")) ext = "." + name.substringAfterLast(".").take(5)
                }
            }
            val out = File(ctx.cacheDir, "import_${System.currentTimeMillis()}_${(0..9999).random()}$ext")
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(out).use { output -> input.copyTo(output) }
            }
            if (out.exists() && out.length() > 0) CopiedImport(displayName, out)
            else CopiedImport(displayName, null)
        } catch (e: Exception) {
            CopiedImport(displayName, null)
        }
    }

    private val cropLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val docId = result.data?.getStringExtra(CropActivity.EXTRA_RESULT_DOC_ID)
            if (docId != null) startActivity(ReviewActivity.intent(requireActivity(), docId))
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_home, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        recycler = view.findViewById(R.id.doc_list)
        emptyState = view.findViewById(R.id.empty_state)
        statsView = view.findViewById(R.id.tv_home_stats)
        skeletonView = view.findViewById(R.id.skeleton_list)
        recycler.layoutManager = LinearLayoutManager(requireContext())
        adapter = DocListAdapter(false,
            onOpen = { doc -> startActivity(ReviewActivity.intent(requireActivity(), doc.id)) },
            onLongPress = { doc -> showDocMenu(doc) },
        )
        recycler.adapter = adapter

        // Favorites (Phase 3): horizontal row of favourited documents,
        // reusing the grid card + Coil thumbnails. Hidden when empty.
        favSection = view.findViewById(R.id.favorites_section)
        favAdapter = FavoritesAdapter(
            onOpen = { doc -> startActivity(ReviewActivity.intent(requireActivity(), doc.id)) },
            onLongPress = { doc -> showDocMenu(doc) },
        )
        view.findViewById<RecyclerView>(R.id.fav_list).apply {
            layoutManager =
                LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
            adapter = favAdapter
        }

        // Recently used tools (Phase 3): horizontal row of ToolTiles,
        // most recent first. Hidden when empty.
        recentSection = view.findViewById(R.id.recent_tools_section)
        recentAdapter = RecentToolsAdapter { entry ->
            // Re-record on launch so the most-recently-used order stays
            // fresh (a tile launched twice in a row moves to the front).
            Settings.recordRecentTool(requireContext(), entry.key)
            entry.launch()
        }
        view.findViewById<RecyclerView>(R.id.recent_tools_list).apply {
            layoutManager =
                LinearLayoutManager(requireContext(), LinearLayoutManager.HORIZONTAL, false)
            adapter = recentAdapter
        }

        // Per-row overflow menu (R.id.doc_overflow): the button lives in
        // the shared row layouts but is GONE unless wired here, so the
        // Documents tab is unaffected. Wiring happens on attach because
        // the adapter (shared, owned elsewhere) binds rows, not this
        // fragment; the position is resolved at click time, so recycling
        // can never open the menu for the wrong document.
        recycler.addOnChildAttachStateChangeListener(
            object : RecyclerView.OnChildAttachStateChangeListener {
                override fun onChildViewAttachedToWindow(view: View) {
                    val overflow = view.findViewById<View>(R.id.doc_overflow) ?: return
                    overflow.visibility = View.VISIBLE
                    overflow.setOnClickListener {
                        val pos = recycler.getChildAdapterPosition(view)
                        if (pos != RecyclerView.NO_POSITION) {
                            showDocMenu(adapter.currentList[pos].doc)
                        }
                    }
                }

                override fun onChildViewDetachedFromWindow(view: View) = Unit
            },
        )

        view.findViewById<MaterialButton>(R.id.btn_scan).setOnClickListener {
            startActivity(ScannerActivity.intent(requireActivity()))
        }
        view.findViewById<MaterialButton>(R.id.btn_import).setOnClickListener {
            importLauncher.launch(arrayOf("image/*"))
        }
        // Header settings shortcut: the toolbar stays hidden on Home, so
        // this gear is the only way to reach Settings from this tab.
        view.findViewById<ImageButton>(R.id.btn_home_settings).setOnClickListener {
            (requireActivity() as MainActivity).openSettingsTab()
        }
        // Quick tools are MaterialCardViews now (redesign 2026-12-05),
        // not MaterialButtons — same ids, same destinations. Each launch
        // is recorded, so the Recently-used-tools section learns from
        // Home launches too (the dashboard records its own).
        view.findViewById<View>(R.id.btn_convert).setOnClickListener {
            Settings.recordRecentTool(requireContext(), "convert")
            startActivity(ConvertActivity.intent(requireActivity()))
        }
        view.findViewById<View>(R.id.btn_pdf_tools).setOnClickListener {
            Settings.recordRecentTool(requireContext(), "pdf_tools")
            startActivity(PdfToolsActivity.intent(requireActivity()))
        }
        view.findViewById<View>(R.id.btn_collage).setOnClickListener {
            Settings.recordRecentTool(requireContext(), "collage")
            startActivity(CollageActivity.intent(requireActivity()))
        }
        // OCR is not a standalone screen: pick a document and open it in
        // Review, exactly like the Tools dashboard's OCR card — the user
        // then taps Review's OCR button to extract the text.
        view.findViewById<View>(R.id.btn_ocr).setOnClickListener {
            Settings.recordRecentTool(requireContext(), "ocr")
            pickDocument { docId ->
                startActivity(ReviewActivity.intent(requireActivity(), docId))
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshRecentTools()
        reloadIfDirty()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) {
            refreshRecentTools()
            reloadIfDirty()
        }
    }

    /** Reload only when the store changed since the last load. */
    private fun reloadIfDirty() {
        if (!::adapter.isInitialized) return
        if (DocumentStore.version == lastLoadedVersion) return
        // A load for exactly this version is already running: its results
        // are fresh, so don't start a second one.
        if (loadingVersion == DocumentStore.version) return
        reload()
    }

    private fun reload() {
        val gen = ++loadGen
        val loadVersion = DocumentStore.version
        loadingVersion = loadVersion
        val ctx = requireContext().applicationContext
        // Phase 7 skeleton: only the first load (no rows yet) shows the
        // placeholder rows — a reload over existing rows must not flash.
        if (::skeletonView.isInitialized && lastLoadedVersion == -1L
            && adapter.currentList.isEmpty()
        ) {
            skeletonView.visibility = View.VISIBLE
        }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    DocumentStore.listDocuments(ctx).map { doc ->
                        val first = doc.pages.firstOrNull()
                        val thumbFile = first?.let {
                            DocumentStore.pageFile(ctx, doc.id, it.fileName)
                        }
                        DocItem(doc, thumbFile)
                    }
                }
                // Only the newest load submits: an older one finishing
                // after a newer one must not overwrite fresher data.
                if (!isAdded || gen != loadGen) return@launch
                // Stamp the version this load actually read, not the
                // current one: a mutation during the read leaves the
                // version behind, so the next check reloads again.
                lastLoadedVersion = loadVersion
                adapter.submitList(items)
                if (::skeletonView.isInitialized) skeletonView.visibility = View.GONE
                // Favourites are the favourited subset of this same load
                // (DocumentStore.listFavorites is exactly this filter) —
                // no second manifest read. The section hides when empty.
                val favItems = items.filter { it.doc.favorite }
                favAdapter.submitList(favItems)
                favSection.visibility = if (favItems.isEmpty()) View.GONE else View.VISIBLE
                // Warm Home stats (Theme Push 2): real counts from this
                // same load — folders are the distinct non-empty folder
                // names of the live (non-trashed) documents.
                val folderCount = items.map { it.doc.folder.trim() }
                    .filter { it.isNotEmpty() }.distinct().size
                statsView.text = resources.getQuantityString(
                    R.plurals.home_stats_documents, items.size, items.size,
                ) + " · " + resources.getQuantityString(
                    R.plurals.home_stats_folders, folderCount, folderCount,
                )
                if (items.isEmpty()) {
                    EmptyState.show(
                        emptyState,
                        getString(R.string.empty_docs_title),
                        getString(R.string.empty_docs_message),
                    )
                } else {
                    EmptyState.hide(emptyState)
                }
            } finally {
                if (gen == loadGen) {
                    loadingVersion = null
                    if (::skeletonView.isInitialized) skeletonView.visibility = View.GONE
                }
            }
        }
    }

    /**
     * Recently used tools live in Settings, not in the document store,
     * so a tool launch never bumps [DocumentStore.version] — this
     * refresh runs on every resume, not only on a version change.
     * Cheap: one SharedPreferences read.
     */
    private fun refreshRecentTools() {
        if (!::recentAdapter.isInitialized) return
        val entries = Settings.recentTools(requireContext()).mapNotNull { key ->
            recentToolEntry(key)?.copy(key = key)
        }
        recentAdapter.submitList(entries)
        recentSection.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
    }

    /** One recently-used tool: display data + the launch that
     *  ToolsFragment performs for the same key. Unknown keys (e.g. from
     *  a newer build) resolve to null and are skipped, never shown as a
     *  dead tile. */
    private data class RecentToolEntry(
        @StringRes val titleRes: Int,
        @StringRes val descRes: Int,
        @DrawableRes val iconRes: Int,
        /** Stable tool key (the recent_tools pref value) — used to
         *  re-record recency when the tile is launched. */
        val key: String = "",
        val launch: () -> Unit,
    )

    private fun recentToolEntry(key: String): RecentToolEntry? = when (key) {
        "convert" -> RecentToolEntry(
            R.string.tools_convert, R.string.tools_convert_desc, R.drawable.ic_tool_convert,
        ) { startActivity(ConvertActivity.intent(requireActivity())) }
        "resize" -> RecentToolEntry(
            R.string.tools_resize, R.string.tools_resize_desc, R.drawable.ic_tool_resize,
        ) { startActivity(ConvertActivity.intent(requireActivity(), preselectResize = true)) }
        "compress_image" -> RecentToolEntry(
            R.string.tools_compress_image, R.string.tools_compress_image_desc,
            R.drawable.ic_tool_compress,
        ) { startActivity(ConvertActivity.intent(requireActivity(), preselectMode = ConvertActivity.MODE_COMPRESS)) }
        "image_to_pdf" -> RecentToolEntry(
            R.string.tools_image_to_pdf, R.string.tools_image_to_pdf_desc,
            R.drawable.ic_tool_image_pdf,
        ) { startActivity(ConvertActivity.intent(requireActivity(), preselectMode = ConvertActivity.MODE_IMAGE_TO_PDF)) }
        "collage" -> RecentToolEntry(
            R.string.tool_collage, R.string.tools_collage_desc, R.drawable.ic_tool_collage,
        ) { startActivity(CollageActivity.intent(requireActivity())) }
        "merge_pdf" -> RecentToolEntry(
            R.string.merge_pdfs, R.string.tools_merge_pdf_desc, R.drawable.ic_tool_merge,
        ) { startActivity(PdfToolsActivity.intent(requireActivity(), PdfToolsActivity.TOOL_MERGE)) }
        "split_pdf" -> RecentToolEntry(
            R.string.split_pdf, R.string.tools_split_pdf_desc, R.drawable.ic_tool_split,
        ) { startActivity(PdfToolsActivity.intent(requireActivity(), PdfToolsActivity.TOOL_SPLIT)) }
        "rotate_pdf" -> RecentToolEntry(
            R.string.tools_rotate_pdf, R.string.tools_rotate_pdf_desc, R.drawable.ic_tool_rotate,
        ) { startActivity(PdfToolsActivity.intent(requireActivity(), PdfToolsActivity.TOOL_ROTATE)) }
        "compress_pdf" -> RecentToolEntry(
            R.string.compress_pdf, R.string.tools_compress_pdf_desc,
            R.drawable.ic_tool_compress_pdf,
        ) { startActivity(PdfToolsActivity.intent(requireActivity(), PdfToolsActivity.TOOL_COMPRESS)) }
        "reorder_pages" -> RecentToolEntry(
            R.string.tools_reorder_pages, R.string.tools_reorder_pages_desc,
            R.drawable.ic_tool_reorder,
        ) { startActivity(PdfToolsActivity.intent(requireActivity(), PdfToolsActivity.TOOL_REORDER)) }
        "watermark_pdf" -> RecentToolEntry(
            R.string.watermark_pdf, R.string.tools_watermark_pdf_desc,
            R.drawable.ic_tool_watermark,
        ) { startActivity(PdfToolsActivity.intent(requireActivity(), PdfToolsActivity.TOOL_WATERMARK)) }
        "pdf_to_image" -> RecentToolEntry(
            R.string.tools_pdf_to_image, R.string.tools_pdf_to_image_desc,
            R.drawable.ic_tool_pdf_to_image,
        ) { startActivity(PdfToolsActivity.intent(requireActivity(), PdfToolsActivity.TOOL_PDF_TO_IMAGE)) }
        "pdf_export" -> RecentToolEntry(
            R.string.tools_pdf_export, R.string.tools_pdf_export_desc,
            R.drawable.ic_tool_export_pdf,
        ) { pickDocument { docId -> startActivity(PdfExportActivity.intent(requireActivity(), docId)) } }
        "ocr" -> RecentToolEntry(
            R.string.tools_ocr, R.string.tools_ocr_desc, R.drawable.ic_tool_ocr,
        ) { pickDocument { docId -> startActivity(ReviewActivity.intent(requireActivity(), docId)) } }
        "batch" -> RecentToolEntry(
            R.string.tools_batch, R.string.tools_batch_desc, R.drawable.ic_tool_batch,
        ) { startActivity(BatchActivity.intent(requireActivity())) }
        // Home-only key (not a dashboard card): the PDF-tools card opens
        // PdfToolsActivity with no tool, i.e. all sections.
        "pdf_tools" -> RecentToolEntry(
            R.string.tool_pdf, R.string.tools_pdf_desc, R.drawable.ic_pdf,
        ) { startActivity(PdfToolsActivity.intent(requireActivity())) }
        else -> null
    }

    /**
     * Favourites row: one [DocItem] per favourite, reusing the grid card
     * (item_document_grid) and the same Coil thumbnail loading as
     * [DocListAdapter]. The grid card is match_parent by design, so each
     * item is fixed to [R.dimen.fav_card_width] here. Tap opens Review;
     * long-press opens the same document menu as the Recent list.
     */
    private class FavoritesAdapter(
        private val onOpen: (ScannedDocument) -> Unit,
        private val onLongPress: (ScannedDocument) -> Unit,
    ) : ListAdapter<DocItem, FavoritesAdapter.Holder>(DIFF) {

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.doc_thumb)
            val name: TextView = view.findViewById(R.id.doc_name)
            val meta: TextView = view.findViewById(R.id.doc_meta)
            val star: ImageView = view.findViewById(R.id.doc_star)
            val folder: TextView = view.findViewById(R.id.doc_folder)
            val trashBadge: TextView = view.findViewById(R.id.doc_trash_badge)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_document_grid, parent, false)
            // Fixed card width: the grid card is match_parent, which in a
            // horizontal list would make every card full-width.
            view.layoutParams.width =
                parent.resources.getDimensionPixelSize(R.dimen.fav_card_width)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = getItem(position)
            val doc = item.doc
            val thumbFile = item.thumbFile
            if (thumbFile != null && thumbFile.exists()) {
                holder.thumb.load(thumbFile) {
                    // Same path, new content must not reuse the old cached
                    // bitmap — same key as DocListAdapter.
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
            // Every row here is a favourite; the star is always on.
            holder.star.visibility = View.VISIBLE
            if (doc.folder.isNotBlank()) {
                holder.folder.visibility = View.VISIBLE
                holder.folder.text = doc.folder
            } else {
                holder.folder.visibility = View.GONE
            }
            // Favourites are never trashed (listFavorites excludes them).
            holder.trashBadge.visibility = View.GONE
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

    /**
     * Recently-used-tools row: one ToolTile per tool, reusing item_tool.
     * The tile is match_parent by design, so each tile is fixed to
     * [R.dimen.recent_tool_card_width] here.
     */
    private class RecentToolsAdapter(
        private val onClick: (RecentToolEntry) -> Unit,
    ) : ListAdapter<RecentToolEntry, RecentToolsAdapter.Holder>(DIFF) {

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val icon: ImageView = view.findViewById(R.id.tool_icon)
            val title: TextView = view.findViewById(R.id.tool_title)
            val desc: TextView = view.findViewById(R.id.tool_desc)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_tool, parent, false)
            view.layoutParams.width =
                parent.resources.getDimensionPixelSize(R.dimen.recent_tool_card_width)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val entry = getItem(position)
            holder.icon.setImageResource(entry.iconRes)
            holder.title.setText(entry.titleRes)
            holder.desc.setText(entry.descRes)
            holder.itemView.setOnClickListener { onClick(entry) }
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<RecentToolEntry>() {
                override fun areItemsTheSame(
                    oldItem: RecentToolEntry,
                    newItem: RecentToolEntry,
                ): Boolean = oldItem.titleRes == newItem.titleRes

                override fun areContentsTheSame(
                    oldItem: RecentToolEntry,
                    newItem: RecentToolEntry,
                ): Boolean = oldItem.titleRes == newItem.titleRes &&
                    oldItem.descRes == newItem.descRes &&
                    oldItem.iconRes == newItem.iconRes
            }
        }
    }

    /** Small document picker for tools that need a document first
     *  (OCR). Same pattern as ToolsFragment's picker: list the
     *  documents by name + page count, open the picked one. */
    private fun pickDocument(onPick: (String) -> Unit) {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val docs = withContext(Dispatchers.IO) {
                DocumentStore.listDocuments(ctx.applicationContext)
            }
            if (!isAdded) return@launch
            if (docs.isEmpty()) {
                Toast.makeText(ctx, R.string.empty_docs_text, Toast.LENGTH_LONG).show()
                return@launch
            }
            val names = docs.map { "${it.name} (${it.pages.size})" }.toTypedArray()
            AlertDialog.Builder(ctx)
                .setTitle(R.string.pick_document_title)
                .setItems(names) { _, which -> onPick(docs[which].id) }
                .show()
        }
    }

    private fun showDocMenu(doc: ScannedDocument) {
        val options = arrayOf(
            getString(R.string.rename),
            getString(R.string.export_pdf),
            getString(R.string.share),
            if (doc.favorite) getString(R.string.unfavorite) else getString(R.string.favorite),
            getString(R.string.move_to_folder),
            getString(R.string.delete),
        )
        AlertDialog.Builder(requireContext())
            .setTitle(doc.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showRename(doc)
                    1 -> startActivity(PdfExportActivity.intent(requireActivity(), doc.id))
                    2 -> shareAsPdf(doc)
                    3 -> toggleFavorite(doc)
                    4 -> showMoveToFolder(doc)
                    5 -> confirmTrash(doc)
                }
            }
            .show()
    }

    private fun toggleFavorite(doc: ScannedDocument) {
        val ctx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                DocumentStore.setFavorite(ctx, doc, !doc.favorite)
            }
            reload()
        }
    }

    private fun showMoveToFolder(doc: ScannedDocument) {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val folders = withContext(Dispatchers.IO) {
                DocumentStore.listFolders(ctx.applicationContext)
            }
            if (!isAdded) return@launch
            val items = (folders + getString(R.string.new_folder)).toTypedArray()
            AlertDialog.Builder(ctx)
                .setTitle(R.string.move_to_folder)
                .setItems(items) { _, which ->
                    if (which < folders.size) {
                        moveToFolder(doc, folders[which])
                    } else {
                        // Labelled for TalkBack (A-06): the dialog title
                        // alone does not label the field.
                        val input = EditText(ctx).apply {
                            hint = getString(R.string.new_folder)
                        }
                        AlertDialog.Builder(ctx)
                            .setTitle(R.string.new_folder)
                            .setView(input)
                            .setPositiveButton(R.string.save) { _, _ ->
                                val name = input.text.toString().trim()
                                if (name.isNotEmpty()) moveToFolder(doc, name)
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    }
                }
                .show()
        }
    }

    private fun moveToFolder(doc: ScannedDocument, folder: String) {
        val ctx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                DocumentStore.moveToFolder(ctx, doc, folder)
            }
            reload()
        }
    }

    private fun shareAsPdf(doc: ScannedDocument) {
        val ctx = requireContext()
        val progress = ProgressDialog.show(
            ctx, getString(R.string.share), getString(R.string.pdf_creating),
        )
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val appCtx = ctx.applicationContext
                    val out = DocumentStore.uniqueExportFile(appCtx, doc.name, "pdf")
                    val pages = doc.pages.map { DocumentStore.pageFile(appCtx, doc.id, it.fileName) }
                    PdfTools.imagesToPdf(
                        appCtx, pages, out,
                        PdfOptions(
                            pageSize = Settings.pdfPageSize(appCtx),
                            landscape = Settings.pdfLandscape(appCtx),
                            marginPt = Settings.pdfMarginPt(appCtx),
                            jpegQuality = Settings.jpegQuality(appCtx),
                        ),
                    )
                    out
                }
                progress.dismiss()
                ShareHelper.shareFile(ctx, file, "application/pdf", doc.name)
            } catch (e: Exception) {
                progress.dismiss()
                Toast.makeText(
                    ctx,
                    getString(R.string.error_pdf_failed, e.message ?: ""),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun showRename(doc: ScannedDocument) {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            setText(doc.name)
            // Labelled for TalkBack (A-06).
            hint = getString(R.string.rename)
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.rename)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    val appCtx = ctx.applicationContext
                    viewLifecycleOwner.lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            DocumentStore.renameDocument(appCtx, doc, name)
                        }
                        reload()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmTrash(doc: ScannedDocument) {
        val ctx = requireContext()
        AlertDialog.Builder(ctx)
            .setTitle(R.string.delete_doc_title)
            .setMessage(getString(R.string.delete_doc_message, doc.name))
            .setPositiveButton(R.string.delete) { _, _ ->
                val appCtx = ctx.applicationContext
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DocumentStore.trashDocument(appCtx, doc)
                    }
                    Toast.makeText(ctx, R.string.moved_to_trash, Toast.LENGTH_SHORT).show()
                    reload()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
