package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Point
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.akylas.documentscanner.NativeScanner
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Manual corner adjustment + perspective-correct crop.
 *
 * Loads the captured/imported image, auto-detects the document quad with the
 * native engine, lets the user drag the corners, pick an enhancement
 * (Original / Enhance / Document) and rotate, then crops with the native
 * engine and saves the page into a document (creating one if needed).
 */
class CropActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_PATH = "image_path"
        const val EXTRA_DOC_ID = "doc_id"
        const val EXTRA_REPLACE_INDEX = "replace_index"
        const val EXTRA_RESULT_DOC_ID = "result_doc_id"
        /** The user wants to retake the photo instead of this crop. */
        const val RESULT_RETAKE = 2

        fun intent(
            activity: Activity,
            imagePath: String,
            docId: String? = null,
            replaceIndex: Int = -1,
        ): Intent = Intent(activity, CropActivity::class.java).apply {
            putExtra(EXTRA_IMAGE_PATH, imagePath)
            putExtra(EXTRA_DOC_ID, docId)
            putExtra(EXTRA_REPLACE_INDEX, replaceIndex)
        }
    }

    private lateinit var cornerView: CornerEditView
    private var bitmap: Bitmap? = null
    private var transforms: String = ""
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_crop)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.crop_title)
        supportActionBar?.subtitle = if (intent.getIntExtra(EXTRA_REPLACE_INDEX, -1) >= 0) {
            getString(
                R.string.crop_subtitle_replace,
                intent.getIntExtra(EXTRA_REPLACE_INDEX, -1) + 1,
            )
        } else {
            getString(R.string.crop_subtitle_new)
        }

        cornerView = findViewById(R.id.corner_view)
        val progress = findViewById<View>(R.id.crop_progress)
        val btnConfirm = findViewById<MaterialButton>(R.id.btn_confirm)
        val btnRetake = findViewById<MaterialButton>(R.id.btn_retake)
        val btnRotate = findViewById<MaterialButton>(R.id.btn_rotate)
        val btnOriginal = findViewById<MaterialButton>(R.id.btn_enh_original)
        val btnEnhance = findViewById<MaterialButton>(R.id.btn_enh_enhance)
        val btnDocument = findViewById<MaterialButton>(R.id.btn_enh_document)

        val enhanceButtons = listOf(btnOriginal to "", btnEnhance to "enhance", btnDocument to "whitepaper")
        fun markEnhance(selected: MaterialButton) {
            enhanceButtons.forEach { (b, _) -> b.isChecked = (b == selected) }
        }
        enhanceButtons.forEach { (button, transform) ->
            button.setOnClickListener {
                transforms = transform
                markEnhance(button)
            }
        }
        markEnhance(btnOriginal)

        btnRotate.setOnClickListener { rotateAndRedetect(progress) }
        btnRetake.setOnClickListener {
            if (busy) return@setOnClickListener
            setResult(RESULT_RETAKE)
            finish()
        }
        btnConfirm.setOnClickListener { confirm(progress) }

        val imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH)
        if (imagePath.isNullOrEmpty()) {
            Toast.makeText(this, R.string.error_no_image, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        loadAndDetect(imagePath, progress)
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onDestroy() {
        super.onDestroy()
        // The source bitmap (up to ~36 MB) is ours to free; the view is gone.
        bitmap?.recycle()
        bitmap = null
    }

    private fun setBusy(b: Boolean, progress: View) {
        busy = b
        progress.visibility = if (b) View.VISIBLE else View.GONE
    }

    private fun loadAndDetect(imagePath: String, progress: View) {
        setBusy(true, progress)
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) { Bitmaps.loadForEdit(this@CropActivity, imagePath) }
            if (bmp == null) {
                Toast.makeText(this@CropActivity, R.string.error_load_image, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            bitmap = bmp
            cornerView.setBitmap(bmp)
            val quads = withContext(Dispatchers.Default) {
                runCatching { NativeScanner.scanDocument(bmp) }.getOrDefault(emptyList())
            }
            val quad = quads.firstOrNull() ?: defaultQuad(bmp)
            cornerView.setQuad(quad)
            setBusy(false, progress)
        }
    }

    private fun defaultQuad(bmp: Bitmap): NativeScanner.Quad {
        val mx = (bmp.width * 0.05).toInt()
        val my = (bmp.height * 0.05).toInt()
        return NativeScanner.Quad(
            Point(mx, my),
            Point(bmp.width - mx, my),
            Point(bmp.width - mx, bmp.height - my),
            Point(mx, bmp.height - my),
        )
    }

    private fun rotateAndRedetect(progress: View) {
        val bmp = bitmap ?: return
        if (busy) return
        setBusy(true, progress)
        lifecycleScope.launch {
            val rotated = withContext(Dispatchers.Default) { Bitmaps.rotate(bmp, 90f) }
            bitmap = rotated
            cornerView.setBitmap(rotated)
            val quads = withContext(Dispatchers.Default) {
                runCatching { NativeScanner.scanDocument(rotated) }.getOrDefault(emptyList())
            }
            cornerView.setQuad(quads.firstOrNull() ?: defaultQuad(rotated))
            setBusy(false, progress)
        }
    }

    private fun confirm(progress: View) {
        val bmp = bitmap ?: return
        val quad = cornerView.getQuad() ?: return
        if (busy) return
        if (!CornerEditView.isValidQuad(quad)) {
            Toast.makeText(this, R.string.error_quad_invalid, Toast.LENGTH_LONG).show()
            return
        }
        setBusy(true, progress)
        val docId = intent.getStringExtra(EXTRA_DOC_ID)
        val replaceIndex = intent.getIntExtra(EXTRA_REPLACE_INDEX, -1)
        lifecycleScope.launch {
            var cropped: Bitmap? = null
            try {
                val fresh = withContext(Dispatchers.Default) {
                    NativeScanner.crop(bmp, quad, transforms)
                }
                cropped = fresh
                val doc = withContext(Dispatchers.IO) {
                    val existing = docId?.let { DocumentStore.loadDocument(this@CropActivity, it) }
                    val target = existing ?: DocumentStore.createDocument(this@CropActivity)
                    if (replaceIndex >= 0) {
                        require(replaceIndex < target.pages.size) {
                            getString(R.string.error_replace_index)
                        }
                        DocumentStore.replacePage(this@CropActivity, target, replaceIndex, fresh)
                    } else {
                        DocumentStore.addPage(this@CropActivity, target, fresh)
                    }
                    target
                }
                setResult(Activity.RESULT_OK, Intent().putExtra(EXTRA_RESULT_DOC_ID, doc.id))
                finish()
            } catch (e: Exception) {
                setBusy(false, progress)
                Toast.makeText(
                    this@CropActivity,
                    getString(R.string.error_crop_failed, e.message ?: ""),
                    Toast.LENGTH_LONG,
                ).show()
            } finally {
                // Recycled on success and failure alike — never leak the crop.
                cropped?.recycle()
            }
        }
    }
}
