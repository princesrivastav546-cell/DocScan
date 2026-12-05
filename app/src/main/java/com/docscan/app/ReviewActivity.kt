package com.docscan.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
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
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    private lateinit var emptyView: TextView
    private lateinit var titleView: TextView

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
        emptyView = findViewById(R.id.empty_pages)
        titleView = findViewById(R.id.doc_title)
        recycler.layoutManager = GridLayoutManager(this, 3)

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

    private data class PageItem(val page: Page, val thumb: Bitmap?)

    private fun reload() {
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val d = DocumentStore.loadDocument(this@ReviewActivity, docId) ?: return@withContext null
                val items = d.pages.map { page ->
                    PageItem(page, Bitmaps.decodeThumbnail(DocumentStore.pageFile(this@ReviewActivity, docId, page.fileName)))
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
            emptyView.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            recycler.adapter = PageAdapter(items,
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
            )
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
            Toast.makeText(this, R.string.ocr_no_pages, Toast.LENGTH_SHORT).show()
            return
        }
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
                ShareHelper.shareFile(this@ReviewActivity, file, "application/pdf", d.name)
            } catch (e: Exception) {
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
        val progressBar = ProgressBar(this).apply { isIndeterminate = true }
        val messageView = TextView(this).apply {
            text = getString(R.string.ocr_starting)
            setPadding(48, 16, 48, 0)
        }
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(progressBar)
            addView(messageView)
            setPadding(48, 32, 48, 16)
        }
        val progressDialog = AlertDialog.Builder(this)
            .setTitle(R.string.ocr_title)
            .setView(container)
            .setCancelable(false)
            .create()
        progressDialog.show()

        lifecycleScope.launch {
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
        val textView = TextView(this).apply {
            setText(if (text.isBlank()) getString(R.string.ocr_no_text) else text)
            setPadding(48, 16, 48, 16)
            textSize = 15f
        }
        val scroll = android.widget.ScrollView(this).apply { addView(textView) }
        AlertDialog.Builder(this)
            .setTitle(R.string.ocr_title)
            .setView(scroll)
            .setPositiveButton(R.string.copy) { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("DocScan OCR", text))
                Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private class PageAdapter(
        private val items: List<PageItem>,
        private val onEdit: (Int) -> Unit,
        private val onRetake: (Int) -> Unit,
        private val onDelete: (Int) -> Unit,
        private val onMove: (Int, Int) -> Unit,
    ) : RecyclerView.Adapter<PageAdapter.Holder>() {

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.page_thumb)
            val label: TextView = view.findViewById(R.id.page_label)
            val btnUp: ImageButton = view.findViewById(R.id.btn_up)
            val btnDown: ImageButton = view.findViewById(R.id.btn_down)
            val btnRetake: ImageButton = view.findViewById(R.id.btn_retake)
            val btnDelete: ImageButton = view.findViewById(R.id.btn_delete)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_page, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.thumb.setImageBitmap(item.thumb)
            holder.label.text = holder.itemView.context.getString(R.string.page_number, position + 1)
            holder.itemView.setOnClickListener { onEdit(position) }
            holder.btnUp.setOnClickListener { onMove(position, position - 1) }
            holder.btnDown.setOnClickListener { onMove(position, position + 1) }
            holder.btnRetake.setOnClickListener { onRetake(position) }
            holder.btnDelete.setOnClickListener { onDelete(position) }
            holder.btnUp.isEnabled = position > 0
            holder.btnDown.isEnabled = position < items.size - 1
        }
    }
}
