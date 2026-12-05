package com.docscan.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

/** Per-cell colour filter, applied both in the preview and in the export. */
enum class CollageFilter {
    NONE,
    GRAYSCALE,
    BLACK_WHITE,
    SEPIA,
}

/**
 * One filled collage cell. Immutable — edits replace the instance
 * ([CollageCell.copy]), so a snapshot taken for a background render can
 * never be mutated under it.
 *
 * [source] is a local file: either a document page
 * ([DocumentStore.pageFile]) or a gallery image copied into the cache dir
 * (see [CollageActivity]). [rotation] is 0/90/180/270 clockwise.
 * [zoom] is 1..3 (1 = the whole cover-cropped image is visible);
 * [panX]/[panY] are -1..1 and shift the visible window inside the image
 * (they only have an effect while zoomed in — that shift IS the crop).
 */
data class CollageCell(
    val source: File,
    val rotation: Int = 0,
    val zoom: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val filter: CollageFilter = CollageFilter.NONE,
)

/** Collage styling: gap between cells, cell border and canvas background. */
data class CollageStyle(
    val spacingDp: Int = 8,
    val borderWidthDp: Int = 0,
    val borderColor: Int = Color.WHITE,
    val backgroundColor: Int = Color.WHITE,
)

/**
 * A collage layout: a fixed set of cell rectangles (fractions of the
 * canvas, 0..1) and the canvas aspect ratio (width / height).
 *
 * TWO_BY_ONE and SIDE_BY_SIDE both hold two photos in one row, but they
 * are different layouts: TWO_BY_ONE splits the canvas in half, SIDE_BY_SIDE
 * gives the left photo 60% and the right 40% on a wider (3:2) canvas.
 */
enum class CollageLayout(val labelRes: Int, val aspect: Float) {
    GRID_2X2(R.string.collage_layout_2x2, 1f),
    GRID_3X3(R.string.collage_layout_3x3, 1f),
    TWO_BY_ONE(R.string.collage_layout_2x1, 2f),
    ONE_BY_TWO(R.string.collage_layout_1x2, 0.5f),
    SIDE_BY_SIDE(R.string.collage_layout_side, 1.5f);

    val capacity: Int get() = cellRects().size

    fun cellRects(): List<RectF> = when (this) {
        GRID_2X2 -> listOf(
            RectF(0f, 0f, 0.5f, 0.5f),
            RectF(0.5f, 0f, 1f, 0.5f),
            RectF(0f, 0.5f, 0.5f, 1f),
            RectF(0.5f, 0.5f, 1f, 1f),
        )
        GRID_3X3 -> (0 until 9).map { i ->
            val col = i % 3
            val row = i / 3
            RectF(col / 3f, row / 3f, (col + 1) / 3f, (row + 1) / 3f)
        }
        TWO_BY_ONE -> listOf(
            RectF(0f, 0f, 0.5f, 1f),
            RectF(0.5f, 0f, 1f, 1f),
        )
        ONE_BY_TWO -> listOf(
            RectF(0f, 0f, 1f, 0.5f),
            RectF(0f, 0.5f, 1f, 1f),
        )
        SIDE_BY_SIDE -> listOf(
            RectF(0f, 0f, 0.6f, 1f),
            RectF(0.6f, 0f, 1f, 1f),
        )
    }
}

/**
 * The collage renderer — the single bitmap pipeline the live preview and
 * the export both use, so the preview shows exactly what will be saved
 * (only the output size differs).
 *
 * Spacing and border widths are given in dp and scaled against a
 * 360dp-wide reference canvas, so a preview (900px) and an export
 * (3000px) are proportionally identical instead of the export's gaps
 * shrinking to nothing on the bigger canvas.
 *
 * Memory: one cell is decoded at a time, sampled down to roughly the
 * cell's pixel size (times the zoom, so zoomed cells stay sharp), drawn,
 * then recycled. Full-res sources are only decoded during export; the
 * preview never holds more than its own ~900px bitmap.
 */
object CollageRenderer {

    /** Preview longest edge (px). Small enough to re-render on every slider move. */
    const val PREVIEW_MAX_EDGE = 900

    /** Export longest edge (px). 3000px prints well and stays well inside memory. */
    const val EXPORT_MAX_EDGE = 3000

    /** Largest single decoded cell image (longest edge, px). Caps export memory. */
    private const val MAX_DECODE_EDGE = 2500

    /** Reference canvas width the dp-based style values are measured against. */
    private const val REFERENCE_WIDTH_DP = 360f

