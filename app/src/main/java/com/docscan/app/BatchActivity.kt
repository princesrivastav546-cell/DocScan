package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.EditText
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
                getString(R.string.source_info, sources.size, FormatUtils.formatSize(total))
        }
    }

    private fun selectedFormat(): ImageFormat = when (findViewById<RadioGroup>(R.id.rg_format).checkedRadioButtonId) {
        R.id.rb_png -> ImageFormat.PNG
        R.id.rb_webp -> ImageFormat.WEBP
        else -> ImageFormat.JPEG
    }

    private fun runBatch() {
        if (sources.isEmpty()) {
            Toast.makeText(this, R.string.batch_no_source, Toast.LENGTH_SHORT).show()
            return
        }
        if (busy) return
        busy = true
        val progress = findViewById<ProgressBar>(R.id.progress)
        val tvProgress = findViewById<TextView>(R.id.tv_progress)
        progress.visibility = View.VISIBLE
        progress.max = sources.size
        progress.progress = 0

        val isCompress = findViewById<RadioGroup>(R.id.rg_operation).checkedRadioButtonId == R.id.rb_compress
        val format = selectedFormat()
        val quality = findViewById<SeekBar>(R.id.seek_quality).progress + 1
        val target = FormatUtils.parseSize(findViewById<EditText>(R.id.et_target_size).text.toString())

        lifecycleScope.launch {
            val outputs = mutableListOf<File>()
            var done = 0
            try {
                for ((index, src) in sources.withIndex()) {
                    tvProgress.text = getString(R.string.batch_progress, index + 1, sources.size)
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
                    outputs.add(out)
                    done++
                    progress.progress = done
                }
                AlertDialog.Builder(this@BatchActivity)
                    .setTitle(R.string.batch_title)
                    .setMessage(getString(R.string.batch_done, done, sources.size))
                    .setPositiveButton(R.string.share) { _, _ ->
                        ShareHelper.shareFiles(this@BatchActivity, outputs, "image/*", "DocScan")
                    }
                    .setNegativeButton(R.string.close, null)
                    .show()
            } catch (e: Exception) {
                Toast.makeText(
                    this@BatchActivity,
                    getString(R.string.error_convert_failed, e.message ?: ""),
                    Toast.LENGTH_LONG,
                ).show()
            } finally {
                busy = false
                progress.visibility = View.GONE
                tvProgress.text = getString(R.string.batch_done, done, sources.size)
            }
        }
    }
}
