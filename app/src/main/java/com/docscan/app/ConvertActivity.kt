package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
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
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * Image converter + resize + DPI + target size + watermark.
 * Source: gallery images and/or all pages of a document. Output goes to
 * the exports folder; every size shown is measured, never guessed.
 *
 * Threading: the form is read once on the main thread into [FormSettings]
 * and only that snapshot travels to background work — background code never
 * touches views.
 */
class ConvertActivity : AppCompatActivity() {

    companion object {
        private const val EXTRA_PRESELECT_RESIZE = "preselect_resize"

        fun intent(activity: Activity, preselectResize: Boolean = false): Intent =
            Intent(activity, ConvertActivity::class.java).apply {
                putExtra(EXTRA_PRESELECT_RESIZE, preselectResize)
            }
    }

    /** One snapshot of the form, read on the main thread. */
    private data class FormSettings(
        val format: ImageFormat,
        val isPdf: Boolean,
        val quality: Int,
        val targetBytes: Long?,
        val dpi: Int?,
        val watermark: String,
        val resizeEnabled: Boolean,
        val percentMode: Boolean,
        val percent: Int,
        val width: Int?,
        val height: Int?,
        val keepAspect: Boolean,
    )

    private val sources = mutableListOf<File>()
    private var busy = false
    /**
     * Bitmaps currently shown in img_preview. The ImageView is shared by
     * the source thumbnail and the convert preview; each setter recycles
     * the bitmap it replaces (and the other one, which is no longer
     * displayed), and onDestroy frees whichever is showing — a replaced
     * preview used to stay allocated, up to ~2000px, on every tap.
     */
    private var sourceThumb: Bitmap? = null
    private var previewBitmap: Bitmap? = null

    override fun onDestroy() {
        super.onDestroy()
        sourceThumb?.recycle()
        sourceThumb = null
        previewBitmap?.recycle()
        previewBitmap = null
    }

