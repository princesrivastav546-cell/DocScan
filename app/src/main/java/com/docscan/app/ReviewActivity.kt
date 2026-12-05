package com.docscan.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.TypedValue
import android.view.LayoutInflater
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
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Multi-page review: thumbnails of every page, add / retake / reorder /
 * delete pages, and OCR the whole document into copyable text.
 */
class ReviewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_DOC_ID = "doc_id"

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

    private var lastEditIndex = -1

    override fun onCreate(savedInstanceState: Bundle?) {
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
                lastEditIndex = index
                val page = doc?.pages?.getOrNull(index) ?: return@PageAdapter
                val path = DocumentStore.pageFile(this@ReviewActivity, docId, page.fileName).absolutePath
                cropLauncher.launch(CropActivity.intent(this@ReviewActivity, path, docId, index))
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
            scannerLauncher.launch(ScannerActivity.intent(this, docId, -1))
        }
        findViewById<MaterialButton>(R.id.btn_ocr).setOnClickListener { ocrAll() }
        findViewById<MaterialButton>(R.id.btn_done).setOnClickListener { finish() }
        findViewById<MaterialButton>(R.id.btn_export_pdf).setOnClickListener {
            startActivity(PdfExportActivity.intent(this, docId))
        }
        findViewById<MaterialButton>(R.id.btn_share_pdf).setOnClickListener { shareAsPdf() }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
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
            titleView.text = getString(R.string.review_title, d.name, d.pages.size)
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
     * During a drag the adapter swaps items in its own in-drag copy
     * (PageAdapter.moveItem); nothing is persisted until the drop, when
     * [onDrop] runs one DocumentStore.movePage(from, to) — the same
     * removeAt + add + manifest write the arrows use. A sequence of
     * one-step drag moves and a single removeAt(from) + add(to) give
     * the same final order, so the persisted manifest order always
     * matches what the grid showed at drop time. The drop then reloads
     * from the manifest, so the grid, the in-memory document and every
     * later export all agree on the new order.
     */
    private class PageDragCallback(
        private val adapter: PageAdapter,
        private val onDrop: (Int, Int) -> Unit,
    ) : ItemTouchHelper.Callback() {

        /** Adapter position where the current drag started, or -1. */
        private var dragFrom = -1

        /** Adapter position the dragged page currently sits at, or -1. */
        private var dragTo = -1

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
            val from = viewHolder.bindingAdapterPosition
            val to = target.bindingAdapterPosition
            if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
            if (!adapter.moveItem(from, to)) return false
            dragTo = to
            return true
        }

        override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
            super.onSelectedChanged(viewHolder, actionState)
            if (actionState == ItemTouchHelper.ACTION_STATE_DRAG && viewHolder != null) {
                dragFrom = viewHolder.bindingAdapterPosition
                dragTo = dragFrom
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
                        val text = OcrHelper.ocrBitmap(this@ReviewActivity, bmp) { pct ->
                            if (pct >= 0) {
                                runOnUiThread {
                                    messageView.text = getString(R.string.ocr_downloading, pct)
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
                // User tapped Cancel: the first-use tessdata download can
                // take a while on a slow connection, so this must stay
                // silent — no error toast for a deliberate cancel. The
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
                val shareButton = android.widget.Button(this@ReviewActivity).apply {
                    setText(R.string.share)
                    setOnClickListener { shareOcrText(text) }
                }
                val saveButton = android.widget.Button(this@ReviewActivity).apply {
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

    private class PageAdapter(
        private val onEdit: (Int) -> Unit,
        private val onRetake: (Int) -> Unit,
        private val onDelete: (Int) -> Unit,
        private val onMove: (Int, Int) -> Unit,
        private val onStartDrag: (Holder) -> Unit,
    ) : ListAdapter<PageItem, PageAdapter.Holder>(DIFF) {

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.page_thumb)
            val dragHandle: ImageView = view.findViewById(R.id.drag_handle)
            val label: TextView = view.findViewById(R.id.page_label)
            val btnUp: ImageButton = view.findViewById(R.id.btn_up)
            val btnDown: ImageButton = view.findViewById(R.id.btn_down)
            val btnRetake: ImageButton = view.findViewById(R.id.btn_retake)
            val btnDelete: ImageButton = view.findViewById(R.id.btn_delete)
        }

        /**
         * In-drag working copy of the list. ListAdapter's differ must
         * not be touched mid-drag — a submitList + DiffUtil pass would
         * fight ItemTouchHelper's own drag animation — so drag moves
         * swap items here and are persisted once, on drop, through
         * DocumentStore.movePage. The next submitList (any reload)
         * clears it; until then it always mirrors the manifest order,
         * so getItem stays consistent with the document.
         */
        private var dragItems: MutableList<PageItem>? = null

        override fun submitList(list: List<PageItem>?) {
            dragItems = null
            super.submitList(list)
        }

        override fun getItem(position: Int): PageItem =
            dragItems?.getOrNull(position) ?: super.getItem(position)

        /**
         * Move one page during a drag; called once per item the dragged
         * card crosses. Uses the same removeAt + add as
         * DocumentStore.movePage, so the final order after a drag equals
         * one movePage(dragFrom, dragTo) at drop time.
         */
        fun moveItem(from: Int, to: Int): Boolean {
            val list = dragItems ?: currentList.toMutableList().also { dragItems = it }
            if (from !in list.indices || to !in list.indices) return false
            val item = list.removeAt(from)
            list.add(to, item)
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
            holder.itemView.setOnClickListener { onEdit(position) }
            // Long-press the thumbnail (or the drag handle sitting on
            // it) to pick the page up and drag it to a new position.
            // A tap still opens the crop editor; the handle is a small
            // overlay on the thumbnail, so it gets the same listener —
            // without it a long-press landing exactly on the handle
            // would do nothing. No long-press is wired on the item or
            // the buttons, so nothing else can start an accidental drag.
            val startDrag = View.OnLongClickListener { onStartDrag(holder); true }
            holder.thumb.setOnLongClickListener(startDrag)
            holder.dragHandle.setOnLongClickListener(startDrag)
            holder.btnUp.setOnClickListener { onMove(position, position - 1) }
            holder.btnDown.setOnClickListener { onMove(position, position + 1) }
            holder.btnRetake.setOnClickListener { onRetake(position) }
            holder.btnDelete.setOnClickListener { onDelete(position) }
            holder.btnUp.isEnabled = position > 0
            holder.btnDown.isEnabled = position < itemCount - 1
        }

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<PageItem>() {
                override fun areItemsTheSame(oldItem: PageItem, newItem: PageItem): Boolean =
                    oldItem.page.fileName == newItem.page.fileName

                override fun areContentsTheSame(oldItem: PageItem, newItem: PageItem): Boolean {
                    if (oldItem.page != newItem.page) return false
                    return oldItem.thumbFile.absolutePath == newItem.thumbFile.absolutePath &&
                        oldItem.thumbFile.lastModified() == newItem.thumbFile.lastModified()
                }
            }
        }
    }
}
