package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Batch processing: convert or compress many images at once — from the
 * gallery or from a whole document. Real progress, real per-file results.
 */
class BatchActivity : AppCompatActivity() {

    companion object {
        fun intent(activity: Activity): Intent = Intent(activity, BatchActivity::class.java)
    }

    private val sources = mutableListOf<File>()
    private var busy = false
    /** Finished outputs of the last run, so the results card can share them. */
    private var lastOutputs: List<File> = emptyList()

    private val pickImagesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) { uris.mapNotNull { copyUriToCache(it) } }
            if (files.isEmpty()) {
                Toast.makeText(this@BatchActivity, R.string.no_image_loaded, Toast.LENGTH_LONG).show()
                return@launch
            }
            sources.clear()
            sources.addAll(files)
            updateSourceInfo()
        }
    }

    private fun copyUriToCache(uri: Uri): File? {
        return try {
            var ext = ".jpg"
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIdx >= 0) {
                    val name = cursor.getString(nameIdx) ?: ""
                    if (name.contains(".")) ext = "." + name.substringAfterLast(".").take(5)
                }
            }
            val out = File(cacheDir, "batch_${System.currentTimeMillis()}_${(0..9999).random()}$ext")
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
        setContentView(R.layout.activity_batch)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.batch_title)

        val tvQuality = findViewById<TextView>(R.id.tv_quality_label)
        val seekQuality = findViewById<SeekBar>(R.id.seek_quality)
        seekQuality.progress = (Settings.jpegQuality(this) - 1).coerceIn(0, 99)
        fun showQuality() {
            tvQuality.text = getString(R.string.quality) + ": ${seekQuality.progress + 1}"
        }
        showQuality()
        seekQuality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) = showQuality()
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        findViewById<MaterialButton>(R.id.btn_pick_images).setOnClickListener {
            pickImagesLauncher.launch(arrayOf("image/*"))
        }
        findViewById<MaterialButton>(R.id.btn_pick_document).setOnClickListener { pickDocument() }
        findViewById<MaterialButton>(R.id.btn_run).setOnClickListener { runBatch() }
        findViewById<MaterialButton>(R.id.btn_clear_files).setOnClickListener {
            sources.clear()
            updateSourceInfo()
        }
        findViewById<MaterialButton>(R.id.btn_share_results).setOnClickListener {
            if (lastOutputs.isNotEmpty()) {
                ShareHelper.shareFiles(this, lastOutputs, "image/*", "DocScan")
            }
        }
        updateSourceInfo()

        // U-32: make the form truthful per mode. The format radios stay
        // visible in both modes — the chosen format IS honoured by
        // Compress (B-10, verified) as well as Convert. Target size only
        // applies to Compress (Convert ignores it), and quality only
        // applies to Convert (compressToTargetSize always starts at 92),
        // so each is hidden in the mode that ignores it.
        val rgOperation = findViewById<RadioGroup>(R.id.rg_operation)
        fun syncBatchFormVisibility() {
            val isCompress = rgOperation.checkedRadioButtonId == R.id.rb_compress
            val targetVis = if (isCompress) View.VISIBLE else View.GONE
            val qualityVis = if (isCompress) View.GONE else View.VISIBLE
            findViewById<View>(R.id.tv_target_size_label).visibility = targetVis
            findViewById<View>(R.id.et_target_size).visibility = targetVis
            tvQuality.visibility = qualityVis
            seekQuality.visibility = qualityVis
        }
        rgOperation.setOnCheckedChangeListener { _, _ -> syncBatchFormVisibility() }
        syncBatchFormVisibility()
        // Fix-all B-M9: a rotation recreated the activity and dropped
        // the picked images + results — restore them (cache files
        // survive a rotation in the same process).
        restorePickedState(savedInstanceState)
    }

    companion object {
        private const val KEY_SOURCES = "batch_sources"
        private const val KEY_OUTPUTS = "batch_outputs"
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(KEY_SOURCES, ArrayList(sources.map { it.absolutePath }))
        outState.putStringArrayList(KEY_OUTPUTS, ArrayList(lastOutputs.map { it.absolutePath }))
    }

    private fun restorePickedState(state: Bundle?) {
        if (state == null) return
        val srcPaths = state.getStringArrayList(KEY_SOURCES) ?: return
        sources.clear()
        sources.addAll(srcPaths.map { File(it) }.filter { it.exists() })
        lastOutputs = (state.getStringArrayList(KEY_OUTPUTS) ?: arrayListOf())
            .map { File(it) }.filter { it.exists() }
        // A rotation cancels the in-flight run (lifecycleScope), so the
        // screen always restores idle — never stuck "busy".
        busy = false
        updateSourceInfo()
        if (lastOutputs.isNotEmpty()) {
            showBatchResults(lastOutputs.map { BatchFileResult(it.name, it, null) })
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun pickDocument() {
        lifecycleScope.launch {
            val docs = withContext(Dispatchers.IO) { DocumentStore.listDocuments(this@BatchActivity) }
            if (docs.isEmpty()) {
                Toast.makeText(this@BatchActivity, R.string.empty_docs_text, Toast.LENGTH_LONG).show()
                return@launch
            }
            val names = docs.map { "${it.name} (${it.pages.size})" }.toTypedArray()
            AlertDialog.Builder(this@BatchActivity)
                .setTitle(R.string.pick_document_title)
                .setItems(names) { _, which ->
                    val doc = docs[which]
                    sources.clear()
                    sources.addAll(
                        doc.pages.map { DocumentStore.pageFile(this@BatchActivity, doc.id, it.fileName) },
                    )
                    updateSourceInfo()
                }
                .show()
        }
    }

    private fun updateSourceInfo() {
        lifecycleScope.launch {
            val total = withContext(Dispatchers.IO) { sources.sumOf { it.length() } }
            findViewById<TextView>(R.id.tv_source_info).text =
                if (sources.isEmpty()) "" else getString(
                    R.string.source_info, sources.size, FormatUtils.formatSize(total),
                )
            refreshSourceList()
        }
    }

    /** Rebuild the Selected files thumbnail list (name + size + remove
     *  per file). Thumbnails decode sampled, off the main thread, and a
     *  row only receives the bitmap tagged with its own file. */
    private fun refreshSourceList() {
        val list = findViewById<LinearLayout>(R.id.sources_list)
        // Fix-all: the old rows' thumbnails were dropped without
        // recycling — every refresh leaked one bitmap per source.
        for (i in 0 until list.childCount) {
            val thumb = list.getChildAt(i).findViewById<ImageView>(R.id.source_thumb)
            (thumb?.drawable as? BitmapDrawable)?.bitmap?.recycle()
            thumb?.setImageDrawable(null)
        }
        list.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (file in sources.toList()) {
            val row = inflater.inflate(R.layout.item_batch_source, list, false)
            row.findViewById<TextView>(R.id.source_name).text = file.name
            row.findViewById<TextView>(R.id.source_size).text =
                FormatUtils.formatSize(file.length())
            val thumbView = row.findViewById<ImageView>(R.id.source_thumb)
            thumbView.tag = file.absolutePath
            lifecycleScope.launch(Dispatchers.IO) {
                val bitmap = decodeThumb(file, 144)
                withContext(Dispatchers.Main) {
                    if (bitmap != null && thumbView.tag == file.absolutePath) {
                        thumbView.setImageBitmap(bitmap)
                    }
                }
            }
            row.findViewById<MaterialButton>(R.id.btn_remove_source).setOnClickListener {
                sources.remove(file)
                updateSourceInfo()
            }
            list.addView(row)
        }
        findViewById<View>(R.id.btn_clear_files).visibility =
            if (sources.isEmpty()) View.GONE else View.VISIBLE
        findViewById<View>(R.id.tv_no_files).visibility =
            if (sources.isEmpty()) View.VISIBLE else View.GONE
    }

    /** Sampled decode of [file] so the thumbnail stays small. Null when
     *  the file is not a readable image. Plain function — no lambda
     *  returns inside. */
    private fun decodeThumb(file: File, targetPx: Int): Bitmap? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                null
            } else {
                var sample = 1
                while (bounds.outWidth / sample > targetPx ||
                    bounds.outHeight / sample > targetPx
                ) {
                    sample *= 2
                }
                val opts = BitmapFactory.Options().apply { inSampleSize = sample }
                BitmapFactory.decodeFile(file.absolutePath, opts)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun selectedFormat(): ImageFormat = when (findViewById<RadioGroup>(R.id.rg_format).checkedRadioButtonId) {
        R.id.rb_png -> ImageFormat.PNG
        R.id.rb_webp -> ImageFormat.WEBP
        else -> ImageFormat.JPEG
    }

    /** One file's outcome in a batch run. */
    private data class BatchFileResult(
        val name: String,
        val outFile: File?,
        val error: String?,
    )

    private fun runBatch() {
        if (sources.isEmpty()) {
            Toast.makeText(this, R.string.batch_no_source, Toast.LENGTH_SHORT).show()
            return
        }
        if (busy) return
        busy = true
        val btnRun = findViewById<MaterialButton>(R.id.btn_run)
        btnRun.isEnabled = false
        val btnPickImages = findViewById<MaterialButton>(R.id.btn_pick_images)
        val btnPickDocument = findViewById<MaterialButton>(R.id.btn_pick_document)
        val btnClear = findViewById<MaterialButton>(R.id.btn_clear_files)
        btnPickImages.isEnabled = false
        btnPickDocument.isEnabled = false
        btnClear.isEnabled = false
        findViewById<View>(R.id.results_card).visibility = View.GONE
        val progressGroup = findViewById<View>(R.id.progress_group)
        val progress = findViewById<ProgressBar>(R.id.progress)
        val tvProgress = findViewById<TextView>(R.id.tv_progress)
        val tvCurrentFile = findViewById<TextView>(R.id.tv_current_file)
        progressGroup.visibility = View.VISIBLE
        progress.max = sources.size
        progress.progress = 0

        val isCompress = findViewById<RadioGroup>(R.id.rg_operation).checkedRadioButtonId == R.id.rb_compress
        val format = selectedFormat()
        val quality = findViewById<SeekBar>(R.id.seek_quality).progress + 1
        val target = FormatUtils.parseSize(findViewById<EditText>(R.id.et_target_size).text.toString())

        lifecycleScope.launch {
            // U-31: one bad file must not abort the run or discard the
            // outputs already finished — every file is attempted and its
            // own result recorded, then all results are shown at the end.
            val results = mutableListOf<BatchFileResult>()
            try {
                for ((index, src) in sources.withIndex()) {
                    tvProgress.text = getString(R.string.batch_progress, index + 1, sources.size)
                    tvCurrentFile.text = getString(R.string.batch_current_file, src.name)
                    val result = try {
                        val out = withContext(Dispatchers.IO) {
                            if (isCompress) {
                                val targetBytes = target ?: (src.length() / 2).coerceAtLeast(10_000)
                                val file = DocumentStore.uniqueExportFile(
                                    this@BatchActivity,
                                    src.nameWithoutExtension.ifEmpty { "image" } + "_compressed",
                                    format.extension,
                                )
                                ImageTools.compressToTargetSize(
                                    this@BatchActivity, src, targetBytes, file, format,
                                )
                                file
                            } else {
                                val file = DocumentStore.uniqueExportFile(
                                    this@BatchActivity,
                                    src.nameWithoutExtension.ifEmpty { "image" },
                                    format.extension,
                                )
                                ImageTools.convertImage(this@BatchActivity, src, format, quality, file)
                                file
                            }
                        }
                        BatchFileResult(src.name, out, null)
                    } catch (e: Exception) {
                        BatchFileResult(src.name, null, e.message ?: getString(R.string.error_convert_failed, ""))
                    }
                    results.add(result)
                    progress.progress = index + 1
                }
                showBatchResults(results)
            } finally {
                busy = false
                btnRun.isEnabled = true
                btnPickImages.isEnabled = true
                btnPickDocument.isEnabled = true
                btnClear.isEnabled = true
                progressGroup.visibility = View.GONE
                val done = results.count { it.outFile != null }
                tvProgress.text = getString(R.string.batch_done, done, sources.size)
            }
        }
    }

    /** U-31, redesigned: per-file results on screen instead of a dialog —
     *  one row per file (done with its real size, or failed with the
     *  reason), a summary line, and Share for the finished outputs.
     *  Finished outputs stay listed and shareable even when other
     *  files failed. */
    private fun showBatchResults(results: List<BatchFileResult>) {
        lastOutputs = results.mapNotNull { it.outFile }
        val done = lastOutputs.size
        findViewById<TextView>(R.id.tv_results_summary).text =
            getString(R.string.batch_done, done, results.size)
        val list = findViewById<LinearLayout>(R.id.results_list)
        list.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (result in results) {
            val row = inflater.inflate(R.layout.item_batch_result, list, false)
            val out = result.outFile
            val statusView = row.findViewById<TextView>(R.id.result_status)
            if (out != null) {
                statusView.text = "✓"
            } else {
                statusView.text = "✕"
                statusView.setTextColor(getColor(R.color.text_secondary))
            }
            row.findViewById<TextView>(R.id.result_name).text = result.name
            row.findViewById<TextView>(R.id.result_detail).text =
                if (out != null) FormatUtils.formatSize(out.length())
                else result.error ?: ""
            list.addView(row)
        }
        findViewById<View>(R.id.btn_share_results).visibility =
            if (lastOutputs.isEmpty()) View.GONE else View.VISIBLE
        findViewById<View>(R.id.results_card).visibility = View.VISIBLE
    }
}
