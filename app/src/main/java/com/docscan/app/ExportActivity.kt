package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Multi-format document export: the one place a scanned document leaves
 * the app. Format choice is PDF (one combined file) or JPEG / PNG / WebP
 * (one file per page). PDF reuses [PdfTools.imagesToPdf] with the saved
 * page-size / orientation / margin prefs; image export reuses
 * [ImageTools.convertImage] per page. Nothing here duplicates the
 * general-purpose [ConvertActivity] — that converts arbitrary gallery
 * images, this exports one document's pages in order.
 *
 * Threading: the form is read once on the main thread; every file is
 * written on Dispatchers.IO and the progress message is updated per page
 * (image mode). One bad page never aborts the run — its failure is
 * recorded and reported, and the pages that did export stay shareable
 * and saveable. Results can be shared, opened, or saved to Downloads.
 */
class ExportActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_DOC_ID = "doc_id"

        fun intent(activity: Activity, docId: String): Intent =
            Intent(activity, ExportActivity::class.java).putExtra(EXTRA_DOC_ID, docId)
    }

    /** Export format. PDF = one combined file; the rest = one file per page. */
    private enum class ExportFormat { PDF, JPEG, PNG, WEBP }

    private lateinit var docId: String
    private var doc: ScannedDocument? = null
    private var outFiles: List<File> = emptyList()
    private var outFormat: ExportFormat = ExportFormat.PDF
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_export)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.export_title)
        docId = intent.getStringExtra(EXTRA_DOC_ID) ?: run { finish(); return }

        val sizeNames = PdfPageSize.values().map { it.label }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, sizeNames)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        val spnSize = findViewById<Spinner>(R.id.spn_export_page_size)
        spnSize.adapter = adapter
        spnSize.setSelection(Settings.pdfPageSize(this).ordinal)
        findViewById<RadioGroup>(R.id.rg_export_orientation).check(
            if (Settings.pdfLandscape(this)) R.id.rb_export_landscape else R.id.rb_export_portrait,
        )
        findViewById<EditText>(R.id.et_export_margin).setText(Settings.pdfMarginPt(this).toString())

        val tvQuality = findViewById<TextView>(R.id.tv_export_quality_label)
        val seekQuality = findViewById<SeekBar>(R.id.seek_export_quality)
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

        val rgFormat = findViewById<RadioGroup>(R.id.rg_export_format)
        fun syncFormatVisibility() {
            val format = selectedFormat()
            val isPdf = format == ExportFormat.PDF
            findViewById<View>(R.id.group_pdf_options).visibility =
                if (isPdf) View.VISIBLE else View.GONE
            findViewById<View>(R.id.group_image_options).visibility =
                if (isPdf) View.GONE else View.VISIBLE
            // PNG has no lossy quality — the slider would be silently
            // ignored there, so hide it for PNG only.
            val qualityVis = if (format == ExportFormat.JPEG || format == ExportFormat.WEBP) {
                View.VISIBLE
            } else {
                View.GONE
            }
            findViewById<View>(R.id.row_quality).visibility = qualityVis
        }
        rgFormat.setOnCheckedChangeListener { _, _ -> syncFormatVisibility() }
        syncFormatVisibility()

        // U-30 pattern (as in PdfExportActivity): Export stays disabled
        // until the document has loaded — tapping it earlier would be a
        // silent no-op (doc == null).
        val btnExport = findViewById<MaterialButton>(R.id.btn_export)
        btnExport.isEnabled = false
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                DocumentStore.loadDocument(this@ExportActivity, docId)
            }
            if (loaded == null || loaded.pages.isEmpty()) {
                Toast.makeText(this@ExportActivity, R.string.error_no_pages, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            doc = loaded
            findViewById<TextView>(R.id.tv_export_doc_info).text =
                resources.getQuantityString(
                    R.plurals.review_title_pages, loaded.pages.size, loaded.name, loaded.pages.size,
                )
            btnExport.isEnabled = true
        }

        btnExport.setOnClickListener { runExport() }
        findViewById<MaterialButton>(R.id.btn_export_share).setOnClickListener { shareOutputs() }
        findViewById<MaterialButton>(R.id.btn_export_downloads).setOnClickListener { saveToDownloads() }
        findViewById<MaterialButton>(R.id.btn_export_open).setOnClickListener { openOutput() }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun selectedFormat(): ExportFormat =
        when (findViewById<RadioGroup>(R.id.rg_export_format).checkedRadioButtonId) {
            R.id.rb_fmt_jpeg -> ExportFormat.JPEG
            R.id.rb_fmt_png -> ExportFormat.PNG
            R.id.rb_fmt_webp -> ExportFormat.WEBP
            else -> ExportFormat.PDF
        }

    private fun mimeFor(format: ExportFormat): String = when (format) {
        ExportFormat.PDF -> "application/pdf"
        ExportFormat.JPEG -> ImageFormat.JPEG.mime
        ExportFormat.PNG -> ImageFormat.PNG.mime
        ExportFormat.WEBP -> ImageFormat.WEBP.mime
    }

    /** Read the whole form on the main thread. Call before any background work. */
    private fun readForm(): ExportForm {
        val format = selectedFormat()
        return ExportForm(
            format = format,
            pageSize = PdfPageSize.values()[findViewById<Spinner>(R.id.spn_export_page_size).selectedItemPosition],
            landscape = findViewById<RadioGroup>(R.id.rg_export_orientation)
                .checkedRadioButtonId == R.id.rb_export_landscape,
            margin = (findViewById<EditText>(R.id.et_export_margin).text.toString().toIntOrNull()
                ?: Settings.pdfMarginPt(this)).coerceIn(0, 144),
            quality = findViewById<SeekBar>(R.id.seek_export_quality).progress + 1,
        )
    }

    private data class ExportForm(
        val format: ExportFormat,
        val pageSize: PdfPageSize,
        val landscape: Boolean,
        val margin: Int,
        val quality: Int,
    )

    private fun runExport() {
        val d = doc ?: return
        if (busy) return
        busy = true
        val btnExport = findViewById<MaterialButton>(R.id.btn_export)
        btnExport.isEnabled = false
        val form = readForm()
        outFormat = form.format
        // Persist the PDF prefs, like PdfExportActivity does, so the next
        // export (here or there) starts from the same settings.
        if (form.format == ExportFormat.PDF) {
            Settings.setPdfPageSize(this, form.pageSize)
            Settings.setPdfLandscape(this, form.landscape)
            Settings.setPdfMarginPt(this, form.margin)
        }
        val progress = ProgressDialog.show(
            this, getString(R.string.export_title), getString(R.string.export_exporting),
        )
        val progressMessage = progress.findViewById<TextView>(R.id.progress_message)
        lifecycleScope.launch {
            val outputs = mutableListOf<File>()
            val failures = mutableListOf<String>()
            try {
                if (form.format == ExportFormat.PDF) {
                    val out = withContext(Dispatchers.IO) {
                        val file = DocumentStore.uniqueExportFile(this@ExportActivity, d.name, "pdf")
                        val pages = d.pages.map {
                            DocumentStore.pageFile(this@ExportActivity, d.id, it.fileName)
                        }
                        PdfTools.imagesToPdf(
                            this@ExportActivity, pages, file,
                            PdfOptions(
                                pageSize = form.pageSize,
                                landscape = form.landscape,
                                marginPt = form.margin,
                                jpegQuality = form.quality,
                            ),
                        )
                        file
                    }
                    outputs.add(out)
                } else {
                    val imgFormat = when (form.format) {
                        ExportFormat.JPEG -> ImageFormat.JPEG
                        ExportFormat.PNG -> ImageFormat.PNG
                        else -> ImageFormat.WEBP
                    }
                    // One bad page must not abort the run or discard the
                    // pages already exported (BatchActivity pattern).
                    d.pages.forEachIndexed { index, page ->
                        progressMessage?.text =
                            getString(R.string.export_page_progress, index + 1, d.pages.size)
                        try {
                            val out = withContext(Dispatchers.IO) {
                                val file = DocumentStore.uniqueExportFile(
                                    this@ExportActivity,
                                    getString(R.string.export_page_name, d.name, index + 1),
                                    imgFormat.extension,
                                )
                                ImageTools.convertImage(
                                    this@ExportActivity,
                                    DocumentStore.pageFile(this@ExportActivity, d.id, page.fileName),
                                    imgFormat,
                                    form.quality,
                                    file,
                                )
                                file
                            }
                            outputs.add(out)
                        } catch (e: Exception) {
                            failures.add(
                                getString(R.string.export_file_failed, index + 1, e.message ?: ""),
                            )
                        }
                    }
                }
            } catch (e: Exception) {
                // PDF-path failure (or anything unexpected): nothing was
                // produced, so this is a whole-export failure.
                failures.add(e.message ?: "")
            } finally {
                progress.dismiss()
                busy = false
                btnExport.isEnabled = true
            }
            if (outputs.isEmpty()) {
                Toast.makeText(
                    this@ExportActivity,
                    getString(R.string.export_failed, failures.firstOrNull() ?: ""),
                    Toast.LENGTH_LONG,
                ).show()
                return@launch
            }
            outFiles = outputs
            findViewById<TextView>(R.id.tv_export_result).text =
                getString(R.string.export_done, outputs.size, FormatUtils.formatSize(outputs.sumOf { it.length() }))
            findViewById<MaterialButton>(R.id.btn_export_share).visibility = View.VISIBLE
            findViewById<MaterialButton>(R.id.btn_export_downloads).visibility = View.VISIBLE
            findViewById<MaterialButton>(R.id.btn_export_open).visibility =
                if (outputs.size == 1) View.VISIBLE else View.GONE
            // Reveal the result line: it sits at the bottom of the scroll
            // content and could otherwise sit half-clipped below the fold.
            val scrollView = findViewById<ScrollView>(R.id.scroll_export)
            scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
            if (failures.isNotEmpty()) {
                AlertDialog.Builder(this@ExportActivity)
                    .setTitle(R.string.export_title)
                    .setMessage(
                        getString(R.string.export_partial, outputs.size, d.pages.size) +
                            "\n\n" + failures.joinToString("\n"),
                    )
                    .setPositiveButton(R.string.close, null)
                    .show()
            }
        }
    }

    private fun shareOutputs() {
        if (outFiles.isEmpty()) return
        val mime = mimeFor(outFormat)
        if (outFiles.size == 1) {
            ShareHelper.shareFile(this, outFiles[0], mime, doc?.name ?: outFiles[0].name)
        } else {
            ShareHelper.shareFiles(this, outFiles, mime, doc?.name ?: "DocScan")
        }
    }

    private fun saveToDownloads() {
        if (outFiles.isEmpty()) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Toast.makeText(this, R.string.downloads_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        val mime = mimeFor(outFormat)
        lifecycleScope.launch {
            var saved = 0
            withContext(Dispatchers.IO) {
                outFiles.forEach { file ->
                    if (ShareHelper.saveToDownloads(this@ExportActivity, file, file.name, mime) != null) {
                        saved++
                    }
                }
            }
            Toast.makeText(
                this@ExportActivity,
                if (saved == outFiles.size) getString(R.string.saved_downloads)
                else getString(R.string.export_saved_some, saved, outFiles.size),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun openOutput() {
        val file = outFiles.firstOrNull() ?: return
        ShareHelper.openFile(this, file, mimeFor(outFormat))
    }
}
