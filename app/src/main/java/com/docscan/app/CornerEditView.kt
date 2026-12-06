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
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.Toast
import com.akylas.documentscanner.NativeScanner
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Manual corner adjustment: draws the page bitmap (fit-center) with the
 * detected quad on top. Drag any corner handle to move it; the quad stays in
 * bitmap pixel coordinates, so it can go straight to [NativeScanner.crop].
 *
 * Zoom: pinch in/out to zoom 1x–6x around the gesture focal point, drag empty
 * space to pan (clamped so the page can never be lost off-screen), double-tap
 * to toggle fit ↔ ~2.5x on the tapped point. The Zoom button toggles the old
 * 2x centred zoom; [onZoomChanged] reports pinch/double-tap/button changes
 * so the activity can keep the button state in sync.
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

    /** Pinch zoom range: 1x = fit-to-screen, 6x = max (for checking text detail). */
    private var scaling = false

    /**
     * Reports the current zoom factor after any pinch, double-tap or
     * [setZoomed] change, so the activity can sync the Zoom button.
     * Not fired for intermediate pinch steps, only when a gesture ends
     * (or a button/double-tap change lands).
     */
    var onZoomChanged: ((Float) -> Unit)? = null

    private val scaleDetector = ScaleGestureDetector(context, ScaleListener())
    private val gestureDetector = GestureDetector(context, DoubleTapListener())

    /** Pinch: scale around the gesture focal point, clamped to [MIN_ZOOM, MAX_ZOOM]. */
    private inner class ScaleListener : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            scaling = true
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val bmp = bitmap ?: return false
            if (width == 0 || height == 0) return false
            // Bitmap point under the gesture focal point, in the old transform.
            val focusBmp = toBitmap(detector.focusX, detector.focusY)
            val newZoom = (zoomFactor * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
            if (newZoom == zoomFactor) return true
            zoomFactor = newZoom
            // Re-centre so the focal bitmap point stays under the fingers:
            // centre = focal point + (view centre - focus) in bitmap units.
            val baseScale = min(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
            val newScale = baseScale * zoomFactor
            val cx = (focusBmp.x + (width / 2f - detector.focusX) / newScale).toInt()
                .coerceIn(0, bmp.width)
            val cy = (focusBmp.y + (height / 2f - detector.focusY) / newScale).toInt()
                .coerceIn(0, bmp.height)
            zoomCenter = Point(cx, cy)
            recomputeTransform()
            invalidate()
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            scaling = false
            onZoomChanged?.invoke(zoomFactor)
            parent?.requestDisallowInterceptTouchEvent(false)
        }
    }

    /** Double-tap: toggle fit-to-screen ↔ ~2.5x centred on the tapped point. */
    private inner class DoubleTapListener : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val bmp = bitmap ?: return false
            if (zoomFactor > 1.05f) {
                zoomFactor = MIN_ZOOM
                zoomCenter = null
                recomputeTransform()
                invalidate()
                onZoomChanged?.invoke(zoomFactor)
                Toast.makeText(context, R.string.crop_zoom_reset, Toast.LENGTH_SHORT).show()
            } else {
                zoomFactor = DOUBLE_TAP_ZOOM
                zoomCenter = toBitmap(e.x, e.y)
                recomputeTransform()
                invalidate()
                onZoomChanged?.invoke(zoomFactor)
            }
            return true
        }
    }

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
        onZoomChanged?.invoke(zoomFactor)
    }

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 4f * resources.displayMetrics.density
        setShadowLayer(6f, 0f, 0f, Color.BLACK)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // Semi-transparent primary fill inside the quad (was hardcoded
        // old-blue #1565C0 at alpha 60 — now the theme primary).
        val primary = context.getColor(R.color.primary)
        color = Color.argb(60, Color.red(primary), Color.green(primary), Color.blue(primary))
        style = Paint.Style.FILL
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // Round-12 (Adjust-corners redesign, approved preview): solid
        // sage handles like the new scanner UI — the old white fill
        // read as plain white dots. The white ring keeps them visible
        // on a white document; the sage fill reads on dark images.
        color = context.getColor(R.color.primary)
        style = Paint.Style.FILL
        setShadowLayer(6f, 0f, 0f, Color.BLACK)
    }
    private val handleRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        // Ring around the corner handles (was hardcoded old-blue #1565C0,
        // then the theme primary) — now white, for contrast against the
        // sage fill on dark images.
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
    }

    companion object {
        /** Pinch zoom range: 1x = fit-to-screen, 6x = max (for checking text detail). */
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 6f
        /** Double-tap zoom level: close enough to read small print. */
        const val DOUBLE_TAP_ZOOM = 2.5f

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
            zoomFactor = 1f
            scale = baseScale
            offsetX = (width - bmp.width * scale) / 2f
            offsetY = (height - bmp.height * scale) / 2f
        } else {
            // Zoomed: the zoom centre sits in the middle of the view.
            scale = baseScale * zoomFactor
            val cx = center.x.coerceIn(0, bmp.width)
            val cy = center.y.coerceIn(0, bmp.height)
            offsetX = width / 2f - cx * scale
            offsetY = height / 2f - cy * scale
            clampOffsets()
            // Keep the centre consistent with the clamped offsets, so the
            // next pan/pinch starts from where the image actually is.
            zoomCenter = Point(
                ((width / 2f - offsetX) / scale).toInt().coerceIn(0, bmp.width),
                ((height / 2f - offsetY) / scale).toInt().coerceIn(0, bmp.height),
            )
        }
    }

    /**
     * Clamp the pan offsets so the page can never be lost off-screen: when
     * the zoomed image is larger than the view it must still cover it; when
     * it is smaller it stays centred.
     */
    private fun clampOffsets() {
        val bmp = bitmap ?: return
        val imgW = bmp.width * scale
        val imgH = bmp.height * scale
        offsetX = if (imgW <= width) {
            (width - imgW) / 2f
        } else {
            offsetX.coerceIn(width - imgW, 0f)
        }
        offsetY = if (imgH <= height) {
            (height - imgH) / 2f
        } else {
            offsetY.coerceIn(height - imgH, 0f)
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
        // Pinch + double-tap always see the event first; the scale detector
        // owns the gesture while two fingers are down.
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        if (scaling || event.pointerCount > 1) {
            if (event.actionMasked == MotionEvent.ACTION_UP ||
                event.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                dragIndex = -1
                panning = false
            }
            return true
        }
        val q = quad ?: return true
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
                // Claim the touch anyway so the gesture detectors keep
                // receiving the stream (double-tap needs the UP).
                return true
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
                    // recomputeTransform clamps the offsets, so panning
                    // can never push the page off-screen.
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
        return true
    }
}
