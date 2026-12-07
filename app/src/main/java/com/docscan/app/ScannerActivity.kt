package com.docscan.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings as SystemSettings
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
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
import androidx.camera.core.TorchState
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.akylas.documentscanner.AutoScanHandler
import com.akylas.documentscanner.CropView
import com.akylas.documentscanner.CustomImageAnalysisCallback
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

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

        /** Rotation state: the loop document, the pinch-zoom level and
         *  the gridlines toggle, so a rotation mid-scan loses nothing. */
        private const val STATE_LOOP_DOC_ID = "loop_doc_id"
        private const val STATE_ZOOM_RATIO = "zoom_ratio"
        private const val STATE_GRID_ON = "grid_on"
        /** Rotation state: the session's auto-scan / flash toggles, so
         *  a rotation never resets them to the Settings defaults. */
        private const val STATE_AUTO_SCAN = "auto_scan_on"
        private const val STATE_FLASH = "flash_on"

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
    private lateinit var loopBar: View
    private lateinit var galleryButton: MaterialButton
    private lateinit var pageStrip: RecyclerView
    private lateinit var zoomView: TextView
    private lateinit var doneButton: ImageButton
    /** Done's column in the glass control bar (round-11 fix, preview):
     *  the whole column (circle + "Done" label) hides until the first
     *  page is captured, so the bar never shows a dangling label. */
    private lateinit var doneColumn: View
    /** Level pill (round-11 fix, preview): the small dark pill holding
     *  the LevelView + "Level" label. Toggled as one unit. */
    private lateinit var levelPill: View
    private lateinit var gridButton: ImageButton
    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var analysisCallback: CustomImageAnalysisCallback? = null
    private var autoScanHandler: AutoScanHandler? = null
    private var autoScanOn = true
    private var flashOn = false
    /** The flash ImageButton (top bar) — a field, not an onCreate
     *  local, so setFlash() and the torch-state observer can drive
     *  its selected state from anywhere in the activity. */
    private var btnFlash: ImageButton? = null
    /** True once the bound camera reports a flash unit. False (or
     *  unknown before binding) hides the flash button — a camera
     *  without a flash makes enableTorch a silent no-op while the
     *  icon claims the flash is on. */
    private var hasFlashUnit = false
    private var capturing = false
    /** True once the camera is bound; guards against binding twice. */
    private var cameraStarted = false
    /** True while the user is in the system Settings screen we opened. */
    private var awaitingSettingsReturn = false
    /** Last quad/progress state from the CropView, for the hint text. */
    private var lastQuadFound = false
    private var lastProgress = 0
    private lateinit var analysisExecutor: ExecutorService

    /**
     * Phase 4 multi-page loop: the document the captured pages are
     * being saved into. Null until the first page is confirmed — the
     * document itself is created by CropActivity.confirm() on that
     * first confirm (existing createDocument/addPage path), so the loop
     * never invents a second save path. Null also means "no pages yet":
     * the loop bar and Done stay hidden. Only set when the scanner was
     * NOT launched for a retake/replace (replaceIndex < 0).
     */
    private var loopDocId: String? = null

    /** Page files of [loopDocId], in order — the thumbnail strip's data. */
    private val pageFiles = mutableListOf<File>()

    private lateinit var stripAdapter: PageStripAdapter

    /** Live-preview pinch zoom (Phase 4): clamped to the camera's own
     *  zoom range, read once at bind time; kept across captures in
     *  this scanner session (the camera is never rebound between
     *  captures, and the ratio is restored after a rotation). */
    private var minZoomRatio = 1f
    private var maxZoomRatio = 1f
    private var currentZoomRatio = 1f
    private var zoomDetector: ScaleGestureDetector? = null

    /** Rule-of-thirds gridlines overlay on the CropView (Phase 4). */
    private var gridOn = false

    /**
     * Level hint (Phase 4 Push 2): accelerometer-driven bubble level in
     * the top chrome. Registered in onResume, unregistered in onPause —
     * never while Crop is open (this activity is paused then) and never
     * after onDestroy. A null sensor (rare) leaves the view GONE
     * forever. Samples are low-pass filtered (alpha 0.2) so the dot
     * does not jitter; the first sample seeds the filter instead of
     * sweeping from zero.
     */
    private lateinit var levelView: LevelView
    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null
    private var levelListener: SensorEventListener? = null
    private var smoothAx = 0f
    private var smoothAy = 0f
    private var smoothAz = 0f
    private var levelSeeded = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            startCamera()
        } else showPermissionDeniedDialog()
    }

    private val cropLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        capturing = false
        setCaptureProgress(false)
        when (result.resultCode) {
            Activity.RESULT_OK -> {
                val docId = result.data?.getStringExtra(CropActivity.EXTRA_RESULT_DOC_ID)
                val replaceIndex = intent.getIntExtra(EXTRA_REPLACE_INDEX, -1)
                if (replaceIndex >= 0 || docId == null) {
                    // Retake/replace flow, or an unexpected result with
                    // no document: today's behaviour — hand the result
                    // back to whoever launched the scanner and finish.
                    setResult(Activity.RESULT_OK, result.data)
                    finish()
                } else {
                    // Phase 4 loop: CropActivity.confirm() already saved
                    // this page into the document (createDocument on the
                    // first page, addPage after that). Stay on the
                    // scanner for the next page; Done finishes the loop.
                    loopDocId = docId
                    refreshLoopBar()
                }
            }
            CropActivity.RESULT_RETAKE -> {
                // User is back at the scanner — let them shoot again.
            }
            CropActivity.RESULT_DONE -> {
                // Round-12: "Done" on the Adjust-corners screen — the
                // page is already saved by CropActivity.confirm(), so
                // finish the loop exactly like the scanner's own Done
                // instead of staying for the next page. One photo is
                // enough to save and finish.
                val docId = result.data?.getStringExtra(CropActivity.EXTRA_RESULT_DOC_ID)
                val replaceIndex = intent.getIntExtra(EXTRA_REPLACE_INDEX, -1)
                if (replaceIndex >= 0 || docId == null) {
                    // Retake/replace flow, or an unexpected result with
                    // no document: same as RESULT_OK — hand the result
                    // back to whoever launched the scanner and finish.
                    setResult(Activity.RESULT_OK, result.data)
                    finish()
                } else {
                    loopDocId = docId
                    finishLoop()
                }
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
        // Phase 4 loop: gallery pages join the session document
        // (loopDocId) when one exists, not the launch intent's doc.
        val docId = loopDocId ?: intent.getStringExtra(EXTRA_DOC_ID)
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
                    CropActivity.intent(
                        this@ScannerActivity,
                        single.absolutePath,
                        docId,
                        replaceIndex,
                        loopMode = replaceIndex < 0,
                    ),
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
        loopBar = findViewById(R.id.loop_bar)
        galleryButton = findViewById(R.id.btn_gallery)
        pageStrip = findViewById(R.id.page_strip)
        zoomView = findViewById(R.id.tv_zoom)
        doneButton = findViewById(R.id.btn_done)
        doneColumn = findViewById(R.id.col_done)
        gridButton = findViewById(R.id.btn_grid)
        levelView = findViewById(R.id.level_view)
        levelPill = findViewById(R.id.level_pill)
        previewView.scaleType = PreviewView.ScaleType.FIT_CENTER
        cropView.scaleType = PreviewView.ScaleType.FIT_CENTER
        // Detection quad in the design-system success colour (CropView draws
        // its quad — and the auto-scan progress fill — in this colour).
        // Resolved from the theme token so it stays visible on the
        // always-black camera preview in both themes.
        cropView.colors = listOf(ContextCompat.getColor(this, R.color.success))
        // Scanner redesign (definitive reference): cream corner
        // brackets at the detected quad's corners instead of the full
        // outline. The auto-scan progress fill keeps the sage colour
        // (it still uses [colors]).
        cropView.drawCornerBrackets = true
        cropView.bracketColor = ContextCompat.getColor(this, R.color.scanner_frame_cream)
        analysisExecutor = Executors.newSingleThreadExecutor()
        // The hint follows the live detection state (U-07).
        cropView.onScanStateChanged = { quadFound, progress ->
            lastQuadFound = quadFound
            lastProgress = progress
            updateHint()
        }

        findViewById<MaterialButton>(R.id.btn_capture).setOnClickListener { takePhoto() }
        galleryButton.setOnClickListener {
            importLauncher.launch(arrayOf("image/*"))
        }
        // Redesign: the Close pill is a circular back arrow (top-left).
        findViewById<ImageButton>(R.id.btn_back).setOnClickListener { finish() }
        // Redesign: the clock/history circle opens the Documents tab
        // (recent scans) — a real destination, never a dead button.
        findViewById<ImageButton>(R.id.btn_history).setOnClickListener { openDocuments() }
        // Phase 4 loop: Done ends the scan — back to Review when this
        // scanner was launched from Review, straight into Review on
        // the new document when launched fresh (e.g. from Home). The
        // pages are already saved; Done only decides where to go.
        // Hidden until the first page is captured (see refreshLoopBar).
        doneButton.setOnClickListener { finishLoop() }
        // Phase 4 framing aid: rule-of-thirds gridlines on the overlay.
        // A plain overlay toggle — it never touches the detection quads.
        gridButton.setOnClickListener {
            gridOn = !gridOn
            gridButton.isSelected = gridOn
            cropView.showGrid = gridOn
        }
        // Phase 4 Push 2 level hint: accelerometer → bubble level. The
        // listener is created here but only registered in onResume, so
        // no sensor runs while Crop is open or the activity is paused.
        // A missing accelerometer leaves the view GONE forever.
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager?
        accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        levelListener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                updateLevel(event.values[0], event.values[1], event.values[2])
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
                // No-op: tilt only needs the raw vector.
            }
        }
        // Phase 4 pinch zoom on the live preview. The detector lives on
        // the PreviewView only; the CropView overlay above it takes no
        // touches (not clickable, no touch handling), so pinches fall
        // through to the preview and the quad tracking is untouched.
        // The detector is created once the camera is bound (it needs
        // the camera's zoom range); until then touches pass through.
        previewView.setOnTouchListener { _, event ->
            zoomDetector?.onTouchEvent(event) ?: false
        }
        // Thumbnail strip for the loop: one small Coil thumbnail per
        // captured page, newest at the end (scrolled into view).
        stripAdapter = PageStripAdapter()
        pageStrip.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        pageStrip.adapter = stripAdapter
        // Loop state: a retake/replace launch never loops — it keeps
        // today's single-shot behaviour exactly. Otherwise restore the
        // loop across a rotation, or pick up the document this scanner
        // was launched to add pages to (Review → Add page → Scan).
        val replaceIndex = intent.getIntExtra(EXTRA_REPLACE_INDEX, -1)
        if (replaceIndex < 0) {
            loopDocId = savedInstanceState?.getString(STATE_LOOP_DOC_ID)
                ?: intent.getStringExtra(EXTRA_DOC_ID)
            currentZoomRatio = savedInstanceState?.getFloat(STATE_ZOOM_RATIO, 1f) ?: 1f
            gridOn = savedInstanceState?.getBoolean(STATE_GRID_ON, false) ?: false
            gridButton.isSelected = gridOn
            cropView.showGrid = gridOn
            if (loopDocId != null) refreshLoopBar()
        }
        // Start in the user's preferred state from Settings; the toggles
        // below still change auto-scan / flash for this session only.
        // Restored across a rotation (redesign 2026-12-06: the scanner
        // now recreates on rotation for the landscape layout), so a
        // mid-scan rotation never resets the session toggles.
        autoScanOn = savedInstanceState?.getBoolean(STATE_AUTO_SCAN)
            ?: Settings.autoScanDefault(this)
        flashOn = savedInstanceState?.getBoolean(STATE_FLASH)
            ?: Settings.flashDefault(this)
        btnFlash = findViewById(R.id.btn_flash)
        btnFlash?.isSelected = flashOn
        // Flash toggle: setFlash() drives BOTH the preview torch and
        // the capture flash mode, and the icon follows the camera's
        // real torch state (observer in startCamera), so the icon can
        // never claim the flash is on when the torch is off.
        btnFlash?.setOnClickListener { setFlash(!flashOn) }
        // AUTO toggle switch (redesign 2026-12-06, reference image): a
        // SwitchMaterial with an AUTO label, replacing the old "Auto"
        // pill. Same behaviour — it toggles auto-scan for this session.
        // The checked state is set before the listener attaches, so
        // restoring the session state never fires a spurious toggle.
        val autoSwitch = findViewById<SwitchMaterial>(R.id.switch_autoscan)
        autoSwitch.isChecked = autoScanOn
        autoSwitch.setOnCheckedChangeListener { _, checked ->
            autoScanOn = checked
            setAutoScan(autoScanOn)
            updateHint()
        }

        // Round-11 fix: no intro overlay any more — the scanner opens
        // straight to the live camera, so the camera starts here (the
        // permission prompt appears first when needed).
        maybeStartCamera()
    }

    /** Start the camera now, asking for the permission first when
     *  needed. Used from onCreate. */
    private fun maybeStartCamera() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    /** Clock/history button: leave the scanner for the Documents tab
     *  (recent scans) — a real destination, never a dead button. */
    private fun openDocuments() {
        startActivity(MainActivity.intentToDocuments(this))
        finish()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // Phase 4 loop state survives a rotation mid-scan; a retake /
        // replace launch has no loop state to save (loopDocId is null).
        outState.putString(STATE_LOOP_DOC_ID, loopDocId)
        outState.putFloat(STATE_ZOOM_RATIO, currentZoomRatio)
        outState.putBoolean(STATE_GRID_ON, gridOn)
        outState.putBoolean(STATE_AUTO_SCAN, autoScanOn)
        outState.putBoolean(STATE_FLASH, flashOn)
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
        // Phase 4 Push 2: start the level hint while the scanner is
        // visible. Registering the same listener twice is safe (the
        // system replaces it); a missing accelerometer registers nothing.
        val sensor = accelerometer
        val listener = levelListener
        if (sensor != null && listener != null) {
            sensorManager?.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
        }
        // Flash: the torch is dropped when the camera pauses (Home /
        // Crop / another app) and CameraX never restores it on resume,
        // so re-apply the session wish here — otherwise the icon
        // (still "on" from the wish) lies about a dark torch. The
        // camera is null on the very first resume (binding is async),
        // so this is a no-op then; startCamera applies the wish.
        if (flashOn && camera != null && hasFlashUnit) {
            imageCapture?.flashMode = ImageCapture.FLASH_MODE_ON
            camera?.cameraControl?.enableTorch(true)
        }
    }

    override fun onPause() {
        // Phase 4 Push 2: stop the level hint while the scanner is not
        // visible (Crop open, home, another app) — no sensor drain.
        sensorManager?.unregisterListener(levelListener)
        super.onPause()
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
            // Round-11 fix: the long "plain background…" text is gone —
            // the guidance is the short preview text in both modes.
            autoScanOn -> getString(R.string.scanner_hint_manual)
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

    /** Flash / torch toggle (feedback 2026-12-07: "flash acche se
     *  kaam nhi kr rha"). Drives BOTH the preview torch (so the user
     *  sees the light) and the capture flash mode (so the photo
     *  itself fires the flash even if the torch is momentarily off) —
     *  the old code only called enableTorch and never set
     *  ImageCapture.flashMode, so a capture with a failed torch had
     *  no flash at all. The icon is set optimistically here and
     *  corrected by the torchState observer in startCamera; a failed
     *  enableTorch reverts the wish, the flash mode and the icon, so
     *  the icon never claims the flash is on when it is not. */
    private fun setFlash(enabled: Boolean) {
        // Camera not bound yet: remember the wish; startCamera
        // applies it once the camera exists.
        val cam = camera
        if (cam == null) {
            flashOn = enabled
            btnFlash?.isSelected = enabled
            return
        }
        if (!hasFlashUnit) {
            Toast.makeText(this, getString(R.string.flash_not_available), Toast.LENGTH_SHORT).show()
            return
        }
        flashOn = enabled
        imageCapture?.flashMode =
            if (enabled) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
        btnFlash?.isSelected = enabled
        val future = cam.cameraControl.enableTorch(enabled)
        future.addListener({
            try {
                future.get()
            } catch (e: Exception) {
                // Torch refused (in use, or the HAL rejected it):
                // revert the wish, the flash mode and the icon so
                // nothing claims the flash is on.
                flashOn = false
                imageCapture?.flashMode = ImageCapture.FLASH_MODE_OFF
                btnFlash?.isSelected = false
                Toast.makeText(
                    this,
                    getString(R.string.flash_not_available),
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }, ContextCompat.getMainExecutor(this))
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
                // Flash (feedback 2026-12-07): first learn whether
                // this camera can light at all — without a flash unit
                // enableTorch is a silent no-op while the icon claims
                // the flash is on, which is exactly what "flash kaam
                // nhi kr rha" looked like. Hide the button when there
                // is no flash unit. Otherwise apply the session wish
                // now, then observe the real torch state so the icon
                // always matches the torch: the torch is dropped when
                // the camera pauses (Home / Crop / another app) and
                // CameraX never restores it, so onResume re-applies
                // the wish (see below).
                hasFlashUnit = camera?.cameraInfo?.hasFlashUnit() == true
                if (!hasFlashUnit) {
                    btnFlash?.visibility = View.GONE
                } else {
                    if (flashOn) setFlash(true)
                    camera?.cameraInfo?.torchState?.observe(this) { state ->
                        btnFlash?.isSelected = state == TorchState.ON
                    }
                }
                // Phase 4 pinch zoom: clamp to this camera's own zoom
                // range (read after binding — zoomState has no value
                // before that). The range and the current ratio are
                // session state: the camera is never rebound between
                // captures, so the zoom survives every capture in the
                // loop, and a rotation restores it via saved state.
                // Zooming the camera output does not move the overlay:
                // the native detector runs on the (zoomed) frame and the
                // CropView scales its quads from the frame size, exactly
                // as before — only the camera's zoom ratio changes.
                val zoomState = camera?.cameraInfo?.zoomState?.value
                minZoomRatio = zoomState?.minZoomRatio ?: 1f
                maxZoomRatio = zoomState?.maxZoomRatio ?: 1f
                currentZoomRatio = currentZoomRatio.coerceIn(minZoomRatio, maxZoomRatio)
                camera?.cameraControl?.setZoomRatio(currentZoomRatio)
                updateZoomLabel()
                zoomView.visibility = View.VISIBLE
                zoomDetector = ScaleGestureDetector(
                    this,
                    object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                        override fun onScale(detector: ScaleGestureDetector): Boolean {
                            val cam = camera ?: return false
                            currentZoomRatio = (currentZoomRatio * detector.scaleFactor)
                                .coerceIn(minZoomRatio, maxZoomRatio)
                            cam.cameraControl.setZoomRatio(currentZoomRatio)
                            updateZoomLabel()
                            return true
                        }
                    },
                )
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
                    // Phase 4 loop: the session document is loopDocId
                    // once the first page is confirmed — the launch
                    // intent's docId is null on a fresh scan, so passing
                    // it again would create a NEW document on every
                    // capture instead of appending to the loop document.
                    val docId = loopDocId ?: intent.getStringExtra(EXTRA_DOC_ID)
                    val replaceIndex = intent.getIntExtra(EXTRA_REPLACE_INDEX, -1)
                    cropLauncher.launch(
                        CropActivity.intent(
                            this@ScannerActivity,
                            file.absolutePath,
                            docId,
                            replaceIndex,
                            loopMode = replaceIndex < 0,
                        ),
                    )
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

    /**
     * Phase 4 loop bar: thumbnail strip of the loop document's pages.
     * Called after every confirmed capture and once at launch when
     * the scanner was opened on an existing document (Review → Add
     * page → Scan shows its pages immediately). A null [loopDocId]
     * hides the whole bar and Done — no pages captured yet. The page
     * count lives on the gallery tile ("1 page" / "3 pages",
     * definitive reference), not in this bar. Reads the manifest,
     * never the in-memory page list, so the strip always matches the
     * store.
     */
    private fun refreshLoopBar() {
        val docId = loopDocId
        if (docId == null) {
            loopBar.visibility = View.GONE
            doneColumn.visibility = View.GONE
            galleryButton.setText(R.string.scanner_gallery)
            return
        }
        loopBar.visibility = View.VISIBLE
        doneColumn.visibility = View.VISIBLE
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) {
                val doc = DocumentStore.loadDocument(this@ScannerActivity, docId)
                    ?: return@withContext emptyList<File>()
                doc.pages.map { DocumentStore.pageFile(this@ScannerActivity, docId, it.fileName) }
            }
            pageFiles.clear()
            pageFiles.addAll(files)
            stripAdapter.notifyDataSetChanged()
            galleryButton.text = resources.getQuantityString(
                R.plurals.scanner_pages_count, files.size, files.size,
            )
            if (files.isNotEmpty()) pageStrip.scrollToPosition(files.size - 1)
        }
    }

    /**
     * Phase 4 loop end. The pages are already saved in the document —
     * Done only decides where the user lands. Launched from Review
     * (Add page / retake-adjacent flows carry a docId): return to that
     * Review, which reloads. Launched fresh (Home Scan): open Review
     * on the new document, so one captured page + Done ends in Review
     * with the one-page document, exactly as the single-scan flow did.
     */
    private fun finishLoop() {
        // A capture is still writing its JPEG / opening Crop: let it
        // land first — finishing now would drop its result.
        if (capturing) return
        val docId = loopDocId ?: return
        val launchedDocId = intent.getStringExtra(EXTRA_DOC_ID)
        setResult(
            Activity.RESULT_OK,
            Intent().putExtra(EXTRA_RESULT_DOC_ID, docId),
        )
        if (launchedDocId == null) {
            startActivity(ReviewActivity.intent(this, docId))
        }
        finish()
    }

    /** Zoom pill text ("1.0×", "2.5×") — one decimal, always shown once
     *  the camera is bound. */
    private fun updateZoomLabel() {
        zoomView.text = getString(R.string.scanner_zoom_label, currentZoomRatio)
    }

    /**
     * Level hint (Phase 4 Push 2): one accelerometer sample → bubble
     * position. Tilt is the angle of the gravity vector from the
     * device's Z axis (0° = flat on the table, screen up). The dot is
     * fed the low-pass-filtered in-plane components, normalised by g,
     * so its direction is the low side and its deflection is
     * sin(tilt) / sin(12°). Beyond 45° the phone is not in a tabletop
     * scanning posture (e.g. scanning a wall), so the view hides
     * instead of showing a permanently red indicator. Called on the
     * main thread — the listener is registered from onResume.
     */
    private fun updateLevel(ax: Float, ay: Float, az: Float) {
        if (!levelSeeded) {
            smoothAx = ax
            smoothAy = ay
            smoothAz = az
            levelSeeded = true
        } else {
            val alpha = 0.2f
            smoothAx += alpha * (ax - smoothAx)
            smoothAy += alpha * (ay - smoothAy)
            smoothAz += alpha * (az - smoothAz)
        }
        val g = sqrt(smoothAx * smoothAx + smoothAy * smoothAy + smoothAz * smoothAz)
        if (g < 1f) return
        val tiltRadians = atan2(
            sqrt(smoothAx * smoothAx + smoothAy * smoothAy),
            abs(smoothAz),
        )
        val tiltDegrees = Math.toDegrees(tiltRadians.toDouble()).toFloat()
        if (tiltDegrees > LevelView.HIDDEN_BEYOND_DEGREES) {
            levelPill.visibility = View.GONE
            return
        }
        levelPill.visibility = View.VISIBLE
        // Fix-all C-M2: the accelerometer reports device coordinates,
        // but the Level dot is drawn in screen coordinates — in
        // landscape the dot was 90° off. Rotate (x, y) by the display
        // rotation first (the tilt magnitude is unaffected: a rotation
        // in the x/y plane preserves sqrt(x²+y²)).
        val (tiltX, tiltY) = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> smoothAy to -smoothAx
            Surface.ROTATION_180 -> -smoothAx to -smoothAy
            Surface.ROTATION_270 -> -smoothAy to smoothAx
            else -> smoothAx to smoothAy
        }
        levelView.setTilt(tiltX / g, tiltY / g, tiltDegrees)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /**
     * Thumbnail strip for the multi-page loop: one small Coil thumbnail
     * per captured page, built in code (no new layout file). Same
     * loading pattern as Review's grid — the cache key carries the
     * file's last-modified time, so a replaced page never reuses a
     * stale cached bitmap.
     */
    private inner class PageStripAdapter : RecyclerView.Adapter<PageStripAdapter.Holder>() {

        inner class Holder(val image: ImageView) : RecyclerView.ViewHolder(image)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val image = ImageView(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(dp(56), dp(72)).apply {
                    marginEnd = dp(8)
                }
                scaleType = ImageView.ScaleType.CENTER_CROP
                // Rounded thumb (round-9): same 12dp corners as the other
                // thumbnails; the camera-card fill matches the loop bar.
                setBackgroundResource(R.drawable.bg_thumb_rounded_camera_card)
                clipToOutline = true
            }
            return Holder(image)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val file = pageFiles[position]
            holder.image.contentDescription =
                getString(R.string.scanner_thumb_desc, position + 1)
            if (file.exists()) {
                holder.image.load(file) {
                    // Same path, new content (e.g. a replaced page) must
                    // not reuse the old cached bitmap.
                    memoryCacheKey(file.absolutePath + "|" + file.lastModified())
                }
            } else {
                holder.image.setImageDrawable(null)
            }
        }

        override fun getItemCount(): Int = pageFiles.size
    }
}
