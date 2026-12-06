package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.dispose
import coil.load
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Collage editor: combine scanned pages and gallery images into one
 * picture.
 *
 * Sources: pages picked from the user's documents (grid picker with Coil
 * thumbnails) and images imported from the gallery. Every picked image
 * lands in a real cell — empty slots show as "+" placeholders in the
 * preview and in the export, never as a fake photo.
 *
 * Layouts (2x2, 3x3, 2x1, 1x2, side-by-side) re-lay the same cells live.
 * Tap a cell in the preview or the strip to select it: rotate (90° steps),
 * cycle a colour filter, replace or remove it, and zoom / crop it (pinch
 * the preview or use the zoom slider to set the visible window; dragging
 * the photo in the preview pans that window — the same cover-window math
 * the renderer uses; double-tap the preview resets the photo's zoom
 * back to fit).
 * Drag strip tiles to reorder.
 *
 * Preview and export share one renderer ([CollageRenderer]): the preview
 * is the export output at 900px, the export renders the same cells at
 * 3000px. Export (JPG/PNG/PDF, quality control) runs on a background
 * thread with a progress dialog and saves via [DocumentStore] (unique
 * file name — never overwrites) with Share / Save to Downloads, exactly
 * like the PDF export screen.
 *
 * Memory: the preview holds only its own ~900px bitmap; sources are
 * decoded sampled to cell size one at a time and recycled after drawing.
 */
class CollageActivity : AppCompatActivity() {

    companion object {
        fun intent(activity: Activity): Intent =
            Intent(activity, CollageActivity::class.java)

        private const val KEY_LAYOUT = "collage_layout"
        private const val KEY_CELLS_PATHS = "collage_cells_paths"
        private const val KEY_CELLS_ROT = "collage_cells_rot"
        private const val KEY_CELLS_ZOOM = "collage_cells_zoom"
        private const val KEY_CELLS_PANX = "collage_cells_panx"
        private const val KEY_CELLS_PANY = "collage_cells_pany"
        private const val KEY_CELLS_FILTER = "collage_cells_filter"
        private const val KEY_OVERFLOW_PATHS = "collage_overflow_paths"
        private const val KEY_OVERFLOW_ROT = "collage_overflow_rot"
        private const val KEY_OVERFLOW_ZOOM = "collage_overflow_zoom"
        private const val KEY_OVERFLOW_PANX = "collage_overflow_panx"
        private const val KEY_OVERFLOW_PANY = "collage_overflow_pany"
        private const val KEY_OVERFLOW_FILTER = "collage_overflow_filter"
        private const val KEY_SPACING = "collage_spacing"
        private const val KEY_BORDER_W = "collage_border_w"
        private const val KEY_BORDER_COLOR = "collage_border_color"
        private const val KEY_BG_COLOR = "collage_bg_color"
        private const val KEY_SELECTED = "collage_selected"
        private const val KEY_FILENAME = "collage_filename"
        private const val KEY_FORMAT_ID = "collage_format_id"
        private const val KEY_QUALITY = "collage_quality"
        private const val KEY_OUTFILE = "collage_outfile"
    }

    /** Colour choices for borders and background. The two brand entries
     *  resolve from the theme tokens (primary / success); the rest are
     *  generic content colours the user picks for their collage. Lazy:
     *  the tokens need a Context, so they resolve on first use. */
    private val SWATCH_COLORS: List<Int> by lazy {
        listOf(
            Color.WHITE,
            Color.BLACK,
            Color.rgb(0x9E, 0x9E, 0x9E),
            ContextCompat.getColor(this, R.color.primary),
            ContextCompat.getColor(this, R.color.success),
            Color.rgb(0xC6, 0x28, 0x28),
            Color.rgb(0xF9, 0xA8, 0x25),
            Color.rgb(0x2E, 0x7D, 0x32),
        )
    }

    private lateinit var previewView: ImageView
    private lateinit var previewContainer: View
    private lateinit var emptyStateView: View
    private lateinit var layoutDetailView: TextView
    private lateinit var stripAdapter: CellStripAdapter
    private lateinit var layoutGroup: MaterialButtonToggleGroup
    private lateinit var cellControls: View
    private lateinit var tvCellTitle: TextView
    private lateinit var btnFilter: MaterialButton
    private lateinit var seekZoom: SeekBar
    private lateinit var tvZoomValue: TextView
    private lateinit var seekSpacing: SeekBar
    private lateinit var tvSpacingValue: TextView
    private lateinit var seekBorder: SeekBar
    private lateinit var tvBorderValue: TextView
    private lateinit var borderColours: LinearLayout
    private lateinit var bgColours: LinearLayout
    private lateinit var etFilename: EditText
    private lateinit var rgFormat: RadioGroup
    private lateinit var tvQualityLabel: TextView
    private lateinit var seekQuality: SeekBar
    private lateinit var btnExport: MaterialButton
    private lateinit var btnShare: MaterialButton
    private lateinit var btnDownloads: MaterialButton
    private lateinit var tvResult: TextView

    /** One slot per layout cell; null = empty slot. Always layout-sized. */
    private val cells = mutableListOf<CollageCell?>()
    /**
     * Photos pushed out when switching to a smaller layout, in order.
     * They refill the new empty slots when switching back to a bigger
     * layout, so a layout switch never silently deletes a photo.
     */
    private val overflow = mutableListOf<CollageCell>()
    private var layout = CollageLayout.GRID_2X2
    private var style = CollageStyle()
    /** Selected cell index (-1 = none). */
    private var selectedIndex = -1
    /** Picker target: -1 = fill empty slots, >= 0 = replace that cell. */
    private var pendingTarget = -1
    private var busy = false
    private var outFile: File? = null

    /** The bitmap currently shown in the preview (owned here, recycled on replace). */
    private var previewBitmap: Bitmap? = null
    /** Latest render snapshot; the render loop always uses the newest one. */
    private var pendingCells: List<CollageCell?> = emptyList()
    private var pendingLayout: CollageLayout = CollageLayout.GRID_2X2
    private var pendingStyle: CollageStyle = CollageStyle()
    private var renderPending = false
    private var renderJob: Job? = null

    // Drag-to-pan state for the selected cell in the preview.
    private var panLastX = 0f
    private var panLastY = 0f
    private var panMovedDist = 0f
    private var panActive = false
    private var panImgW = 0
    private var panImgH = 0
    private var panCellAspect = 1f
    private var panCellRect: RectF? = null
    private var panWindow: RectF? = null

