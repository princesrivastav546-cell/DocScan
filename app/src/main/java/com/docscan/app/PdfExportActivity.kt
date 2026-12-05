package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Export one document as PDF: page size (A4/A3/Letter/Legal), orientation,
 * margins, optional password and watermark. The result can be shared,
 * opened, or saved to Downloads.
 */
class PdfExportActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_DOC_ID = "doc_id"

        fun intent(activity: Activity, docId: String): Intent =
            Intent(activity, PdfExportActivity::class.java).putExtra(EXTRA_DOC_ID, docId)
    }

    private lateinit var docId: String
    private var doc: ScannedDocument? = null
    private var outFile: File? = null
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_pdf_export)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.pdf_export_title)
        docId = intent.getStringExtra(EXTRA_DOC_ID) ?: run { finish(); return }

        val sizeNames = PdfPageSize.values().map { it.label }
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, sizeNames)
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        val spnSize = findViewById<Spinner>(R.id.spn_page_size)
        spnSize.adapter = adapter
        spnSize.setSelection(Settings.pdfPageSize(this).ordinal)
        findViewById<RadioGroup>(R.id.rg_orientation).check(
            if (Settings.pdfLandscape(this)) R.id.rb_landscape else R.id.rb_portrait,
        )
        findViewById<EditText>(R.id.et_margin).setText(Settings.pdfMarginPt(this).toString())

        // U-30: Create stays disabled until the document has loaded —
        // tapping it earlier was a silent no-op (doc == null).
        val btnCreate = findViewById<MaterialButton>(R.id.btn_create)
        btnCreate.isEnabled = false
        lifecycleScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                DocumentStore.loadDocument(this@PdfExportActivity, docId)
            }
            if (loaded == null || loaded.pages.isEmpty()) {
                Toast.makeText(this@PdfExportActivity, R.string.error_no_pages, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            doc = loaded
            findViewById<TextView>(R.id.tv_doc_info).text =
                resources.getQuantityString(
                    R.plurals.review_title_pages, loaded.pages.size, loaded.name, loaded.pages.size,
                )
            btnCreate.isEnabled = true
        }

        findViewById<MaterialButton>(R.id.btn_create).setOnClickListener { createPdf() }
        findViewById<MaterialButton>(R.id.btn_share).setOnClickListener {
            outFile?.let { ShareHelper.shareFile(this, it, "application/pdf", doc?.name ?: it.name) }
        }
        findViewById<MaterialButton>(R.id.btn_downloads).setOnClickListener { saveToDownloads() }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun createPdf() {
        val d = doc ?: return
        if (busy) return
        busy = true
        // U-28: Create is disabled while the PDF is being built (the
        // progress dialog already shows; the button must not look tappable).
        findViewById<MaterialButton>(R.id.btn_create).isEnabled = false
        val progress = ProgressDialog.show(
            this, getString(R.string.pdf_export_title), getString(R.string.pdf_creating),
        )
        lifecycleScope.launch {
            try {
                val pageSize = PdfPageSize.values()[findViewById<Spinner>(R.id.spn_page_size).selectedItemPosition]
                val landscape =
                    findViewById<RadioGroup>(R.id.rg_orientation).checkedRadioButtonId == R.id.rb_landscape
                val margin = (findViewById<EditText>(R.id.et_margin).text.toString().toIntOrNull()
                    ?: Settings.pdfMarginPt(this@PdfExportActivity)).coerceIn(0, 144)
                val password = findViewById<EditText>(R.id.et_password).text.toString().trim()
                val watermark = findViewById<EditText>(R.id.et_watermark).text.toString().trim()
                Settings.setPdfPageSize(this@PdfExportActivity, pageSize)
                Settings.setPdfLandscape(this@PdfExportActivity, landscape)
                Settings.setPdfMarginPt(this@PdfExportActivity, margin)
                val file = withContext(Dispatchers.IO) {
                    val out = DocumentStore.uniqueExportFile(this@PdfExportActivity, d.name, "pdf")
                    val pages = d.pages.map {
                        DocumentStore.pageFile(this@PdfExportActivity, d.id, it.fileName)
                    }
                    PdfTools.imagesToPdf(
                        this@PdfExportActivity, pages, out,
                        PdfOptions(
                            pageSize = pageSize,
                            landscape = landscape,
                            marginPt = margin,
                            jpegQuality = Settings.jpegQuality(this@PdfExportActivity),
                            password = password.ifEmpty { null },
                            watermark = watermark.ifEmpty { null },
                        ),
                    )
                    out
                }
                outFile = file
                findViewById<TextView>(R.id.tv_result).text =
                    getString(R.string.pdf_created, FormatUtils.formatSize(file.length()))
                findViewById<MaterialButton>(R.id.btn_share).visibility = View.VISIBLE
                findViewById<MaterialButton>(R.id.btn_downloads).visibility = View.VISIBLE
            } catch (e: Exception) {
                Toast.makeText(
                    this@PdfExportActivity,
                    getString(R.string.error_pdf_failed, e.message ?: ""),
                    Toast.LENGTH_LONG,
                ).show()
            } finally {
                progress.dismiss()
                busy = false
                findViewById<MaterialButton>(R.id.btn_create).isEnabled = true
            }
        }
    }

    private fun saveToDownloads() {
        val file = outFile ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Toast.makeText(this, R.string.downloads_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            val uri = withContext(Dispatchers.IO) {
                ShareHelper.saveToDownloads(this@PdfExportActivity, file, file.name, "application/pdf")
            }
            Toast.makeText(
                this@PdfExportActivity,
                if (uri != null) getString(R.string.saved_downloads) else getString(R.string.error_save_downloads),
                Toast.LENGTH_LONG,
            ).show()
        }
    }
}