    private val PLACEHOLDER_FILL = Color.rgb(0xE8, 0xE8, 0xE8)
    private val PLACEHOLDER_MARK = Color.rgb(0x9E, 0x9E, 0x9E)

    /**
     * The visible window of an image (in image pixels) for a cell: start
     * from the largest centred rect with the cell's aspect ratio that fits
     * inside the image (cover-fit, no distortion), shrink it by [zoom]
     * around its centre, then shift it by [panX]/[panY] (-1..1), clamped
     * so the window never leaves the image. Pure math, shared by the
     * renderer and the preview's drag-to-pan handling.
     */
    fun coverWindow(
        imgW: Int,
        imgH: Int,
        cellAspect: Float,
        zoom: Float,
        panX: Float,
        panY: Float,
    ): RectF {
        require(imgW > 0 && imgH > 0) { "Image size must be positive" }
        val imageAspect = imgW.toFloat() / imgH
        // Largest centred rect with the cell's aspect that fits the image.
        var winW: Float
        var winH: Float
        if (imageAspect > cellAspect) {
            winH = imgH.toFloat()
            winW = winH * cellAspect
        } else {
            winW = imgW.toFloat()
            winH = winW / cellAspect
        }
        // Zoom shrinks the window around its centre.
        val z = zoom.coerceIn(1f, 3f)
        winW /= z
        winH /= z
        // Pan shifts the centre, at most to the image edge.
        val cx = (imgW / 2f + panX.coerceIn(-1f, 1f) * (imgW - winW) / 2f)
            .coerceIn(winW / 2f, imgW - winW / 2f)
        val cy = (imgH / 2f + panY.coerceIn(-1f, 1f) * (imgH - winH) / 2f)
            .coerceIn(winH / 2f, imgH - winH / 2f)
        return RectF(cx - winW / 2f, cy - winH / 2f, cx + winW / 2f, cy + winH / 2f)
    }

    /** Canvas size (px) for [layout] at [maxEdgePx] longest edge. */
    fun canvasSize(layout: CollageLayout, maxEdgePx: Int): Pair<Int, Int> =
        if (layout.aspect >= 1f) {
            maxEdgePx to (maxEdgePx / layout.aspect).roundToInt().coerceAtLeast(1)
        } else {
            (maxEdgePx * layout.aspect).roundToInt().coerceAtLeast(1) to maxEdgePx
        }