    private val pickImagesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) { uris.mapNotNull { copyUriToCache(it) } }
            if (files.isEmpty()) {
                Toast.makeText(this@ConvertActivity, R.string.no_image_loaded, Toast.LENGTH_LONG).show()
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
            val out = File(cacheDir, "convert_${System.currentTimeMillis()}_${(0..9999).random()}$ext")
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
        setContentView(R.layout.activity_convert)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.convert_title)

        val cbResize = findViewById<CheckBox>(R.id.cb_resize)
        val rgMode = findViewById<RadioGroup>(R.id.rg_resize_mode)
        val etPercent = findViewById<EditText>(R.id.et_percent)
        val rowPixels = findViewById<View>(R.id.row_pixels)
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

        if (intent.getBooleanExtra(EXTRA_PRESELECT_RESIZE, false)) cbResize.isChecked = true
        fun syncResizeVisibility() {
            val on = cbResize.isChecked
            val percentMode = rgMode.checkedRadioButtonId == R.id.rb_percent
            rgMode.visibility = if (on) View.VISIBLE else View.GONE
            etPercent.visibility = if (on && percentMode) View.VISIBLE else View.GONE
            rowPixels.visibility = if (on && !percentMode) View.VISIBLE else View.GONE
            // "Keep aspect ratio" only means something for pixel resize:
            // in Percent mode the aspect is always kept, so hide it there.
            findViewById<View>(R.id.cb_keep_aspect).visibility =
                if (on && !percentMode) View.VISIBLE else View.GONE
        }
        cbResize.setOnCheckedChangeListener { _, _ -> syncResizeVisibility() }
        rgMode.setOnCheckedChangeListener { _, _ -> syncResizeVisibility() }
        syncResizeVisibility()

        // U-23: hide fields the selected format ignores. In PDF mode DPI
        // and target size do nothing (they only apply to image output), and
        // the quality slider is not a PDF setting — the PDF pages are
        // written at the slider's current value as JPEG pages, but the user
        // cannot meaningfully tune PDF quality from it — so hide all three
        // rather than let the user set values that are silently ignored.
        // (readForm still reads the slider's current value for PDF mode.)
        val rgFormat = findViewById<RadioGroup>(R.id.rg_format)
        fun syncFormatVisibility() {
            val isPdf = rgFormat.checkedRadioButtonId == R.id.rb_pdf
            val vis = if (isPdf) View.GONE else View.VISIBLE
            tvQuality.visibility = vis
            seekQuality.visibility = vis
            findViewById<View>(R.id.tv_dpi_label).visibility = vis
            findViewById<View>(R.id.et_dpi).visibility = vis
            findViewById<View>(R.id.tv_target_size_label).visibility = vis
            findViewById<View>(R.id.et_target_size).visibility = vis
        }
        rgFormat.setOnCheckedChangeListener { _, _ -> syncFormatVisibility() }
        syncFormatVisibility()

        findViewById<MaterialButton>(R.id.btn_pick_images).setOnClickListener {
            pickImagesLauncher.launch(arrayOf("image/*"))
        }
        findViewById<MaterialButton>(R.id.btn_pick_document).setOnClickListener { pickDocument() }
        findViewById<MaterialButton>(R.id.btn_preview).setOnClickListener { preview() }
        findViewById<MaterialButton>(R.id.btn_save).setOnClickListener { saveAll() }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun pickDocument() {
        lifecycleScope.launch {
            val docs = withContext(Dispatchers.IO) { DocumentStore.listDocuments(this@ConvertActivity) }
            if (docs.isEmpty()) {
                Toast.makeText(this@ConvertActivity, R.string.empty_docs_text, Toast.LENGTH_LONG).show()
                return@launch
            }
            val names = docs.map { "${it.name} (${it.pages.size})" }.toTypedArray()
            AlertDialog.Builder(this@ConvertActivity)
                .setTitle(R.string.pick_document_title)
                .setItems(names) { _, which ->
                    val doc = docs[which]
                    sources.clear()
                    sources.addAll(
                        doc.pages.map { DocumentStore.pageFile(this@ConvertActivity, doc.id, it.fileName) },
                    )
                    updateSourceInfo()
                }
                .show()
        }
    }

    private fun updateSourceInfo() {
        lifecycleScope.launch {
            val (total, first) = withContext(Dispatchers.IO) {
                sources.sumOf { it.length() } to sources.firstOrNull()
            }
            findViewById<TextView>(R.id.tv_source_info).text =
                getString(R.string.source_info, sources.size, FormatUtils.formatSize(total))
            val thumb = first?.let {
                withContext(Dispatchers.IO) { Bitmaps.decodeThumbnail(it, 600) }
            }
            // The preview ImageView is shared with preview(): free both
            // previously shown bitmaps before showing the new thumbnail.
            previewBitmap?.recycle()
            previewBitmap = null
            sourceThumb?.recycle()
            sourceThumb = thumb
            findViewById<ImageView>(R.id.img_preview).setImageBitmap(thumb)
        }
    }

    /** Read the whole form on the main thread. Call before any background work. */
    private fun readForm(): FormSettings {
        val formatId = findViewById<RadioGroup>(R.id.rg_format).checkedRadioButtonId
        return FormSettings(
            format = when (formatId) {
                R.id.rb_png -> ImageFormat.PNG
                R.id.rb_webp -> ImageFormat.WEBP
                else -> ImageFormat.JPEG
            },
            isPdf = formatId == R.id.rb_pdf,
            quality = findViewById<SeekBar>(R.id.seek_quality).progress + 1,
            targetBytes = FormatUtils.parseSize(
                findViewById<EditText>(R.id.et_target_size).text.toString(),
            ),
            dpi = findViewById<EditText>(R.id.et_dpi).text.toString().trim().toIntOrNull(),
            watermark = findViewById<EditText>(R.id.et_watermark).text.toString().trim(),
            resizeEnabled = findViewById<CheckBox>(R.id.cb_resize).isChecked,
            percentMode = findViewById<RadioGroup>(R.id.rg_resize_mode).checkedRadioButtonId == R.id.rb_percent,
            percent = findViewById<EditText>(R.id.et_percent).text.toString().toIntOrNull() ?: 100,
            width = findViewById<EditText>(R.id.et_width).text.toString().toIntOrNull(),
            height = findViewById<EditText>(R.id.et_height).text.toString().toIntOrNull(),
            keepAspect = findViewById<CheckBox>(R.id.cb_keep_aspect).isChecked,
        )
    }

    /** Load + resize + watermark one source into a ready-to-encode bitmap. */
    private fun prepareBitmap(src: File, settings: FormSettings, applyWatermark: Boolean = true): Bitmap? {
        val loaded = Bitmaps.loadForEdit(this, src.absolutePath, 4000) ?: return null
        var bmp = loaded
        if (settings.resizeEnabled) {
            val resized = resizeBitmap(bmp, settings)
                ?: throw IllegalArgumentException(getString(R.string.error_resize_invalid))
            if (resized !== bmp) {
                bmp.recycle()
                bmp = resized
            }
        }
        if (applyWatermark && settings.watermark.isNotEmpty()) {
            val marked = ImageTools.applyTextWatermark(bmp, settings.watermark)
            if (marked !== bmp) {
                bmp.recycle()
                bmp = marked
            }
        }
        return bmp
    }

    /** Resize [bmp] per [settings]; null when the settings are invalid. */
    private fun resizeBitmap(bmp: Bitmap, settings: FormSettings): Bitmap? {
        return try {
            if (settings.percentMode) {
                if (settings.percent !in 1..500) return null
                val w = (bmp.width * settings.percent / 100f).toInt().coerceAtLeast(1)
                val h = (bmp.height * settings.percent / 100f).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(bmp, w, h, true)
            } else {
                val w = settings.width
                val h = settings.height
                if (w == null || h == null || w <= 0 || h <= 0) return null
                val (tw, th) = if (settings.keepAspect) {
                    val scale = minOf(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
                    (bmp.width * scale).toInt().coerceAtLeast(1) to
                        (bmp.height * scale).toInt().coerceAtLeast(1)
                } else {
                    w to h
                }
                Bitmap.createScaledBitmap(bmp, tw, th, true)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Encode [bitmap] per [settings]; returns bytes + the quality actually used. */
    private fun encodeBitmap(bitmap: Bitmap, settings: FormSettings): Pair<ByteArray, Int> {
        val format = settings.format
        val targetBytes = settings.targetBytes
        if (targetBytes == null || format == ImageFormat.PNG) {
            val bytes = ByteArrayOutputStream().also { out ->
                bitmap.compress(ImageTools.compressFormat(format), settings.quality, out)
            }.toByteArray()
            return bytes to settings.quality
        }
        var cur = bitmap
        var usedQuality = settings.quality
        var result: ByteArray? = null
        for (round in 0 until 6) {
            var q = settings.quality
            while (q >= 25) {
                val bytes = ByteArrayOutputStream().also { out ->
                    cur.compress(ImageTools.compressFormat(format), q, out)
                }.toByteArray()
                if (bytes.size <= targetBytes) {
                    result = bytes
                    usedQuality = q
                    break
                }
                q -= 7
            }
            if (result != null) break
            val w = (cur.width * 0.8f).toInt().coerceAtLeast(100)
            val h = (cur.height * 0.8f).toInt().coerceAtLeast(100)
            if (w >= cur.width && h >= cur.height) break
            val scaled = Bitmap.createScaledBitmap(cur, w, h, true)
            if (cur !== bitmap) cur.recycle()
            cur = scaled
            usedQuality = 25
        }
        val bytes = result ?: ByteArrayOutputStream().also { out ->
            cur.compress(ImageTools.compressFormat(format), 25, out)
        }.toByteArray().also { usedQuality = 25 }
        if (cur !== bitmap) cur.recycle()
        return bytes to usedQuality
    }

    /** Error message for the form, or null when the form is valid. */
    private fun formError(settings: FormSettings): String? {
        if (settings.resizeEnabled) {
            val resizeOk = if (settings.percentMode) {
                settings.percent in 1..500
            } else {
                val w = settings.width
                val h = settings.height
                w != null && h != null && w > 0 && h > 0
            }
            if (!resizeOk) return getString(R.string.error_resize_invalid)
        }
        val dpi = settings.dpi
        if (dpi != null && dpi !in 1..1200) return getString(R.string.error_dpi_invalid)
        return null
    }

    private fun preview() {
        if (sources.isEmpty()) {
            Toast.makeText(this, R.string.convert_no_source, Toast.LENGTH_SHORT).show()
            return
        }
        if (busy) return
        busy = true
        val settings = readForm()
        formError(settings)?.let { error ->
            busy = false
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            try {
                val first = sources.first()
                if (settings.isPdf) {
                    findViewById<TextView>(R.id.tv_preview_info).text = getString(
                        R.string.preview_info,
                        "PDF",
                        "${sources.size} pages",
                        Settings.pdfPageSize(this@ConvertActivity).label,
                    )
                    return@launch
                }
                val (info, thumb) = withContext(Dispatchers.IO) {
                    val bmp = prepareBitmap(first, settings) ?: return@withContext null to null
                    val (bytes, usedQ) = encodeBitmap(bmp, settings)
                    val info = getString(
                        R.string.preview_info,
                        settings.format.extension.uppercase(),
                        "${bmp.width}×${bmp.height}",
                        FormatUtils.formatSize(bytes.size.toLong()) + " · q$usedQ",
                    )
                    // Preview only: cap the longest edge at 600px. The old
                    // code kept 50% of a up-to-4000px bitmap (~2000px) in
                    // the ImageView and never recycled it on the next
                    // preview — a memory burst on every tap.
                    val scale = minOf(
                        1f,
                        600f / maxOf(bmp.width, bmp.height).toFloat(),
                    )
                    val previewBmp = Bitmap.createScaledBitmap(
                        bmp,
                        (bmp.width * scale).toInt().coerceAtLeast(1),
                        (bmp.height * scale).toInt().coerceAtLeast(1),
                        true,
                    )
                    bmp.recycle()
                    info to previewBmp
                }
                if (info == null) {
                    Toast.makeText(this@ConvertActivity, R.string.no_image_loaded, Toast.LENGTH_LONG).show()
                    return@launch
                }
                findViewById<TextView>(R.id.tv_preview_info).text = info
                // Free the previously shown bitmaps (source thumb is no
                // longer displayed once a convert preview is shown).
                sourceThumb?.recycle()
                sourceThumb = null
                previewBitmap?.recycle()
                previewBitmap = thumb
                findViewById<ImageView>(R.id.img_preview).setImageBitmap(thumb)
            } catch (e: Exception) {
                Toast.makeText(
                    this@ConvertActivity,
                    e.message ?: getString(R.string.error_convert_failed, ""),
                    Toast.LENGTH_LONG,
                ).show()
            } finally {
                busy = false
            }
        }
    }

    private fun saveAll() {
        if (sources.isEmpty()) {
            Toast.makeText(this, R.string.convert_no_source, Toast.LENGTH_SHORT).show()
            return
        }
        if (busy) return
        busy = true
        val settings = readForm()
        formError(settings)?.let { error ->
            busy = false
            Toast.makeText(this, error, Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            try {
                val outputs = withContext(Dispatchers.IO) { processAll(settings) }
                val total = outputs.sumOf { it.length() }
                AlertDialog.Builder(this@ConvertActivity)
                    .setTitle(R.string.save)
                    .setMessage(
                        getString(R.string.convert_done, outputs.size) + "\n" +
                            FormatUtils.formatSize(total),
                    )
                    .setPositiveButton(R.string.share) { _, _ ->
                        if (outputs.size == 1) {
                            ShareHelper.shareFile(
                                this@ConvertActivity, outputs[0],
                                mimeFor(outputs[0]),
                            )
                        } else {
                            ShareHelper.shareFiles(this@ConvertActivity, outputs, "image/*", "DocScan")
                        }
                    }
                    .setNeutralButton(R.string.save_to_downloads) { _, _ -> saveToDownloads(outputs) }
                    .setNegativeButton(R.string.close, null)
                    .show()
            } catch (e: Exception) {
                Toast.makeText(
                    this@ConvertActivity,
                    getString(R.string.error_convert_failed, e.message ?: ""),
                    Toast.LENGTH_LONG,
                ).show()
            } finally {
                busy = false
            }
        }
    }

    /** Process every source per [settings]; returns the written output files. */
    private fun processAll(settings: FormSettings): List<File> {
        if (settings.isPdf) {
            val temps = mutableListOf<File>()
            try {
                sources.forEachIndexed { index, src ->
                    // PDF mode: the watermark is drawn by PdfTools on the page
                    // canvas, so do NOT burn it into the bitmap as well.
                    val bmp = prepareBitmap(src, settings, applyWatermark = false)
                        ?: throw IllegalStateException("Could not load ${src.name}")
                    try {
                        val tmp = File(cacheDir, "pdfpage_$index.jpg")
                        FileOutputStream(tmp).use { out ->
                            bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
                        }
                        temps.add(tmp)
                    } finally {
                        bmp.recycle()
                    }
                }
                val out = DocumentStore.uniqueExportFile(
                    this, "DocScan ${System.currentTimeMillis()}", "pdf",
                )
                PdfTools.imagesToPdf(
                    this, temps, out,
                    PdfOptions(
                        pageSize = Settings.pdfPageSize(this),
                        landscape = Settings.pdfLandscape(this),
                        marginPt = Settings.pdfMarginPt(this),
                        jpegQuality = settings.quality,
                        watermark = settings.watermark.ifEmpty { null },
                    ),
                )
                return listOf(out)
            } finally {
                temps.forEach { it.delete() }
            }
        }
        val outputs = mutableListOf<File>()
        sources.forEachIndexed { index, src ->
            val bmp = prepareBitmap(src, settings)
                ?: throw IllegalStateException("Could not load ${src.name}")
            try {
                val (bytes, _) = encodeBitmap(bmp, settings)
                val base = src.nameWithoutExtension.ifEmpty { "image" }
                val out = DocumentStore.uniqueExportFile(
                    this, if (sources.size > 1) "${base}_$index" else base, settings.format.extension,
                )
                FileOutputStream(out).use { it.write(bytes) }
                if (settings.dpi != null) {
                    // Honour the stamp result: a failed DPI write is an error,
                    // not something to silently skip.
                    val stamped = when (settings.format) {
                        ImageFormat.JPEG -> ImageTools.setJpegDpi(out, settings.dpi)
                        ImageFormat.PNG -> ImageTools.setPngDpi(out, settings.dpi)
                        ImageFormat.WEBP -> true // WEBP has no DPI chunk support here
                    }
                    if (!stamped) throw IllegalStateException(getString(R.string.error_dpi_failed))
                }
                outputs.add(out)
            } finally {
                bmp.recycle()
            }
        }
        return outputs
    }

    private fun mimeFor(file: File): String = when (file.extension.lowercase()) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "pdf" -> "application/pdf"
        else -> "image/jpeg"
    }

    private fun saveToDownloads(outputs: List<File>) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Toast.makeText(this, R.string.downloads_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            var saved = 0
            withContext(Dispatchers.IO) {
                outputs.forEach { file ->
                    if (ShareHelper.saveToDownloads(this@ConvertActivity, file, file.name, mimeFor(file)) != null) {
                        saved++
                    }
                }
            }
            Toast.makeText(
                this@ConvertActivity,
                if (saved == outputs.size) getString(R.string.saved_downloads)
                else getString(R.string.error_save_failed, "$saved/${outputs.size}"),
                Toast.LENGTH_LONG,
            ).show()
        }
    }
}
