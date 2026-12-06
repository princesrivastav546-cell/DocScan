package com.docscan.app

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Settings tab: PDF defaults, JPEG quality, storage usage, cache, about.
 * Every setting is read back by the tools that use it.
 *
 * Hosted by [MainActivity]; the fragment instance is added once and
 * shown/hidden, never recreated on tab switches.
 */
class SettingsFragment : Fragment() {

    private lateinit var etMargin: EditText

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_settings, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ctx = requireContext()

        // Appearance: grid/list layout of the Documents tab.
        val swGrid = view.findViewById<SwitchMaterial>(R.id.sw_grid_view)
        swGrid.isChecked = Settings.gridView(ctx)
        swGrid.setOnCheckedChangeListener { _, checked ->
            Settings.setGridView(requireContext(), checked)
        }

        // Appearance: theme mode (System / Light / Dark) + accent colour.
        // Changing either recreates the host activity so
        // ThemeHelper.applyTheme (first line of onCreate) picks the new
        // pref up immediately. The checked radio is set before the
        // listener is attached, so setup never fires a change; the guard
        // below also skips a tap on the already-active option.
        val rgThemeMode = view.findViewById<RadioGroup>(R.id.rg_theme_mode)
        when (Settings.themeMode(ctx)) {
            Settings.ThemeMode.LIGHT -> rgThemeMode.check(R.id.rb_theme_light)
            Settings.ThemeMode.DARK -> rgThemeMode.check(R.id.rb_theme_dark)
            else -> rgThemeMode.check(R.id.rb_theme_system)
        }
        rgThemeMode.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.rb_theme_light -> Settings.ThemeMode.LIGHT
                R.id.rb_theme_dark -> Settings.ThemeMode.DARK
                else -> Settings.ThemeMode.SYSTEM
            }
            if (mode != Settings.themeMode(requireContext())) {
                Settings.setThemeMode(requireContext(), mode)
                requireActivity().recreate()
            }
        }

        val rgAccent = view.findViewById<RadioGroup>(R.id.rg_accent)
        when (Settings.accentColor(ctx)) {
            Settings.AccentColor.SAGE -> rgAccent.check(R.id.rb_accent_sage)
            Settings.AccentColor.TERRACOTTA -> rgAccent.check(R.id.rb_accent_terracotta)
            else -> rgAccent.check(R.id.rb_accent_olive)
        }
        rgAccent.setOnCheckedChangeListener { _, checkedId ->
            val accent = when (checkedId) {
                R.id.rb_accent_sage -> Settings.AccentColor.SAGE
                R.id.rb_accent_terracotta -> Settings.AccentColor.TERRACOTTA
                else -> Settings.AccentColor.OLIVE
            }
            if (accent != Settings.accentColor(requireContext())) {
                Settings.setAccentColor(requireContext(), accent)
                requireActivity().recreate()
            }
        }

        // Scanning defaults: the scanner starts in this state; its
        // in-scanner toggles still change them for the session only.
        val swAutoScan = view.findViewById<SwitchMaterial>(R.id.sw_autoscan_default)
        swAutoScan.isChecked = Settings.autoScanDefault(ctx)
        swAutoScan.setOnCheckedChangeListener { _, checked ->
            Settings.setAutoScanDefault(requireContext(), checked)
        }

        val swFlash = view.findViewById<SwitchMaterial>(R.id.sw_flash_default)
        swFlash.isChecked = Settings.flashDefault(ctx)
        swFlash.setOnCheckedChangeListener { _, checked ->
            Settings.setFlashDefault(requireContext(), checked)
        }

        // PDF page size
        val sizeNames = PdfPageSize.values().map { it.label }
        val sizeAdapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_item, sizeNames)
        sizeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        val spnSize = view.findViewById<Spinner>(R.id.spn_pdf_size)
        spnSize.adapter = sizeAdapter
        spnSize.setSelection(Settings.pdfPageSize(ctx).ordinal)
        spnSize.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?, v: android.view.View?, position: Int, id: Long,
            ) {
                Settings.setPdfPageSize(requireContext(), PdfPageSize.values()[position])
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        val swLandscape = view.findViewById<SwitchMaterial>(R.id.sw_landscape)
        swLandscape.isChecked = Settings.pdfLandscape(ctx)
        swLandscape.setOnCheckedChangeListener { _, checked ->
            Settings.setPdfLandscape(requireContext(), checked)
        }

        etMargin = view.findViewById(R.id.et_margin)
        etMargin.setText(Settings.pdfMarginPt(ctx).toString())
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
        val ocrAdapter = ArrayAdapter(ctx, android.R.layout.simple_spinner_item, ocrLabels)
        ocrAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        val spnOcr = view.findViewById<Spinner>(R.id.spn_ocr_lang)
        spnOcr.adapter = ocrAdapter
        spnOcr.setSelection(ocrValues.indexOf(Settings.ocrLanguage(ctx)).coerceAtLeast(0))
        spnOcr.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?, v: android.view.View?, position: Int, id: Long,
            ) {
                Settings.setOcrLanguage(requireContext(), ocrValues[position])
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }

        val tvQuality = view.findViewById<TextView>(R.id.tv_quality_label)
        val seekQuality = view.findViewById<SeekBar>(R.id.seek_quality)
        fun showQuality(q: Int) {
            tvQuality.text = getString(R.string.settings_quality) + ": $q"
        }
        val startQuality = Settings.jpegQuality(ctx)
        seekQuality.progress = (startQuality - 10).coerceIn(0, 90)
        showQuality(startQuality)
        seekQuality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val q = progress + 10
                showQuality(q)
                Settings.setJpegQuality(requireContext(), q)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        // PDF compression quality: default for the compress SeekBar in
        // PDF Tools (worker 3 reads Settings.pdfCompressQuality there).
        val tvCompressQuality = view.findViewById<TextView>(R.id.tv_compress_quality_label)
        val seekCompressQuality = view.findViewById<SeekBar>(R.id.seek_compress_quality)
        fun showCompressQuality(q: Int) {
            tvCompressQuality.text = getString(R.string.settings_pdf_compress_quality) + ": $q"
        }
        val startCompressQuality = Settings.pdfCompressQuality(ctx)
        seekCompressQuality.progress = (startCompressQuality - 10).coerceIn(0, 90)
        showCompressQuality(startCompressQuality)
        seekCompressQuality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val q = progress + 10
                showCompressQuality(q)
                Settings.setPdfCompressQuality(requireContext(), q)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        val tvStorage = view.findViewById<TextView>(R.id.tv_storage)
        viewLifecycleOwner.lifecycleScope.launch {
            val appCtx = ctx.applicationContext
            val (scans, exports, trash) = withContext(Dispatchers.IO) {
                Triple(
                    dirSize(DocumentStore.rootDir(appCtx)),
                    dirSize(DocumentStore.exportsDir(appCtx)),
                    DocumentStore.trashSizeBytes(appCtx),
                )
            }
            if (!isAdded) return@launch
            tvStorage.text = getString(
                R.string.settings_storage_used,
                FormatUtils.formatSize(scans),
                FormatUtils.formatSize(exports),
                FormatUtils.formatSize(trash),
            )
        }

        view.findViewById<Button>(R.id.btn_clear_cache).setOnClickListener {
            AlertDialog.Builder(ctx)
                .setTitle(R.string.clear_cache_title)
                .setMessage(R.string.clear_cache_message)
                .setPositiveButton(R.string.delete) { _, _ ->
                    viewLifecycleOwner.lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            ctx.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
                        }
                        Toast.makeText(ctx, R.string.settings_cache_cleared, Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        view.findViewById<TextView>(R.id.tv_version).text =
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
        if (!::etMargin.isInitialized) return
        val raw = etMargin.text.toString().trim()
        if (raw.isEmpty()) return
        val value = raw.toIntOrNull()
        if (value == null) {
            Toast.makeText(requireContext(), R.string.margin_invalid, Toast.LENGTH_SHORT).show()
            return
        }
        Settings.setPdfMarginPt(requireContext(), value)
    }

    private fun dirSize(dir: File): Long {
        var total = 0L
        dir.listFiles()?.forEach { f ->
            total += if (f.isDirectory) dirSize(f) else f.length()
        }
        return total
    }
}
