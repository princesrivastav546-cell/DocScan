package com.docscan.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.Toast
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.min

/**
 * ImageView with pinch-to-zoom for the live enhancement preview on the crop
 * screen (the [CornerEditView] has its own pinch handling for the corner
 * editor; this view covers the preview shown when Enhance / Document is
 * selected, so zoom works on both halves of the screen).
 *
 * The image starts fit-to-screen. Pinch in/out zooms 1x–6x around the
 * gesture focal point, one-finger drag pans (clamped so the image can never
 * be lost off-screen), double-tap toggles fit ↔ ~2.5x on the tapped point,
 * and a single tap still performs a click — [CropActivity] uses that to
 * close the preview and return to corner editing. Setting a new image
 * (or clearing it) resets the zoom.
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : AppCompatImageView(context, attrs, defStyleAttr) {

    companion object {
        /** 1x = fit-to-screen, 6x = max (for checking text detail). */
        const val MIN_ZOOM = 1f
        const val MAX_ZOOM = 6f
        /** Double-tap zoom level: close enough to read small print. */
        const val DOUBLE_TAP_ZOOM = 2.5f
    }

    /** Fit-center mapping of the drawable into the view; the user transform applies after it. */
    private val baseMatrix = Matrix()
    /** User zoom/pan, in view coordinates (applied after [baseMatrix]). */
    private val userMatrix = Matrix()
    private val tmpValues = FloatArray(9)

    private var scaling = false
    private var panning = false
    private var lastX = 0f
    private var lastY = 0f

    private val scaleDetector = ScaleGestureDetector(context, ScaleListener())
    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                toggleZoom(e.x, e.y)
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                // Tap-to-close (CropActivity's click listener) still works.
                performClick()
                return true
            }
        },
    )

    init {
        scaleType = ScaleType.MATRIX
        isClickable = true
    }

    private fun userScale(): Float {
        userMatrix.getValues(tmpValues)
        return tmpValues[Matrix.MSCALE_X]
    }

    /** Pinch: scale around the gesture focal point, clamped to 1x–6x. */
    private inner class ScaleListener : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            scaling = true
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val current = userScale()
            if (current <= 0f) return false
            val wanted = (current * detector.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
            val factor = wanted / current
            if (factor != 1f) {
                userMatrix.postScale(factor, factor, detector.focusX, detector.focusY)
                applyMatrix()
            }
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            scaling = false
            parent?.requestDisallowInterceptTouchEvent(false)
        }
    }

    /** Double-tap: toggle fit-to-screen ↔ ~2.5x centred on the tapped point. */
    private fun toggleZoom(x: Float, y: Float) {
        if (drawable == null) return
        if (userScale() > 1.05f) {
            userMatrix.reset()
            Toast.makeText(context, R.string.crop_zoom_reset, Toast.LENGTH_SHORT).show()
        } else {
            userMatrix.postScale(DOUBLE_TAP_ZOOM, DOUBLE_TAP_ZOOM, x, y)
        }
        applyMatrix()
    }

    private fun computeBaseMatrix() {
        val d = drawable ?: return
        if (width == 0 || height == 0) return
        if (d.intrinsicWidth <= 0 || d.intrinsicHeight <= 0) return
        val s = min(
            width.toFloat() / d.intrinsicWidth,
            height.toFloat() / d.intrinsicHeight,
        )
        baseMatrix.setScale(s, s)
        baseMatrix.postTranslate(
            (width - d.intrinsicWidth * s) / 2f,
            (height - d.intrinsicHeight * s) / 2f,
        )
    }

    /**
     * Applies base + user matrices, clamping the pan first so the image can
     * never be lost off-screen: when zoomed larger than the view it must
     * still cover it; when smaller it stays centred.
     */
    private fun applyMatrix() {
        val d = drawable ?: return
        if (width == 0 || height == 0) return
        val total = Matrix(baseMatrix)
        total.postConcat(userMatrix)
        val rect = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        total.mapRect(rect)
        var dx = 0f
        var dy = 0f
        if (rect.width() <= width) {
            dx = (width - rect.width()) / 2f - rect.left
        } else if (rect.left > 0) {
            dx = -rect.left
        } else if (rect.right < width) {
            dx = width - rect.right
        }
        if (rect.height() <= height) {
            dy = (height - rect.height()) / 2f - rect.top
        } else if (rect.top > 0) {
            dy = -rect.top
        } else if (rect.bottom < height) {
            dy = height - rect.bottom
        }
        if (dx != 0f || dy != 0f) userMatrix.postTranslate(dx, dy)
        val final = Matrix(baseMatrix)
        final.postConcat(userMatrix)
        imageMatrix = final
    }

    /** A new image starts fit-to-screen, unzoomed. */
    override fun setImageBitmap(bm: Bitmap?) {
        super.setImageBitmap(bm)
        userMatrix.reset()
        computeBaseMatrix()
        applyMatrix()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        userMatrix.reset()
        computeBaseMatrix()
        applyMatrix()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        userMatrix.reset()
        computeBaseMatrix()
        applyMatrix()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        if (drawable == null) return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (!scaling && userScale() > 1f) {
                    panning = true
                    lastX = event.x
                    lastY = event.y
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (panning && !scaling && event.pointerCount == 1) {
                    userMatrix.postTranslate(event.x - lastX, event.y - lastY)
                    lastX = event.x
                    lastY = event.y
                    applyMatrix()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                panning = false
                parent?.requestDisallowInterceptTouchEvent(false)
            }
        }
        return true
    }
}
