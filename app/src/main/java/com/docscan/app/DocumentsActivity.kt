package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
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

/**
 * Documents tab: search, folders, favorites, trash, grid/list views.
 * Every action is real — rename, favorite, move to folder, export as PDF,
 * share, move to trash, restore, delete permanently, empty trash.
 *
 * Search is debounced (~300 ms) and the list uses DiffUtil + Coil thumbnails,
 * so typing a query or returning to this tab no longer re-reads every
 * manifest and re-decodes every thumbnail (U-17, P-01, P-02).
 */
class DocumentsActivity : AppCompatActivity() {

    private enum class Filter { ALL, FAVORITES, TRASH, FOLDER }

    private lateinit var recycler: RecyclerView
    private lateinit var emptyState: View
    private lateinit var chipGroup: ChipGroup
    private lateinit var btnEmptyTrash: MaterialButton

    private var filter = Filter.ALL
    private var folderName = ""
    private var query = ""
    private var grid = false

    private lateinit var adapter: DocListAdapter
    private var currentItems: List<DocItem> = emptyList()
    private var searchJob: Job? = null
    private var lastChips: Triple<List<String>, Filter, String>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_documents)
        setSupportActionBar(findViewById(R.id.toolbar))
        title = getString(R.string.documents_title)
        grid = Settings.gridView(this)

        recycler = findViewById(R.id.doc_list)
        emptyState = findViewById(R.id.empty_state)
        chipGroup = findViewById(R.id.folder_chips)
        btnEmptyTrash = findViewById(R.id.btn_empty_trash)

        NavHelper.bind(this, findViewById(R.id.bottom_nav), R.id.nav_documents)

        findViewById<EditText>(R.id.search_box).addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString() ?: ""
                // Debounce: only reload once the user stops typing.
                searchJob?.cancel()
                searchJob = lifecycleScope.launch {
                    delay(300)
                    reload()
                }
            }
        })

        findViewById<MaterialButton>(R.id.btn_view_toggle).setOnClickListener { view ->
            grid = !grid
            Settings.setGridView(this, grid)
            (view as MaterialButton).text =
                getString(if (grid) R.string.view_list else R.string.view_grid)
            applyLayoutManager()
            setAdapter()
        }
        findViewById<MaterialButton>(R.id.btn_view_toggle).text =
            getString(if (grid) R.string.view_list else R.string.view_grid)
        applyLayoutManager()
        setAdapter()

        btnEmptyTrash.setOnClickListener { confirmEmptyTrash() }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun applyLayoutManager() {
        recycler.layoutManager =
            if (grid) GridLayoutManager(this, 2) else LinearLayoutManager(this)
    }

    /**
     * (Re)creates the adapter for the current grid/list mode and submits the
     * last loaded items. Thumbnails are not re-decoded on a toggle: Coil
     * serves them from its memory cache (U-19).
     */
    private fun setAdapter() {
        adapter = DocListAdapter(grid,
            onOpen = { doc ->
                if (filter == Filter.TRASH) showDocMenu(doc)
                else startActivity(ReviewActivity.intent(this@DocumentsActivity, doc.id))
            },
            onLongPress = { doc -> showDocMenu(doc) },
        )
        recycler.adapter = adapter
        adapter.submitList(currentItems)
    }

    private fun reload() {
        lifecycleScope.launch {
            val (items, folders) = withContext(Dispatchers.IO) {
                val base = when (filter) {
                    Filter.ALL -> DocumentStore.listDocuments(this@DocumentsActivity)
                    Filter.FAVORITES -> DocumentStore.listFavorites(this@DocumentsActivity)
                    Filter.TRASH -> DocumentStore.listTrashed(this@DocumentsActivity)
                    Filter.FOLDER -> DocumentStore.listDocuments(this@DocumentsActivity)
                        .filter { it.folder == folderName }
                }
                val q = query.trim().lowercase()
                val filtered = if (q.isEmpty()) base else base.filter { it.name.lowercase().contains(q) }
                val items = filtered.map { doc ->
                    val first = doc.pages.firstOrNull()
                    val thumbFile = first?.let {
                        DocumentStore.pageFile(this@DocumentsActivity, doc.id, it.fileName)
                    }
                    DocItem(doc, thumbFile)
                }
                items to DocumentStore.listFolders(this@DocumentsActivity)
            }
            currentItems = items
            adapter.submitList(items)
            // Chips only rebuild when the folder list or the selection changed.
            val chipsState = Triple(folders, filter, folderName)
            if (chipsState != lastChips) {
                lastChips = chipsState
                buildChips(folders)
            }
            btnEmptyTrash.visibility =
                if (filter == Filter.TRASH && items.isNotEmpty()) View.VISIBLE else View.GONE
            if (items.isEmpty()) {
                val (title, message) = when {
                    filter == Filter.TRASH -> getString(R.string.empty_trash_title) to
                        getString(R.string.empty_trash_message)
                    query.isNotBlank() -> getString(R.string.no_results) to ""
                    else -> getString(R.string.empty_docs_title) to
                        getString(R.string.empty_docs_message)
                }
                EmptyState.show(emptyState, title, message)
            } else {
                EmptyState.hide(emptyState)
            }
        }
    }

    private fun buildChips(folders: List<String>) {
        chipGroup.removeAllViews()
        fun addChip(label: String, selected: Boolean, onClick: () -> Unit) {
            val chip = Chip(this).apply {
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
        val count = currentItems.size
        AlertDialog.Builder(this)
            .setTitle(R.string.empty_trash_title_confirm)
            .setMessage(getString(R.string.empty_trash_confirm_message, count))
            .setPositiveButton(R.string.delete_permanently) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DocumentStore.deleteAllTrashed(this@DocumentsActivity)
                    }
                    Toast.makeText(this@DocumentsActivity, R.string.trash_emptied, Toast.LENGTH_SHORT).show()
                    reload()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showDocMenu(doc: ScannedDocument) {
        if (filter == Filter.TRASH) {
            AlertDialog.Builder(this)
                .setTitle(doc.name)
                .setItems(arrayOf(getString(R.string.restore), getString(R.string.delete_permanently))) { _, which ->
                    if (which == 0) {
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                DocumentStore.restoreDocument(this@DocumentsActivity, doc)
                            }
                            Toast.makeText(this@DocumentsActivity, R.string.restored, Toast.LENGTH_SHORT).show()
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
            getString(R.string.delete),
        )
        AlertDialog.Builder(this)
            .setTitle(doc.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showRename(doc)
                    1 -> startActivity(PdfExportActivity.intent(this, doc.id))
                    2 -> shareAsPdf(doc)
                    3 -> toggleFavorite(doc)
                    4 -> showMoveToFolder(doc)
                    5 -> confirmTrash(doc)
                }
            }
            .show()
    }

    private fun showRename(doc: ScannedDocument) {
        val input = EditText(this).apply { setText(doc.name) }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            DocumentStore.renameDocument(this@DocumentsActivity, doc, name)
                        }
                        reload()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun toggleFavorite(doc: ScannedDocument) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                DocumentStore.setFavorite(this@DocumentsActivity, doc, !doc.favorite)
            }
            reload()
        }
    }

    private fun showMoveToFolder(doc: ScannedDocument) {
        lifecycleScope.launch {
            val folders = withContext(Dispatchers.IO) {
                DocumentStore.listFolders(this@DocumentsActivity)
            }
            val items = (folders + getString(R.string.new_folder)).toTypedArray()
            AlertDialog.Builder(this@DocumentsActivity)
                .setTitle(R.string.move_to_folder)
                .setItems(items) { _, which ->
                    if (which < folders.size) {
                        moveToFolder(doc, folders[which])
                    } else {
                        showNewFolder(doc)
                    }
                }
                .show()
        }
    }

    private fun showNewFolder(doc: ScannedDocument) {
        val input = EditText(this)
        AlertDialog.Builder(this)
            .setTitle(R.string.new_folder)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) moveToFolder(doc, name)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun moveToFolder(doc: ScannedDocument, folder: String) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                DocumentStore.moveToFolder(this@DocumentsActivity, doc, folder)
            }
            reload()
        }
    }

    private fun confirmPermanentDelete(doc: ScannedDocument) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_permanent_title)
            .setMessage(getString(R.string.delete_permanent_message, doc.name))
            .setPositiveButton(R.string.delete_permanently) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DocumentStore.deleteDocument(this@DocumentsActivity, doc.id)
                    }
                    Toast.makeText(this@DocumentsActivity, R.string.deleted_forever, Toast.LENGTH_SHORT).show()
                    reload()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmTrash(doc: ScannedDocument) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_doc_title)
            .setMessage(getString(R.string.delete_doc_message, doc.name))
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DocumentStore.trashDocument(this@DocumentsActivity, doc)
                    }
                    Toast.makeText(this@DocumentsActivity, R.string.moved_to_trash, Toast.LENGTH_SHORT).show()
                    reload()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun shareAsPdf(doc: ScannedDocument) {
        val progress = ProgressDialog.show(
            this, getString(R.string.share), getString(R.string.pdf_creating),
        )
        lifecycleScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val out = DocumentStore.uniqueExportFile(this@DocumentsActivity, doc.name, "pdf")
                    val pages = doc.pages.map { DocumentStore.pageFile(this@DocumentsActivity, doc.id, it.fileName) }
                    PdfTools.imagesToPdf(
                        this@DocumentsActivity, pages, out,
                        PdfOptions(
                            pageSize = Settings.pdfPageSize(this@DocumentsActivity),
                            landscape = Settings.pdfLandscape(this@DocumentsActivity),
                            marginPt = Settings.pdfMarginPt(this@DocumentsActivity),
                            jpegQuality = Settings.jpegQuality(this@DocumentsActivity),
                        ),
                    )
                    out
                }
                progress.dismiss()
                ShareHelper.shareFile(this@DocumentsActivity, file, "application/pdf", doc.name)
            } catch (e: Exception) {
                progress.dismiss()
                Toast.makeText(
                    this@DocumentsActivity,
                    getString(R.string.error_pdf_failed, e.message ?: ""),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    companion object {
        fun intent(activity: Activity): Intent = Intent(activity, DocumentsActivity::class.java)
    }
}