    /**
     * Render the collage at [maxEdgePx] longest edge. Returns null when no
     * cell holds a photo. Every source is decoded, drawn and recycled one
     * at a time — the canvas is the only bitmap that survives the call.
     * Call from a background thread; this does blocking I/O.
     */
    fun render(
        context: Context,
        cells: List<CollageCell?>,
        layout: CollageLayout,
        style: CollageStyle,
        maxEdgePx: Int,
    ): Bitmap? {
        if (cells.none { it != null }) return null
        val (canvasW, canvasH) = canvasSize(layout, maxEdgePx)
        // dp -> px against the reference canvas, so preview and export
        // keep the same proportions.
        val dpScale = canvasW / REFERENCE_WIDTH_DP
        val gapPx = style.spacingDp * dpScale
        val borderPx = style.borderWidthDp * dpScale

        val out = Bitmap.createBitmap(canvasW, canvasH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(style.backgroundColor)

        val rects = layout.cellRects()
        cells.forEachIndexed { index, cell ->
            if (index >= rects.size) return@forEachIndexed
            val slot = rects[index]
            val dst = RectF(
                slot.left * canvasW + gapPx / 2f,
                slot.top * canvasH + gapPx / 2f,
                slot.right * canvasW - gapPx / 2f,
                slot.bottom * canvasH - gapPx / 2f,
            )
            if (dst.width() <= 0f || dst.height() <= 0f) return@forEachIndexed
            if (cell == null) {
                drawPlaceholder(canvas, dst)
            } else {
                drawCell(context, canvas, cell, dst)
            }
            if (borderPx > 0f) {
                val borderPaint = Paint().apply {
                    color = style.borderColor
                    // 'style' alone would resolve to the outer CollageStyle
                    // parameter (a val) — qualify it to set the Paint's style.
                    this.style = Paint.Style.STROKE
                    strokeWidth = borderPx
                    isAntiAlias = true
                }
                val half = borderPx / 2f
                canvas.drawRect(
                    RectF(
                        dst.left + half,
                        dst.top + half,
                        dst.right - half,
                        dst.bottom - half,
                    ),
                    borderPaint,
                )
            }
        }
        return out
    }

    /** Empty slot: grey fill with a centred "+" — the same in preview and export. */
    private fun drawPlaceholder(canvas: Canvas, dst: RectF) {
        val fill = Paint().apply { color = PLACEHOLDER_FILL }
        canvas.drawRect(dst, fill)
        val mark = Paint().apply {
            color = PLACEHOLDER_MARK
            isAntiAlias = true
            textAlign = Paint.Align.CENTER
            textSize = minOf(dst.width(), dst.height()) * 0.4f
        }
        canvas.drawText("+", dst.centerX(), dst.centerY() + mark.textSize * 0.35f, mark)
    }

    /** Decode one cell (sampled to its pixel size), transform it, draw it, recycle it. */
    private fun drawCell(context: Context, canvas: Canvas, cell: CollageCell, dst: RectF) {
        val decodeEdge = (maxOf(dst.width(), dst.height()) * cell.zoom)
            .roundToInt().coerceIn(1, MAX_DECODE_EDGE)
        var bmp = Bitmaps.loadForEdit(context, cell.source.absolutePath, decodeEdge) ?: return
        try {
            if (cell.rotation % 360 != 0) {
                bmp = Bitmaps.rotate(bmp, (cell.rotation % 360).toFloat())
            }
            val cellAspect = dst.width() / dst.height()
            val window = coverWindow(bmp.width, bmp.height, cellAspect, cell.zoom, cell.panX, cell.panY)
            val src = Rect(
                window.left.roundToInt().coerceIn(0, bmp.width - 1),
                window.top.roundToInt().coerceIn(0, bmp.height - 1),
                window.right.roundToInt().coerceIn(1, bmp.width),
                window.bottom.roundToInt().coerceIn(1, bmp.height),
            )
            // Rounding must never leave an empty source rect.
            if (src.right <= src.left) src.right = (src.left + 1).coerceAtMost(bmp.width)
            if (src.bottom <= src.top) src.bottom = (src.top + 1).coerceAtMost(bmp.height)
            val paint = filterPaint(cell.filter)
            canvas.drawBitmap(bmp, src, dst, paint)
        } finally {
            bmp.recycle()
        }
    }

    /** Paint carrying the cell's colour filter, or null for no filter. */
    fun filterPaint(filter: CollageFilter): Paint? = when (filter) {
        CollageFilter.NONE -> null
        CollageFilter.GRAYSCALE -> Paint().apply {
            colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
        }
        CollageFilter.BLACK_WHITE -> Paint().apply {
            // Greyscale, then a contrast boost (1.6x around mid-grey).
            val matrix = ColorMatrix().apply { setSaturation(0f) }
            val contrast = ColorMatrix(
                floatArrayOf(
                    1.6f, 0f, 0f, 0f, -76.8f,
                    0f, 1.6f, 0f, 0f, -76.8f,
                    0f, 0f, 1.6f, 0f, -76.8f,
                    0f, 0f, 0f, 1f, 0f,
                ),
            )
            matrix.postConcat(contrast)
            colorFilter = ColorMatrixColorFilter(matrix)
        }
        CollageFilter.SEPIA -> Paint().apply {
            colorFilter = ColorMatrixColorFilter(
                ColorMatrix(
                    floatArrayOf(
                        0.393f, 0.769f, 0.189f, 0f, 0f,
                        0.349f, 0.686f, 0.168f, 0f, 0f,
                        0.272f, 0.534f, 0.131f, 0f, 0f,
                        0f, 0f, 0f, 1f, 0f,
                    ),
                ),
            )
        }
    }

    /**
     * Write [bitmap] as a single-page PDF whose page matches the collage
     * aspect exactly (150 dpi), so the PDF looks like the preview instead
     * of letterboxing the collage onto an A4 page.
     */
    fun writePdf(bitmap: Bitmap, outFile: File) {
        val doc = PdfDocument()
        try {
            val wPt = (bitmap.width * 72f / 150f).roundToInt().coerceAtLeast(1)
            val hPt = (bitmap.height * 72f / 150f).roundToInt().coerceAtLeast(1)
            val pageInfo = PdfDocument.PageInfo.Builder(wPt, hPt, 1).create()
            val page = doc.startPage(pageInfo)
            page.canvas.drawBitmap(
                bitmap,
                null,
                RectF(0f, 0f, wPt.toFloat(), hPt.toFloat()),
                null,
            )
            doc.finishPage(page)
            FileOutputStream(outFile).use { out -> doc.writeTo(out) }
        } finally {
            doc.close()
        }
    }
}
