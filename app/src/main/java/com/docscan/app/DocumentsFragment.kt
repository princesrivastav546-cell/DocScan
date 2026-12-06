package com.docscan.app

import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Documents tab: search, folders, favorites, trash, grid/list views.
 * Every action is real — rename, favorite, move to folder, export as PDF,
 * share, move to trash, restore, delete permanently, empty trash.
 *
 * Search is debounced (~300 ms) and the list uses DiffUtil + Coil thumbnails,
 * so typing a query or returning to this tab no longer re-reads every
 * manifest and re-decodes every thumbnail (U-17, P-01, P-02).
 *
 * Hosted by [MainActivity]; the fragment instance is added once and
 * shown/hidden, never recreated on tab switches. The list reloads only when
 * [DocumentStore.version] changed since the last load, so a tab switch
 * never re-reads the manifests for unchanged data.
 */
class DocumentsFragment : Fragment() {

    private enum class Filter { ALL, FAVORITES, TRASH, FOLDER }

    /** In-memory sort applied to the loaded items (the store itself
     * always returns newest-first). Sorting never re-reads the disk. */
    private enum class Sort(@StringRes val labelRes: Int) {
        NEWEST(R.string.sort_newest),
        OLDEST(R.string.sort_oldest),
        NAME_ASC(R.string.sort_name_az),
        NAME_DESC(R.string.sort_name_za),
        MOST_PAGES(R.string.sort_most_pages),
    }

    private lateinit var recycler: RecyclerView
    private lateinit var emptyState: View
    /** Skeleton placeholder rows while the first load runs (Phase 7). */
    private lateinit var skeletonView: View
    private lateinit var chipGroup: ChipGroup
    private lateinit var trashBar: View
    private lateinit var tvTrashInfo: TextView
    private lateinit var btnEmptyTrash: MaterialButton
    private lateinit var btnSort: MaterialButton

    /** Multi-select state (Phase 4 Push 3): selection lives in the
     *  fragment only — DocumentStore has no selection concept and its
     *  format is untouched. Long-press enters selection mode (non-trash
     *  filters only); back press or Clear exits it. */
    private val selectedIds = LinkedHashSet<String>()
    private var selectionMode = false
    private lateinit var selectionBar: View
    private lateinit var tvSelectionCount: TextView
    private lateinit var btnSelFavorite: MaterialButton
    private lateinit var btnSelInfo: MaterialButton
    private lateinit var backCallback: OnBackPressedCallback

    private var filter = Filter.ALL
    private var folderName = ""
    private var query = ""
    private var grid = false
    private var sort = Sort.NEWEST

    private lateinit var adapter: DocListAdapter
    private var currentItems: List<DocItem> = emptyList()
    private var searchJob: Job? = null
    private var lastChips: Triple<List<String>, Filter, String>? = null

    /** [DocumentStore.version] the list was last loaded at (-1 = never). */
    private var lastLoadedVersion = -1L
    /** Version a load currently in flight started at (null = no load running). */
    private var loadingVersion: Long? = null
    /** Monotonic load id; only the newest load may submit its results. */
    private var loadGen = 0

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_documents, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        grid = Settings.gridView(requireContext())

        recycler = view.findViewById(R.id.doc_list)
        emptyState = view.findViewById(R.id.empty_state)
        skeletonView = view.findViewById(R.id.skeleton_list)
        chipGroup = view.findViewById(R.id.folder_chips)
        trashBar = view.findViewById(R.id.trash_bar)
        tvTrashInfo = view.findViewById(R.id.tv_trash_info)
        btnEmptyTrash = view.findViewById(R.id.btn_empty_trash)
        btnSort = view.findViewById(R.id.btn_sort)
        btnSort.setOnClickListener { showSortMenu() }
        updateSortButton()

