package com.docscan.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.InputType
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** Which annotation tool is active on the canvas. */
enum class AnnotateTool { PEN, ARROW, RECT, TEXT }

/** Shape of one drawn mark. */
enum class StrokeKind { FREE, RECT, ARROW }

/**
 * One drawn mark, in bitmap pixel coordinates. FREE marks carry a [Path];
 * LINE / RECT / ARROW marks carry a start and an end point.
 */
data class DrawStroke(
    val kind: StrokeKind,
    val path: Path?,
    val startX: Float,
    val startY: Float,
    val endX: Float,
    val endY: Float,
    val color: Int,
    val widthPx: Float,
)

/**
 * One placed text note, in bitmap pixel coordinates. [x]/[y] is the
 * baseline start of the text; the note can be dragged to a new spot.
 */
data class TextMark(
    var x: Float,
    var y: Float,
    val text: String,
    val color: Int,
    val sizePx: Float,
)

/** One undoable step: adding a mark, moving a note, or clearing the page. */
sealed class AnnotateUndo {
    class StrokeAdded(val stroke: DrawStroke) : AnnotateUndo()
    class TextAdded(val text: TextMark) : AnnotateUndo()
    class TextMoved(val text: TextMark, val oldX: Float, val oldY: Float) : AnnotateUndo()
    class Cleared(val strokes: List<DrawStroke>, val texts: List<TextMark>) : AnnotateUndo()
}

/**
 * Annotation canvas: draws the page bitmap fit-to-screen with the user's
 * strokes and text notes on top, all in bitmap pixel coordinates.
 *
 * Pen draws freehand, Arrow draws a line with a head, Rectangle draws a
 * box, and Text places a note where the user taps (the activity asks for
 * the wording through [onRequestText]); a placed note can be dragged to
 * move it. [bake] draws every mark onto a mutable copy of the page
 * bitmap, so Save stores the annotations inside the page image itself —
 * they survive PDF export, sharing and reopening, because they ARE the
 * image. No zoom: the page is shown fit-to-screen, which keeps the
 * view↔bitmap mapping a single fit-center transform.
 */
