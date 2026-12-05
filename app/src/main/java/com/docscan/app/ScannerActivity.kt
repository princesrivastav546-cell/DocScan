package com.docscan.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings as SystemSettings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.akylas.documentscanner.AutoScanHandler
import com.akylas.documentscanner.CropView
import com.akylas.documentscanner.CustomImageAnalysisCallback
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Live scanner: CameraX preview with the native engine detecting the document
 * quad on every frame (zero-copy YUV path) and drawing it on the CropView
 * overlay. Capture saves a full-res JPEG and hands it to [CropActivity].
 * Auto-scan captures automatically once the quad is steady.
 */
class ScannerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_DOC_ID = "doc_id"
        const val EXTRA_REPLACE_INDEX = "replace_index"
        const val EXTRA_RESULT_DOC_ID = "result_doc_id"

        fun intent(activity: Activity, docId: String? = null, replaceIndex: Int = -1): Intent =
            Intent(activity, ScannerActivity::class.java).apply {
                putExtra(EXTRA_DOC_ID, docId)
                putExtra(EXTRA_REPLACE_INDEX, replaceIndex)
            }
    }

    private lateinit var previewView: PreviewView
    private lateinit var cropView: CropView
    private lateinit var hintView: TextView
    private lateinit var captureProgress: View
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var analysisCallback: CustomImageAnalysisCallback? = null
    private var autoScanHandler: AutoScanHandler? = null
    private var autoScanOn = true
    private var flashOn = false
    private var capturing = false
    /** True once the camera is bound; guards against binding twice. */
    private var cameraStarted = false
    /** True while the user is in the system Settings screen we opened. */
    private var awaitingSettingsReturn = false
    /** Last quad/progress state from the CropView, for the hint text. */
    private var lastQuadFound = false
    private var lastProgress = 0
    private lateinit var analysisExecutor: ExecutorService

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) startCamera() else showPermissionDeniedDialog()
    }

    private val cropLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        capturing = false
        setCaptureProgress(false)
        when (result.resultCode) {
            Activity.RESULT_OK -> {
                setResult(Activity.RESULT_OK, result.data)
                finish()
            }
            CropActivity.RESULT_RETAKE -> {
                // User is back at the scanner — let them shoot again.
            }
            else -> {
                // Cancelled crop — stay on the scanner.
            }
        }
    }

    /** One gallery pick: the display name shown to the user + the cached
     *  copy (null when the copy failed, so the failure can be reported by
     *  name instead of failing the whole import silently). */
    private data class CopiedImport(val displayName: String, val file: File?)

    /**
     * Gallery import from the scanner (multi-select — the same pattern as
     * HomeFragment / ReviewActivity). One image keeps the camera flow
     * (CropActivity first, with this scan's doc / replace index); several
     * images become pages of the target document (the one being added to,
     * or a new one when scanning fresh) and the scanner finishes with
     * RESULT_OK, so Review reloads and Home reloads on resume. A file
     * that fails to copy or decode is skipped and named to the user —
     * never the whole import, and never claimed as imported.
     */
    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        val docId = intent.getStringExtra(EXTRA_DOC_ID)
        val replaceIndex = intent.getIntExtra(EXTRA_REPLACE_INDEX, -1)
        lifecycleScope.launch {
            val copied = withContext(Dispatchers.IO) {
                uris.map { copyUriToCache(this@ScannerActivity, it) }
            }
            val ok = copied.filter { it.file != null }
            if (ok.isEmpty()) {
                Toast.makeText(
                    this@ScannerActivity,
                    R.string.error_import_failed,
                    Toast.LENGTH_LONG,
                ).show()
                return@launch
            }
            if (uris.size == 1 || replaceIndex >= 0) {
                val single = ok[0].file
                if (single == null) {
                    Toast.makeText(
                        this@ScannerActivity,
                        R.string.error_import_failed,
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                if (replaceIndex >= 0 && uris.size > 1) {
                    Toast.makeText(
                        this@ScannerActivity,
                        R.string.scanner_import_replace_first,
                        Toast.LENGTH_LONG,
                    ).show()
                }
                cropLauncher.launch(
                    CropActivity.intent(this@ScannerActivity, single.absolutePath, docId, replaceIndex),
                )
                return@launch
            }
            val failed = copied.filter { it.file == null }.map { it.displayName }.toMutableList()
            val imported = withContext(Dispatchers.IO) {
                val existing = docId?.let { DocumentStore.loadDocument(this@ScannerActivity, it) }
                val target = existing ?: DocumentStore.createDocument(this@ScannerActivity)
                var added = 0
                for (item in ok) {
                    val file = item.file ?: continue
                    // One page at a time, EXIF rotation honoured, longest
                    // edge capped — the bitmap is recycled after each page
                    // so a 10-photo import never holds 10 full bitmaps.
                    val bmp = Bitmaps.loadForEdit(this@ScannerActivity, file.absolutePath, 4000)
                    if (bmp == null) {
                        failed.add(item.displayName)
                        continue
                    }
                    try {
                        DocumentStore.addPage(this@ScannerActivity, target, bmp)
                        added++
                    } catch (e: Exception) {
                        failed.add(item.displayName)
                    } finally {
                        bmp.recycle()
                    }
                }
                if (added == 0) {
                    // Nothing landed: don't leave an empty document behind.
                    if (existing == null) {
                        DocumentStore.deleteDocument(this@ScannerActivity, target.id)
                    }
                    null to 0
                } else {
                    target.id to added
                }
            }
            val (targetId, added) = imported
            if (targetId == null) {
                Toast.makeText(
                    this@ScannerActivity,
                    R.string.error_import_failed,
                    Toast.LENGTH_LONG,
                ).show()
                return@launch
            }
            if (failed.isNotEmpty()) {
                Toast.makeText(
                    this@ScannerActivity,
                    getString(
                        R.string.import_multi_partial,
                        added, uris.size, failed.joinToString(", "),
                    ),
                    Toast.LENGTH_LONG,
                ).show()
            } else {
                Toast.makeText(
                    this@ScannerActivity,
                    getString(R.string.import_multi_done, added),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            setResult(
                Activity.RESULT_OK,
                Intent().putExtra(EXTRA_RESULT_DOC_ID, targetId),
            )
            finish()
        }
    }

    /** Copy one gallery Uri into cache, keeping its display name for error
     *  reports. Same pattern as HomeFragment / ReviewActivity. */
    private fun copyUriToCache(ctx: Context, uri: Uri): CopiedImport {
        var displayName = "image"
        var ext = ".jpg"
        return try {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIdx >= 0) {
                    val name = cursor.getString(nameIdx) ?: ""
                    if (name.isNotEmpty()) displayName = name
                    if (name.contains(".")) ext = "." + name.substringAfterLast(".").take(5)
                }
            }
            val out = File(ctx.cacheDir, "import_${System.currentTimeMillis()}_${(0..9999).random()}$ext")
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(out).use { output -> input.copyTo(output) }
            }
            if (out.exists() && out.length() > 0) CopiedImport(displayName, out)
            else CopiedImport(displayName, null)
        } catch (e: Exception) {
            CopiedImport(displayName, null)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_scanner)
        previewView = findViewById(R.id.preview_view)
        cropView = findViewById(R.id.crop_view)
        hintView = findViewById(R.id.tv_hint)
        captureProgress = findViewById(R.id.capture_progress)
        previewView.scaleType = PreviewView.ScaleType.FIT_CENTER
        cropView.scaleType = PreviewView.ScaleType.FIT_CENTER
        // Detection quad in the design-system success colour (CropView draws
        // its quad — and the auto-scan progress fill — in this colour).
        // Resolved from the theme token so it stays visible on the
        // always-black camera preview in both themes.
        cropView.colors = listOf(ContextCompat.getColor(this, R.color.success))
        analysisExecutor = Executors.newSingleThreadExecutor()
        // The hint follows the live detection state (U-07).
        cropView.onScanStateChanged = { quadFound, progress ->
            lastQuadFound = quadFound
            lastProgress = progress
            updateHint()
        }

        findViewById<MaterialButton>(R.id.btn_capture).setOnClickListener { takePhoto() }
        findViewById<MaterialButton>(R.id.btn_gallery).setOnClickListener {
            importLauncher.launch(arrayOf("image/*"))
        }
        findViewById<MaterialButton>(R.id.btn_close).setOnClickListener { finish() }
        // Start in the user's preferred state from Settings; the toggles
        // below still change auto-scan / flash for this session only.
        autoScanOn = Settings.autoScanDefault(this)
        flashOn = Settings.flashDefault(this)
        val btnFlash = findViewById<MaterialButton>(R.id.btn_flash)
        btnFlash.isChecked = flashOn
        btnFlash.setOnClickListener {
            flashOn = !flashOn
            camera?.cameraControl?.enableTorch(flashOn)
            btnFlash.isChecked = flashOn
        }
        val btnAuto = findViewById<MaterialButton>(R.id.btn_autoscan)
        btnAuto.isChecked = autoScanOn
        btnAuto.setOnClickListener {
            autoScanOn = !autoScanOn
            btnAuto.isChecked = autoScanOn
            setAutoScan(autoScanOn)
            updateHint()
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        // Back from the system Settings screen we opened from the
        // permission dialog: start the camera if it was granted, or show
        // the dialog again so the user is never stuck on a black preview.
        if (awaitingSettingsReturn) {
            awaitingSettingsReturn = false
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            ) {
                startCamera()
            } else {
                showPermissionDeniedDialog()
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        autoScanHandler?.destroy()
        autoScanHandler = null
        analysisExecutor.shutdown()
    }

    /**
     * Camera permission was denied (U-06). A plain toast + finish left a
     * user who tapped "Don't ask again" with no way forward, so explain
     * and offer a path: re-ask while the system still allows it, or open
     * the app's Settings page once it is permanently denied.
     */
    private fun showPermissionDeniedDialog() {
        val permanentlyDenied = !shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.camera_permission_rationale_title)
            .setCancelable(false)
        if (permanentlyDenied) {
            builder
                .setMessage(R.string.camera_permission_settings_message)
                .setPositiveButton(R.string.open_settings) { _, _ ->
                    awaitingSettingsReturn = true
                    startActivity(
                        Intent(
                            SystemSettings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.fromParts("package", packageName, null),
                        ),
                    )
                }
        } else {
            builder
                .setMessage(R.string.camera_permission_rationale_message)
                .setPositiveButton(R.string.camera_permission_try_again) { _, _ ->
                    permissionLauncher.launch(Manifest.permission.CAMERA)
                }
        }
        builder.setNegativeButton(R.string.close) { _, _ -> finish() }
        builder.show()
    }

    /** Hint text that reflects the live auto-scan state (U-07). */
    private fun updateHint() {
        hintView.text = when {
            capturing -> getString(R.string.scanner_hint_capturing)
            autoScanOn && lastQuadFound && lastProgress > 0 ->
                getString(R.string.scanner_hint_capturing_auto)
            autoScanOn && lastQuadFound -> getString(R.string.scanner_hint_hold_steady)
            autoScanOn -> getString(R.string.scanner_hint_contrast)
            lastQuadFound -> getString(R.string.scanner_hint_quad_manual)
            else -> getString(R.string.scanner_hint_manual)
        }
    }

    private fun setCaptureProgress(show: Boolean) {
        captureProgress.visibility = if (show) View.VISIBLE else View.GONE
        updateHint()
    }

    private fun setAutoScan(enabled: Boolean) {
        val callback = analysisCallback ?: return
        if (enabled) {
            autoScanHandler?.destroy()
            autoScanHandler = AutoScanHandler(this, cropView, object : AutoScanHandler.OnAutoScan {
                override fun onAutoScan(corners: String) {
                    runOnUiThread { takePhoto() }
                }
            })
            callback.autoScanHandler = autoScanHandler
        } else {
            callback.autoScanHandler = null
            autoScanHandler?.destroy()
            autoScanHandler = null
        }
    }

    private fun startCamera() {
        if (cameraStarted) return
        cameraStarted = true
        val providerFuture = ProcessCameraProvider.getInstance(this)
        providerFuture.addListener({
            try {
                val provider = providerFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }
            imageCapture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()
            val callback = CustomImageAnalysisCallback(this, cropView)
            analysisCallback = callback
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also {
                    it.setAnalyzer(analysisExecutor, ImageAnalysis.Analyzer { proxy ->
                        try {
                            callback.analyze(proxy)
                        } finally {
                            proxy.close()
                        }
                    })
                }
            try {
                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageCapture,
                    analysis,
                )
                setAutoScan(autoScanOn)
                if (flashOn) camera?.cameraControl?.enableTorch(true)
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.error_camera_start, e.message ?: ""), Toast.LENGTH_LONG).show()
                finish()
            }
            } catch (e: Exception) {
                Toast.makeText(this, getString(R.string.error_camera_start, e.message ?: ""), Toast.LENGTH_LONG).show()
                finish()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun takePhoto() {
        val capture = imageCapture ?: return
        if (capturing) return
        capturing = true
        setCaptureProgress(true)
        capture.targetRotation = previewView.display.rotation
        val file = File(cacheDir, "capture_${System.currentTimeMillis()}.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(
            options,
            ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    val docId = intent.getStringExtra(EXTRA_DOC_ID)
                    val replaceIndex = intent.getIntExtra(EXTRA_REPLACE_INDEX, -1)
                    cropLauncher.launch(CropActivity.intent(this@ScannerActivity, file.absolutePath, docId, replaceIndex))
                }

                override fun onError(exception: ImageCaptureException) {
                    capturing = false
                    setCaptureProgress(false)
                    Toast.makeText(
                        this@ScannerActivity,
                        getString(R.string.error_capture_failed, exception.message ?: ""),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            },
        )
    }
}
