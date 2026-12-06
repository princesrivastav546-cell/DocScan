package com.docscan.app

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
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
        /** Intent extra selecting one tool section; absent = show all sections. */
        const val EXTRA_TOOL = "tool"
        const val TOOL_MERGE = "merge"
        const val TOOL_SPLIT = "split"
        const val TOOL_ROTATE = "rotate"
        const val TOOL_REORDER = "reorder"
        const val TOOL_COMPRESS = "compress"
        const val TOOL_WATERMARK = "watermark"
        const val TOOL_PDF_TO_IMAGE = "pdf_to_image"

        // Fix-all B-M9: rotation state keys (picked PDFs + reorder/rotate
        // page order and rotations).
        private const val KEY_MERGE_FILES = "pdftools_merge_files"
        private const val KEY_SPLIT_FILE = "pdftools_split_file"
        private const val KEY_REORDER_FILE = "pdftools_reorder_file"
        private const val KEY_REORDER_INDICES = "pdftools_reorder_indices"
        private const val KEY_REORDER_ROTATIONS = "pdftools_reorder_rotations"
        private const val KEY_COMPRESS_FILE = "pdftools_compress_file"
        private const val KEY_WATERMARK_FILE = "pdftools_watermark_file"
        private const val KEY_ROTATE_FILE = "pdftools_rotate_file"
        private const val KEY_ROTATE_INDICES = "pdftools_rotate_indices"
        private const val KEY_ROTATE_ROTATIONS = "pdftools_rotate_rotations"
        private const val KEY_IMAGE_FILE = "pdftools_image_file"

        fun intent(activity: Activity, tool: String? = null): Intent =
            Intent(activity, PdfToolsActivity::class.java).apply {
                if (tool != null) putExtra(EXTRA_TOOL, tool)
            }
    }

    private val mergeFiles = mutableListOf<File>()
    private var splitFile: File? = null
    private var reorderFile: File? = null
    private var compressFile: File? = null
    private var watermarkFile: File? = null
    private var rotateFile: File? = null
    private var pdfToImageFile: File? = null
    private val reorderPages = mutableListOf<ReorderItem>()
    private val rotatePages = mutableListOf<ReorderItem>()
    private var reorderAdapter: ReorderAdapter? = null
    private var rotateAdapter: ReorderAdapter? = null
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
            // A re-pick recycles the old adapter's thumbnails first.
            reorderAdapter?.recycleCache()
            reorderAdapter = ReorderAdapter(
                reorderPages, { busy }, loadThumb = pageThumbLoader(file),
            )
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

    /**
     * Standalone Rotate (Phase 5): mirrors [pickReorderLauncher] exactly,
     * but the list is rotate-only — no up/down moves, just the per-page
     * rotate button ([ReorderAdapter] with rotateOnly = true).
     */
    private val pickRotateLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) { copyUriToCache(uri, "rotate") }
            if (file == null) return@launch
            rotateFile = file
            val pages = withContext(Dispatchers.IO) { PdfTools.pdfPageCount(this@PdfToolsActivity, file) }
            if (pages <= 0) {
                Toast.makeText(this@PdfToolsActivity, R.string.error_pdf_unreadable, Toast.LENGTH_LONG).show()
                return@launch
            }
            rotatePages.clear()
            repeat(pages) { rotatePages.add(ReorderItem(it, 0)) }
            findViewById<TextView>(R.id.tv_rotate_info).text =
                getString(R.string.picked_pdf, file.name, pages)
            // A re-pick recycles the old adapter's thumbnails first.
            rotateAdapter?.recycleCache()
            rotateAdapter = ReorderAdapter(
                rotatePages, { busy }, rotateOnly = true,
                loadThumb = pageThumbLoader(file),
            )
            findViewById<RecyclerView>(R.id.rotate_list).adapter = rotateAdapter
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

    /**
     * PDF to Image (Phase 5 Push 2): mirrors the other single-file pick
     * launchers — copy to cache, count pages, show the picked summary.
     */
    private val pickPdfToImageLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) { copyUriToCache(uri, "pdftoimage") }
            if (file == null) return@launch
            pdfToImageFile = file
            val pages = withContext(Dispatchers.IO) { PdfTools.pdfPageCount(this@PdfToolsActivity, file) }
            findViewById<TextView>(R.id.tv_pdf_to_image_info).text =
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
        ThemeHelper.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pdf_tools)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.pdf_tools_title)

        // Deep-link from a Tools dashboard card: show only the requested
        // tool section. No extra (e.g. the Home launch) shows all sections.
        when (intent.getStringExtra(EXTRA_TOOL)) {
            TOOL_MERGE -> showOnlyTool(R.id.card_merge, R.string.merge_pdfs)
            TOOL_SPLIT -> showOnlyTool(R.id.card_split, R.string.split_pdf)
            TOOL_ROTATE -> showOnlyTool(R.id.card_rotate, R.string.tools_rotate_pdf)
            TOOL_REORDER -> showOnlyTool(R.id.card_reorder, R.string.rotate_reorder)
            TOOL_COMPRESS -> showOnlyTool(R.id.card_compress, R.string.compress_pdf)
            TOOL_WATERMARK -> showOnlyTool(R.id.card_watermark, R.string.watermark_pdf)
            TOOL_PDF_TO_IMAGE -> showOnlyTool(R.id.card_pdf_to_image, R.string.tools_pdf_to_image)
            else -> { /* null or unknown key: show all sections as before */ }
        }

        findViewById<RecyclerView>(R.id.reorder_list).layoutManager = LinearLayoutManager(this)
        findViewById<RecyclerView>(R.id.rotate_list).layoutManager = LinearLayoutManager(this)

        val tvCompressQuality = findViewById<TextView>(R.id.tv_compress_quality)
        val seekQuality = findViewById<SeekBar>(R.id.seek_compress_quality)
        // Start from the saved compress quality (default 70, matching the
        // previous hard-coded progress 60 + 10). Quality = progress + 10.
        seekQuality.progress = (Settings.pdfCompressQuality(this) - 10)
            .coerceIn(0, seekQuality.max)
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
        findViewById<MaterialButton>(R.id.btn_pick_rotate).setOnClickListener {
            pickRotateLauncher.launch(arrayOf("application/pdf"))
        }
        findViewById<MaterialButton>(R.id.btn_rotate_run).setOnClickListener { runRotate() }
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

        // PDF to Image: format radio + DPI/quality sliders + pick/run.
        // DPI = progress + 72 (72–300, default 150); quality = progress + 10
        // (10–100, default 90) — the same progress+offset pattern as the
        // compress quality slider above.
        val tvPdfToImageDpi = findViewById<TextView>(R.id.tv_pdf_to_image_dpi)
        val seekPdfToImageDpi = findViewById<SeekBar>(R.id.seek_pdf_to_image_dpi)
        val tvPdfToImageQuality = findViewById<TextView>(R.id.tv_pdf_to_image_quality)
        val seekPdfToImageQuality = findViewById<SeekBar>(R.id.seek_pdf_to_image_quality)
        val rgPdfToImageFormat = findViewById<RadioGroup>(R.id.rg_pdf_to_image_format)
        fun showPdfToImageDpi() {
            tvPdfToImageDpi.text = getString(R.string.pdf_to_image_dpi, seekPdfToImageDpi.progress + 72)
        }
        fun showPdfToImageQuality() {
            tvPdfToImageQuality.text =
                getString(R.string.pdf_to_image_quality, seekPdfToImageQuality.progress + 10)
        }
        showPdfToImageDpi()
        showPdfToImageQuality()
        seekPdfToImageDpi.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) = showPdfToImageDpi()
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        seekPdfToImageQuality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) = showPdfToImageQuality()
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        // JPEG quality only applies to JPG — PNG is lossless.
        rgPdfToImageFormat.setOnCheckedChangeListener { _, checkedId ->
            seekPdfToImageQuality.isEnabled = checkedId == R.id.rb_pdf_to_image_jpg
        }
        findViewById<MaterialButton>(R.id.btn_pick_pdf_to_image).setOnClickListener {
            pickPdfToImageLauncher.launch(arrayOf("application/pdf"))
        }
        findViewById<MaterialButton>(R.id.btn_pdf_to_image_run).setOnClickListener { runPdfToImage() }
        // Fix-all B-M9: a rotation recreated the activity and dropped
        // every picked PDF — restore them (cache files survive a
        // rotation in the same process), mirroring CollageActivity.
        restorePickedState(savedInstanceState)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(KEY_MERGE_FILES, ArrayList(mergeFiles.map { it.absolutePath }))
        splitFile?.let { outState.putString(KEY_SPLIT_FILE, it.absolutePath) }
        reorderFile?.let { outState.putString(KEY_REORDER_FILE, it.absolutePath) }
        outState.putIntArray(KEY_REORDER_INDICES, reorderPages.map { it.originalIndex }.toIntArray())
        outState.putIntArray(KEY_REORDER_ROTATIONS, reorderPages.map { it.rotation }.toIntArray())
        compressFile?.let { outState.putString(KEY_COMPRESS_FILE, it.absolutePath) }
        watermarkFile?.let { outState.putString(KEY_WATERMARK_FILE, it.absolutePath) }
        rotateFile?.let { outState.putString(KEY_ROTATE_FILE, it.absolutePath) }
        outState.putIntArray(KEY_ROTATE_INDICES, rotatePages.map { it.originalIndex }.toIntArray())
        outState.putIntArray(KEY_ROTATE_ROTATIONS, rotatePages.map { it.rotation }.toIntArray())
        pdfToImageFile?.let { outState.putString(KEY_IMAGE_FILE, it.absolutePath) }
    }

    private fun restorePickedState(state: Bundle?) {
        if (state == null) return
        lifecycleScope.launch {
            val merge = (state.getStringArrayList(KEY_MERGE_FILES) ?: arrayListOf())
                .map { File(it) }.filter { it.exists() }
            if (merge.isNotEmpty()) {
                mergeFiles.clear()
                mergeFiles.addAll(merge)
                findViewById<TextView>(R.id.tv_merge_info).text =
                    getString(R.string.picked_pdfs, merge.size)
            }
            splitFile = restorePickedPdf(state, KEY_SPLIT_FILE, R.id.tv_split_info)
            compressFile = restorePickedPdf(state, KEY_COMPRESS_FILE, R.id.tv_compress_info, withSize = true)
            watermarkFile = restorePickedPdf(state, KEY_WATERMARK_FILE, R.id.tv_watermark_info)
            pdfToImageFile = restorePickedPdf(state, KEY_IMAGE_FILE, R.id.tv_pdf_to_image_info)
            reorderFile = restoreReorderList(
                state, KEY_REORDER_FILE, KEY_REORDER_INDICES, KEY_REORDER_ROTATIONS,
                reorderPages, R.id.tv_reorder_info, R.id.reorder_list, rotateOnly = false,
            )
            rotateFile = restoreReorderList(
                state, KEY_ROTATE_FILE, KEY_ROTATE_INDICES, KEY_ROTATE_ROTATIONS,
                rotatePages, R.id.tv_rotate_info, R.id.rotate_list, rotateOnly = true,
            )
        }
    }

    /** Restore one picked PDF + its info label, recomputing the page count. */
    private suspend fun restorePickedPdf(
        state: Bundle, key: String, infoId: Int, withSize: Boolean = false,
    ): File? {
        val path = state.getString(key) ?: return null
        val file = File(path)
        if (!file.exists()) return null
        val pages = withContext(Dispatchers.IO) { PdfTools.pdfPageCount(this@PdfToolsActivity, file) }
        findViewById<TextView>(infoId).text =
            getString(R.string.picked_pdf, file.name, pages) +
                if (withSize) " · " + FormatUtils.formatSize(file.length()) else ""
        return file
    }

    /** Restore a reorder/rotate list: the file, its page order and the
     * per-page rotations the user had already set, plus the adapter. */
    private suspend fun restoreReorderList(
        state: Bundle, fileKey: String, indicesKey: String, rotationsKey: String,
        pages: MutableList<ReorderItem>, infoId: Int, listId: Int, rotateOnly: Boolean,
    ): File? {
        val path = state.getString(fileKey) ?: return null
        val file = File(path)
        if (!file.exists()) return null
        val count = withContext(Dispatchers.IO) { PdfTools.pdfPageCount(this@PdfToolsActivity, file) }
        if (count <= 0) return null
        val indices = state.getIntArray(indicesKey)
        val rotations = state.getIntArray(rotationsKey)
        pages.clear()
        if (indices != null && indices.size == count) {
            indices.forEachIndexed { i, original ->
                pages.add(ReorderItem(original, rotations?.getOrNull(i) ?: 0))
            }
        } else {
            repeat(count) { pages.add(ReorderItem(it, 0)) }
        }
        findViewById<TextView>(infoId).text = getString(R.string.picked_pdf, file.name, count)
        if (rotateOnly) rotateAdapter?.recycleCache() else reorderAdapter?.recycleCache()
        val adapter = ReorderAdapter(
            pages, { busy }, rotateOnly = rotateOnly,
            loadThumb = pageThumbLoader(file),
        )
        if (rotateOnly) rotateAdapter = adapter else reorderAdapter = adapter
        findViewById<RecyclerView>(listId).adapter = adapter
        return file
    }

    override fun onDestroy() {
        reorderAdapter?.recycleCache()
        rotateAdapter?.recycleCache()
        super.onDestroy()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    /**
     * Focused-section view: hide every tool card except [cardId] and retitle
     * the screen to that tool. The hidden cards keep their state; only
     * visibility changes, so no feature is removed.
     */
    /** Card heading TextViews, hidden in focused mode where the toolbar
     * already shows the same title (the heading duplicated it). */
    private val toolHeadings = mapOf(
        R.id.card_merge to R.id.tv_merge_heading,
        R.id.card_split to R.id.tv_split_heading,
        R.id.card_rotate to R.id.tv_rotate_heading,
        R.id.card_reorder to R.id.tv_reorder_heading,
        R.id.card_compress to R.id.tv_compress_heading,
        R.id.card_watermark to R.id.tv_watermark_heading,
        R.id.card_pdf_to_image to R.id.tv_pdf_to_image_heading,
    )

    private fun showOnlyTool(cardId: Int, @StringRes titleRes: Int) {
        // Fix-all: the shown card's heading duplicates the toolbar title
        // in focused mode — hide it (all-sections mode never calls this,
        // so the headings stay visible there).
        toolHeadings[cardId]?.let { headingId ->
            findViewById<View>(headingId)?.visibility = View.GONE
        }
        listOf(
            R.id.card_merge,
            R.id.card_split,
            R.id.card_rotate,
            R.id.card_reorder,
            R.id.card_compress,
            R.id.card_watermark,
            R.id.card_pdf_to_image,
        ).forEach { id ->
            findViewById<View>(id).visibility =
                if (id == cardId) View.VISIBLE else View.GONE
        }
        title = getString(titleRes)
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
            R.id.btn_pick_rotate, R.id.btn_rotate_run,
            R.id.btn_pick_reorder, R.id.btn_reorder_run,
            R.id.btn_pick_compress, R.id.btn_compress_run,
            R.id.btn_pick_watermark, R.id.btn_watermark_run,
            R.id.btn_pick_pdf_to_image, R.id.btn_pdf_to_image_run,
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
     * Split results now show a first-page thumbnail + "Part NN · size"
     * label per part (no timestamp filenames), and tapping a part opens
     * the preview dialog with Open / Share / Save to Downloads / Close.
     * Thumbnails render lazily off the main thread and are recycled
     * when the dialog dismisses.
     */
    private fun showSplitResult(parts: List<File>) {
        if (parts.isEmpty()) {
            Toast.makeText(this, getString(R.string.split_done, 0), Toast.LENGTH_LONG).show()
            return
        }
        findViewById<TextView>(R.id.tv_split_info).text =
            getString(R.string.split_done, parts.size)
        val adapter = SplitPartsAdapter(parts) { position, file, onThumb ->
            lifecycleScope.launch(Dispatchers.IO) {
                val bitmap = renderFirstPageThumb(file, 120)
                withContext(Dispatchers.Main) { onThumb(bitmap) }
            }
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.split_result_title, parts.size))
            .setAdapter(adapter) { _, which -> showSplitPart(parts[which], which) }
            .setNeutralButton(R.string.save_all_downloads) { _, _ ->
                saveAllToDownloads(parts)
            }
            .setNegativeButton(R.string.close, null)
            .create()
        dialog.setOnDismissListener { adapter.recycleCache() }
        dialog.show()
    }

    /**
     * Single split part: first-page preview + short label only (the
     * timestamp filename is never shown here; it is still used for the
     * share/save/open operations). Four stacked buttons so nothing
     * clips on a 360dp screen. Saving leaves the dialog open.
     */
    private fun showSplitPart(file: File, index: Int) {
        val dialog = Dialog(this)
        dialog.setContentView(R.layout.dialog_split_part)
        dialog.setCancelable(true)
        dialog.findViewById<TextView>(R.id.split_title).text =
            getString(R.string.split_part_short, index + 1, FormatUtils.formatSize(file.length()))
        val previewView = dialog.findViewById<ImageView>(R.id.split_preview)
        var previewBitmap: Bitmap? = null
        lifecycleScope.launch(Dispatchers.IO) {
            val bitmap = renderFirstPageThumb(file, 480)
            withContext(Dispatchers.Main) {
                if (bitmap == null) {
                    previewView.contentDescription =
                        getString(R.string.split_preview_unavailable)
                } else if (dialog.isShowing) {
                    previewBitmap = bitmap
                    previewView.setImageBitmap(bitmap)
                } else {
                    bitmap.recycle()
                }
            }
        }
        dialog.findViewById<MaterialButton>(R.id.btn_open).setOnClickListener {
            ShareHelper.openFile(this, file, "application/pdf")
        }
        dialog.findViewById<MaterialButton>(R.id.btn_share).setOnClickListener {
            ShareHelper.shareFile(this, file, "application/pdf", file.name)
        }
        dialog.findViewById<MaterialButton>(R.id.btn_save_downloads).setOnClickListener {
            saveFileToDownloads(file)
        }
        dialog.findViewById<MaterialButton>(R.id.btn_close).setOnClickListener {
            dialog.dismiss()
        }
        dialog.setOnDismissListener { previewBitmap?.recycle() }
        dialog.show()
    }

    /**
     * Render page [pageIndex] of [file] as a bitmap [widthPx] wide
     * (height scaled by the page aspect). Null on any failure. Single
     * return at the end and no bare return inside a lambda. Each call
     * opens its own PdfRenderer, so concurrent renders from different
     * rows are independent.
     */
    private fun renderPageThumb(file: File, pageIndex: Int, widthPx: Int): Bitmap? {
        var bitmap: Bitmap? = null
        try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    if (pageIndex in 0 until renderer.pageCount) {
                        renderer.openPage(pageIndex).use { page ->
                            val heightPx = (widthPx.toFloat() * page.height / page.width)
                                .toInt().coerceAtLeast(1)
                            val rendered = Bitmap.createBitmap(
                                widthPx, heightPx, Bitmap.Config.ARGB_8888,
                            )
                            try {
                                page.render(
                                    rendered, null, null,
                                    PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY,
                                )
                                bitmap = rendered
                            } catch (e: Exception) {
                                rendered.recycle()
                                throw e
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            bitmap = null
        }
        return bitmap
    }

    /** First-page thumbnail (split results): page 0 via [renderPageThumb]. */
    private fun renderFirstPageThumb(file: File, widthPx: Int): Bitmap? =
        renderPageThumb(file, 0, widthPx)

    /**
     * Thumbnail loader for a reorder/rotate list: renders page
     * [pageIndex] of [file] off the main thread and delivers the bitmap
     * on the main thread (null on any failure). Mirrors the split
     * results loader. Render width is density-aware (56dp thumb, capped
     * at xxxhdpi) so the preview stays crisp without wasting memory.
     */
    private fun pageThumbLoader(file: File): (Int, (Bitmap?) -> Unit) -> Unit =
        { pageIndex, onThumb ->
            lifecycleScope.launch(Dispatchers.IO) {
                val widthPx =
                    (56f * resources.displayMetrics.density).toInt().coerceIn(56, 224)
                val bitmap = renderPageThumb(file, pageIndex, widthPx)
                withContext(Dispatchers.Main) { onThumb(bitmap) }
            }
        }

    /**
     * Save one [file] to Downloads/DocScan via MediaStore (Android 10+).
     * Shared by the split per-part dialog and the merge/reorder/compress/
     * watermark result dialog. The copy runs off the main thread and the
     * dialog stays open, so the user can then Open / Share / Close.
     * [mimeType] defaults to PDF; the PDF-to-Image results pass the image
     * MIME type instead.
     */
    private fun saveFileToDownloads(file: File, mimeType: String = "application/pdf") {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Toast.makeText(this, R.string.downloads_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            val saved = withContext(Dispatchers.IO) {
                ShareHelper.saveToDownloads(
                    this@PdfToolsActivity, file, file.name, mimeType,
                )
            } != null
            Toast.makeText(
                this@PdfToolsActivity,
                if (saved) getString(R.string.saved_downloads)
                else getString(R.string.error_save_failed, file.name),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun saveAllToDownloads(files: List<File>, mimeType: String = "application/pdf") {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Toast.makeText(this, R.string.downloads_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            var saved = 0
            withContext(Dispatchers.IO) {
                files.forEach { file ->
                    if (ShareHelper.saveToDownloads(
                            this@PdfToolsActivity, file, file.name, mimeType,
                        ) != null
                    ) {
                        saved++
                    }
                }
            }
            Toast.makeText(
                this@PdfToolsActivity,
                if (saved == files.size) getString(R.string.saved_downloads)
                else getString(R.string.error_save_failed, "$saved/${files.size}"),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    /**
     * Standalone Rotate (Phase 5): mirrors [runReorder] minus the reorder
     * — only the per-page rotations are applied, via [PdfTools.rotatePdf].
     * Nothing to rotate is a plain toast, not an error dialog.
     */
    private fun runRotate() {
        val input = rotateFile ?: run {
            Toast.makeText(this, R.string.no_pdf_picked, Toast.LENGTH_SHORT).show()
            return
        }
        if (rotatePages.isEmpty()) return
        val rotations = rotatePages.mapIndexedNotNull { pos, item ->
            if (item.rotation != 0) pos to item.rotation else null
        }.toMap()
        if (rotations.isEmpty()) {
            Toast.makeText(this, R.string.rotate_nothing, Toast.LENGTH_SHORT).show()
            return
        }
        if (busy) return
        setBusy(true, getString(R.string.pdf_working_rotate))
        lifecycleScope.launch {
            try {
                val out = withContext(Dispatchers.IO) {
                    val file = DocumentStore.uniqueExportFile(this@PdfToolsActivity, "Rotated", "pdf")
                    PdfTools.rotatePdf(this@PdfToolsActivity, input, rotations, file)
                    file
                }
                showResult(
                    getString(R.string.rotate_saved, FormatUtils.formatSize(out.length())),
                    out,
                )
            } catch (e: Exception) {
                showError(e)
            } finally {
                setBusy(false)
            }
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
                        R.string.compressed_saved_skipped_words,
                        FormatUtils.formatSize(before),
                        FormatUtils.formatSize(out.length()),
                        compressResult.skippedImages,
                    )
                } else {
                    getString(
                        R.string.compressed_saved_words,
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

    /**
     * PDF to Image (Phase 5 Push 2): render every page to JPG/PNG at the
     * chosen DPI into a timestamped folder under exports/, then list the
     * images with Open / Save-all-to-Downloads, mirroring the split flow.
     */
    private fun runPdfToImage() {
        val input = pdfToImageFile ?: run {
            Toast.makeText(this, R.string.no_pdf_picked, Toast.LENGTH_SHORT).show()
            return
        }
        if (busy) return
        val isPng = findViewById<RadioButton>(R.id.rb_pdf_to_image_png).isChecked
        val format = if (isPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        val mimeType = if (isPng) "image/png" else "image/jpeg"
        val dpi = (findViewById<SeekBar>(R.id.seek_pdf_to_image_dpi).progress + 72).toFloat()
        val quality = findViewById<SeekBar>(R.id.seek_pdf_to_image_quality).progress + 10
        setBusy(true, getString(R.string.pdf_working_pdf_to_image))
        lifecycleScope.launch {
            try {
                val files = withContext(Dispatchers.IO) {
                    val dir = File(
                        DocumentStore.exportsDir(this@PdfToolsActivity),
                        "pdf_to_image_${System.currentTimeMillis()}",
                    )
                    PdfTools.pdfToImages(this@PdfToolsActivity, input, dir, format, dpi, quality)
                }
                showPdfToImageResult(files, mimeType)
            } catch (e: Exception) {
                showError(e)
            } finally {
                setBusy(false)
            }
        }
    }

    /**
     * PDF-to-Image results: one "Page N · size" row per image; tapping a
     * row opens that image, and Save all copies every image to Downloads.
     */
    private fun showPdfToImageResult(files: List<File>, mimeType: String) {
        val totalSize = files.sumOf { it.length() }
        findViewById<TextView>(R.id.tv_pdf_to_image_info).text =
            getString(R.string.pdf_to_image_saved, files.size, FormatUtils.formatSize(totalSize))
        if (files.isEmpty()) {
            Toast.makeText(
                this,
                getString(R.string.pdf_to_image_saved, 0, FormatUtils.formatSize(0)),
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        val labels = files.mapIndexed { index, file ->
            getString(R.string.pdf_to_image_page, index + 1, FormatUtils.formatSize(file.length()))
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.pdf_to_image_result_title, files.size))
            .setAdapter(
                android.widget.ArrayAdapter(this, R.layout.item_dialog_row, labels),
            ) { _, which ->
                ShareHelper.openFile(this, files[which], mimeType)
            }
            .setNeutralButton(R.string.save_all_downloads) { _, _ ->
                saveAllToDownloads(files, mimeType)
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    /**
     * Result dialog for merge / reorder / compress / watermark. The output
     * lives in the app-private exports dir (DocumentStore.uniqueExportFile),
     * so the dialog now offers Save to Downloads alongside Open / Share /
     * Close. AlertDialog only supports three buttons, so this reuses the
     * shipped four-stacked-button layout from the split per-part dialog
     * (dialog_split_part.xml) with its preview hidden — the same stacked
     * layout already proven to fit a 360dp screen, with the same
     * Save-to-Downloads label and the same save helper as the split flow.
     * Saving leaves the dialog open; only Close dismisses it.
     */
    private fun showResult(message: String, file: File) {
        val dialog = Dialog(this)
        dialog.setContentView(R.layout.dialog_split_part)
        dialog.setCancelable(true)
        dialog.findViewById<ImageView>(R.id.split_preview).visibility = View.GONE
        dialog.findViewById<TextView>(R.id.split_title).text = message
        dialog.findViewById<MaterialButton>(R.id.btn_open).setOnClickListener {
            ShareHelper.openFile(this, file, "application/pdf")
        }
        dialog.findViewById<MaterialButton>(R.id.btn_share).setOnClickListener {
            ShareHelper.shareFile(this, file, "application/pdf", file.name)
        }
        dialog.findViewById<MaterialButton>(R.id.btn_save_downloads).setOnClickListener {
            saveFileToDownloads(file)
        }
        dialog.findViewById<MaterialButton>(R.id.btn_close).setOnClickListener {
            dialog.dismiss()
        }
        dialog.show()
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
     *
     * Quick preview: each row shows a thumbnail of its page, rendered
     * lazily via [loadThumb] on first bind (same pattern as
     * SplitPartsAdapter). The cache is keyed by [ReorderItem.originalIndex]
     * — the PDF page — not by position, because reorder moves change
     * positions. The ImageView is tagged with its page index so a
     * recycled row never receives another row's bitmap.
     */
    private class ReorderAdapter(
        private val items: MutableList<ReorderItem>,
        private val isBusy: () -> Boolean,
        private val rotateOnly: Boolean = false,
        private val loadThumb: (Int, (Bitmap?) -> Unit) -> Unit,
    ) : RecyclerView.Adapter<ReorderAdapter.Holder>() {

        private val thumbs = mutableMapOf<Int, Bitmap?>()
        private val loading = mutableSetOf<Int>()

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.page_thumb)
            val label: TextView = view.findViewById(R.id.page_label)
            val rotation: TextView = view.findViewById(R.id.page_rotation)
            val btnUp: MaterialButton = view.findViewById(R.id.btn_up)
            val btnDown: MaterialButton = view.findViewById(R.id.btn_down)
            val btnRotate: MaterialButton = view.findViewById(R.id.btn_rotate)
        }

        fun recycleCache() {
            thumbs.values.forEach { it?.recycle() }
            thumbs.clear()
            loading.clear()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_pdf_page, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            // The thumbnail identifies the page, so the label is just
            // the number — "Page N" cannot fit beside the thumb and the
            // three buttons at 360dp / 1.5x font scale. TalkBack still
            // hears the full "Page N" via contentDescription.
            holder.label.text = "${item.originalIndex + 1}"
            holder.label.contentDescription = holder.itemView.context.getString(
                R.string.page_number, item.originalIndex + 1,
            )
            // Quick preview: cached bitmap, placeholder while loading,
            // failed renders keep the placeholder (never a stale thumb).
            val pageIndex = item.originalIndex
            holder.thumb.tag = pageIndex
            if (thumbs.containsKey(pageIndex)) {
                thumbs[pageIndex]?.let { holder.thumb.setImageBitmap(it) }
                    ?: holder.thumb.setImageDrawable(null)
            } else {
                holder.thumb.setImageDrawable(null)
                if (loading.add(pageIndex)) {
                    loadThumb(pageIndex) { bitmap ->
                        loading.remove(pageIndex)
                        thumbs[pageIndex] = bitmap
                        if (holder.thumb.tag == pageIndex && bitmap != null) {
                            holder.thumb.setImageBitmap(bitmap)
                        }
                    }
                }
            }
            holder.rotation.text = if (item.rotation == 0) "" else "${item.rotation}°"
            if (rotateOnly) {
                // Standalone Rotate: no moving pages, only the rotate button.
                holder.btnUp.visibility = View.GONE
                holder.btnDown.visibility = View.GONE
            }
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

    /**
     * Split results list: thumbnail + "Part NN · size" per row. Thumbnails
     * load lazily via [loadThumb] on first bind; the ImageView is tagged
     * with its position so a recycled row never receives another row's
     * bitmap. Plain nested class (not inner) with no nested class inside.
     */
    private class SplitPartsAdapter(
        private val parts: List<File>,
        private val loadThumb: (Int, File, (Bitmap?) -> Unit) -> Unit,
    ) : BaseAdapter() {

        private val thumbs = mutableMapOf<Int, Bitmap?>()
        private val loading = mutableSetOf<Int>()

        override fun getCount(): Int = parts.size

        override fun getItem(position: Int): Any = parts[position]

        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView ?: LayoutInflater.from(parent.context)
                .inflate(R.layout.item_split_part, parent, false)
            val thumbView = view.findViewById<ImageView>(R.id.split_thumb)
            val labelView = view.findViewById<TextView>(R.id.split_label)
            val file = parts[position]
            labelView.text = parent.context.getString(
                R.string.split_part_short, position + 1, FormatUtils.formatSize(file.length()),
            )
            thumbView.tag = position
            if (thumbs.containsKey(position)) {
                val cached = thumbs[position]
                if (cached != null) {
                    thumbView.setImageBitmap(cached)
                } else {
                    thumbView.setImageDrawable(null)
                    thumbView.contentDescription = parent.context.getString(
                        R.string.split_preview_unavailable,
                    )
                }
            } else {
                thumbView.setImageDrawable(null)
                thumbView.contentDescription = parent.context.getString(
                    R.string.split_preview_desc,
                )
                if (loading.add(position)) {
                    loadThumb(position, file) { bitmap ->
                        loading.remove(position)
                        thumbs[position] = bitmap
                        if (thumbView.tag == position) {
                            if (bitmap != null) {
                                thumbView.setImageBitmap(bitmap)
                            } else {
                                thumbView.contentDescription = parent.context.getString(
                                    R.string.split_preview_unavailable,
                                )
                            }
                        }
                    }
                }
            }
            return view
        }

        fun recycleCache() {
            thumbs.values.forEach { it?.recycle() }
            thumbs.clear()
            loading.clear()
        }
    }
}
