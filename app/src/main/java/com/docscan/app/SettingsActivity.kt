package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Settings tab: PDF defaults, JPEG quality, storage usage, cache, about.
 * Every setting is read back by the tools that use it.
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var etMargin: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        setSupportActionBar(findViewById(R.id.toolbar))
        title = getString(R.string.settings_title)
        NavHelper.bind(this, findViewById(R.id.bottom_nav), R.id.nav_settings)

        // PDF page size
        val sizeNames = PdfPageSize.values().map { it.label }
        val sizeAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, sizeNames)
        sizeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        val spnSize = findViewById<Spinner>(R.id.spn_pdf_size)
        spnSize.adapter = sizeAdapter
        spnSize.setSelection(Settings.pdfPageSize(this).ordinal)
        spnSize.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long,
            ) {
                Settings.setPdfPageSize(this@SettingsActivity, PdfPageSize.values()[position])
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        val swLandscape = findViewById<SwitchMaterial>(R.id.sw_landscape)
        swLandscape.isChecked = Settings.pdfLandscape(this)
        swLandscape.setOnCheckedChangeListener { _, checked ->
            Settings.setPdfLandscape(this, checked)
        }

        etMargin = findViewById(R.id.et_margin)
        etMargin.setText(Settings.pdfMarginPt(this).toString())
        etMargin.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) saveMargin()
        }

        // OCR language: English, Hindi, or both (Tesseract "eng+hin").
        val ocrLabels = listOf(
            getString(R.string.ocr_lang_english),
            getString(R.string.ocr_lang_hindi),
            getString(R.string.ocr_lang_both),
        )
        val ocrValues = TessDataManager.SUPPORTED_LANGUAGES
        val ocrAdapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, ocrLabels)
        ocrAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        val spnOcr = findViewById<Spinner>(R.id.spn_ocr_lang)
        spnOcr.adapter = ocrAdapter
        spnOcr.setSelection(ocrValues.indexOf(Settings.ocrLanguage(this)).coerceAtLeast(0))
        spnOcr.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long,
            ) {
                Settings.setOcrLanguage(this@SettingsActivity, ocrValues[position])
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        val tvQuality = findViewById<TextView>(R.id.tv_quality_label)
        val seekQuality = findViewById<SeekBar>(R.id.seek_quality)
        fun showQuality(q: Int) {
            tvQuality.text = getString(R.string.settings_quality) + ": $q"
        }
        val startQuality = Settings.jpegQuality(this)
        seekQuality.progress = (startQuality - 10).coerceIn(0, 90)
        showQuality(startQuality)
        seekQuality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val q = progress + 10
                showQuality(q)
                Settings.setJpegQuality(this@SettingsActivity, q)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val tvStorage = findViewById<TextView>(R.id.tv_storage)
        lifecycleScope.launch {
            val (scans, exports, trash) = withContext(Dispatchers.IO) {
                Triple(
                    dirSize(DocumentStore.rootDir(this@SettingsActivity)),
                    dirSize(DocumentStore.exportsDir(this@SettingsActivity)),
                    DocumentStore.trashSizeBytes(this@SettingsActivity),
                )
            }
            tvStorage.text = getString(
                R.string.settings_storage_used,
                FormatUtils.formatSize(scans),
                FormatUtils.formatSize(exports),
                FormatUtils.formatSize(trash),
            )
        }

        findViewById<Button>(R.id.btn_clear_cache).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle(R.string.clear_cache_title)
                .setMessage(R.string.clear_cache_message)
                .setPositiveButton(R.string.delete) { _, _ ->
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            cacheDir.listFiles()?.forEach { it.deleteRecursively() }
                        }
                        Toast.makeText(this@SettingsActivity, R.string.settings_cache_cleared, Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        findViewById<TextView>(R.id.tv_version).text =
            getString(R.string.settings_version, BuildConfig.VERSION_NAME)
    }

    override fun onPause() {
        super.onPause()
        // Persist the margin even when the field never loses focus first
        // (Back, home, or a bottom-nav tap).
        saveMargin()
    }

    /** Save the margin field; tells the user when the value is not a number. */
    private fun saveMargin() {
        val raw = etMargin.text.toString().trim()
        if (raw.isEmpty()) return
        val value = raw.toIntOrNull()
        if (value == null) {
            Toast.makeText(this, R.string.margin_invalid, Toast.LENGTH_SHORT).show()
            return
        }
        Settings.setPdfMarginPt(this, value)
    }

    private fun dirSize(dir: File): Long {
        var total = 0L
        dir.listFiles()?.forEach { f ->
            total += if (f.isDirectory) dirSize(f) else f.length()
        }
        return total
    }

    companion object {
        fun intent(activity: Activity): Intent = Intent(activity, SettingsActivity::class.java)
    }
}