class AnnotateView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    /** Bitmap → view transform (fit-center), recomputed on layout. */
    private val viewMatrix = Matrix()
    private var scale = 1f
    private var offsetX = 0f
    private var offsetY = 0f

    private var pageBitmap: Bitmap? = null

    var tool: AnnotateTool = AnnotateTool.PEN
    var strokeColor: Int = Color.BLACK
    // Fix-all: the old 10px default (4px thin) was nearly invisible
    // on a ~3000px page — thin 8px, medium 16px, thick 32px.
    var strokeWidthPx: Float = 16f
    var textColor: Int = Color.BLACK
    var textSizePx: Float = 80f

    /** Called when the user taps with the Text tool: the activity shows
     *  the text input dialog for that bitmap point. */
    var onRequestText: ((Float, Float) -> Unit)? = null

    private val strokes = mutableListOf<DrawStroke>()
    private val texts = mutableListOf<TextMark>()
    private val undoStack = ArrayDeque<AnnotateUndo>()

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    /** Stroke being drawn right now (not committed yet). */
    private var currentPath: Path? = null
    private var currentKind: StrokeKind = StrokeKind.FREE
    private var currentStartX = 0f
    private var currentStartY = 0f
    private var currentEndX = 0f
    private var currentEndY = 0f
    /** Text note being dragged, or null. */
    private var draggingText: TextMark? = null
    private var dragGrabDX = 0f
    private var dragGrabDY = 0f
    private var dragMoved = false
    /** Position the dragged note started from, so the move can be undone. */
    private var dragStartX = 0f
    private var dragStartY = 0f

    val hasAnnotations: Boolean
        get() = strokes.isNotEmpty() || texts.isNotEmpty()

    fun setPageBitmap(bm: Bitmap) {
        pageBitmap = bm
        recomputeTransform()
        invalidate()
    }

    /** Place a text note at a bitmap point (clamped inside the page). */
    fun addText(x: Float, y: Float, text: String, color: Int, sizePx: Float) {
        val bmp = pageBitmap ?: return
        // Fix-all: the old clamp only kept the note's START inside the
        // page — a long note placed near the right edge ran off it.
        // Measure the text and keep the whole note on the page.
        textPaint.textSize = sizePx
        val textWidth = textPaint.measureText(text)
        val mark = TextMark(
            x.coerceIn(0f, max(0f, bmp.width - textWidth - 8f)),
            y.coerceIn(sizePx, bmp.height.toFloat()),
            text,
            color,
            sizePx,
        )
        texts.add(mark)
        undoStack.addLast(AnnotateUndo.TextAdded(mark))
        invalidate()
    }

    /** Undo the last step (added mark, moved note, or clear). */
    fun undo() {
        when (val op = undoStack.removeLastOrNull()) {
            is AnnotateUndo.StrokeAdded -> strokes.remove(op.stroke)
            is AnnotateUndo.TextAdded -> texts.remove(op.text)
            is AnnotateUndo.TextMoved -> {
                op.text.x = op.oldX
                op.text.y = op.oldY
            }
            is AnnotateUndo.Cleared -> {
                strokes.clear()
                strokes.addAll(op.strokes)
                texts.clear()
                texts.addAll(op.texts)
            }
            null -> {
                // Nothing to undo; the Undo button stays silent.
            }
        }
        invalidate()
    }

    /** Remove every mark (undoable, as one step). */
    fun clearAll() {
        if (strokes.isEmpty() && texts.isEmpty()) return
        undoStack.addLast(AnnotateUndo.Cleared(strokes.toList(), texts.toList()))
        strokes.clear()
        texts.clear()
        invalidate()
    }

    /**
     * Bake every annotation into a mutable copy of the page bitmap and
     * return it. The caller saves the returned bitmap as the page image
     * (see AnnotateActivity.save), so the annotations are part of the
     * image, not an overlay that only this screen knows about.
     */
    fun bake(): Bitmap? {
        val bmp = pageBitmap ?: return null
        val out = bmp.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        for (stroke in strokes) drawStroke(canvas, stroke)
        for (mark in texts) drawTextMark(canvas, mark)
        return out
    }

    private fun recomputeTransform() {
        val bmp = pageBitmap ?: return
        if (width == 0 || height == 0) return
        scale = min(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        offsetX = (width - bmp.width * scale) / 2f
        offsetY = (height - bmp.height * scale) / 2f
        viewMatrix.setScale(scale, scale)
        viewMatrix.postTranslate(offsetX, offsetY)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recomputeTransform()
    }

    private fun toBitmap(x: Float, y: Float): PointF =
        PointF((x - offsetX) / scale, (y - offsetY) / scale)

    /** The note under a bitmap point, if any (topmost first). */
    private fun hitText(bx: Float, by: Float): TextMark? {
        // 28dp of finger tolerance, in bitmap pixels.
        val tol = 28f * resources.displayMetrics.density / scale
        for (mark in texts.asReversed()) {
            textPaint.textSize = mark.sizePx
            val w = textPaint.measureText(mark.text)
            if (bx >= mark.x - tol && bx <= mark.x + w + tol &&
                by >= mark.y - mark.sizePx - tol && by <= mark.y + tol
            ) {
                return mark
            }
        }
        return null
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = pageBitmap ?: return
        canvas.drawBitmap(bmp, viewMatrix, null)
        canvas.save()
        canvas.concat(viewMatrix)
        for (stroke in strokes) drawStroke(canvas, stroke)
        // The stroke in progress, so the user sees it while drawing.
        val path = currentPath
        if (path != null) {
            drawStroke(
                canvas,
                DrawStroke(
                    currentKind, path, currentStartX, currentStartY,
                    currentEndX, currentEndY, strokeColor, strokeWidthPx,
                ),
            )
        }
        for (mark in texts) drawTextMark(canvas, mark)
        canvas.restore()
    }

    private fun drawStroke(canvas: Canvas, stroke: DrawStroke) {
        strokePaint.color = stroke.color
        strokePaint.strokeWidth = stroke.widthPx
        when (stroke.kind) {
            StrokeKind.FREE -> {
                val p = stroke.path ?: return
                canvas.drawPath(p, strokePaint)
            }
            StrokeKind.RECT -> canvas.drawRect(
                min(stroke.startX, stroke.endX), min(stroke.startY, stroke.endY),
                max(stroke.startX, stroke.endX), max(stroke.startY, stroke.endY),
                strokePaint,
            )
            StrokeKind.ARROW -> drawArrow(
                canvas, stroke.startX, stroke.startY, stroke.endX, stroke.endY,
            )
        }
    }

    private fun drawArrow(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) {
        canvas.drawLine(x1, y1, x2, y2, strokePaint)
        val len = hypot(x2 - x1, y2 - y1)
        if (len < 1f) return
        val angle = atan2(y2 - y1, x2 - x1)
        // Head length scales with the arrow, with sane bounds in bitmap px.
        val head = min(90f, len * 0.3f).coerceAtLeast(24f)
        val spread = 0.45f
        canvas.drawLine(
            x2, y2,
            x2 - head * cos(angle - spread), y2 - head * sin(angle - spread),
            strokePaint,
        )
        canvas.drawLine(
            x2, y2,
            x2 - head * cos(angle + spread), y2 - head * sin(angle + spread),
            strokePaint,
        )
    }

    private fun drawTextMark(canvas: Canvas, mark: TextMark) {
        textPaint.color = mark.color
        textPaint.textSize = mark.sizePx
        canvas.drawText(mark.text, mark.x, mark.y, textPaint)
    }

    /** Cancel whatever gesture is in progress (second finger, etc.). */
    private fun cancelGesture() {
        currentPath = null
        draggingText = null
        dragMoved = false
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (pageBitmap == null) return true
        if (event.pointerCount > 1) {
            cancelGesture()
            return true
        }
        val point = toBitmap(event.x, event.y)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (tool == AnnotateTool.TEXT) {
                    val hit = hitText(point.x, point.y)
                    if (hit != null) {
                        draggingText = hit
                        dragStartX = hit.x
                        dragStartY = hit.y
                        dragGrabDX = point.x - hit.x
                        dragGrabDY = point.y - hit.y
                        dragMoved = false
                    } else {
                        onRequestText?.invoke(point.x, point.y)
                    }
                } else {
                    currentKind = when (tool) {
                        AnnotateTool.PEN -> StrokeKind.FREE
                        AnnotateTool.ARROW -> StrokeKind.ARROW
                        AnnotateTool.RECT -> StrokeKind.RECT
                        AnnotateTool.TEXT -> StrokeKind.FREE
                    }
                    currentStartX = point.x
                    currentStartY = point.y
                    currentEndX = point.x
                    currentEndY = point.y
                    currentPath = Path().apply { moveTo(point.x, point.y) }
                }
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dragging = draggingText
                if (dragging != null) {
                    val bmp = pageBitmap ?: return true
                    val newX = (point.x - dragGrabDX).coerceIn(0f, max(0f, bmp.width - 40f))
                    val newY = (point.y - dragGrabDY)
                        .coerceIn(dragging.sizePx, bmp.height.toFloat())
                    if (newX != dragging.x || newY != dragging.y) dragMoved = true
                    dragging.x = newX
                    dragging.y = newY
                    invalidate()
                    return true
                }
                val path = currentPath ?: return true
                if (currentKind == StrokeKind.FREE) {
                    path.lineTo(point.x, point.y)
                } else {
                    currentEndX = point.x
                    currentEndY = point.y
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                val dragging = draggingText
                if (dragging != null) {
                    if (dragMoved) {
                        // Undo restores the position the drag started
                        // from (captured in ACTION_DOWN).
                        undoStack.addLast(
                            AnnotateUndo.TextMoved(dragging, dragStartX, dragStartY),
                        )
                    }
                    draggingText = null
                    dragMoved = false
                    invalidate()
                    return true
                }
                val path = currentPath
                if (path != null) {
                    val stroke = DrawStroke(
                        currentKind, if (currentKind == StrokeKind.FREE) path else null,
                        currentStartX, currentStartY, currentEndX, currentEndY,
                        strokeColor, strokeWidthPx,
                    )
                    strokes.add(stroke)
                    undoStack.addLast(AnnotateUndo.StrokeAdded(stroke))
                    currentPath = null
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelGesture()
                return true
            }
            else -> return super.onTouchEvent(event)
        }
    }
}

