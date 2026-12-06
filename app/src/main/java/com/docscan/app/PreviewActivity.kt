package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-screen preview of one Review page, opened by tapping its thumbnail.
 * Pinch-to-zoom / pan / double-tap reset via [ZoomableImageView] — the
 * same gestures as the crop screen's enhancement preview.
 *
 * Edit does NOT open the crop editor from here: it returns an "edit page
 * N" result, and [ReviewActivity] launches CropActivity through its own
 * cropLauncher, so the crop result (and its RESULT_RETAKE handling)
 * still lands in ReviewActivity and reloads the grid.
 */
class PreviewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_DOC_ID = "doc_id"
        const val EXTRA_PAGE_INDEX = "page_index"
        const val EXTRA_IMAGE_PATH = "image_path"
        /** Returned to ReviewActivity when the user taps Edit. */
        const val EXTRA_RESULT_EDIT_INDEX = "edit_page_index"

        fun intent(
            activity: Activity,
            docId: String,
            pageIndex: Int,
            imagePath: String,
        ): Intent = Intent(activity, PreviewActivity::class.java).apply {
            putExtra(EXTRA_DOC_ID, docId)
            putExtra(EXTRA_PAGE_INDEX, pageIndex)
            putExtra(EXTRA_IMAGE_PATH, imagePath)
        }
    }

    private var bitmap: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_preview)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        val pageIndex = intent.getIntExtra(EXTRA_PAGE_INDEX, -1)
        val imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH)
        if (pageIndex < 0 || imagePath.isNullOrEmpty()) {
            finish()
            return
        }
        // Fix-all: the title showed only "Page N" — show "Page N of M"
        // so the user knows where they are in the document.
        title = getString(R.string.page_number, pageIndex + 1)
        lifecycleScope.launch {
            val total = withContext(Dispatchers.IO) {
                DocumentStore.loadDocument(
                    this@PreviewActivity,
                    intent.getStringExtra(EXTRA_DOC_ID) ?: "",
                )?.pages?.size
            }
            if (total != null && total > 0) {
                title = getString(R.string.preview_page_counter, pageIndex + 1, total)
            }
        }
        val imageView = findViewById<ZoomableImageView>(R.id.preview_image)
        findViewById<MaterialButton>(R.id.btn_edit).setOnClickListener {
            setResult(
                Activity.RESULT_OK,
                Intent().putExtra(EXTRA_RESULT_EDIT_INDEX, pageIndex),
            )
            finish()
        }
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                Bitmaps.loadForEdit(this@PreviewActivity, imagePath)
            }
            if (bmp == null) {
                Toast.makeText(this@PreviewActivity, R.string.error_load_image, Toast.LENGTH_LONG).show()
                finish()
                return@launch
            }
            bitmap = bmp
            imageView.setImageBitmap(bmp)
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onDestroy() {
        super.onDestroy()
        // The preview bitmap (up to ~36 MB) is ours to free; the view is gone.
        bitmap?.recycle()
        bitmap = null
    }
}