        // Fix-all: the search box gets a clear (X) button that appears
        // while there is text to clear (the Search IME action is set in
        // the layout). Tapping the X clears the query, never the focus.
        val searchBox = view.findViewById<EditText>(R.id.search_box)
        fun updateSearchClearIcon() {
            val clear = if (searchBox.text.isNullOrEmpty()) 0 else R.drawable.ic_collage_close
            searchBox.setCompoundDrawablesRelativeWithIntrinsicBounds(
                R.drawable.ic_search, 0, clear, 0,
            )
        }
        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString() ?: ""
                updateSearchClearIcon()
                // Debounce: only reload once the user stops typing.
                searchJob?.cancel()
                searchJob = viewLifecycleOwner.lifecycleScope.launch {
                    delay(300)
                    reload()
                }
            }
        })
        searchBox.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                val clear = searchBox.compoundDrawablesRelative[2]
                if (clear != null) {
                    val clearStart = searchBox.width - searchBox.paddingEnd - clear.intrinsicWidth
                    if (event.x >= clearStart) {
                        searchBox.text.clear()
                        return@setOnTouchListener true
                    }
                }
            }
            false
        }

        view.findViewById<MaterialButton>(R.id.btn_view_toggle).setOnClickListener { v ->
            grid = !grid
            Settings.setGridView(requireContext(), grid)
            (v as MaterialButton).text =
                getString(if (grid) R.string.view_list else R.string.view_grid)
            applyLayoutManager()
            setAdapter()
        }
        view.findViewById<MaterialButton>(R.id.btn_view_toggle).text =
            getString(if (grid) R.string.view_list else R.string.view_grid)
        applyLayoutManager()
        setAdapter()

        // Per-row overflow menu (R.id.doc_overflow): the button lives in
        // the shared row layouts but is GONE unless wired here — same
        // pattern as HomeFragment (Phase 4 Push 4 closes the gap: the
        // overflow was wired on Home only). Wiring happens on attach
        // because the adapter binds rows, not this fragment; the
        // position is resolved at click time, so recycling can never
        // open the menu for the wrong document. Opens the same menu as
        // long-press (showDocMenu — full menu, or the trash menu in
        // the Trash filter).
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

        btnEmptyTrash.setOnClickListener { confirmEmptyTrash() }

        // Selection bar (Phase 4 Push 3): GONE until selection mode.
        selectionBar = view.findViewById(R.id.selection_bar)
        tvSelectionCount = view.findViewById(R.id.tv_selection_count)
        btnSelFavorite = view.findViewById(R.id.btn_sel_favorite)
        btnSelInfo = view.findViewById(R.id.btn_sel_info)
        view.findViewById<MaterialButton>(R.id.btn_select_all).setOnClickListener { selectAll() }
        view.findViewById<MaterialButton>(R.id.btn_clear_selection).setOnClickListener { exitSelectionMode() }
        view.findViewById<MaterialButton>(R.id.btn_sel_share).setOnClickListener { shareSelected() }
        view.findViewById<MaterialButton>(R.id.btn_sel_export).setOnClickListener { exportSelected() }
        btnSelFavorite.setOnClickListener { favoriteSelected() }
        view.findViewById<MaterialButton>(R.id.btn_sel_move).setOnClickListener {
            showMoveToFolder(selectedDocs())
        }
        btnSelInfo.setOnClickListener {
            selectedDocs().firstOrNull()?.let { showFileInfo(it) }
        }
        view.findViewById<MaterialButton>(R.id.btn_sel_delete).setOnClickListener {
            confirmTrashSelected()
        }

        // Back exits selection mode first (Phase 4 Push 3). The callback
        // is disabled outside selection mode, so the press falls through
        // to MainActivity's back-to-Home handling as before.
        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() { exitSelectionMode() }
        }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback)
    }

    override fun onResume() {
        super.onResume()
        reloadIfDirty()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) reloadIfDirty()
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

    private fun applyLayoutManager() {
        recycler.layoutManager =
            if (grid) GridLayoutManager(requireContext(), 2) else LinearLayoutManager(requireContext())
    }

    /**
     * (Re)creates the adapter for the current grid/list mode and submits the
     * last loaded items. Thumbnails are not re-decoded on a toggle: Coil
     * serves them from its memory cache (U-19).
     */
    private fun setAdapter() {
        adapter = DocListAdapter(grid,
            onOpen = { doc ->
                if (selectionMode) toggleSelection(doc)
                else if (filter == Filter.TRASH) showDocMenu(doc)
                else startActivity(ReviewActivity.intent(requireActivity(), doc.id))
            },
            onLongPress = { doc ->
                if (selectionMode) toggleSelection(doc)
                else if (filter == Filter.TRASH) showDocMenu(doc)
                else enterSelectionMode(doc)
            },
        )
        recycler.adapter = adapter
        // A grid/list toggle recreates the adapter: re-apply the live
        // selection state so badges do not vanish mid-selection.
        adapter.setSelection(selectionMode, selectedIds.toSet())
        adapter.submitList(currentItems)
    }

    private fun updateSortButton() {
        if (::btnSort.isInitialized) btnSort.text = getString(sort.labelRes)
    }

    private fun showSortMenu() {
        val menu = PopupMenu(requireContext(), btnSort)
        Sort.values().forEach { option ->
            menu.menu.add(Menu.NONE, option.ordinal, Menu.NONE, getString(option.labelRes))
        }
        menu.setOnMenuItemClickListener { item ->
            val selected = Sort.values().getOrNull(item.itemId)
            if (selected != null && selected != sort) {
                sort = selected
                updateSortButton()
                applySortAndSubmit()
            }
            true
        }
        menu.show()
    }

    /** Sorts the already-loaded items in memory; never re-reads the disk. */
    private fun sortedItems(items: List<DocItem>): List<DocItem> = when (sort) {
        Sort.NEWEST -> if (filter == Filter.TRASH) {
            items.sortedByDescending { it.doc.trashedAt }
        } else {
            items.sortedByDescending { it.doc.updatedAt }
        }
        Sort.OLDEST -> if (filter == Filter.TRASH) {
            items.sortedBy { it.doc.trashedAt }
        } else {
            items.sortedBy { it.doc.updatedAt }
        }
        Sort.NAME_ASC -> items.sortedBy { it.doc.name.lowercase() }
        Sort.NAME_DESC -> items.sortedByDescending { it.doc.name.lowercase() }
        Sort.MOST_PAGES -> items.sortedByDescending { it.doc.pages.size }
    }

    private fun applySortAndSubmit() {
        currentItems = sortedItems(currentItems)
        adapter.submitList(currentItems)
    }

    // ---- Multi-select (Phase 4 Push 3) ----

    /** Documents currently selected, in list order. */
    private fun selectedDocs(): List<ScannedDocument> =
        currentItems.map { it.doc }.filter { selectedIds.contains(it.id) }

    private fun enterSelectionMode(doc: ScannedDocument) {
        selectionMode = true
        selectedIds.add(doc.id)
        updateSelectionBar()
    }

    private fun toggleSelection(doc: ScannedDocument) {
        if (!selectedIds.remove(doc.id)) selectedIds.add(doc.id)
        if (selectedIds.isEmpty()) exitSelectionMode() else updateSelectionBar()
    }

    private fun selectAll() {
        selectedIds.clear()
        selectedIds.addAll(currentItems.map { it.doc.id })
        updateSelectionBar()
    }

    private fun exitSelectionMode() {
        selectionMode = false
        selectedIds.clear()
        updateSelectionBar()
    }

    /** Shows/hides the selection bar and keeps the adapter, the count,
     *  the Favorite label and the File-info enablement in sync with the
     *  live selection. Safe to call when the adapter is not yet built. */
    private fun updateSelectionBar() {
        if (!::selectionBar.isInitialized) return
        selectionBar.visibility = if (selectionMode) View.VISIBLE else View.GONE
        if (::backCallback.isInitialized) backCallback.isEnabled = selectionMode
        if (::adapter.isInitialized) adapter.setSelection(selectionMode, selectedIds.toSet())
        if (!selectionMode) return
        val count = selectedIds.size
        tvSelectionCount.text =
            resources.getQuantityString(R.plurals.docs_selected_count, count, count)
        val docs = selectedDocs()
        // Favorite labels the action that applies to the whole selection:
        // "Remove favorite" only when every selected document is one.
        btnSelFavorite.text = getString(
            if (docs.isNotEmpty() && docs.all { it.favorite }) R.string.unfavorite
            else R.string.favorite,
        )
        // File info describes one document, so it needs exactly one.
        btnSelInfo.isEnabled = count == 1
    }

    private fun reload() {
        val gen = ++loadGen
        val loadVersion = DocumentStore.version
        loadingVersion = loadVersion
        val ctx = requireContext().applicationContext
        // Phase 7 skeleton: only the first load (no rows yet) shows the
        // placeholder rows — search/filter/sort reloads keep the existing
        // rows visible instead of flashing.
        if (::skeletonView.isInitialized && lastLoadedVersion == -1L
            && adapter.currentList.isEmpty()
        ) {
            skeletonView.visibility = View.VISIBLE
        }
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val (items, folders, trashBytes) = withContext(Dispatchers.IO) {
                    val base = when (filter) {
                        Filter.ALL -> DocumentStore.listDocuments(ctx)
                        Filter.FAVORITES -> DocumentStore.listFavorites(ctx)
                        Filter.TRASH -> DocumentStore.listTrashed(ctx)
                        Filter.FOLDER -> DocumentStore.listDocuments(ctx)
                            .filter { it.folder == folderName }
                    }
                    val q = query.trim().lowercase()
                    // Name-only search used to be the rule; folder names
                    // match too now (Phase 4 Push 3). OCR text stays out.
                    val filtered = if (q.isEmpty()) base else base.filter {
                        it.name.lowercase().contains(q) || it.folder.lowercase().contains(q)
                    }
                    val items = filtered.map { doc ->
                        val first = doc.pages.firstOrNull()
                        val thumbFile = first?.let {
                            DocumentStore.pageFile(ctx, doc.id, it.fileName)
                        }
                        DocItem(doc, thumbFile)
                    }
                    val trashBytes = if (filter == Filter.TRASH) {
                        DocumentStore.trashSizeBytes(ctx)
                    } else {
                        0L
                    }
                    Triple(items, DocumentStore.listFolders(ctx), trashBytes)
                }
                // Only the newest load submits: an older one finishing
                // after a newer one must not overwrite fresher data.
                if (!isAdded || gen != loadGen) return@launch
                // Stamp the version this load actually read, not the
                // current one: a mutation during the read leaves the
                // version behind, so the next check reloads again.
                lastLoadedVersion = loadVersion
                currentItems = sortedItems(items)
                adapter.submitList(currentItems)
                // A store mutation that landed while this load was reading
                // (a page saved by the multi-page scan loop between
                // createDocument and addPage) can leave these items a step
                // behind — a "0 pages" row for a document that already has
                // pages. Reload at once instead of leaving the stale list
                // on screen until the next resume or tab switch.
                if (DocumentStore.version != loadVersion) {
                    reload()
                }
                if (::skeletonView.isInitialized) skeletonView.visibility = View.GONE
                // Prune the selection to documents still in the list: a
                // search, a trash/restore or a delete during selection
                // must not leave ghost ids behind. An emptied selection
                // exits selection mode instead of showing an empty bar.
                if (selectionMode) {
                    selectedIds.retainAll(currentItems.map { it.doc.id }.toSet())
                    if (selectedIds.isEmpty()) exitSelectionMode() else updateSelectionBar()
                }
                // Chips only rebuild when the folder list or the selection changed.
                val chipsState = Triple(folders, filter, folderName)
                if (chipsState != lastChips) {
                    lastChips = chipsState
                    buildChips(folders)
                }
                // Trash bar: count + size, only for a non-empty Trash filter.
                trashBar.visibility =
                    if (filter == Filter.TRASH && items.isNotEmpty()) View.VISIBLE else View.GONE
                if (filter == Filter.TRASH) {
                    tvTrashInfo.text = getString(
                        R.string.trash_info,
                        items.size,
                        FormatUtils.formatSize(trashBytes),
                    )
                }
                if (items.isEmpty()) {
                    // Each empty state keeps its own copy AND icon
                    // (Phase 4 Push 4): folder for an empty library,
                    // search for no matches, check for an empty Trash.
                    // A no-match search wins over the filter state: a
                    // search in Trash with no matches is "no results",
                    // not "Trash is empty".
                    val (title, message, icon) = when {
                        query.isNotBlank() -> Triple(
                            getString(R.string.no_results), "",
                            R.drawable.ic_search,
                        )
                        filter == Filter.TRASH -> Triple(
                            getString(R.string.empty_trash_title),
                            getString(R.string.empty_trash_message),
                            R.drawable.ic_check_circle,
                        )
                        filter == Filter.FAVORITES -> Triple(
                            getString(R.string.empty_favorites_title),
                            getString(R.string.empty_favorites_message),
                            R.drawable.ic_star,
                        )
                        filter == Filter.FOLDER -> Triple(
                            getString(R.string.empty_folder_title, folderName),
                            getString(R.string.empty_folder_message),
                            R.drawable.ic_folder,
                        )
                        else -> Triple(
                            getString(R.string.empty_docs_title),
                            getString(R.string.empty_docs_message),
                            R.drawable.ic_folder,
                        )
                    }
                    EmptyState.show(emptyState, title, message, icon)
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

    private fun buildChips(folders: List<String>) {
        chipGroup.removeAllViews()
        fun addChip(label: String, selected: Boolean, onClick: () -> Unit) {
            val chip = Chip(requireContext()).apply {
                text = label
                isCheckable = true
                isChecked = selected
                setOnClickListener { onClick() }
            }
            chipGroup.addView(chip)
        }
        addChip(getString(R.string.filter_all), filter == Filter.ALL) {
            filter = Filter.ALL
            reload()
        }
        addChip(getString(R.string.filter_favorites), filter == Filter.FAVORITES) {
            filter = Filter.FAVORITES
            reload()
        }
        folders.forEach { folder ->
            addChip(folder, filter == Filter.FOLDER && folderName == folder) {
                filter = Filter.FOLDER
                folderName = folder
                reload()
            }
        }
        addChip(getString(R.string.filter_trash), filter == Filter.TRASH) {
            filter = Filter.TRASH
            reload()
        }
    }

    /** Empty trash (U-34): confirmed, permanent, and never automatic. */
    private fun confirmEmptyTrash() {
        val ctx = requireContext()
        val count = currentItems.size
        AlertDialog.Builder(ctx)
            .setTitle(R.string.empty_trash_title_confirm)
            .setMessage(getString(R.string.empty_trash_confirm_message, count))
            .setPositiveButton(R.string.delete_permanently) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DocumentStore.deleteAllTrashed(ctx.applicationContext)
                    }
                    Toast.makeText(ctx, R.string.trash_emptied, Toast.LENGTH_SHORT).show()
                    reload()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showDocMenu(doc: ScannedDocument) {
        val ctx = requireContext()
        if (filter == Filter.TRASH) {
            AlertDialog.Builder(ctx)
                .setTitle(doc.name)
                .setItems(arrayOf(getString(R.string.restore), getString(R.string.delete_permanently))) { _, which ->
                    if (which == 0) {
                        viewLifecycleOwner.lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                DocumentStore.restoreDocument(ctx.applicationContext, doc)
                            }
                            Toast.makeText(ctx, R.string.restored, Toast.LENGTH_SHORT).show()
                            reload()
                        }
                    } else {
                        confirmPermanentDelete(doc)
                    }
                }
                .show()
            return
        }
        val options = arrayOf(
            getString(R.string.rename),
            getString(R.string.export_pdf),
            getString(R.string.share),
            if (doc.favorite) getString(R.string.unfavorite) else getString(R.string.favorite),
            getString(R.string.move_to_folder),
            getString(R.string.docs_file_info),
            getString(R.string.delete),
        )
        AlertDialog.Builder(ctx)
            .setTitle(doc.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showRename(doc)
                    1 -> startActivity(PdfExportActivity.intent(requireActivity(), doc.id))
                    2 -> shareAsPdf(doc)
                    3 -> toggleFavorite(doc)
                    4 -> showMoveToFolder(listOf(doc))
                    5 -> showFileInfo(doc)
                    6 -> confirmTrash(doc)
                }
            }
            .show()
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
                    viewLifecycleOwner.lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            DocumentStore.renameDocument(ctx.applicationContext, doc, name)
                        }
                        reload()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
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

    private fun showMoveToFolder(docs: List<ScannedDocument>) {
        if (docs.isEmpty()) return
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
                        moveToFolder(docs, folders[which])
                    } else {
                        showNewFolder(docs)
                    }
                }
                .show()
        }
    }

    private fun showNewFolder(docs: List<ScannedDocument>) {
        val ctx = requireContext()
        // Labelled for TalkBack (A-06): the dialog title alone does not
        // label the field.
        val input = EditText(ctx).apply { hint = getString(R.string.new_folder) }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.new_folder)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) moveToFolder(docs, name)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun moveToFolder(docs: List<ScannedDocument>, folder: String) {
        val ctx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                docs.forEach { DocumentStore.moveToFolder(ctx, it, folder) }
            }
            reload()
        }
    }

    private fun confirmPermanentDelete(doc: ScannedDocument) {
        val ctx = requireContext()
        AlertDialog.Builder(ctx)
            .setTitle(R.string.delete_permanent_title)
            .setMessage(getString(R.string.delete_permanent_message, doc.name))
            .setPositiveButton(R.string.delete_permanently) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DocumentStore.deleteDocument(ctx.applicationContext, doc.id)
                    }
                    Toast.makeText(ctx, R.string.deleted_forever, Toast.LENGTH_SHORT).show()
                    reload()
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
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DocumentStore.trashDocument(ctx.applicationContext, doc)
                    }
                    Toast.makeText(ctx, R.string.moved_to_trash, Toast.LENGTH_SHORT).show()
                    reload()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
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
                    PdfTools.imagesToPdf(appCtx, pages, out, pdfOptions(appCtx))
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

    // ---- Multi-select actions + file info (Phase 4 Push 3) ----

    /** PDF options from the user's Settings, shared by the single and
     *  multi-document share/export paths so both honour the same
     *  page size, margins and JPEG quality. */
    private fun pdfOptions(appCtx: Context) = PdfOptions(
        pageSize = Settings.pdfPageSize(appCtx),
        landscape = Settings.pdfLandscape(appCtx),
        marginPt = Settings.pdfMarginPt(appCtx),
        jpegQuality = Settings.jpegQuality(appCtx),
    )

    /** Renders one PDF per selected document (same path as [shareAsPdf])
     *  and shares them all with one ACTION_SEND_MULTIPLE chooser.
     *  Selection mode stays on afterwards. */
    private fun shareSelected() {
        val docs = selectedDocs()
        if (docs.isEmpty()) return
        val ctx = requireContext()
        val progress = ProgressDialog.show(
            ctx, getString(R.string.share), getString(R.string.pdf_creating),
        )
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val files = withContext(Dispatchers.IO) {
                    val appCtx = ctx.applicationContext
                    docs.map { doc ->
                        val out = DocumentStore.uniqueExportFile(appCtx, doc.name, "pdf")
                        val pages = doc.pages.map {
                            DocumentStore.pageFile(appCtx, doc.id, it.fileName)
                        }
                        PdfTools.imagesToPdf(appCtx, pages, out, pdfOptions(appCtx))
                        out
                    }
                }
                progress.dismiss()
                ShareHelper.shareFiles(
                    ctx, files, "application/pdf",
                    getString(R.string.docs_share_title),
                )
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

    /** Exports one PDF per selected document into the exports folder
     *  (same path as [shareAsPdf], minus the share sheet) and reports
     *  how many were written. Selection mode stays on afterwards. */
    private fun exportSelected() {
        val docs = selectedDocs()
        if (docs.isEmpty()) return
        val ctx = requireContext()
        val progress = ProgressDialog.show(
            ctx, getString(R.string.export_pdf), getString(R.string.pdf_creating),
        )
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val count = withContext(Dispatchers.IO) {
                    val appCtx = ctx.applicationContext
                    docs.forEach { doc ->
                        val out = DocumentStore.uniqueExportFile(appCtx, doc.name, "pdf")
                        val pages = doc.pages.map {
                            DocumentStore.pageFile(appCtx, doc.id, it.fileName)
                        }
                        PdfTools.imagesToPdf(appCtx, pages, out, pdfOptions(appCtx))
                    }
                    docs.size
                }
                progress.dismiss()
                Toast.makeText(
                    ctx,
                    resources.getQuantityString(R.plurals.docs_exported_count, count, count),
                    Toast.LENGTH_SHORT,
                ).show()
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

    /** Favorites every selected document — or unfavorites all of them
     *  when every one is already a favorite (same label rule as the
     *  action-bar button). Selection mode stays on afterwards. */
    private fun favoriteSelected() {
        val docs = selectedDocs()
        if (docs.isEmpty()) return
        val target = !docs.all { it.favorite }
        val ctx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                docs.forEach { DocumentStore.setFavorite(ctx, it, target) }
            }
            reload()
        }
    }

    /** Moves the selection to trash (confirmed, count in the title) and
     *  exits selection mode — the selected documents are gone from the
     *  list, so there is nothing left to select. */
    private fun confirmTrashSelected() {
        val docs = selectedDocs()
        if (docs.isEmpty()) return
        val ctx = requireContext()
        AlertDialog.Builder(ctx)
            .setTitle(getString(R.string.docs_delete_title, docs.size))
            .setMessage(R.string.docs_delete_message)
            .setPositiveButton(R.string.delete) { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        docs.forEach { DocumentStore.trashDocument(ctx.applicationContext, it) }
                    }
                    Toast.makeText(ctx, R.string.moved_to_trash, Toast.LENGTH_SHORT).show()
                    exitSelectionMode()
                    reload()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Per-document file info (Phase 4 Push 3): name, page count, size
     *  on disk, created (earliest page) and modified dates, folder and
     *  the on-disk storage path. Size and path are read off the main
     *  thread; the dialog is built only if the fragment is still added.
     *  Reachable from the document menu and from the selection bar
     *  (exactly one selected). */
    private fun showFileInfo(doc: ScannedDocument) {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val (size, path) = withContext(Dispatchers.IO) {
                val appCtx = ctx.applicationContext
                DocumentStore.docSizeBytes(appCtx, doc) to
                    DocumentStore.docDir(appCtx, doc.id).absolutePath
            }
            if (!isAdded) return@launch
            val view = layoutInflater.inflate(R.layout.dialog_file_info, null)
            val dateFormat = SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault())
            view.findViewById<TextView>(R.id.info_name).text = doc.name
            view.findViewById<TextView>(R.id.info_pages).text = resources.getQuantityString(
                R.plurals.docs_info_pages_count, doc.pages.size, doc.pages.size,
            )
            view.findViewById<TextView>(R.id.info_size).text = FormatUtils.formatSize(size)
            val created = doc.pages.minOfOrNull { it.createdAt }
            view.findViewById<TextView>(R.id.info_created).text =
                created?.let { dateFormat.format(Date(it)) }
                    ?: getString(R.string.docs_info_no_date)
            view.findViewById<TextView>(R.id.info_modified).text =
                dateFormat.format(Date(doc.updatedAt))
            view.findViewById<TextView>(R.id.info_folder).text =
                doc.folder.ifBlank { getString(R.string.docs_info_no_folder) }
            view.findViewById<TextView>(R.id.info_location).text = path
            AlertDialog.Builder(ctx)
                .setTitle(R.string.docs_file_info)
                .setView(view)
                .setPositiveButton(getString(android.R.string.ok), null)
                .show()
        }
    }
}
