package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Point
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.akylas.documentscanner.NativeScanner
import com.google.android.material.button.MaterialButton
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Manual corner adjustment + perspective-correct crop.
 *
 * Loads the captured/imported image, lets the user drag the corners, pick an
 * enhancement (Original / Enhance / Document) and rotate, then crops with the
 * native engine and saves the page into a document (creating one if needed).
 *
 * Edge detection on load runs only for a fresh capture / import. Opening an
 * already-saved page for editing ("Replacing page N") starts with the
 * full-page quad as-is — the saved page IS the document, so its saved
 * corners are the image edges. Detection never runs by itself there; the
 * user runs it on demand with "Detect edges" only. "Reset corners" and
 * Rotate restore the full-page quad for a saved page instead of
 * detecting; for a fresh capture / import they re-detect as before.
 *
 * Zoom: pinch in/out (1x–6x) with pan and double-tap reset on the corner
 * editor, and the same gestures on the enhancement preview ([ZoomableImageView]).
 */
class CropActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_PATH = "image_path"
        const val EXTRA_DOC_ID = "doc_id"
        const val EXTRA_REPLACE_INDEX = "replace_index"
        const val EXTRA_RESULT_DOC_ID = "result_doc_id"
        /**
         * Phase 4 multi-page loop: when true, confirming this crop saves
         * the page and returns to the scanner for the next page instead
         * of finishing the flow. Only the scanner passes true (and only
         * when it is not a retake/replace); every other caller leaves
         * the default false and sees the unchanged "Confirm" button.
         */
        const val EXTRA_LOOP_MODE = "loop_mode"
        /** The user wants to retake the photo instead of this crop. */
        const val RESULT_RETAKE = 2
        /**
         * Round-12: the user tapped "Done" on the Adjust-corners
         * screen — the page is already saved by [confirm], but the
         * caller must FINISH the document instead of looping for the
         * next page, so one photo is enough to save. Only ever
         * returned in loop mode; non-loop callers never see it
         * (Done is hidden there and behaves like Confirm).
         */
        const val RESULT_DONE = 3

        fun intent(
            activity: Activity,
            imagePath: String,
            docId: String? = null,
            replaceIndex: Int = -1,
            loopMode: Boolean = false,
        ): Intent = Intent(activity, CropActivity::class.java).apply {
            putExtra(EXTRA_IMAGE_PATH, imagePath)
            putExtra(EXTRA_DOC_ID, docId)
            putExtra(EXTRA_REPLACE_INDEX, replaceIndex)
            putExtra(EXTRA_LOOP_MODE, loopMode)
        }
    }

    private lateinit var cornerView: CornerEditView
    private lateinit var previewImage: ImageView
    private lateinit var btnPreviewClose: MaterialButton
    private var bitmap: Bitmap? = null
    /** Transformed crop shown as the live enhancement preview (U-09). */
    private var previewBitmap: Bitmap? = null
    private var transforms: String = ""
    private var zoomOn = false
    private var busy = false
    /** True when the loaded image is an already-saved page being edited
     * (round-4 fix #1): detection never auto-runs and Reset / Rotate
     * restore the full-page quad instead of detecting. Set in
     * [loadAndDetect]; every button handler is busy-guarded until then. */
    private var isSavedEdit = false
    /** C0 defence: corners to restore after a reload triggered by a
     * recycled bitmap (see [reloadIfNeeded]) — the user's corners must
     * survive the reload, never reset to a fresh detection. */
    private var pendingQuad: NativeScanner.Quad? = null
    /** C0 defence: action to re-run once the bitmap has been reloaded. */
    private var pendingAction: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_crop)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.crop_title)
        val replaceIndex = intent.getIntExtra(EXTRA_REPLACE_INDEX, -1)
        supportActionBar?.subtitle = if (replaceIndex >= 0) {
            getString(R.string.crop_subtitle_replace, replaceIndex + 1)
        } else {
            getString(R.string.crop_subtitle_new)
        }
        // Show which document is being edited too (U-10): "Doc name · New
        // page" / "Doc name · Replacing page N". Falls back to the plain
        // subtitle above when the document cannot be loaded.
        val docIdForTitle = intent.getStringExtra(EXTRA_DOC_ID)
        if (docIdForTitle != null) {
            lifecycleScope.launch {
                val name = withContext(Dispatchers.IO) {
                    DocumentStore.loadDocument(this@CropActivity, docIdForTitle)?.name
                }
                if (name != null) {
                    supportActionBar?.subtitle = if (replaceIndex >= 0) {
                        getString(R.string.crop_subtitle_replace_doc, name, replaceIndex + 1)
                    } else {
                        getString(R.string.crop_subtitle_new_doc, name)
                    }
                }
            }
        }

        cornerView = findViewById(R.id.corner_view)
        previewImage = findViewById(R.id.preview_image)
        btnPreviewClose = findViewById(R.id.btn_preview_close)
        val progress = findViewById<View>(R.id.crop_progress)
        val btnConfirm = findViewById<MaterialButton>(R.id.btn_confirm)
        val btnRetake = findViewById<MaterialButton>(R.id.btn_retake)
        val btnRotate = findViewById<MaterialButton>(R.id.btn_rotate)
        val btnResetCorners = findViewById<MaterialButton>(R.id.btn_reset_corners)
        val btnDetectEdges = findViewById<MaterialButton>(R.id.btn_detect_edges)
        val btnZoom = findViewById<MaterialButton>(R.id.btn_zoom)
        val btnOriginal = findViewById<MaterialButton>(R.id.btn_enh_original)
        val btnEnhance = findViewById<MaterialButton>(R.id.btn_enh_enhance)
        val btnDocument = findViewById<MaterialButton>(R.id.btn_enh_document)
        val btnDone = findViewById<MaterialButton>(R.id.btn_done)

        val enhanceButtons = listOf(btnOriginal to "", btnEnhance to "enhance", btnDocument to "whitepaper")
        fun markEnhance(selected: MaterialButton) {
            enhanceButtons.forEach { (b, _) -> b.isChecked = (b == selected) }
        }
        enhanceButtons.forEach { (button, transform) ->
            button.setOnClickListener {
                transforms = transform
                markEnhance(button)
                updateEnhancePreview(progress)
            }
        }
        markEnhance(btnOriginal)

        btnRotate.setOnClickListener { rotateAndRedetect(progress) }
        btnResetCorners.setOnClickListener { resetCorners(progress) }
        // Feedback fix #5a: detection on demand only — the user taps this
        // to run edge detection; nothing auto-runs it for a saved page.
        btnDetectEdges.setOnClickListener { detectEdges(progress) }
        btnZoom.setOnClickListener {
            zoomOn = !zoomOn
            btnZoom.isChecked = zoomOn
            hidePreview()
            cornerView.setZoomed(zoomOn)
        }
        // Keep the Zoom button in sync when the user pinches or double-taps
        // instead of using the button: zoomed = button checked.
        cornerView.onZoomChanged = { zoom ->
            zoomOn = zoom > 1.05f
            btnZoom.isChecked = zoomOn
        }
        btnPreviewClose.setOnClickListener { hidePreview() }
        previewImage.setOnClickListener { hidePreview() }
        btnRetake.setOnClickListener {
            if (busy) return@setOnClickListener
            setResult(RESULT_RETAKE)
            finish()
        }
        btnConfirm.setOnClickListener { confirm(progress) }

        // Phase 4 loop: confirming returns to the scanner for the next
        // page, so say so on the button. Every other caller keeps the
        // plain "Confirm" label (loopMode defaults to false).
        val loopMode = intent.getBooleanExtra(EXTRA_LOOP_MODE, false)
        if (loopMode) {
            btnConfirm.text = getString(R.string.scanner_confirm_loop)
        }
        // Round-12: "Done" saves this page and FINISHES the document,
        // so one photo is enough — the loop's only exit used to be the
        // scanner's Done pill, which the user never reaches from here.
        // Only meaningful in loop mode: every other caller already
        // finishes on Confirm, so Done stays hidden there instead of
        // duplicating it.
        btnDone.visibility = if (loopMode) View.VISIBLE else View.GONE
        btnDone.setOnClickListener { confirm(progress, finishAfterSave = true) }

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
        previewBitmap?.recycle()
        previewBitmap = null
    }

    private fun setBusy(b: Boolean, progress: View) {
        busy = b
        progress.visibility = if (b) View.VISIBLE else View.GONE
    }

    /**
     * C0 defence: the field bitmap can be recycled out from under us
     * (the old preview path recycled the source bitmap itself when
     * scale == 1f — see updateEnhancePreview). When it is gone, reload
     * it from the intent's image path and re-run [action] once loaded,
     * keeping the user's current corners. Returns true when the caller
     * must stop (a reload started, or there is no image path to reload
     * from); false when the bitmap is valid and the caller may proceed.
     */
    private fun reloadIfNeeded(progress: View, action: () -> Unit): Boolean {
        val bmp = bitmap
        if (bmp != null && !bmp.isRecycled) return false
        val imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH) ?: return true
        pendingQuad = cornerView.getQuad()
        pendingAction = action
        loadAndDetect(imagePath, progress)
        return true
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
            // Round-4 fix #1: an already-saved page opened for editing
            // ("Replacing page N") must NOT auto-run edge detection, and
            // must NOT get an auto-placed inset quad either — it starts
            // with the full-page quad (the saved page IS the document,
            // so its saved corners are the image edges) and detection
            // runs only when the user taps "Detect edges". A fresh
            // capture / import still auto-detects on load.
            val isEdit = withContext(Dispatchers.IO) { isSavedPageEdit(imagePath) }
            isSavedEdit = isEdit
            val quad = if (isEdit) {
                fullPageQuad(bmp)
            } else {
                val quads = withContext(Dispatchers.Default) {
                    runCatching { NativeScanner.scanDocument(bmp) }.getOrDefault(emptyList())
                }
                quads.firstOrNull() ?: defaultQuad(bmp)
            }
            cornerView.setQuad(quad)
            // C0 defence: a reload after a recycled bitmap keeps the
            // user's corners and re-runs the action that triggered it.
            pendingQuad?.let { cornerView.setQuad(it) }
            pendingQuad = null
            setBusy(false, progress)
            pendingAction?.let { pendingAction = null; it() }
        }
    }

    /**
     * True when [imagePath] is a page already saved in a document and now
     * being edited (Review → preview → CropActivity with that page's file
     * and its index). Call from Dispatchers.IO: it reads the manifest.
     *
     * `replaceIndex >= 0` alone is NOT enough: a fresh retake from the
     * scanner and a gallery import replacing a page carry the same
     * replace index, but their images are fresh cache files
     * (capture_*.jpg / import_*.jpg) that SHOULD auto-detect. Only a
     * path inside this document's own folder counts as editing an
     * already-captured image — fresh files live in cacheDir, never
     * there. The exact page-file match is kept as a fallback, so the
     * indexed page itself still matches even if the folder comparison
     * somehow disagrees (e.g. path normalisation differences).
     */
    private fun isSavedPageEdit(imagePath: String): Boolean {
        val docId = intent.getStringExtra(EXTRA_DOC_ID) ?: return false
        val replaceIndex = intent.getIntExtra(EXTRA_REPLACE_INDEX, -1)
        if (replaceIndex < 0) return false
        // Round-4 fix #1: any file inside the document's own folder is a
        // saved page, whatever the manifest index says — the index can
        // drift if the manifest changed between Review's read and this
        // launch (reorder / delete), and the old exact-match-only check
        // would then wrongly auto-detect a saved page.
        val docDirPath = try {
            DocumentStore.docDir(this, docId).canonicalPath
        } catch (e: Exception) {
            return false
        }
        val parentPath = try {
            File(imagePath).parentFile?.canonicalPath
        } catch (e: Exception) {
            null
        }
        if (parentPath == docDirPath) return true
        val doc = DocumentStore.loadDocument(this, docId) ?: return false
        val page = doc.pages.getOrNull(replaceIndex) ?: return false
        return try {
            File(imagePath).canonicalPath ==
                DocumentStore.pageFile(this, docId, page.fileName).canonicalPath
        } catch (e: Exception) {
            false
        }
    }

    /**
     * The saved corners of an already-saved page (round-4 fix #1): the
     * page file IS the cropped document, so its corners are the image
     * edges — no inset, no detection. The old behaviour used
     * [defaultQuad] (5% inset) here, which looked exactly like an
     * auto-detection that had placed the corners for the user.
     */
    private fun fullPageQuad(bmp: Bitmap): NativeScanner.Quad {
        return NativeScanner.Quad(
            Point(0, 0),
            Point(bmp.width, 0),
            Point(bmp.width, bmp.height),
            Point(0, bmp.height),
        )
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

    /**
     * Live preview of the selected enhancement (U-09): run the same native
     * crop + transform the confirm path uses, on a downscaled (≤1000px)
     * copy, and show the result over the corner editor — so the user sees
     * what "Enhance" / "Document" will do before it is saved. Original
     * hides the preview and returns to corner editing. The full-res
     * confirm still crops from [bitmap], never from this preview.
     */
    private fun updateEnhancePreview(progress: View) {
        if (reloadIfNeeded(progress) { updateEnhancePreview(progress) }) return
        val bmp = bitmap ?: return
        val quad = cornerView.getQuad() ?: return
        val transform = transforms
        if (transform.isEmpty()) {
            hidePreview()
            return
        }
        if (busy) return
        setBusy(true, progress)
        lifecycleScope.launch {
            val preview = withContext(Dispatchers.Default) {
                runCatching {
                    val scale = minOf(
                        1f,
                        1000f / maxOf(bmp.width, bmp.height).toFloat(),
                    )
                    val small = Bitmap.createScaledBitmap(
                        bmp,
                        (bmp.width * scale).toInt().coerceAtLeast(1),
                        (bmp.height * scale).toInt().coerceAtLeast(1),
                        true,
                    )
                    try {
                        val scaledQuad = NativeScanner.Quad(
                            Point((quad.topLeft.x * scale).toInt(), (quad.topLeft.y * scale).toInt()),
                            Point((quad.topRight.x * scale).toInt(), (quad.topRight.y * scale).toInt()),
                            Point((quad.bottomRight.x * scale).toInt(), (quad.bottomRight.y * scale).toInt()),
                            Point((quad.bottomLeft.x * scale).toInt(), (quad.bottomLeft.y * scale).toInt()),
                        )
                        NativeScanner.crop(small, scaledQuad, transform)
                    } finally {
                        // C0: when scale == 1f createScaledBitmap
                        // returns the SOURCE object unchanged — only
                        // recycle a bitmap we actually own, never the
                        // activity's field bitmap.
                        if (small !== bmp) small.recycle()
                    }
                }.getOrNull()
            }
            previewBitmap?.recycle()
            previewBitmap = preview
            if (preview != null) {
                previewImage.setImageBitmap(preview)
                previewImage.visibility = View.VISIBLE
                btnPreviewClose.visibility = View.VISIBLE
                cornerView.visibility = View.INVISIBLE
            } else {
                // Transform failed on the preview copy: stay on the corner
                // editor and let confirm (full-res) report the real error.
                hidePreview()
            }
            setBusy(false, progress)
            // The user may have picked another transform while this
            // preview was generating (the tap was ignored while busy):
            // re-render so the preview always matches the selection.
            if (transforms != transform) updateEnhancePreview(progress)
        }
    }

    /** Back to corner editing; frees the preview bitmap. */
    private fun hidePreview() {
        previewBitmap?.recycle()
        previewBitmap = null
        previewImage.setImageDrawable(null)
        previewImage.visibility = View.GONE
        btnPreviewClose.visibility = View.GONE
        cornerView.visibility = View.VISIBLE
    }

    /**
     * On-demand edge detection (feedback fix #5a, round-4 fix #1): runs the
     * native detector on the current bitmap and moves the corners to the
     * detected quad (full-page quad when nothing is found). This is the
     * ONLY way detection runs for an already-saved page being edited —
     * only the "Detect edges" button calls it. [resetCorners] and
     * [rotateAndRedetect] restore the full-page quad for a saved page
     * instead of detecting; for a fresh capture / import they
     * re-detect as before.
     */
    private fun detectEdges(progress: View) {
        if (reloadIfNeeded(progress) { detectEdges(progress) }) return
        val bmp = bitmap ?: return
        if (busy) return
        hidePreview()
        setBusy(true, progress)
        lifecycleScope.launch {
            val quads = withContext(Dispatchers.Default) {
                runCatching { NativeScanner.scanDocument(bmp) }.getOrDefault(emptyList())
            }
            cornerView.setQuad(quads.firstOrNull() ?: defaultQuad(bmp))
            setBusy(false, progress)
        }
    }

    /**
     * Put the corners back where they were (U-12). For a saved page
     * being edited that is the full-page quad — detection must not run
     * by itself here either (round-4 fix #1). A fresh capture / import
     * re-runs native detection, as before.
     */
    private fun resetCorners(progress: View) {
        if (reloadIfNeeded(progress) { resetCorners(progress) }) return
        if (busy) return
        val bmp = bitmap ?: return
        if (isSavedEdit) {
            hidePreview()
            cornerView.setQuad(fullPageQuad(bmp))
            return
        }
        detectEdges(progress)
    }
    private fun rotateAndRedetect(progress: View) {
        if (reloadIfNeeded(progress) { rotateAndRedetect(progress) }) return
        val bmp = bitmap ?: return
        if (busy) return
        hidePreview()
        setBusy(true, progress)
        lifecycleScope.launch {
            val rotated = withContext(Dispatchers.Default) { Bitmaps.rotate(bmp, 90f) }
            bitmap = rotated
            cornerView.setBitmap(rotated)
            if (isSavedEdit) {
                // Round-4 fix #1: rotating a saved page keeps its saved
                // (full-page) corners — detection must not run here
                // either; the user taps "Detect edges" if they want it.
                cornerView.setQuad(fullPageQuad(rotated))
            } else {
                val quads = withContext(Dispatchers.Default) {
                    runCatching { NativeScanner.scanDocument(rotated) }.getOrDefault(emptyList())
                }
                cornerView.setQuad(quads.firstOrNull() ?: defaultQuad(rotated))
            }
            setBusy(false, progress)
        }
    }

    private fun confirm(progress: View, finishAfterSave: Boolean = false) {
        if (reloadIfNeeded(progress) { confirm(progress, finishAfterSave) }) return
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
        // Id of a document created by this save (null when adding to an
        // existing one): a failed save must not leave it behind empty.
        var createdDocId: String? = null
        lifecycleScope.launch {
            var cropped: Bitmap? = null
            try {
                val fresh = withContext(Dispatchers.Default) {
                    NativeScanner.crop(bmp, quad, transforms)
                }
                cropped = fresh
                val doc = withContext(Dispatchers.IO) {
                    val existing = docId?.let { DocumentStore.loadDocument(this@CropActivity, it) }
                    val target = existing
                        ?: DocumentStore.createDocument(this@CropActivity).also { createdDocId = it.id }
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
                // Round-12: Done returns RESULT_DONE so the scanner
                // finishes the loop instead of staying for the next
                // page. The page itself is saved by exactly the same
                // path as Confirm — only the result code differs.
                val resultCode = if (finishAfterSave) RESULT_DONE else Activity.RESULT_OK
                setResult(resultCode, Intent().putExtra(EXTRA_RESULT_DOC_ID, doc.id))
                finish()
            } catch (e: Exception) {
                // A failed first-page save must not leave an empty document
                // behind: it would show as a "0 pages" row with no
                // thumbnail. Only a document created by this save, still
                // with no pages, is removed — an existing document is
                // never touched.
                createdDocId?.let { id ->
                    val saved = DocumentStore.loadDocument(this@CropActivity, id)
                    if (saved != null && saved.pages.isEmpty()) {
                        DocumentStore.deleteDocument(this@CropActivity, id)
                    }
                }
                setBusy(false, progress)
                // C0: never show the raw native error ("Failed to
                // access bitmap pixels") — a friendly message in a
                // Snackbar anchored above the bottom card, so it never
                // covers the buttons underneath.
                Snackbar.make(
                    findViewById(android.R.id.content),
                    R.string.error_crop_failed_friendly,
                    Snackbar.LENGTH_LONG,
                ).setAnchorView(R.id.bottom_card).show()
            } finally {
                // Recycled on success and failure alike — never leak the crop.
                cropped?.recycle()
            }
        }
    }
}