    /** Pinch-to-zoom state for the preview (see [onPreviewTouch]). */
    private lateinit var pinchDetector: ScaleGestureDetector
    private var pinchCellIndex = -1
    private var pinchLastFocusX = 0f
    private var pinchLastFocusY = 0f
    private var pinchActive = false
    /** True once a pinch has happened in the current gesture (suppresses the tap). */
    private var pinchUsed = false
    /** Last single-tap up (time + position) for double-tap-to-reset. */
    private var lastTapUpTime = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f

    private val galleryLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) { uris.mapNotNull { copyUriToCache(it) } }
            if (files.isEmpty()) {
                Toast.makeText(this@CollageActivity, R.string.no_image_loaded, Toast.LENGTH_LONG).show()
                return@launch
            }
            addPickedFiles(files, pendingTarget)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_collage)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        title = getString(R.string.collage_title)

        previewView = findViewById(R.id.collage_preview)
        previewContainer = findViewById(R.id.collage_preview_container)
        emptyStateView = findViewById(R.id.empty_state)
        layoutDetailView = findViewById(R.id.tv_layout_detail)
        cellControls = findViewById(R.id.cell_controls)
        tvCellTitle = findViewById(R.id.tv_cell_title)
        btnFilter = findViewById(R.id.btn_filter)
        seekZoom = findViewById(R.id.seek_zoom)
        tvZoomValue = findViewById(R.id.tv_zoom_value)
        seekSpacing = findViewById(R.id.seek_spacing)
        tvSpacingValue = findViewById(R.id.tv_spacing_value)
        seekBorder = findViewById(R.id.seek_border)
        tvBorderValue = findViewById(R.id.tv_border_value)
        borderColours = findViewById(R.id.border_colours)
        bgColours = findViewById(R.id.bg_colours)
        etFilename = findViewById(R.id.et_collage_name)
        rgFormat = findViewById(R.id.rg_format)
        tvQualityLabel = findViewById(R.id.tv_quality_label)
        seekQuality = findViewById(R.id.seek_quality)
        btnExport = findViewById(R.id.btn_export)
        btnShare = findViewById(R.id.btn_share)
        btnDownloads = findViewById(R.id.btn_downloads)
        tvResult = findViewById(R.id.tv_result)
        layoutGroup = findViewById(R.id.layout_group)

        etFilename.setText("Collage")

        // Cells start empty, sized to the default layout.
        repeat(layout.capacity) { cells.add(null) }

        // Cell strip: horizontal tiles, long-press drag to reorder.
        val strip = findViewById<RecyclerView>(R.id.cell_strip)
        strip.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        stripAdapter = CellStripAdapter(
            getCells = { cells },
            getSelected = { selectedIndex },
            onTileClick = { index ->
                if (cells.getOrNull(index) == null) showAddMenu(index) else selectCell(index)
            },
            onRemoveClick = { index -> removeCell(index) },
        )
        strip.adapter = stripAdapter
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT, 0,
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder,
            ): Boolean {
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                Collections.swap(cells, from, to)
                if (selectedIndex == from) selectedIndex = to
                else if (selectedIndex == to) selectedIndex = from
                stripAdapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                stripAdapter.notifyDataSetChanged()
                updateCellControls()
                requestPreviewRender()
            }
        }).attachToRecyclerView(strip)

        findViewById<MaterialButton>(R.id.btn_add_photos).setOnClickListener { showAddMenu(-1) }
        layoutGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            // selectionRequired keeps one button checked, so an uncheck
            // event only ever precedes the new button's check event.
            if (!isChecked) return@addOnButtonCheckedListener
            val newLayout = layoutForButton(checkedId) ?: return@addOnButtonCheckedListener
            if (newLayout != layout) applyLayout(newLayout)
        }
        // The short layout names under the icon buttons are part of the
        // option: tapping one selects its layout, like tapping the icon.
        val layoutLabelClicks = mapOf(
            R.id.tv_layout_label_2x2 to R.id.btn_layout_2x2,
            R.id.tv_layout_label_3x3 to R.id.btn_layout_3x3,
            R.id.tv_layout_label_2x1 to R.id.btn_layout_2x1,
            R.id.tv_layout_label_1x2 to R.id.btn_layout_1x2,
            R.id.tv_layout_label_side to R.id.btn_layout_side,
        )
        layoutLabelClicks.forEach { (labelId, buttonId) ->
            findViewById<TextView>(labelId).setOnClickListener { layoutGroup.check(buttonId) }
        }

        findViewById<MaterialButton>(R.id.btn_rotate).setOnClickListener {
            val cell = selectedCell() ?: return@setOnClickListener
            cells[selectedIndex] = cell.copy(rotation = (cell.rotation + 90) % 360)
            requestPreviewRender()
        }
        btnFilter.setOnClickListener {
            val cell = selectedCell() ?: return@setOnClickListener
            val next = when (cell.filter) {
                CollageFilter.NONE -> CollageFilter.GRAYSCALE
                CollageFilter.GRAYSCALE -> CollageFilter.BLACK_WHITE
                CollageFilter.BLACK_WHITE -> CollageFilter.SEPIA
                CollageFilter.SEPIA -> CollageFilter.NONE
            }
            cells[selectedIndex] = cell.copy(filter = next)
            updateCellControls()
            requestPreviewRender()
        }
        findViewById<MaterialButton>(R.id.btn_replace).setOnClickListener {
            if (selectedCell() != null) showAddMenu(selectedIndex)
        }
        findViewById<MaterialButton>(R.id.btn_remove).setOnClickListener {
            val index = selectedIndex
            if (cells.getOrNull(index) != null) removeCell(index)
        }

        seekZoom.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                val cell = selectedCell() ?: return
                val zoom = 1f + progress / 100f
                // Back at 1x the whole photo is visible, so any old pan
                // is meaningless — clear it, or it would snap the photo
                // sideways the next time the user zooms in.
                cells[selectedIndex] = cell.copy(
                    zoom = zoom,
                    panX = if (zoom <= 1f) 0f else cell.panX,
                    panY = if (zoom <= 1f) 0f else cell.panY,
                )
                tvZoomValue.text = getString(R.string.collage_zoom_value, zoom)
                requestPreviewRender()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        seekSpacing.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                style = style.copy(spacingDp = progress)
                tvSpacingValue.text = getString(R.string.collage_dp_value, progress)
                requestPreviewRender()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        seekBorder.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                style = style.copy(borderWidthDp = progress)
                tvBorderValue.text = getString(R.string.collage_dp_value, progress)
                requestPreviewRender()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })

        buildSwatches(borderColours, style.borderColor) { color ->
            style = style.copy(borderColor = color)
            requestPreviewRender()
        }
        buildSwatches(bgColours, style.backgroundColor) { color ->
            style = style.copy(backgroundColor = color)
            requestPreviewRender()
        }

        rgFormat.setOnCheckedChangeListener { _, _ -> syncQualityVisibility() }
        seekQuality.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                tvQualityLabel.text = getString(R.string.quality) + ": ${progress + 1}"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        syncQualityVisibility()

        btnExport.setOnClickListener { exportCollage() }
        btnShare.setOnClickListener {
            outFile?.let { ShareHelper.shareFile(this, it, mimeFor(it), it.name) }
        }
        btnDownloads.setOnClickListener { saveToDownloads() }

        // Pinch-to-zoom on the preview (ZoomableImageView pattern:
        // ScaleGestureDetector, 1x–3x to match the zoom slider and the
        // renderer). The pinch zooms the photo under the focal point and
        // pans it as the focal point moves; the strip's long-press drag
        // reorder is untouched — it lives on the RecyclerView, not here.
        pinchDetector = ScaleGestureDetector(
            this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    val index = cellIndexAtPoint(detector.focusX, detector.focusY)
                    if (cells.getOrNull(index) == null) return false
                    if (index != selectedIndex) selectCell(index)
                    if (!beginCellPan(index)) return false
                    pinchCellIndex = index
                    pinchLastFocusX = detector.focusX
                    pinchLastFocusY = detector.focusY
                    pinchActive = true
                    pinchUsed = true
                    // Keep the ScrollView from stealing the gesture.
                    previewView.parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val cell = cells.getOrNull(pinchCellIndex) ?: return false
                    val newZoom = (cell.zoom * detector.scaleFactor).coerceIn(1f, 3f)
                    // Back at 1x the whole photo is visible: clear any
                    // old pan, or it would snap the photo sideways the
                    // next time the user zooms in.
                    val newPanX = if (newZoom <= 1f) 0f else cell.panX
                    val newPanY = if (newZoom <= 1f) 0f else cell.panY
                    cells[pinchCellIndex] = cell.copy(zoom = newZoom, panX = newPanX, panY = newPanY)
                    // Rebuild the pan window at the new zoom before
                    // panning, so the focal-point shift is measured
                    // against the current window.
                    panWindow = CollageRenderer.coverWindow(
                        panImgW, panImgH, panCellAspect, newZoom, newPanX, newPanY,
                    )
                    val fdx = detector.focusX - pinchLastFocusX
                    val fdy = detector.focusY - pinchLastFocusY
                    pinchLastFocusX = detector.focusX
                    pinchLastFocusY = detector.focusY
                    if (pinchCellIndex == selectedIndex && (fdx != 0f || fdy != 0f)) {
                        applyPanDelta(fdx, fdy)
                    }
                    val updated = cells.getOrNull(pinchCellIndex) ?: return true
                    if (pinchCellIndex == selectedIndex) syncZoomUi(updated.zoom)
                    requestPreviewRender()
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    pinchActive = false
                    pinchCellIndex = -1
                    panActive = false
                    panWindow = null
                    // Do NOT release the ScrollView intercept here: a
                    // finger may still be down (one finger lifted, the
                    // other still dragging). onPreviewTouch releases it
                    // on ACTION_UP / ACTION_CANCEL, when the gesture is
                    // really over.
                    requestPreviewRender()
                }
            },
        )

        previewView.setOnTouchListener { _, event -> onPreviewTouch(event) }

        if (savedInstanceState != null) restoreState(savedInstanceState)
        tvSpacingValue.text = getString(R.string.collage_dp_value, style.spacingDp)
        tvBorderValue.text = getString(R.string.collage_dp_value, style.borderWidthDp)
        tvQualityLabel.text = getString(R.string.quality) + ": ${seekQuality.progress + 1}"
        stripAdapter.notifyDataSetChanged()
        updateCellControls()
        updateExportEnabled()
        updateLayoutDetail()
        sizePreviewContainer()
        requestPreviewRender()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    override fun onDestroy() {
        super.onDestroy()
        renderJob?.cancel()
        previewBitmap?.recycle()
        previewBitmap = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_LAYOUT, layout.ordinal)
        outState.putStringArrayList(KEY_CELLS_PATHS, ArrayList(cells.map { it?.source?.absolutePath ?: "" }))
        outState.putIntArray(KEY_CELLS_ROT, cells.map { it?.rotation ?: 0 }.toIntArray())
        outState.putFloatArray(KEY_CELLS_ZOOM, cells.map { it?.zoom ?: 1f }.toFloatArray())
        outState.putFloatArray(KEY_CELLS_PANX, cells.map { it?.panX ?: 0f }.toFloatArray())
        outState.putFloatArray(KEY_CELLS_PANY, cells.map { it?.panY ?: 0f }.toFloatArray())
        outState.putStringArrayList(KEY_CELLS_FILTER, ArrayList(cells.map { it?.filter?.name ?: CollageFilter.NONE.name }))
        outState.putStringArrayList(KEY_OVERFLOW_PATHS, ArrayList(overflow.map { it.source.absolutePath }))
        outState.putIntArray(KEY_OVERFLOW_ROT, overflow.map { it.rotation }.toIntArray())
        outState.putFloatArray(KEY_OVERFLOW_ZOOM, overflow.map { it.zoom }.toFloatArray())
        outState.putFloatArray(KEY_OVERFLOW_PANX, overflow.map { it.panX }.toFloatArray())
        outState.putFloatArray(KEY_OVERFLOW_PANY, overflow.map { it.panY }.toFloatArray())
        outState.putStringArrayList(KEY_OVERFLOW_FILTER, ArrayList(overflow.map { it.filter.name }))
        outState.putInt(KEY_SPACING, style.spacingDp)
        outState.putInt(KEY_BORDER_W, style.borderWidthDp)
        outState.putInt(KEY_BORDER_COLOR, style.borderColor)
        outState.putInt(KEY_BG_COLOR, style.backgroundColor)
        outState.putInt(KEY_SELECTED, selectedIndex)
        outState.putString(KEY_FILENAME, etFilename.text.toString())
        outState.putInt(KEY_FORMAT_ID, rgFormat.checkedRadioButtonId)
        outState.putInt(KEY_QUALITY, seekQuality.progress)
        outState.putString(KEY_OUTFILE, outFile?.absolutePath)
    }

    private fun restoreState(state: Bundle) {
        layout = CollageLayout.values().getOrNull(state.getInt(KEY_LAYOUT, 0)) ?: CollageLayout.GRID_2X2
        layoutGroup.check(buttonIdFor(layout))
        val paths = state.getStringArrayList(KEY_CELLS_PATHS) ?: arrayListOf()
        val rots = state.getIntArray(KEY_CELLS_ROT) ?: IntArray(0)
        val zooms = state.getFloatArray(KEY_CELLS_ZOOM) ?: FloatArray(0)
        val panXs = state.getFloatArray(KEY_CELLS_PANX) ?: FloatArray(0)
        val panYs = state.getFloatArray(KEY_CELLS_PANY) ?: FloatArray(0)
        val filters = state.getStringArrayList(KEY_CELLS_FILTER) ?: arrayListOf()
        cells.clear()
        paths.forEachIndexed { i, path ->
            val file = File(path)
            cells.add(
                if (path.isNotEmpty() && file.exists()) {
                    CollageCell(
                        source = file,
                        rotation = rots.getOrNull(i) ?: 0,
                        zoom = zooms.getOrNull(i) ?: 1f,
                        panX = panXs.getOrNull(i) ?: 0f,
                        panY = panYs.getOrNull(i) ?: 0f,
                        filter = runCatching { CollageFilter.valueOf(filters.getOrNull(i) ?: "") }
                            .getOrDefault(CollageFilter.NONE),
                    )
                } else {
                    null
                },
            )
        }
        while (cells.size < layout.capacity) cells.add(null)
        while (cells.size > layout.capacity) {
            val dropped = cells.removeAt(cells.size - 1)
            if (dropped != null) overflow.add(0, dropped)
        }
        val oPaths = state.getStringArrayList(KEY_OVERFLOW_PATHS) ?: arrayListOf()
        val oRots = state.getIntArray(KEY_OVERFLOW_ROT) ?: IntArray(0)
        val oZooms = state.getFloatArray(KEY_OVERFLOW_ZOOM) ?: FloatArray(0)
        val oPanXs = state.getFloatArray(KEY_OVERFLOW_PANX) ?: FloatArray(0)
        val oPanYs = state.getFloatArray(KEY_OVERFLOW_PANY) ?: FloatArray(0)
        val oFilters = state.getStringArrayList(KEY_OVERFLOW_FILTER) ?: arrayListOf()
        oPaths.forEachIndexed { i, path ->
            val file = File(path)
            if (file.exists()) {
                overflow.add(
                    CollageCell(
                        source = file,
                        rotation = oRots.getOrNull(i) ?: 0,
                        zoom = oZooms.getOrNull(i) ?: 1f,
                        panX = oPanXs.getOrNull(i) ?: 0f,
                        panY = oPanYs.getOrNull(i) ?: 0f,
                        filter = runCatching { CollageFilter.valueOf(oFilters.getOrNull(i) ?: "") }
                            .getOrDefault(CollageFilter.NONE),
                    ),
                )
            }
        }
        style = CollageStyle(
            spacingDp = state.getInt(KEY_SPACING, style.spacingDp),
            borderWidthDp = state.getInt(KEY_BORDER_W, style.borderWidthDp),
            borderColor = state.getInt(KEY_BORDER_COLOR, style.borderColor),
            backgroundColor = state.getInt(KEY_BG_COLOR, style.backgroundColor),
        )
        seekSpacing.progress = style.spacingDp
        seekBorder.progress = style.borderWidthDp
        buildSwatches(borderColours, style.borderColor) { color ->
            style = style.copy(borderColor = color)
            requestPreviewRender()
        }
        buildSwatches(bgColours, style.backgroundColor) { color ->
            style = style.copy(backgroundColor = color)
            requestPreviewRender()
        }
        selectedIndex = state.getInt(KEY_SELECTED, -1)
        if (selectedIndex !in cells.indices || cells[selectedIndex] == null) selectedIndex = -1
        etFilename.setText(state.getString(KEY_FILENAME, "Collage"))
        rgFormat.check(state.getInt(KEY_FORMAT_ID, R.id.rb_jpg))
        seekQuality.progress = state.getInt(KEY_QUALITY, seekQuality.progress)
        val outPath = state.getString(KEY_OUTFILE)
        if (!outPath.isNullOrEmpty()) {
            val file = File(outPath)
            if (file.exists()) {
                outFile = file
                tvResult.text = getString(
                    R.string.collage_saved, file.name, FormatUtils.formatSize(file.length()),
                )
                btnShare.visibility = View.VISIBLE
                btnDownloads.visibility = View.VISIBLE
            }
        }
    }

    /** The selected filled cell, or null (and the selection is cleared). */
    private fun selectedCell(): CollageCell? {
        val cell = cells.getOrNull(selectedIndex)
        if (cell == null) selectedIndex = -1
        return cell
    }

    private fun selectCell(index: Int) {
        selectedIndex = index
        stripAdapter.notifyDataSetChanged()
        updateCellControls()
    }

    private fun updateCellControls() {
        val cell = selectedCell()
        if (cell == null) {
            cellControls.visibility = View.GONE
            return
        }
        cellControls.visibility = View.VISIBLE
        tvCellTitle.text = getString(R.string.collage_cell_title, selectedIndex + 1)
        btnFilter.text = getString(R.string.collage_filter, filterLabel(cell.filter))
        syncZoomUi(cell.zoom)
    }

    /** Keep the zoom slider + value label in step with [zoom] (slider or pinch). */
    private fun syncZoomUi(zoom: Float) {
        seekZoom.progress = ((zoom - 1f) * 100f).roundToInt().coerceIn(0, 200)
        tvZoomValue.text = getString(R.string.collage_zoom_value, zoom)
    }

    private fun filterLabel(filter: CollageFilter): String = when (filter) {
        CollageFilter.NONE -> getString(R.string.collage_filter_none)
        CollageFilter.GRAYSCALE -> getString(R.string.collage_filter_grayscale)
        CollageFilter.BLACK_WHITE -> getString(R.string.collage_filter_bw)
        CollageFilter.SEPIA -> getString(R.string.collage_filter_sepia)
    }

    /**
     * Remove the photo in [index] after the same confirmation the
     * per-cell Remove button used to own. Shared by that button and by
     * the × on each filled strip tile.
     */
    private fun removeCell(index: Int) {
        if (cells.getOrNull(index) == null) return
        AlertDialog.Builder(this)
            .setTitle(R.string.collage_remove_title)
            .setMessage(getString(R.string.collage_remove_message, index + 1))
            .setPositiveButton(R.string.delete) { _, _ ->
                cells[index] = null
                selectedIndex = -1
                stripAdapter.notifyDataSetChanged()
                updateCellControls()
                updateExportEnabled()
                requestPreviewRender()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** "2×2 · Square · 1:1" line under the layout buttons. */
    private fun updateLayoutDetail() {
        layoutDetailView.text = getString(
            R.string.collage_layout_detail,
            getString(layout.labelRes),
            aspectLabel(layout),
        )
    }

    private fun aspectLabel(layout: CollageLayout): String = getString(
        when (layout) {
            CollageLayout.GRID_2X2, CollageLayout.GRID_3X3 -> R.string.collage_aspect_square
            CollageLayout.TWO_BY_ONE -> R.string.collage_aspect_wide_2_1
            CollageLayout.ONE_BY_TWO -> R.string.collage_aspect_tall_1_2
            CollageLayout.SIDE_BY_SIDE -> R.string.collage_aspect_wide_3_2
        },
    )

    /**
     * Size the preview container to the chosen layout's aspect ratio, so
     * the live preview is the same shape as the export (clamped so a
     * tall layout never pushes the controls off a 360dp screen, and so
     * a wide layout still gets a usable preview).
     */
    private fun sizePreviewContainer() {
        previewContainer.post {
            val w = previewContainer.width
            if (w <= 0) return@post
            val targetH = (w / layout.aspect).roundToInt().coerceIn(dp(160), dp(360))
            val params = previewContainer.layoutParams
            if (params.height != targetH) {
                params.height = targetH
                previewContainer.layoutParams = params
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun updateExportEnabled() {
        btnExport.isEnabled = !busy && cells.any { it != null }
    }

    private fun updateEmptyState() {
        if (cells.none { it != null }) {
            EmptyState.show(
                emptyStateView,
                getString(R.string.collage_empty_title),
                getString(R.string.collage_empty_message),
            )
        } else {
            EmptyState.hide(emptyStateView)
        }
    }

    /** Re-render the preview from the latest state (serialised, latest wins). */
    private fun requestPreviewRender() {
        pendingCells = cells.toList()
        pendingLayout = layout
        pendingStyle = style
        if (renderJob?.isActive == true) {
            renderPending = true
            return
        }
        renderJob = lifecycleScope.launch {
            do {
                renderPending = false
                val snapCells = pendingCells
                val snapLayout = pendingLayout
                val snapStyle = pendingStyle
                val bmp = withContext(Dispatchers.Default) {
                    CollageRenderer.render(
                        this@CollageActivity, snapCells, snapLayout, snapStyle,
                        CollageRenderer.PREVIEW_MAX_EDGE,
                    )
                }
                if (isDestroyed) {
                    bmp?.recycle()
                } else {
                    previewBitmap?.recycle()
                    previewBitmap = bmp
                    previewView.setImageBitmap(bmp)
                    updateEmptyState()
                }
            } while (renderPending)
        }
    }

    // ---- Layout switching -------------------------------------------------

    private fun layoutForButton(buttonId: Int): CollageLayout? = when (buttonId) {
        R.id.btn_layout_2x2 -> CollageLayout.GRID_2X2
        R.id.btn_layout_3x3 -> CollageLayout.GRID_3X3
        R.id.btn_layout_2x1 -> CollageLayout.TWO_BY_ONE
        R.id.btn_layout_1x2 -> CollageLayout.ONE_BY_TWO
        R.id.btn_layout_side -> CollageLayout.SIDE_BY_SIDE
        else -> null
    }

    private fun buttonIdFor(layout: CollageLayout): Int = when (layout) {
        CollageLayout.GRID_2X2 -> R.id.btn_layout_2x2
        CollageLayout.GRID_3X3 -> R.id.btn_layout_3x3
        CollageLayout.TWO_BY_ONE -> R.id.btn_layout_2x1
        CollageLayout.ONE_BY_TWO -> R.id.btn_layout_1x2
        CollageLayout.SIDE_BY_SIDE -> R.id.btn_layout_side
    }

    private fun applyLayout(newLayout: CollageLayout) {
        val oldCapacity = cells.size
        val newCapacity = newLayout.capacity
        if (newCapacity < oldCapacity) {
            var moved = 0
            for (i in newCapacity until oldCapacity) {
                cells[i]?.let { overflow.add(it); moved++ }
            }
            cells.subList(newCapacity, oldCapacity).clear()
            if (moved > 0) {
                Toast.makeText(this, getString(R.string.collage_overflow, moved), Toast.LENGTH_LONG).show()
            }
        } else if (newCapacity > oldCapacity) {
            repeat(newCapacity - oldCapacity) {
                cells.add(overflow.removeFirstOrNull())
            }
        }
        layout = newLayout
        if (selectedIndex >= cells.size || cells.getOrNull(selectedIndex) == null) {
            selectedIndex = -1
        }
        // A new layout re-lays the photos, so every zoom/crop resets
        // to fit — otherwise a photo stays stuck zoomed into a dark
        // corner of itself under the new cell shape, and the old pan
        // window (built for the previous layout's cells) would pan the
        // photo to the wrong place. Overflow photos reset too, so they
        // come back fitted when the layout grows again.
        for (i in cells.indices) {
            cells[i] = cells[i]?.copy(zoom = 1f, panX = 0f, panY = 0f)
        }
        for (i in overflow.indices) {
            overflow[i] = overflow[i].copy(zoom = 1f, panX = 0f, panY = 0f)
        }
        panActive = false
        panWindow = null
        panCellRect = null
        pinchActive = false
        pinchCellIndex = -1
        stripAdapter.notifyDataSetChanged()
        updateCellControls()
        updateExportEnabled()
        updateLayoutDetail()
        sizePreviewContainer()
        requestPreviewRender()
    }

    // ---- Source picking ---------------------------------------------------

    private fun showAddMenu(targetIndex: Int) {
        pendingTarget = targetIndex
        val items = arrayOf(
            getString(R.string.collage_from_documents),
            getString(R.string.collage_from_gallery),
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.collage_add_photos)
            .setItems(items) { _, which ->
                if (which == 0) pickDocument() else galleryLauncher.launch(arrayOf("image/*"))
            }
            .show()
    }

    private fun pickDocument() {
        lifecycleScope.launch {
            val docs = withContext(Dispatchers.IO) { DocumentStore.listDocuments(this@CollageActivity) }
            if (!isUsable()) return@launch
            if (docs.isEmpty()) {
                Toast.makeText(this@CollageActivity, R.string.empty_docs_text, Toast.LENGTH_LONG).show()
                return@launch
            }
            val names = docs.map { "${it.name} (${it.pages.size})" }.toTypedArray()
            AlertDialog.Builder(this@CollageActivity)
                .setTitle(R.string.pick_document_title)
                .setItems(names) { _, which -> showPagePicker(docs[which]) }
                .show()
        }
    }

    /** Grid picker for one document's pages (Coil thumbnails, multi-select). */
    private fun showPagePicker(doc: ScannedDocument) {
        val ctx = this
        val files = doc.pages.map { DocumentStore.pageFile(ctx, doc.id, it.fileName) }
        val container = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val pad = resources.getDimensionPixelSize(R.dimen.dialog_padding_small)
            setPadding(pad, pad, pad, pad)
        }
        val recycler = RecyclerView(ctx).apply {
            layoutManager = GridLayoutManager(ctx, 3)
        }
        val doneButton = MaterialButton(ctx).apply {
            text = getString(R.string.collage_add, 0)
            isEnabled = false
        }
        val adapter = PagePickAdapter(files) { count ->
            doneButton.text = getString(R.string.collage_add, count)
            doneButton.isEnabled = count > 0
        }
        recycler.adapter = adapter
        // Fix-all: 420dp of grid + title + Done + Cancel overflowed a
        // short screen at a large font scale — cap the grid at 55% of
        // the screen height (420dp on tall screens, less on short ones).
        val maxHeightPx = (resources.displayMetrics.heightPixels * 0.55).toInt()
        val heightPx = minOf((420 * resources.displayMetrics.density).toInt(), maxHeightPx)
        container.addView(
            recycler,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                heightPx,
            ),
        )
        container.addView(
            doneButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = resources.getDimensionPixelSize(R.dimen.spacing_small) },
        )
        val dialog = AlertDialog.Builder(ctx)
            .setTitle(getString(R.string.collage_pick_pages_title, doc.name))
            .setView(container)
            .setNegativeButton(R.string.cancel, null)
            .create()
        doneButton.setOnClickListener {
            val picked = adapter.selected.sorted().map { files[it] }
            addPickedFiles(picked, pendingTarget)
            dialog.dismiss()
        }
        dialog.show()
    }

    /**
     * Fill cells with [files]: a target cell is replaced first, then the
     * remaining files fill empty slots in order. Files that do not fit are
     * reported instead of being silently dropped.
     */
    private fun addPickedFiles(files: List<File>, targetIndex: Int) {
        if (files.isEmpty()) return
        val queue = files.toMutableList()
        if (targetIndex in cells.indices) {
            cells[targetIndex] = CollageCell(queue.removeAt(0))
            selectedIndex = targetIndex
        }
        var i = 0
        while (queue.isNotEmpty() && i < cells.size) {
            if (cells[i] == null) {
                cells[i] = CollageCell(queue.removeAt(0))
                if (selectedIndex < 0) selectedIndex = i
            }
            i++
        }
        if (queue.isNotEmpty()) {
            Toast.makeText(this, R.string.collage_layout_full, Toast.LENGTH_LONG).show()
        }
        stripAdapter.notifyDataSetChanged()
        updateCellControls()
        updateExportEnabled()
        requestPreviewRender()
    }

    /** Copy a gallery Uri into the cache dir (same pattern as ConvertActivity). */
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
            val out = File(cacheDir, "collage_${System.currentTimeMillis()}_${(0..9999).random()}$ext")
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(out).use { output -> input.copyTo(output) }
            }
            if (out.exists() && out.length() > 0) out else null
        } catch (e: Exception) {
            null
        }
    }

    // ---- Preview touch: tap to select, pinch to zoom, drag to pan ----

    private fun onPreviewTouch(event: MotionEvent): Boolean {
        pinchDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pinchUsed = false
                panMovedDist = 0f
                panActive = false
                panLastX = event.x
                panLastY = event.y
                // Claim the whole gesture from the parent ScrollView
                // right now, on the first finger down. Waiting until
                // onScaleBegin is too late: the ScrollView intercepts
                // the first finger's moves past touch slop, so the
                // second finger never reaches the pinch detector and
                // the pinch feels blocked — and a single-finger pan
                // gets stolen mid-drag the same way.
                previewView.parent?.requestDisallowInterceptTouchEvent(true)
                val cell = selectedCell()
                if (cell != null && cell.zoom > 1.05f) {
                    beginCellPan(selectedIndex)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                // While a pinch is in progress the scale listener owns
                // the gesture — the single-finger pan must not also run.
                if (panActive && !pinchActive) {
                    val dx = event.x - panLastX
                    val dy = event.y - panLastY
                    panLastX = event.x
                    panLastY = event.y
                    panMovedDist += hypot(dx, dy)
                    val slop = ViewConfiguration.get(this).scaledTouchSlop
                    if (panMovedDist > slop) {
                        // Keep the ScrollView out for the whole drag:
                        // it re-checks interception on every move.
                        previewView.parent?.requestDisallowInterceptTouchEvent(true)
                        applyPanDelta(dx, dy)
                        requestPreviewRender()
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasPan = panActive && panMovedDist > ViewConfiguration.get(this).scaledTouchSlop
                panActive = false
                panWindow = null
                // The gesture is over: give the ScrollView its
                // interception back (onScaleEnd deliberately does not
                // do this — a finger can still be down then).
                previewView.parent?.requestDisallowInterceptTouchEvent(false)
                // A pinch is not a tap: never open the add menu or
                // reselect after pinching.
                if (!wasPan && !pinchUsed && event.actionMasked == MotionEvent.ACTION_UP) {
                    val now = SystemClock.uptimeMillis()
                    val isDoubleTap = now - lastTapUpTime <
                        ViewConfiguration.getDoubleTapTimeout() &&
                        hypot(event.x - lastTapX, event.y - lastTapY) <
                        ViewConfiguration.get(this).scaledDoubleTapSlop
                    lastTapUpTime = now
                    lastTapX = event.x
                    lastTapY = event.y
                    // Double-tap a zoomed photo resets its zoom back
                    // to fit (same pattern as the Crop screen); a
                    // double-tap on a fitted or empty photo is just
                    // a tap.
                    if (!isDoubleTap || !resetCellCropAt(event.x, event.y)) {
                        handlePreviewTap(event.x, event.y)
                    }
                } else {
                    requestPreviewRender()
                }
            }
        }
        return true
    }

    /**
     * Reset the photo under a preview-view point to fit (zoom 1x, no
     * pan). Returns false when there is nothing to reset (empty slot,
     * or the photo is already fitted), so the caller can treat the tap
     * normally instead.
     */
    private fun resetCellCropAt(x: Float, y: Float): Boolean {
        val index = cellIndexAtPoint(x, y)
        val cell = cells.getOrNull(index) ?: return false
        if (cell.zoom <= 1.01f && cell.panX == 0f && cell.panY == 0f) return false
        cells[index] = cell.copy(zoom = 1f, panX = 0f, panY = 0f)
        if (index == selectedIndex) syncZoomUi(1f)
        // Same confirmation as the Crop screen's double-tap reset.
        Toast.makeText(this, R.string.crop_zoom_reset, Toast.LENGTH_SHORT).show()
        requestPreviewRender()
        return true
    }

    /**
     * Set up the pan window for [index]'s cell: decode a small copy for
     * exact image dims (same pipeline as the renderer, so the pan math
     * matches the render), honouring rotation. Returns false when the
     * cell can't be panned (empty slot or undecodable). Does not check
     * zoom — the caller decides whether panning applies (a pinch can
     * start at 1x and zoom in).
     */
    private fun beginCellPan(index: Int): Boolean {
        val cell = cells.getOrNull(index) ?: return false
        val small = Bitmaps.loadForEdit(this, cell.source.absolutePath, 800) ?: return false
        var w = small.width
        var h = small.height
        small.recycle()
        if (cell.rotation % 180 != 0) {
            val tmp = w
            w = h
            h = tmp
        }
        val rect = layout.cellRects().getOrNull(index) ?: return false
        panImgW = w
        panImgH = h
        // Fraction aspect times canvas aspect = real cell aspect.
        panCellAspect = (rect.width() / rect.height()) * layout.aspect
        panCellRect = rect
        panWindow = CollageRenderer.coverWindow(
            w, h, panCellAspect, cell.zoom, cell.panX, cell.panY,
        )
        panActive = true
        return true
    }

    /**
     * A view-space drag (dx, dy in preview-view px) as a pan of the
     * selected cell's zoom window. Shared by the single-finger drag and
     * by the pinch focal-point movement. No-op when nothing is set up.
     */
    private fun applyPanDelta(dx: Float, dy: Float) {
        val bmp = previewBitmap ?: return
        val window = panWindow ?: return
        val rect = panCellRect ?: return
        val cell = selectedCell() ?: return
        // At 1x the whole photo is visible: there is nothing to pan,
        // and panning here would only store a stale offset that snaps
        // the photo sideways on the next zoom-in.
        if (cell.zoom <= 1f) return
        val s = min(
            previewView.width.toFloat() / bmp.width,
            previewView.height.toFloat() / bmp.height,
        )
        val cellWBitmapPx = rect.width() * bmp.width
        val cellHBitmapPx = rect.height() * bmp.height
        // View px -> bitmap px -> image px. Dragging the photo right
        // moves the visible window left.
        val dxImg = (dx / s) * (window.width() / cellWBitmapPx)
        val dyImg = (dy / s) * (window.height() / cellHBitmapPx)
        val newCx = (window.centerX() - dxImg)
            .coerceIn(window.width() / 2f, panImgW - window.width() / 2f)
        val newCy = (window.centerY() - dyImg)
            .coerceIn(window.height() / 2f, panImgH - window.height() / 2f)
        val denomX = panImgW - window.width()
        val denomY = panImgH - window.height()
        val newPanX = if (denomX > 0f) {
            ((newCx - panImgW / 2f) * 2f / denomX).coerceIn(-1f, 1f)
        } else {
            0f
        }
        val newPanY = if (denomY > 0f) {
            ((newCy - panImgH / 2f) * 2f / denomY).coerceIn(-1f, 1f)
        } else {
            0f
        }
        cells[selectedIndex] = cell.copy(panX = newPanX, panY = newPanY)
        panWindow = CollageRenderer.coverWindow(
            panImgW, panImgH, panCellAspect, cell.zoom, newPanX, newPanY,
        )
    }

    /** Cell index under a preview-view point, or -1 when outside any cell. */
    private fun cellIndexAtPoint(x: Float, y: Float): Int {
        val bmp = previewBitmap ?: return -1
        val vw = previewView.width.toFloat()
        val vh = previewView.height.toFloat()
        if (vw <= 0f || vh <= 0f) return -1
        val s = min(vw / bmp.width, vh / bmp.height)
        val dx = (vw - bmp.width * s) / 2f
        val dy = (vh - bmp.height * s) / 2f
        val bx = (x - dx) / s
        val by = (y - dy) / s
        if (bx < 0f || by < 0f || bx > bmp.width || by > bmp.height) return -1
        val fx = bx / bmp.width
        val fy = by / bmp.height
        val index = layout.cellRects().indexOfFirst { it.contains(fx, fy) }
        return if (index in cells.indices) index else -1
    }

    /** Tap a preview cell to select it (or to add a photo to an empty slot). */
    private fun handlePreviewTap(x: Float, y: Float) {
        val index = cellIndexAtPoint(x, y)
        if (index < 0 || index >= cells.size) return
        if (cells[index] == null) showAddMenu(index) else selectCell(index)
    }

    // ---- Style swatches ---------------------------------------------------

    private fun buildSwatches(container: LinearLayout, selectedColor: Int, onPick: (Int) -> Unit) {
        container.removeAllViews()
        val size = (40 * resources.displayMetrics.density).toInt()
        val margin = (4 * resources.displayMetrics.density).toInt()
        val radius = 8 * resources.displayMetrics.density
        SWATCH_COLORS.forEach { color ->
            val swatch = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(size, size).apply { marginEnd = margin }
                gravity = android.view.Gravity.CENTER
                textSize = 18f
                tag = color
                // Fix-all: the swatches are plain colour squares — TalkBack
                // read them as empty. Name each colour (selection state
                // is appended in refreshSwatches).
                contentDescription = swatchColorName(color)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = radius
                    setColor(color)
                }
                setOnClickListener {
                    onPick(color)
                    refreshSwatches(container, color)
                }
            }
            container.addView(swatch)
        }
        refreshSwatches(container, selectedColor)
    }

    private fun refreshSwatches(container: LinearLayout, selectedColor: Int) {
        for (i in 0 until container.childCount) {
            val swatch = container.getChildAt(i) as TextView
            val color = swatch.tag as Int
            swatch.text = if (color == selectedColor) "✓" else ""
            swatch.setTextColor(if (isLightColor(color)) Color.BLACK else Color.WHITE)
            swatch.contentDescription = swatchColorName(color) +
                if (color == selectedColor) ", selected" else ""
        }
    }

    /** TalkBack label for a style swatch colour. */
    private fun swatchColorName(color: Int): String = when (color) {
        Color.WHITE -> "White"
        Color.BLACK -> "Black"
        Color.rgb(0x9E, 0x9E, 0x9E) -> "Grey"
        ContextCompat.getColor(this, R.color.primary) -> "Theme"
        ContextCompat.getColor(this, R.color.success) -> "Green"
        Color.rgb(0xC6, 0x28, 0x28) -> "Red"
        Color.rgb(0xF9, 0xA8, 0x25) -> "Amber"
        Color.rgb(0x2E, 0x7D, 0x32) -> "Dark green"
        else -> String.format("#%06X", 0xFFFFFF and color)
    }

    private fun isLightColor(color: Int): Boolean {
        val luminance = 0.299 * Color.red(color) + 0.587 * Color.green(color) +
            0.114 * Color.blue(color)
        return luminance > 128
    }

    private fun syncQualityVisibility() {
        // Quality only means something for JPG (PNG ignores it, PDF has none).
        val isJpg = rgFormat.checkedRadioButtonId == R.id.rb_jpg
        val vis = if (isJpg) View.VISIBLE else View.GONE
        tvQualityLabel.visibility = vis
        seekQuality.visibility = vis
    }

    // ---- Export -----------------------------------------------------------

    private fun exportCollage() {
        if (cells.none { it != null }) {
            Toast.makeText(this, R.string.collage_no_photos, Toast.LENGTH_SHORT).show()
            return
        }
        if (busy) return
        busy = true
        updateExportEnabled()
        val isPdf = rgFormat.checkedRadioButtonId == R.id.rb_pdf
        val format = when (rgFormat.checkedRadioButtonId) {
            R.id.rb_png -> ImageFormat.PNG
            else -> ImageFormat.JPEG
        }
        val quality = seekQuality.progress + 1
        val baseName = etFilename.text.toString().trim().ifEmpty { "Collage" }
        val cellsSnap = cells.toList()
        val layoutSnap = layout
        val styleSnap = style
        val progress = ProgressDialog.show(
            this, getString(R.string.collage_title), getString(R.string.collage_exporting),
        )
        lifecycleScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val ctx = this@CollageActivity
                    val ext = when {
                        isPdf -> "pdf"
                        format == ImageFormat.PNG -> "png"
                        else -> "jpg"
                    }
                    val out = DocumentStore.uniqueExportFile(ctx, baseName, ext)
                    val bmp = CollageRenderer.render(
                        ctx, cellsSnap, layoutSnap, styleSnap, CollageRenderer.EXPORT_MAX_EDGE,
                    ) ?: throw IllegalStateException(getString(R.string.collage_no_photos))
                    try {
                        if (isPdf) {
                            CollageRenderer.writePdf(bmp, out)
                        } else {
                            FileOutputStream(out).use { o ->
                                bmp.compress(ImageTools.compressFormat(format), quality, o)
                            }
                        }
                    } finally {
                        bmp.recycle()
                    }
                    out
                }
                outFile = file
                tvResult.text = getString(
                    R.string.collage_saved, file.name, FormatUtils.formatSize(file.length()),
                )
                btnShare.visibility = View.VISIBLE
                btnDownloads.visibility = View.VISIBLE
            } catch (e: Exception) {
                Toast.makeText(
                    this@CollageActivity,
                    getString(R.string.collage_error_export, e.message ?: ""),
                    Toast.LENGTH_LONG,
                ).show()
            } finally {
                progress.dismiss()
                busy = false
                updateExportEnabled()
            }
        }
    }

    private fun mimeFor(file: File): String = when (file.extension.lowercase()) {
        "png" -> "image/png"
        "pdf" -> "application/pdf"
        else -> "image/jpeg"
    }

    private fun saveToDownloads() {
        val file = outFile ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            Toast.makeText(this, R.string.downloads_unsupported, Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            val uri = withContext(Dispatchers.IO) {
                ShareHelper.saveToDownloads(this@CollageActivity, file, file.name, mimeFor(file))
            }
            Toast.makeText(
                this@CollageActivity,
                if (uri != null) getString(R.string.saved_downloads)
                else getString(R.string.error_save_downloads),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    /** True while this activity is still usable (picker dialog guard). */
    private fun isUsable(): Boolean = !isFinishing && !isDestroyed

    // ---- Adapters ---------------------------------------------------------
    // Plain (non-inner) classes with constructor lambdas: an inner class
    // may not declare a nested Holder class in Kotlin, and these adapters
    // need no other activity state.

    /** Strip tiles: one per layout slot, filled or an "Add" tile. */
    private class CellStripAdapter(
        private val getCells: () -> List<CollageCell?>,
        private val getSelected: () -> Int,
        private val onTileClick: (Int) -> Unit,
        private val onRemoveClick: (Int) -> Unit,
    ) : RecyclerView.Adapter<CellStripAdapter.Holder>() {

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.cell_thumb)
            val addIcon: ImageView = view.findViewById(R.id.cell_add_icon)
            val btnRemove: ImageButton = view.findViewById(R.id.cell_remove)
            val label: TextView = view.findViewById(R.id.cell_label)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_collage_cell, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = getCells().size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val cell = getCells().getOrNull(position)
            val ctx = holder.itemView.context
            if (cell != null && cell.source.exists()) {
                holder.thumb.background =
                    ContextCompat.getDrawable(ctx, R.drawable.collage_thumb_bg)
                holder.thumb.load(cell.source) {
                    memoryCacheKey(cell.source.absolutePath + "|" + cell.source.lastModified())
                }
                holder.addIcon.visibility = View.GONE
                holder.btnRemove.visibility = View.VISIBLE
                holder.label.text = ctx.getString(R.string.collage_cell_title, position + 1)
            } else {
                // Cancel any in-flight thumbnail load for this recycled view,
                // or it could land after the rebind and cover the "+" icon.
                holder.thumb.dispose()
                holder.thumb.setImageDrawable(null)
                holder.thumb.background =
                    ContextCompat.getDrawable(ctx, R.drawable.collage_placeholder_bg)
                holder.addIcon.visibility = View.VISIBLE
                holder.btnRemove.visibility = View.GONE
                holder.label.text = ctx.getString(R.string.collage_add_photo_label)
            }
            holder.itemView.background = if (position == getSelected()) {
                GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 12f * ctx.resources.displayMetrics.density
                    setStroke(
                        (3 * ctx.resources.displayMetrics.density).toInt(),
                        ContextCompat.getColor(ctx, R.color.primary),
                    )
                }
            } else {
                null
            }
            holder.itemView.setOnClickListener { onTileClick(position) }
            holder.btnRemove.setOnClickListener { onRemoveClick(position) }
        }
    }

    /** Page picker grid: tap a page to toggle it, Done adds the selection. */
    private class PagePickAdapter(
        private val files: List<File>,
        private val onCountChanged: (Int) -> Unit,
    ) : RecyclerView.Adapter<PagePickAdapter.Holder>() {

        val selected = mutableSetOf<Int>()

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.pick_thumb)
            val check: TextView = view.findViewById(R.id.pick_check)
            val label: TextView = view.findViewById(R.id.pick_label)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_collage_pick, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = files.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val file = files[position]
            if (file.exists()) {
                holder.thumb.load(file) {
                    memoryCacheKey(file.absolutePath + "|" + file.lastModified())
                }
            } else {
                holder.thumb.dispose()
                holder.thumb.setImageDrawable(null)
            }
            holder.label.text = holder.itemView.context.getString(R.string.page_number, position + 1)
            holder.check.visibility = if (selected.contains(position)) View.VISIBLE else View.GONE
            holder.itemView.setOnClickListener {
                if (selected.contains(position)) selected.remove(position) else selected.add(position)
                notifyItemChanged(position)
                onCountChanged(selected.size)
            }
        }
    }
}