/**
 * Annotation editor (user feedback fix #6): doodle (pen / arrow /
 * rectangle, with colour + line width + undo) and text notes on one page
 * of a document. On Save the marks are baked into a mutable copy of the
 * page bitmap and stored with [DocumentStore.replacePage], so the saved
 * page image — and every PDF / share made from it — contains them.
 * Local only, no new dependencies.
 */
class AnnotateActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_PATH = "image_path"
        const val EXTRA_DOC_ID = "doc_id"
        const val EXTRA_PAGE_INDEX = "page_index"

        fun intent(
            activity: Activity,
            imagePath: String,
            docId: String,
            pageIndex: Int,
        ): Intent = Intent(activity, AnnotateActivity::class.java).apply {
            putExtra(EXTRA_IMAGE_PATH, imagePath)
            putExtra(EXTRA_DOC_ID, docId)
            putExtra(EXTRA_PAGE_INDEX, pageIndex)
        }
    }

    private lateinit var annotateView: AnnotateView
    private lateinit var docId: String
    private var pageIndex = -1
    private var bitmap: Bitmap? = null
    private var busy = false

    /** One palette for pen and text alike: the same colour applies to
     *  whatever the user draws or writes next. */
    private var currentColor: Int = Color.BLACK
    private var currentWidthPx = 16f
    private var currentTextSizePx = 80f

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_annotate)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        docId = intent.getStringExtra(EXTRA_DOC_ID) ?: run { finish(); return }
        pageIndex = intent.getIntExtra(EXTRA_PAGE_INDEX, -1)
        if (pageIndex < 0) {
            finish()
            return
        }
        val imagePath = intent.getStringExtra(EXTRA_IMAGE_PATH) ?: run { finish(); return }
        title = getString(R.string.annotate_title, pageIndex + 1)

        annotateView = findViewById(R.id.annotate_view)
        annotateView.onRequestText = { x, y -> showTextDialog(x, y) }

        // Back (system or toolbar) asks before throwing work away.
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    confirmDiscardIfNeeded { finish() }
                }
            },
        )

        setupTools()
        setupColors()
        setupWidthsAndTextSizes()

        findViewById<MaterialButton>(R.id.btn_undo).setOnClickListener { annotateView.undo() }
        findViewById<MaterialButton>(R.id.btn_clear).setOnClickListener { confirmClear() }
        findViewById<MaterialButton>(R.id.btn_cancel).setOnClickListener {
            confirmDiscardIfNeeded { finish() }
        }
        findViewById<MaterialButton>(R.id.btn_save).setOnClickListener { save() }

        // The page is decoded off the main thread, capped at 3000px on
        // its longest edge — the same cap CropActivity edits with.
        lifecycleScope.launch {
            val bmp = withContext(Dispatchers.IO) {
                Bitmaps.loadForEdit(this@AnnotateActivity, imagePath, 3000)
            }
            if (bmp == null) {
                Toast.makeText(
                    this@AnnotateActivity,
                    R.string.annotate_load_failed,
                    Toast.LENGTH_LONG,
                ).show()
                finish()
                return@launch
            }
            bitmap = bmp
            annotateView.setPageBitmap(bmp)
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        confirmDiscardIfNeeded { finish() }
        return true
    }

    override fun onDestroy() {
        super.onDestroy()
        bitmap?.recycle()
        bitmap = null
    }

    /**
     * Mark one button in a group as selected (filled primary, on-primary
     * text) and restore the others to their default outlined look.
     * Defaults are captured from the first button the first time, so
     * the dark theme's own colours are kept, not guessed.
     */
    private var defaultButtonTint: ColorStateList? = null
    private var defaultTextColors: ColorStateList? = null

    private fun markSelected(selected: MaterialButton, group: List<MaterialButton>) {
        if (defaultButtonTint == null) {
            defaultButtonTint = group.firstOrNull()?.backgroundTintList
            defaultTextColors = group.firstOrNull()?.textColors
        }
        val primary = ContextCompat.getColor(this, R.color.primary)
        for (button in group) {
            if (button == selected) {
                button.backgroundTintList = ColorStateList.valueOf(primary)
                button.setTextColor(ContextCompat.getColor(this, R.color.on_primary))
            } else {
                button.backgroundTintList = defaultButtonTint
                defaultTextColors?.let { button.setTextColor(it) }
            }
        }
    }

    private fun setupTools() {
        val pen = findViewById<MaterialButton>(R.id.btn_tool_pen)
        val arrow = findViewById<MaterialButton>(R.id.btn_tool_arrow)
        val rect = findViewById<MaterialButton>(R.id.btn_tool_rect)
        val text = findViewById<MaterialButton>(R.id.btn_tool_text)
        val group = listOf(pen, arrow, rect, text)
        fun select(button: MaterialButton, tool: AnnotateTool) {
            annotateView.tool = tool
            markSelected(button, group)
        }
        pen.setOnClickListener { select(pen, AnnotateTool.PEN) }
        arrow.setOnClickListener { select(arrow, AnnotateTool.ARROW) }
        rect.setOnClickListener { select(rect, AnnotateTool.RECT) }
        text.setOnClickListener { select(text, AnnotateTool.TEXT) }
        markSelected(pen, group)
    }

    /** Colour swatches are built in code: one per palette colour, with a
     *  light outline so the black swatch stays visible on the dark card. */
    private fun setupColors() {
        val row = findViewById<LinearLayout>(R.id.color_row)
        val palette = listOf(
            Color.BLACK to R.string.annotate_color_black,
            Color.WHITE to R.string.annotate_color_white,
            Color.RED to R.string.annotate_color_red,
            Color.BLUE to R.string.annotate_color_blue,
            Color.parseColor("#2E9E4F") to R.string.annotate_color_green,
            Color.YELLOW to R.string.annotate_color_yellow,
        )
        val swatches = mutableListOf<View>()
        for ((color, labelRes) in palette) {
            val swatch = View(this).apply {
                contentDescription = getString(labelRes)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                    setStroke(dp(2), ContextCompat.getColor(this@AnnotateActivity, R.color.border))
                }
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                    marginStart = dp(4)
                    marginEnd = dp(4)
                }
                alpha = if (color == currentColor) 1f else 0.45f
                setOnClickListener {
                    currentColor = color
                    annotateView.strokeColor = color
                    annotateView.textColor = color
                    swatches.forEach { other -> other.alpha = if (other == it) 1f else 0.45f }
                }
            }
            swatches.add(swatch)
            row.addView(swatch)
        }
        annotateView.strokeColor = currentColor
        annotateView.textColor = currentColor
    }

    private fun setupWidthsAndTextSizes() {
        val thin = findViewById<MaterialButton>(R.id.btn_width_thin)
        val medium = findViewById<MaterialButton>(R.id.btn_width_medium)
        val thick = findViewById<MaterialButton>(R.id.btn_width_thick)
        val widthGroup = listOf(thin, medium, thick)
        // Bitmap pixels at the ~3000px edit size: thin (8px) stays
        // legible, thick (32px) reads as a marker — the old 4px thin
        // stroke was nearly invisible. Defaults are set in markSelected.
        thin.setOnClickListener {
            currentWidthPx = 8f
            annotateView.strokeWidthPx = currentWidthPx
            markSelected(thin, widthGroup)
        }
        medium.setOnClickListener {
            currentWidthPx = 16f
            annotateView.strokeWidthPx = currentWidthPx
            markSelected(medium, widthGroup)
        }
        thick.setOnClickListener {
            currentWidthPx = 32f
            annotateView.strokeWidthPx = currentWidthPx
            markSelected(thick, widthGroup)
        }
        markSelected(medium, widthGroup)
        annotateView.strokeWidthPx = currentWidthPx

        val small = findViewById<MaterialButton>(R.id.btn_text_small)
        val textMedium = findViewById<MaterialButton>(R.id.btn_text_medium)
        val large = findViewById<MaterialButton>(R.id.btn_text_large)
        val sizeGroup = listOf(small, textMedium, large)
        small.setOnClickListener {
            currentTextSizePx = 48f
            annotateView.textSizePx = currentTextSizePx
            markSelected(small, sizeGroup)
        }
        textMedium.setOnClickListener {
            currentTextSizePx = 80f
            annotateView.textSizePx = currentTextSizePx
            markSelected(textMedium, sizeGroup)
        }
        large.setOnClickListener {
            currentTextSizePx = 128f
            annotateView.textSizePx = currentTextSizePx
            markSelected(large, sizeGroup)
        }
        markSelected(textMedium, sizeGroup)
        annotateView.textSizePx = currentTextSizePx
    }

    /** Ask for the note text, then place it where the user tapped. */
    private fun showTextDialog(x: Float, y: Float) {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            hint = getString(R.string.annotate_text_hint)
            val pad = dp(16)
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.annotate_text_title)
            .setView(input)
            .setPositiveButton(R.string.annotate_tool_text) { _, _ ->
                val text = input.text.toString().trim()
                if (text.isEmpty()) {
                    Toast.makeText(
                        this,
                        R.string.annotate_text_empty,
                        Toast.LENGTH_SHORT,
                    ).show()
                } else {
                    annotateView.addText(x, y, text, currentColor, currentTextSizePx)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmClear() {
        if (!annotateView.hasAnnotations) return
        AlertDialog.Builder(this)
            .setTitle(R.string.annotate_clear_title)
            .setMessage(R.string.annotate_clear_message)
            .setPositiveButton(R.string.annotate_clear) { _, _ -> annotateView.clearAll() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Finish, or ask first when there are unsaved annotations. */
    private fun confirmDiscardIfNeeded(onDiscard: () -> Unit) {
        if (!annotateView.hasAnnotations) {
            onDiscard()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.annotate_discard_title)
            .setMessage(R.string.annotate_discard_message)
            .setPositiveButton(R.string.annotate_discard) { _, _ -> onDiscard() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * Bake the annotations into the page image and store it.
     *
     * The bake path is: AnnotateView.bake() draws every stroke and text
     * note onto a mutable ARGB_8888 copy of the page bitmap, and
     * DocumentStore.replacePage() atomically overwrites the page file
     * with that bitmap (JPEG, quality 92) and rewrites the manifest —
     * the same replace path CropActivity uses. ReviewActivity reloads
     * the grid from the manifest, so the annotated thumbnail, PDF
     * export and share all show the annotations.
     */
    private fun save() {
        if (busy) return
        if (!annotateView.hasAnnotations) {
            Toast.makeText(this, R.string.annotate_nothing, Toast.LENGTH_SHORT).show()
            return
        }
        busy = true
        val progress = ProgressDialog.show(
            this,
            getString(R.string.annotate),
            getString(R.string.annotate_saving),
        )
        lifecycleScope.launch {
            // Fix-all: the baked bitmap is tracked here so the finally
            // recycles it on EVERY path — a failed save used to leak it
            // (the recycle sat inside the IO block, after replacePage).
            var baked: Bitmap? = null
            try {
                val fresh = withContext(Dispatchers.Default) { annotateView.bake() }
                    ?: throw IllegalStateException("bake returned null")
                baked = fresh
                withContext(Dispatchers.IO) {
                    val d = DocumentStore.loadDocument(this@AnnotateActivity, docId)
                        ?: throw IllegalStateException("document missing")
                    DocumentStore.replacePage(this@AnnotateActivity, d, pageIndex, fresh)
                }
                setResult(Activity.RESULT_OK)
                Toast.makeText(
                    this@AnnotateActivity,
                    getString(R.string.annotate_saved, pageIndex + 1),
                    Toast.LENGTH_SHORT,
                ).show()
                finish()
            } catch (e: Exception) {
                busy = false
                Toast.makeText(
                    this@AnnotateActivity,
                    getString(R.string.annotate_save_failed, e.message ?: ""),
                    Toast.LENGTH_LONG,
                ).show()
            } finally {
                baked?.recycle()
                progress.dismiss()
            }
        }
    }
}
