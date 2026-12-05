package com.docscan.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.akylas.documentscanner.NativeScanner
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Manual corner adjustment: draws the page bitmap (fit-center) with the
 * detected quad on top. Drag any corner handle to move it; the quad stays in
 * bitmap pixel coordinates, so it can go straight to [NativeScanner.crop].
 */
class CornerEditView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var bitmap: Bitmap? = null
    private var quad: NativeScanner.Quad? = null

    /** Bitmap → view transform, recomputed on layout / bitmap change. */
    private var scale = 1f
    private var offsetX = 0f
    private var offsetY = 0f

    private var dragIndex = -1
    private val touchSlopPx = 48f * resources.displayMetrics.density

    /** Zoom for precise corner placement (U-12): 1x, or 2x centred on a point. */
    private var zoomFactor = 1f
    private var zoomCenter: Point? = null
    private var panning = false
    private var panLastX = 0f
    private var panLastY = 0f

    /**
     * Toggle the 2x zoom. When on, the view is centred on the quad's centre
     * (or the bitmap centre with no quad); drag empty space to pan, drag a
     * corner handle to move that corner. When off, the whole page fits.
     */
    fun setZoomed(enabled: Boolean) {
        zoomFactor = if (enabled) 2f else 1f
        zoomCenter = if (enabled) {
            val q = quad
            if (q != null) {
                val pts = q.toList()
                Point(
                    pts.sumOf { it.x } / 4,
                    pts.sumOf { it.y } / 4,
                )
            } else {
                val bmp = bitmap
                if (bmp != null) Point(bmp.width / 2, bmp.height / 2) else null
            }
        } else {
            null
        }
        recomputeTransform()
        invalidate()
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4f * resources.displayMetrics.density
        setShadowLayer(6f, 0f, 0f, Color.BLACK)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(60, 21, 101, 192)
        style = Paint.Style.FILL
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        setShadowLayer(6f, 0f, 0f, Color.BLACK)
    }
    private val handleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(21, 101, 192)
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
    }

    companion object {
        /**
         * True when [quad] is a usable document outline: every edge is longer
         * than [minEdgePx], the area is non-zero, and the edges do not cross
         * (no bow-tie). Used to reject bad drags and to validate before crop.
         */
        fun isValidQuad(quad: NativeScanner.Quad, minEdgePx: Float = 20f): Boolean {
            val pts = quad.toList()
            for (i in 0..3) {
                val a = pts[i]
                val b = pts[(i + 1) % 4]
                if (hypot((b.x - a.x).toFloat(), (b.y - a.y).toFloat()) < minEdgePx) return false
            }
            // Shoelace area — zero means the corners collapsed onto a line.
            var area = 0.0
            for (i in 0..3) {
                val a = pts[i]
                val b = pts[(i + 1) % 4]
                area += a.x.toDouble() * b.y - b.x.toDouble() * a.y
            }
            if (kotlin.math.abs(area) < minEdgePx * minEdgePx) return false
            // Bow-tie check: opposite edges must not intersect.
            if (segmentsCross(pts[0], pts[1], pts[2], pts[3])) return false
            if (segmentsCross(pts[1], pts[2], pts[3], pts[0])) return false
            return true
        }

        private fun segmentsCross(a: Point, b: Point, c: Point, d: Point): Boolean {
            fun side(p: Point, q: Point, r: Point): Long {
                val v = (q.x - p.x).toLong() * (r.y - p.y) - (q.y - p.y).toLong() * (r.x - p.x)
                return when {
                    v > 0 -> 1L
                    v < 0 -> -1L
                    else -> 0L
                }
            }
            val d1 = side(c, d, a)
            val d2 = side(c, d, b)
            val d3 = side(a, b, c)
            val d4 = side(a, b, d)
            return d1 * d2 < 0 && d3 * d4 < 0
        }
    }

    fun setBitmap(bmp: Bitmap) {
        bitmap = bmp
        recomputeTransform()
        invalidate()
    }

    fun setQuad(q: NativeScanner.Quad) {
        quad = q
        invalidate()
    }

    fun getQuad(): NativeScanner.Quad? = quad

    private fun recomputeTransform() {
        val bmp = bitmap ?: return
        if (width == 0 || height == 0) return
        val baseScale = min(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        val center = zoomCenter
        if (zoomFactor <= 1f || center == null) {
            scale = baseScale
            offsetX = (width - bmp.width * scale) / 2f
            offsetY = (height - bmp.height * scale) / 2f
        } else {
            // 2x zoom: the zoom centre sits in the middle of the view.
            scale = baseScale * zoomFactor
            val cx = center.x.coerceIn(0, bmp.width)
            val cy = center.y.coerceIn(0, bmp.height)
            offsetX = width / 2f - cx * scale
            offsetY = height / 2f - cy * scale
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        recomputeTransform()
    }

    private fun toView(p: Point): Pair<Float, Float> =
        Pair(offsetX + p.x * scale, offsetY + p.y * scale)

    private fun toBitmap(x: Float, y: Float): Point {
        val bmp = bitmap ?: return Point(0, 0)
        val bx = ((x - offsetX) / scale).toInt().coerceIn(0, bmp.width)
        val by = ((y - offsetY) / scale).toInt().coerceIn(0, bmp.height)
        return Point(bx, by)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap ?: return
        // Draw the bitmap through the same scale/offset transform the quad
        // overlay and touch mapping use (fit-centre, or 2x zoomed). The
        // previous drawBitmap(bmp, offsetX, offsetY, null) drew the bitmap
        // at native size, so a 3000px page overflowed the view while the
        // quad was drawn scaled — image and corners did not line up.
        val matrix = Matrix().apply {
            postScale(scale, scale)
            postTranslate(offsetX, offsetY)
        }
        canvas.drawBitmap(bmp, matrix, null)
        val q = quad ?: return
        val pts = q.toList().map { toView(it) }
        val path = Path().apply {
            moveTo(pts[0].first, pts[0].second)
            for (i in 1..3) lineTo(pts[i].first, pts[i].second)
            close()
        }
        canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, linePaint)
        val handleR = 14f * resources.displayMetrics.density
        pts.forEach { (x, y) ->
            canvas.drawCircle(x, y, handleR, handlePaint)
            canvas.drawCircle(x, y, handleR, handleRingPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val q = quad ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val pts = q.toList().map { toView(it) }
                var best = -1
                var bestDist = Float.MAX_VALUE
                pts.forEachIndexed { i, (x, y) ->
                    val d = hypot(event.x - x, event.y - y)
                    if (d < bestDist) {
                        bestDist = d
                        best = i
                    }
                }
                if (best >= 0 && bestDist <= max(touchSlopPx, 56f * resources.displayMetrics.density)) {
                    dragIndex = best
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                // Zoomed in and no corner grabbed: drag empty space to pan.
                if (zoomFactor > 1f) {
                    panning = true
                    panLastX = event.x
                    panLastY = event.y
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (panning) {
                    val bmp = bitmap ?: return false
                    val center = zoomCenter ?: return false
                    // Dragging the image right moves the view centre left.
                    center.x = (center.x - ((event.x - panLastX) / scale).toInt())
                        .coerceIn(0, bmp.width)
                    center.y = (center.y - ((event.y - panLastY) / scale).toInt())
                        .coerceIn(0, bmp.height)
                    panLastX = event.x
                    panLastY = event.y
                    recomputeTransform()
                    invalidate()
                    return true
                }
                if (dragIndex < 0) return false
                val p = toBitmap(event.x, event.y)
                val pts = q.toList().toMutableList()
                pts[dragIndex] = p
                val moved = NativeScanner.Quad(pts[0], pts[1], pts[2], pts[3])
                // Reject drags that would collapse or bow-tie the quad —
                // keep the last good corners instead of a broken shape.
                if (!isValidQuad(moved)) return true
                quad = moved
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragIndex = -1
                panning = false
                parent?.requestDisallowInterceptTouchEvent(false)
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
