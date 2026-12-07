package com.docscan.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Multi-page review: thumbnails of every page, add / retake / reorder /
 * delete pages, and OCR the whole document into copyable text.
 */
class ReviewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_DOC_ID = "doc_id"

        /** Overflow-menu id for "Annotate" (no menu XML: built in code). */
        private const val MENU_ANNOTATE_ID = 1001

        fun intent(activity: Activity, docId: String): Intent =
            Intent(activity, ReviewActivity::class.java).putExtra(EXTRA_DOC_ID, docId)
    }

    private lateinit var docId: String
    private var doc: ScannedDocument? = null
    private lateinit var recycler: RecyclerView
    private lateinit var emptyState: View
    private lateinit var titleView: TextView
    private lateinit var adapter: PageAdapter
    /** The running OCR job, so the progress dialog's Cancel can stop it. */
    private var ocrJob: Job? = null

    /**
     * Annotation editor result: AnnotateActivity already replaced the
     * page image in the store (DocumentStore.replacePage), so a plain
     * reload re-reads the annotated thumbnail from the manifest.
     */
    private val annotateLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result -> if (result.resultCode == Activity.RESULT_OK) reload() }

    private val scannerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result -> if (result.resultCode == Activity.RESULT_OK) reload() }

    private val cropLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) reload()
        // RESULT_RETAKE from an edit means "retake this page": reopen scanner.
        if (result.resultCode == CropActivity.RESULT_RETAKE) {
            val index = lastEditIndex
            if (index >= 0) scannerLauncher.launch(ScannerActivity.intent(this, docId, index))
        }
    }

    /**
     * Full-screen page preview: tapping a thumbnail shows the page
     * before editing it. The preview returns an "edit page N" result;
     * ReviewActivity launches CropActivity through its own cropLauncher,
     * so the crop result (and its RESULT_RETAKE handling) still lands
     * here and reloads the grid.
     */
    private val previewLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
        val index = result.data?.getIntExtra(PreviewActivity.EXTRA_RESULT_EDIT_INDEX, -1) ?: -1
        if (index < 0) return@registerForActivityResult
        lastEditIndex = index
        val page = doc?.pages?.getOrNull(index) ?: return@registerForActivityResult
        val path = DocumentStore.pageFile(this@ReviewActivity, docId, page.fileName).absolutePath
        cropLauncher.launch(CropActivity.intent(this@ReviewActivity, path, docId, index))
    }

    /** One gallery pick: the display name shown to the user + the cached
     *  copy (null when the copy failed, so the failure can be reported by
     *  name instead of failing the whole import silently). */
    private data class CopiedImport(val displayName: String, val file: File?)

    /**
     * Gallery import for "Add page", multi-select — the same pattern as
     * Home's import, adapted to append to THIS document instead of
     * creating a new one. One image goes through CropActivity first
     * (crop → append); several images become new pages directly, each
     * decoded with EXIF rotation honoured and the longest edge capped
     * at 4000px, the bitmap recycled after each page. A file that fails
     * to copy or decode is skipped and named to the user — never the
     * whole import, and never claimed as imported. If every page fails
     * the document is left exactly as it was.
     */
    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            val ctx = this@ReviewActivity
            val copied = withContext(Dispatchers.IO) { uris.map { copyUriToCache(ctx, it) } }
            val ok = copied.filter { it.file != null }
            if (ok.isEmpty()) {
                Toast.makeText(ctx, R.string.error_import_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            if (uris.size == 1) {
                val single = ok[0].file
                if (single == null) {
                    Toast.makeText(ctx, R.string.error_import_failed, Toast.LENGTH_LONG).show()
                    return@launch
                }
                // New page: no page exists to retake, so a Retake from
                // the crop screen must not reopen the scanner for a
                // stale edit index.
                lastEditIndex = -1
                cropLauncher.launch(CropActivity.intent(ctx, single.absolutePath, docId, -1))
                return@launch
            }
            val appCtx = ctx.applicationContext
            val failed = copied.filter { it.file == null }.map { it.displayName }.toMutableList()
            val added = withContext(Dispatchers.IO) {
                val d = DocumentStore.loadDocument(appCtx, docId) ?: return@withContext 0
                var count = 0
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
                        DocumentStore.addPage(appCtx, d, bmp)
                        count++
                    } catch (e: Exception) {
                        failed.add(item.displayName)
                    } finally {
                        bmp.recycle()
                    }
                }
                count
            }
            if (added == 0) {
                Toast.makeText(ctx, R.string.error_import_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            if (failed.isNotEmpty()) {
                Toast.makeText(
                    ctx,
                    getString(
                        R.string.review_import_partial,
                        added, uris.size, failed.joinToString(", "),
                    ),
                    Toast.LENGTH_LONG,
                ).show()
            } else {
                Toast.makeText(ctx, getString(R.string.review_import_added, added), Toast.LENGTH_SHORT).show()
            }
            reload()
        }
    }

    /** Copy one gallery Uri into cache, keeping its display name for error
     *  reports. Same pattern as HomeFragment / ConvertActivity / BatchActivity. */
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

    private var lastEditIndex = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_review)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        docId = intent.getStringExtra(EXTRA_DOC_ID) ?: run { finish(); return }

        recycler = findViewById(R.id.page_grid)
        emptyState = findViewById(R.id.empty_state)
        titleView = findViewById(R.id.doc_title)
        // 2 columns, not 3: on a 360dp screen 3 columns give each cell
        // only ~109dp, and the four 36dp action buttons in item_page
        // (144dp in one row) overflowed and clipped at the cell edge.
        // With 2 columns each cell is 164dp and the actions fit as two
        // rows of two 48dp buttons (see item_page.xml).
        recycler.layoutManager = GridLayoutManager(this, 2)
        lateinit var touchHelper: ItemTouchHelper
        adapter = PageAdapter(
            onEdit = { index ->
                // Tap a thumbnail: full-screen preview first; Edit inside
                // the preview returns here and opens the crop editor.
                val page = doc?.pages?.getOrNull(index) ?: return@PageAdapter
                val path = DocumentStore.pageFile(this@ReviewActivity, docId, page.fileName).absolutePath
                previewLauncher.launch(PreviewActivity.intent(this@ReviewActivity, docId, index, path))
            },
            onRetake = { index ->
                scannerLauncher.launch(ScannerActivity.intent(this@ReviewActivity, docId, index))
            },
            onDelete = { index -> confirmDelete(index) },
            onMove = { from, to -> movePage(from, to) },
            // Long-press a thumbnail (or its drag handle) to start a
            // drag; ItemTouchHelper's own long-press is off, so a
            // long-press on the action buttons can never start a drag.
            onStartDrag = { holder -> touchHelper.startDrag(holder) },
        )
        recycler.adapter = adapter
        // Drag-and-drop reorder (see PageDragCallback): a drop persists
        // through the same movePage the arrows use, so the manifest
        // order is the source of truth for both gestures.
        touchHelper = ItemTouchHelper(
            PageDragCallback(adapter) { from, to -> movePage(from, to) },
        )
        touchHelper.attachToRecyclerView(recycler)

        findViewById<MaterialButton>(R.id.btn_add_page).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.add_page)
                .setItems(
                    arrayOf(
                        getString(R.string.scan_document),
                        getString(R.string.import_image),
                    ),
                ) { _, which ->
                    when (which) {
                        // Camera keeps the exact previous flow.
                        0 -> scannerLauncher.launch(ScannerActivity.intent(this, docId, -1))
                        1 -> importLauncher.launch(arrayOf("image/*"))
                    }
                }
                .show()
        }
        findViewById<MaterialButton>(R.id.btn_ocr).setOnClickListener { ocrAll() }
        findViewById<MaterialButton>(R.id.btn_done).setOnClickListener { finish() }
        findViewById<MaterialButton>(R.id.btn_export).setOnClickListener {
            startActivity(ExportActivity.intent(this, docId))
        }
        findViewById<MaterialButton>(R.id.btn_share_pdf).setOnClickListener { shareAsPdf() }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    /**
     * Toolbar overflow menu: a single "Annotate" item. It is built in
     * code (no menu XML) because this is the only menu item on this
     * screen; it opens a page picker, since Annotate works on one page
     * at a time.
     */
    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(Menu.NONE, MENU_ANNOTATE_ID, Menu.NONE, R.string.annotate)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == MENU_ANNOTATE_ID) {
            showAnnotatePicker()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    /** Pick which page to annotate, then open the annotation editor. */
    private fun showAnnotatePicker() {
        val d = doc ?: return
        if (d.pages.isEmpty()) {
            Toast.makeText(this, R.string.annotate_no_pages, Toast.LENGTH_SHORT).show()
            return
        }
        val labels = d.pages.indices.map { getString(R.string.page_number, it + 1) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.annotate_pick_page)
            .setItems(labels) { _, which -> openAnnotate(which) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun openAnnotate(index: Int) {
        val page = doc?.pages?.getOrNull(index) ?: return
        val path = DocumentStore.pageFile(this@ReviewActivity, docId, page.fileName).absolutePath
        annotateLauncher.launch(AnnotateActivity.intent(this@ReviewActivity, path, docId, index))
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private data class PageItem(val page: Page, val thumbFile: File)

    private fun reload() {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val d = DocumentStore.loadDocument(this@ReviewActivity, docId) ?: return@withContext null
                val items = d.pages.map { page ->
                    PageItem(page, DocumentStore.pageFile(this@ReviewActivity, docId, page.fileName))
                }
                d to items
            }
            if (loaded == null) {
                Toast.makeText(this@ReviewActivity, R.string.error_doc_missing, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            doc = loaded.first
            val (d, items) = loaded
            title = d.name
            // Fix-all: the toolbar already shows the document name, so
            // this title shows only the page count — the name appeared
            // twice on the screen.
            titleView.text = resources.getQuantityString(
                R.plurals.docs_info_pages_count, d.pages.size, d.pages.size,
            )
            adapter.submitList(items)
            if (items.isEmpty()) {
                EmptyState.show(
                    emptyState,
                    getString(R.string.empty_pages_title),
                    getString(R.string.empty_pages_message),
                )
            } else {
                EmptyState.hide(emptyState)
            }
        }
    }

    private fun movePage(from: Int, to: Int) {
        val d = doc ?: return
        if (from !in d.pages.indices || to !in d.pages.indices) return
        lifecycleScope.launch {
            withContext(Dispatchers.IO) { DocumentStore.movePage(this@ReviewActivity, d, from, to) }
            reload()
        }
    }

    /**
     * Drag-and-drop reorder for the Review grid. The user long-presses a
     * page thumbnail (or the drag handle on it) and drags it to its new
     * position; the up/down arrows stay as the tap alternative (and the
     * TalkBack-accessible one — a long-press drag has no keyboard /
     * screen-reader equivalent).
     *
     * During a drag the adapter swaps items in its single list
     * (PageAdapter.moveItem); nothing is persisted until the drop, when
     * [onDrop] runs one DocumentStore.movePage(from, to) — the same
     * removeAt + add + manifest write the arrows use. A sequence of
     * one-step drag moves and a single removeAt(from) + add(to) give
     * the same final order, so the persisted manifest order always
     * matches what the grid showed at drop time. The drop then reloads
     * from the manifest, so the grid, the in-memory document and every
     * later export all agree on the new order.
     *
     * Positions are resolved by page identity, not by
     * bindingAdapterPosition: that value still holds the pre-move
     * position until RecyclerView runs its next layout after a
     * notifyItemMoved, so a move computed from it can swap the wrong
     * pair (and a repeated onMove for one crossing can undo the drag).
     * [dragItem] is the page picked up at drag start; each onMove finds
     * its current index and the target holder's page's current index in
     * the adapter's list, so the swap is always computed from the
     * list's true state.
     */
    private class PageDragCallback(
        private val adapter: PageAdapter,
        private val onDrop: (Int, Int) -> Unit,
    ) : ItemTouchHelper.Callback() {

        /** Adapter position where the current drag started, or -1. */
        private var dragFrom = -1

        /** Adapter position the dragged page currently sits at, or -1. */
        private var dragTo = -1

        /** The page picked up when the drag started. onMove locates it
         *  in the adapter's list by identity (see PageAdapter.indexOf)
         *  instead of trusting bindingAdapterPosition, which still holds
         *  the pre-move value until RecyclerView runs its next layout
         *  after a notifyItemMoved. */
        private var dragItem: PageItem? = null

        override fun getMovementFlags(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
        ): Int {
            // 2-column grid: a page can move up/down within its column
            // and left/right across columns. There is no swipe action.
            val dragFlags = ItemTouchHelper.UP or ItemTouchHelper.DOWN or
                ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT
            return makeMovementFlags(dragFlags, 0)
        }

        // Drags start only from a long-press on the thumbnail / drag
        // handle (PageAdapter wires that to ItemTouchHelper.startDrag),
        // never from a long-press anywhere on the item: a long-press on
        // an action button must not start an accidental drag.
        override fun isLongPressDragEnabled(): Boolean = false

        override fun isItemViewSwipeEnabled(): Boolean = false

        // No swipe action exists (swipe flags are 0); this only satisfies
        // the abstract member of ItemTouchHelper.Callback.
        override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {
            // No-op: swiping is disabled.
        }

        override fun onMove(
            recyclerView: RecyclerView,
            viewHolder: RecyclerView.ViewHolder,
            target: RecyclerView.ViewHolder,
        ): Boolean {
            // Positions from the list's true state, by page identity —
            // never from bindingAdapterPosition, which lags the last
            // notifyItemMoved until the next layout.
            val dragged = dragItem ?: return false
            val from = adapter.indexOf(dragged)
            val targetItem = (target as? PageAdapter.Holder)?.boundItem ?: return false
            val to = adapter.indexOf(targetItem)
            if (from < 0 || to < 0 || from == to) return false
            if (!adapter.moveItem(from, to)) return false
            dragTo = to
            return true
        }

        override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
            super.onSelectedChanged(viewHolder, actionState)
            if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                dragFrom = viewHolder.bindingAdapterPosition
                dragTo = dragFrom
                dragItem = if (dragFrom in 0 until adapter.itemCount) adapter.getItem(dragFrom) else null
                // Dim the dragged card slightly so it reads as "picked up".
                viewHolder.itemView.alpha = DRAG_ALPHA
            }
        }

        override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
            super.clearView(recyclerView, viewHolder)
            viewHolder.itemView.alpha = 1f
            val from = dragFrom
            val to = dragTo
            dragFrom = -1
            dragTo = -1
            dragItem = null
            // Rebind now, synchronously: a move never rebinds the moved
            // holder, so its "Page N" label still shows its old position.
            // Rebinding at drop makes every label match its slot at once,
            // instead of waiting for the drop's reload one IO round-trip
            // later.
            adapter.notifyDataSetChanged()
            if (from >= 0 && to >= 0 && from != to) onDrop(from, to)
        }

        companion object {
            private const val DRAG_ALPHA = 0.7f
        }
    }

    private fun confirmDelete(index: Int) {
        val d = doc ?: return
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_page_title)
            .setMessage(getString(R.string.delete_page_message, index + 1))
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) { DocumentStore.deletePage(this@ReviewActivity, d, index) }
                    reload()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun shareAsPdf() {
        val d = doc ?: return
        if (d.pages.isEmpty()) {
            Toast.makeText(this, R.string.share_pdf_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val progress = ProgressDialog.show(
            this, getString(R.string.share), getString(R.string.pdf_creating),
        )
        lifecycleScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val out = DocumentStore.uniqueExportFile(this@ReviewActivity, d.name, "pdf")
                    val pages = d.pages.map { DocumentStore.pageFile(this@ReviewActivity, docId, it.fileName) }
                    PdfTools.imagesToPdf(
                        this@ReviewActivity, pages, out,
                        PdfOptions(
                            pageSize = Settings.pdfPageSize(this@ReviewActivity),
                            landscape = Settings.pdfLandscape(this@ReviewActivity),
                            marginPt = Settings.pdfMarginPt(this@ReviewActivity),
                            jpegQuality = Settings.jpegQuality(this@ReviewActivity),
                        ),
                    )
                    out
                }
                progress.dismiss()
                ShareHelper.shareFile(this@ReviewActivity, file, "application/pdf", d.name)
            } catch (e: Exception) {
                progress.dismiss()
                Toast.makeText(
                    this@ReviewActivity,
                    getString(R.string.error_pdf_failed, e.message ?: ""),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun ocrAll() {
        val d = doc ?: return
        if (d.pages.isEmpty()) {
            Toast.makeText(this, R.string.ocr_no_pages, Toast.LENGTH_SHORT).show()
            return
        }
        val padLarge = resources.getDimensionPixelSize(R.dimen.dialog_padding_large)
        val padMedium = resources.getDimensionPixelSize(R.dimen.dialog_padding_medium)
        val padSmall = resources.getDimensionPixelSize(R.dimen.dialog_padding_small)
        val progressBar = ProgressBar(this).apply { isIndeterminate = true }
        val messageView = TextView(this).apply {
            text = getString(R.string.ocr_starting)
            setPadding(padLarge, padSmall, padLarge, 0)
        }
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(progressBar)
            addView(messageView)
            setPadding(padLarge, padMedium, padLarge, padSmall)
        }
        val progressDialog = AlertDialog.Builder(this)
            .setTitle(R.string.ocr_title)
            .setView(container)
            .setCancelable(true)
            .setOnCancelListener { ocrJob?.cancel() }
            .setNegativeButton(R.string.cancel) { _, _ -> ocrJob?.cancel() }
            .create()
        progressDialog.show()

        ocrJob = lifecycleScope.launch {
            val fullText = StringBuilder()
            try {
                d.pages.forEachIndexed { index, page ->
                    withContext(Dispatchers.Main) {
                        messageView.text = getString(R.string.ocr_page_progress, index + 1, d.pages.size)
                    }
                    val path = DocumentStore.pageFile(this@ReviewActivity, docId, page.fileName).absolutePath
                    val bmp = withContext(Dispatchers.IO) {
                        Bitmaps.loadForEdit(this@ReviewActivity, path, 2000)
                    }
                    if (bmp != null) {
                        // Fix-all B-M1: OCR ran on the main thread and
                        // froze the UI for whole documents — run it on IO.
                        val text = withContext(Dispatchers.IO) {
                            OcrHelper.ocrBitmap(this@ReviewActivity, bmp) { pct ->
                                if (pct >= 0) {
                                    runOnUiThread {
                                        messageView.text = getString(R.string.ocr_downloading, pct)
                                    }
                                }
                            }
                        }
                        if (text.isNotBlank()) {
                            if (fullText.isNotEmpty()) fullText.append("\n\n")
                            fullText.append(text.trim())
                        }
                        bmp.recycle()
                    }
                }
                progressDialog.dismiss()
                showOcrResult(fullText.toString())
            } catch (e: CancellationException) {
                // User tapped Cancel: the language data is bundled in
                // the app, so there is no download to wait on — this must
                // stay silent, with no error toast for a deliberate cancel. The
                // native OCR call itself has no cancel hook; its result is
                // simply discarded once the coroutine is cancelled.
                if (progressDialog.isShowing) progressDialog.dismiss()
                throw e
            } catch (e: Exception) {
                progressDialog.dismiss()
                Toast.makeText(
                    this@ReviewActivity,
                    getString(R.string.error_ocr_failed, e.message ?: ""),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun showOcrResult(text: String) {
        val padLarge = resources.getDimensionPixelSize(R.dimen.dialog_padding_large)
        val padSmall = resources.getDimensionPixelSize(R.dimen.dialog_padding_small)
        val textView = TextView(this).apply {
            setText(if (text.isBlank()) getString(R.string.ocr_no_text) else text)
            setPadding(padLarge, padSmall, padLarge, padSmall)
            setTextSize(TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.text_size_ocr_result))
            // Selectable so the user can copy part of the text by
            // long-press; whole-text Copy already exists as a button.
            setTextIsSelectable(true)
        }
        val scroll = android.widget.ScrollView(this).apply { addView(textView) }
        // Share + Save sit in their own row under the text (U-15): an
        // AlertDialog only has three button slots, and Copy / Close already
        // take two. They are only shown when there is text to share/save.
        val content = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            // The text area takes the remaining dialog height and scrolls;
            // without the weight a long OCR result would push the dialog
            // (and the Share/Save row) off the bottom of the screen.
            addView(
                scroll,
                android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    0,
                    1f,
                ),
            )
            if (text.isNotBlank()) {
                val row = android.widget.LinearLayout(this@ReviewActivity).apply {
                    orientation = android.widget.LinearLayout.HORIZONTAL
                    setPadding(padLarge, padSmall, padLarge, padSmall)
                }
                val shareButton = MaterialButton(this@ReviewActivity).apply {
                    setText(R.string.share)
                    setOnClickListener { shareOcrText(text) }
                }
                val saveButton = MaterialButton(this@ReviewActivity).apply {
                    setText(R.string.ocr_save_file)
                    setOnClickListener { saveOcrText(text) }
                }
                val rowParams = android.widget.LinearLayout.LayoutParams(
                    0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                )
                row.addView(shareButton, rowParams)
                row.addView(saveButton, rowParams)
                addView(row)
            }
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.ocr_title)
            .setView(content)
            .setPositiveButton(R.string.copy) { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("DocScan OCR", text))
                Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    /** Share the recognised text as a .txt file via the system sheet. */
    private fun shareOcrText(text: String) {
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                val tmp = File(cacheDir, "ocr_${System.currentTimeMillis()}.txt")
                tmp.writeText(text)
                tmp
            }
            ShareHelper.shareFile(this@ReviewActivity, file, "text/plain", doc?.name ?: "DocScan OCR")
        }
    }

    /** Save the recognised text as a .txt file in exports (internal). */
    private fun saveOcrText(text: String) {
        lifecycleScope.launch {
            val file = try {
                withContext(Dispatchers.IO) {
                    val out = DocumentStore.uniqueExportFile(
                        this@ReviewActivity,
                        "${doc?.name ?: "DocScan"}_ocr",
                        "txt",
                    )
                    out.writeText(text)
                    out
                }
            } catch (e: Exception) {
                Toast.makeText(
                    this@ReviewActivity,
                    getString(R.string.error_save_failed, e.message ?: ""),
                    Toast.LENGTH_LONG,
                ).show()
                return@launch
            }
            Toast.makeText(
                this@ReviewActivity,
                getString(R.string.ocr_saved, file.name),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    /**
     * Plain RecyclerView.Adapter (NOT a ListAdapter) backed by a single
     * mutable list. That is deliberate: drag-and-drop reorder needs
     * exactly one data source that getItem, getItemCount and the drag
     * callbacks all read.
     *
     * The previous design was a ListAdapter whose differ held the old
     * list while drag moves swapped a separate dragItems copy and called
     * notifyItemMoved: getItem read the copy, getItemCount and
     * RecyclerView's animation bookkeeping read the differ's list. The
     * two lists agreed on size but disagreed on order, so during a move
     * RecyclerView's pre/post-layout passes saw different items at the
     * same position — it bound an extra ViewHolder for the same page
     * (the ghost third card) and the position-based labels came from
     * different orders (overlapping / jumbled labels). And submitList
     * cleared the drag copy synchronously while the differ applied the
     * new list asynchronously, so any rebind in that window read the
     * OLD order and the grid visually snapped back — the order
     * "reverted". With one list there is nothing to diverge: a drag
     * swaps items here, the drop persists the same order through
     * DocumentStore.movePage, and the reload re-reads it from the
     * manifest.
     */
    private class PageAdapter(
        private val onEdit: (Int) -> Unit,
        private val onRetake: (Int) -> Unit,
        private val onDelete: (Int) -> Unit,
        private val onMove: (Int, Int) -> Unit,
        private val onStartDrag: (Holder) -> Unit,
    ) : RecyclerView.Adapter<PageAdapter.Holder>() {

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.page_thumb)
            val dragHandle: ImageView = view.findViewById(R.id.drag_handle)
            val label: TextView = view.findViewById(R.id.page_label)
            val btnUp: ImageButton = view.findViewById(R.id.btn_up)
            val btnDown: ImageButton = view.findViewById(R.id.btn_down)
            val btnRetake: ImageButton = view.findViewById(R.id.btn_retake)
            val btnDelete: ImageButton = view.findViewById(R.id.btn_delete)
            /** The page this holder currently displays. The drag
             *  callback uses it (not the holder's adapter position,
             *  which lags a notifyItemMoved until the next layout) to
             *  find the page's true index in [items]. */
            var boundItem: PageItem? = null
        }

        /** The single source of truth for the grid: getItem,
         *  getItemCount and every drag callback read this list and
         *  nothing else. */
        private val items = mutableListOf<PageItem>()

        /** Replace the grid contents (reload after any mutation).
         *  Applied synchronously — there is no async differ, so a
         *  rebind can never read a stale order. */
        fun submitList(list: List<PageItem>?) {
            items.clear()
            if (list != null) items.addAll(list)
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = items.size

        fun getItem(position: Int): PageItem = items[position]

        /** Current index of [item] in the grid, by page file (the stable
         *  identity), or -1. Used by the drag callback so a move is
         *  always computed from the list's true state, never from a
         *  possibly stale adapter position. */
        fun indexOf(item: PageItem): Int =
            items.indexOfFirst { it.page.fileName == item.page.fileName }

        /**
         * Move one page during a drag; called once per item the dragged
         * card crosses. Uses the same removeAt + add as
         * DocumentStore.movePage, so the final order after a drag equals
         * one movePage(dragFrom, dragTo) at drop time.
         */
        fun moveItem(from: Int, to: Int): Boolean {
            if (from !in items.indices || to !in items.indices) return false
            val item = items.removeAt(from)
            items.add(to, item)
            notifyItemMoved(from, to)
            return true
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_page, parent, false)
            return Holder(view)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = getItem(position)
            holder.boundItem = item
            val thumbFile = item.thumbFile
            if (thumbFile.exists()) {
                holder.thumb.load(thumbFile) {
                    // Same path, new content (e.g. a replaced page) must not
                    // reuse the old cached bitmap.
                    memoryCacheKey(thumbFile.absolutePath + "|" + thumbFile.lastModified())
                }
            } else {
                holder.thumb.setImageDrawable(null)
            }
            holder.label.text = holder.itemView.context.getString(R.string.page_number, position + 1)
            // Click listeners read the holder's CURRENT adapter position
            // at click time, never the bind-time position: a holder can
            // be moved by a drag after it was bound, and the bind-time
            // position would then point at the wrong page.
            holder.itemView.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onEdit(pos)
            }
            // A tap on the thumbnail (or the drag handle on it) opens
            // the full-screen preview, exactly like a tap on the label:
            // both views are long-clickable (drag), and a long-clickable
            // view consumes the touch, so the tap never reaches the
            // itemView click listener above — which is why only the
            // label used to open the preview. The long-press still
            // starts a drag and suppresses the click (a long-click
            // returning true consumes the gesture), so the two gestures
            // do not interfere.
            val openPreview = View.OnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onEdit(pos)
            }
            holder.thumb.setOnClickListener(openPreview)
            holder.dragHandle.setOnClickListener(openPreview)
            // Long-press the thumbnail (or the drag handle sitting on
            // it) to pick the page up and drag it to a new position.
            // A tap opens the full-screen preview; the handle is a small
            // overlay on the thumbnail, so it gets the same listener —
            // without it a long-press landing exactly on the handle
            // would do nothing. No long-press is wired on the item or
            // the buttons, so nothing else can start an accidental drag.
            val startDrag = View.OnLongClickListener { onStartDrag(holder); true }
            holder.thumb.setOnLongClickListener(startDrag)
            holder.dragHandle.setOnLongClickListener(startDrag)
            holder.btnUp.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onMove(pos, pos - 1)
            }
            holder.btnDown.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onMove(pos, pos + 1)
            }
            holder.btnRetake.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onRetake(pos)
            }
            holder.btnDelete.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onDelete(pos)
            }
            holder.btnUp.isEnabled = position > 0
            holder.btnDown.isEnabled = position < itemCount - 1
            // Fix-all B-M8: a disabled arrow at full alpha reads as
            // tappable — dim it to the Material disabled opacity.
            holder.btnUp.alpha = if (position > 0) 1f else 0.38f
            holder.btnDown.alpha = if (position < itemCount - 1) 1f else 0.38f
            // Feedback 2026-12-07: the four icons rendered dull grey
            // and untinted on the run #86 APK even though the layout
            // carries app:tint — set the olive tint in code too (a
            // direct ImageViewCompat call cannot be dropped by
            // inflation), so the arrows / retake / delete always read
            // as theme olive. Disabled arrows stay dimmed at 0.38
            // alpha above.
            val iconTint = ColorStateList.valueOf(
                ContextCompat.getColor(holder.itemView.context, R.color.primary),
            )
            ImageViewCompat.setImageTintList(holder.btnUp, iconTint)
            ImageViewCompat.setImageTintList(holder.btnDown, iconTint)
            ImageViewCompat.setImageTintList(holder.btnRetake, iconTint)
            ImageViewCompat.setImageTintList(holder.btnDelete, iconTint)
        }

    }
}
