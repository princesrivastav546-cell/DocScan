package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * PDF tools: merge, split, rotate & reorder, compress, watermark.
 * Files are picked with the system file picker (SAF) and copied to the
 * app cache first, because pdfbox needs real files.
 */
class PdfToolsActivity : AppCompatActivity() {

    companion object {
        fun intent(activity: Activity): Intent = Intent(activity, PdfToolsActivity::class.java)
    }

    private val mergeFiles = mutableListOf<File>()
    private var splitFile: File? = null
    private var reorderFile: File? = null
    private var compressFile: File? = null
    private var watermarkFile: File? = null
    private val reorderPages = mutableListOf<ReorderItem>()
    private var reorderAdapter: ReorderAdapter? = null
    private var busy = false
    private var progressDialog: AlertDialog? = null

    private data class ReorderItem(val originalIndex: Int, var rotation: Int)

    private val pickMergeLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) { uris.mapNotNull { copyUriToCache(it, "merge") } }
            if (files.isEmpty()) {
                Toast.makeText(this@PdfToolsActivity, R.string.no_pdf_picked, Toast.LENGTH_SHORT).show()
                return@launch
            }
            mergeFiles.clear()
            mergeFiles.addAll(files)
            findViewById<TextView>(R.id.tv_merge_info).text =
                getString(R.string.picked_pdfs, files.size)
        }
    }

    private val pickSplitLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) { copyUriToCache(uri, "split") }
            if (file == null) return@launch
            splitFile = file
            val pages = withContext(Dispatchers.IO) { PdfTools.pdfPageCount(this@PdfToolsActivity, file) }
            findViewById<TextView>(R.id.tv_split_info).text =
                getString(R.string.picked_pdf, file.name, pages)
        }
    }

    private val pickReorderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) { copyUriToCache(uri, "reorder") }
            if (file == null) return@launch
            reorderFile = file
            val pages = withContext(Dispatchers.IO) { PdfTools.pdfPageCount(this@PdfToolsActivity, file) }
            if (pages <= 0) {
                Toast.makeText(this@PdfToolsActivity, R.string.error_pdf_unreadable, Toast.LENGTH_LONG).show()
                return@launch
            }
            reorderPages.clear()
            repeat(pages) { reorderPages.add(ReorderItem(it, 0)) }
            findViewById<TextView>(R.id.tv_reorder_info).text =
                getString(R.string.picked_pdf, file.name, pages)
            // One adapter for the life of this pick: moves/rotations notify
            // in place (U-29) instead of rebuilding the adapter per tap.
            reorderAdapter = ReorderAdapter(reorderPages) { busy }
            findViewById<RecyclerView>(R.id.reorder_list).adapter = reorderAdapter
        }
    }

    private val pickCompressLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) { copyUriToCache(uri, "compress") }
            if (file == null) return@launch
            compressFile = file
            val pages = withContext(Dispatchers.IO) { PdfTools.pdfPageCount(this@PdfToolsActivity, file) }
            findViewById<TextView>(R.id.tv_compress_info).text =
                getString(R.string.picked_pdf, file.name, pages) +
                    " · " + FormatUtils.formatSize(file.length())
        }
    }

    private val pickWatermarkLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) { copyUriToCache(uri, "watermark") }
            if (file == null) return@launch
            watermarkFile = file
            val pages = withContext(Dispatchers.IO) { PdfTools.pdfPageCount(this@PdfToolsActivity, file) }
            findViewById<TextView>(R.id.tv_watermark_info).text =
                getString(R.string.picked_pdf, file.name, pages)
        }
    }

    private fun copyUriToCache(uri: Uri, prefix: String): File? {
        return try {
            val out = File(cacheDir, "${prefix}_${System.currentTimeMillis()}_${(0..9999).random()}.pdf")
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(out).use { output -> input.copyTo(output) }
            }
            if (out.exists() && out.length() > 0) out else null
        } catch (e: Exception) {
            null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pdf_tools)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.pdf_tools_title)

        findViewById<RecyclerView>(R.id.reorder_list).layoutManager = LinearLayoutManager(this)

        val tvCompressQuality = findViewById<TextView>(R.id.tv_compress_quality)
        val seekQuality = findViewById<SeekBar>(R.id.seek_compress_quality)
        fun showCompressQuality() {
            tvCompressQuality.text =
                getString(R.string.compress_quality) + ": ${seekQuality.progress + 10}"
        }
        showCompressQuality()
        seekQuality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) = showCompressQuality()
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        findViewById<MaterialButton>(R.id.btn_pick_merge).setOnClickListener {
            pickMergeLauncher.launch(arrayOf("application/pdf"))
        }
        findViewById<MaterialButton>(R.id.btn_merge_run).setOnClickListener { runMerge() }
        findViewById<MaterialButton>(R.id.btn_pick_split).setOnClickListener {
            pickSplitLauncher.launch(arrayOf("application/pdf"))
        }
        findViewById<MaterialButton>(R.id.btn_split_run).setOnClickListener { runSplit() }
        findViewById<MaterialButton>(R.id.btn_pick_reorder).setOnClickListener {
            pickReorderLauncher.launch(arrayOf("application/pdf"))
        }
        findViewById<MaterialButton>(R.id.btn_reorder_run).setOnClickListener { runReorder() }
        findViewById<MaterialButton>(R.id.btn_pick_compress).setOnClickListener {
            pickCompressLauncher.launch(arrayOf("application/pdf"))
        }
        findViewById<MaterialButton>(R.id.btn_compress_run).setOnClickListener {
            runCompress(seekQuality.progress + 10)
        }
        findViewById<MaterialButton>(R.id.btn_pick_watermark).setOnClickListener {
            pickWatermarkLauncher.launch(arrayOf("application/pdf"))
        }
        findViewById<MaterialButton>(R.id.btn_watermark_run).setOnClickListener { runWatermark() }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    /**
     * U-27: show the shared progress dialog and disable every pick/run
     * button while an operation is running, so a long merge/compress never
     * looks frozen and cannot be started twice. The pdfbox operations
     * themselves offer no cancellation hook, so there is no Cancel button —
     * progress + disabled buttons is the honest minimum here.
     */
    private fun setBusy(running: Boolean, message: String? = null) {
        busy = running
        listOf(
            R.id.btn_pick_merge, R.id.btn_merge_run,
            R.id.btn_pick_split, R.id.btn_split_run,
            R.id.btn_pick_reorder, R.id.btn_reorder_run,
            R.id.btn_pick_compress, R.id.btn_compress_run,
            R.id.btn_pick_watermark, R.id.btn_watermark_run,
        ).forEach { id -> findViewById<MaterialButton>(id).isEnabled = !running }
        if (running) {
            progressDialog = ProgressDialog.show(
                this,
                getString(R.string.pdf_tools_title),
                message ?: getString(R.string.pdf_creating),
            )
        } else {
            progressDialog?.dismiss()
            progressDialog = null
        }
    }

    private fun runMerge() {
        if (mergeFiles.size < 2) {
            Toast.makeText(this, R.string.no_pdf_picked, Toast.LENGTH_SHORT).show()
            return
        }
        if (busy) return
        setBusy(true, getString(R.string.pdf_working_merge))
        lifecycleScope.launch {
            try {
                val out = withContext(Dispatchers.IO) {
                    val file = DocumentStore.uniqueExportFile(this@PdfToolsActivity, "Merged", "pdf")
                    PdfTools.mergePdfs(this@PdfToolsActivity, mergeFiles.toList(), file)
                    file
                }
                showResult(
                    getString(R.string.merged_saved, FormatUtils.formatSize(out.length())),
                    out,
                )
            } catch (e: Exception) {
                showError(e)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun runSplit() {
        val input = splitFile ?: run {
            Toast.makeText(this, R.string.no_pdf_picked, Toast.LENGTH_SHORT).show()
            return
        }
        if (busy) return
        setBusy(true, getString(R.string.pdf_working_split))
        lifecycleScope.launch {
            try {
                val perFile = findViewById<EditText>(R.id.et_pages_per_file).text.toString()
                    .toIntOrNull() ?: 1
                val parts = withContext(Dispatchers.IO) {
                    val dir = File(DocumentStore.exportsDir(this@PdfToolsActivity), "split_${System.currentTimeMillis()}")
                    PdfTools.splitPdf(this@PdfToolsActivity, input, dir, perFile.coerceAtLeast(1))
                }
                showSplitResult(parts)
            } catch (e: Exception) {
                showError(e)
            } finally {
                setBusy(false)
            }
        }
    }

    /**
     * U-26: split parts used to be unreachable — only a toast named the
     * count while the files sat in internal storage. Now every part is
     * listed; tapping one offers Share/Open for that file, and "Save all
     * to Downloads" copies every part to Downloads/DocScan.
     */
    private fun showSplitResult(parts: List<File>) {
        if (parts.isEmpty()) {
            Toast.makeText(this, getString(R.string.split_done, 0), Toast.LENGTH_LONG).show()
            return
        }
        val labels = parts.map {
            getString(R.string.split_part_label, it.name, FormatUtils.formatSize(it.length()))
        }.toTypedArray()
        findViewById<TextView>(R.id.tv_split_info).text =
            getString(R.string.split_done, parts.size)
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.split_result_title, parts.size))
            .setItems(labels) { _, which -> showSplitPart(parts[which]) }
            .setNeutralButton(R.string.save_all_downloads) { _, _ ->
                saveAllSplitToDownloads(parts)
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun showSplitPart(file: File) {
        AlertDialog.Builder(this)
            .setTitle(file.name)
            .setMessage(FormatUtils.formatSize(file.length()))
            .setPositiveButton(R.string.share) { _, _ ->
                ShareHelper.shareFile(this, file, "application/pdf", file.name)
            }
            .setNeutralButton(R.string.open) { _, _ ->
                ShareHelper.openFile(this, file, "application/pdf")
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun saveAllSplitToDownloads(parts: List<File>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Toast.makeText(this, R.string.downloads_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            var saved = 0
            withContext(Dispatchers.IO) {
                parts.forEach { file ->
                    if (ShareHelper.saveToDownloads(
                            this@PdfToolsActivity, file, file.name, "application/pdf",
                        ) != null
                    ) {
                        saved++
                    }
                }
            }
            Toast.makeText(
                this@PdfToolsActivity,
                if (saved == parts.size) getString(R.string.saved_downloads)
                else getString(R.string.error_save_failed, "$saved/${parts.size}"),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun runReorder() {
        val input = reorderFile ?: run {
            Toast.makeText(this, R.string.no_pdf_picked, Toast.LENGTH_SHORT).show()
            return
        }
        if (reorderPages.isEmpty()) return
        if (busy) return
        setBusy(true, getString(R.string.pdf_working_reorder))
        lifecycleScope.launch {
            try {
                val out = withContext(Dispatchers.IO) {
                    val tmp = File(cacheDir, "reordered_${System.currentTimeMillis()}.pdf")
                    try {
                        val order = reorderPages.map { it.originalIndex }
                        PdfTools.reorderPdf(this@PdfToolsActivity, input, order, tmp)
                        val rotations = reorderPages.mapIndexedNotNull { pos, item ->
                            if (item.rotation != 0) pos to item.rotation else null
                        }.toMap()
                        val file = DocumentStore.uniqueExportFile(this@PdfToolsActivity, "Reordered", "pdf")
                        if (rotations.isEmpty()) {
                            tmp.copyTo(file, overwrite = true)
                        } else {
                            PdfTools.rotatePdf(this@PdfToolsActivity, tmp, rotations, file)
                        }
                        file
                    } finally {
                        // Always remove the intermediate file, even on failure.
                        tmp.delete()
                    }
                }
                showResult(
                    getString(R.string.reorder_saved, FormatUtils.formatSize(out.length())),
                    out,
                )
            } catch (e: Exception) {
                showError(e)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun runCompress(quality: Int) {
        val input = compressFile ?: run {
            Toast.makeText(this, R.string.no_pdf_picked, Toast.LENGTH_SHORT).show()
            return
        }
        if (busy) return
        setBusy(true, getString(R.string.pdf_working_compress))
        lifecycleScope.launch {
            try {
                val before = input.length()
                val result = withContext(Dispatchers.IO) {
                    val file = DocumentStore.uniqueExportFile(this@PdfToolsActivity, "Compressed", "pdf")
                    PdfTools.compressPdf(this@PdfToolsActivity, input, file, quality) to file
                }
                val (compressResult, out) = result
                val message = if (compressResult.skippedImages > 0) {
                    getString(
                        R.string.compressed_saved_skipped,
                        FormatUtils.formatSize(before),
                        FormatUtils.formatSize(out.length()),
                        compressResult.skippedImages,
                    )
                } else {
                    getString(
                        R.string.compressed_saved,
                        FormatUtils.formatSize(before),
                        FormatUtils.formatSize(out.length()),
                    )
                }
                findViewById<TextView>(R.id.tv_compress_info).text = message
                showResult(message, out)
            } catch (e: Exception) {
                showError(e)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun runWatermark() {
        val input = watermarkFile ?: run {
            Toast.makeText(this, R.string.no_pdf_picked, Toast.LENGTH_SHORT).show()
            return
        }
        val text = findViewById<EditText>(R.id.et_watermark).text.toString().trim()
        if (text.isEmpty()) {
            Toast.makeText(this, R.string.watermark_hint, Toast.LENGTH_SHORT).show()
            return
        }
        if (!PdfTools.isWinAnsiText(text)) {
            Toast.makeText(this, R.string.error_watermark_language, Toast.LENGTH_LONG).show()
            return
        }
        if (busy) return
        setBusy(true, getString(R.string.pdf_working_watermark))
        lifecycleScope.launch {
            try {
                val out = withContext(Dispatchers.IO) {
                    val file = DocumentStore.uniqueExportFile(this@PdfToolsActivity, "Watermarked", "pdf")
                    PdfTools.watermarkPdf(this@PdfToolsActivity, input, file, text)
                    file
                }
                showResult(
                    getString(R.string.watermark_saved, FormatUtils.formatSize(out.length())),
                    out,
                )
            } catch (e: Exception) {
                showError(e)
            } finally {
                setBusy(false)
            }
        }
    }

    private fun showResult(message: String, file: File) {
        AlertDialog.Builder(this)
            .setTitle(R.string.done)
            .setMessage(message)
            .setPositiveButton(R.string.share) { _, _ ->
                ShareHelper.shareFile(this, file, "application/pdf", file.name)
            }
            .setNeutralButton(R.string.open) { _, _ ->
                ShareHelper.openFile(this, file, "application/pdf")
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun showError(e: Exception) {
        Toast.makeText(
            this,
            getString(R.string.error_pdf_failed, e.message ?: ""),
            Toast.LENGTH_LONG,
        ).show()
    }

    /**
     * U-29: moves and rotations notify in place — notifyItemMoved /
     * notifyItemChanged — so the list keeps its scroll position and the
     * adapter is never rebuilt per tap. Taps are ignored while a PDF
     * operation is running (busy) so the list cannot change under it.
     */
    private class ReorderAdapter(
        private val items: MutableList<ReorderItem>,
        private val isBusy: () -> Boolean,
    ) : RecyclerView.Adapter<ReorderAdapter.Holder>() {

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val label: TextView = view.findViewById(R.id.page_label)
            val rotation: TextView = view.findViewById(R.id.page_rotation)
            val btnUp: MaterialButton = view.findViewById(R.id.btn_up)
            val btnDown: MaterialButton = view.findViewById(R.id.btn_down)
            val btnRotate: MaterialButton = view.findViewById(R.id.btn_rotate)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_pdf_page, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.label.text = holder.itemView.context.getString(
                R.string.page_number, item.originalIndex + 1,
            )
            holder.rotation.text = if (item.rotation == 0) "" else "${item.rotation}°"
            holder.btnUp.isEnabled = position > 0
            holder.btnDown.isEnabled = position < items.size - 1
            holder.btnUp.setOnClickListener {
                if (isBusy()) return@setOnClickListener
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION || pos <= 0) return@setOnClickListener
                val moved = items.removeAt(pos)
                items.add(pos - 1, moved)
                notifyItemMoved(pos, pos - 1)
                // Both rows changed position: refresh their up/down state.
                notifyItemChanged(pos)
                notifyItemChanged(pos - 1)
            }
            holder.btnDown.setOnClickListener {
                if (isBusy()) return@setOnClickListener
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION || pos >= items.size - 1) return@setOnClickListener
                val moved = items.removeAt(pos)
                items.add(pos + 1, moved)
                notifyItemMoved(pos, pos + 1)
                notifyItemChanged(pos)
                notifyItemChanged(pos + 1)
            }
            holder.btnRotate.setOnClickListener {
                if (isBusy()) return@setOnClickListener
                val pos = holder.bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                items[pos].rotation = (items[pos].rotation + 90) % 360
                notifyItemChanged(pos)
            }
        }
    }
}
