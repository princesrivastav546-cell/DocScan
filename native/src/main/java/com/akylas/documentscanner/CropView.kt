package com.akylas.documentscanner

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.util.AttributeSet
import android.view.View
import androidx.annotation.UiThread
import androidx.camera.view.PreviewView
import kotlin.math.sqrt

class CropView
@JvmOverloads
constructor(context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0) : View(context, attrs, defStyleAttr) {
    private var autoScanProgress: MaxSizeHashMap<Long, Int> = MaxSizeHashMap(10)

    var imageWidth: Int = 0
    var imageHeight: Int = 0

    var scaleType: PreviewView.ScaleType = PreviewView.ScaleType.FIT_CENTER
        get() {
            return field
        }
        set(value) {
            field = value
        }

    /**
     * @property imagePreviewHeight this is needed because height doesn't update immediately
     * after we set the image
     */
    private var imagePreviewHeight = height

    /**
     * @property imagePreviewWidth this is needed because width doesn't update immediately
     * after we set the image
     */
    private var imagePreviewWidth = width

    private var mQuads: List<List<Point>>? = null
    var scale: Float = 1.0f
    var quads: List<List<Point>>?
        get() {return this.mQuads}
        set(value) {
            // The view is normally inflated with an Activity context, but
            // never assume it — post to the UI thread instead of casting.
            post { setQuadsAnimated(value) }
        }
    private var animationQuads: ArrayList<List<Point>>? = null
    private var startAnimationQuads: List<List<Point>>? = null
    private var mAnimator: ValueAnimator? = null

    var linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    var fillPaint: Paint? = null
    var progressFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /**
     * Called on the main thread whenever the detected-quad / auto-scan
     * progress state changes: [quadFound] is true while at least one quad
     * is drawn, [progress] is the highest auto-scan progress (0..100, 0
     * when no auto-scan is running). Lets the scanner hint text follow
     * the live state (U-07) without polling the view.
     */
    var onScanStateChanged: ((quadFound: Boolean, progress: Int) -> Unit)? = null

    private fun notifyScanState() {
        val progress = autoScanProgress.values.maxOrNull() ?: 0
        onScanStateChanged?.invoke(!mQuads.isNullOrEmpty(), progress)
    }
    var colors = listOf(0xFF007AFF.toInt())
    var strokeWidth = 2
    var animationDuration = 200L
    var drawFill = true

    /**
     * Rule-of-thirds gridlines (Phase 4 framing aid). Drawn in plain
     * view coordinates over the whole preview — independent of the
     * detection quads and their FIT_CENTER scaling, so toggling the grid
     * can never disturb quad tracking or the auto-scan progress fill.
     * White at 60% alpha: readable on the always-black camera preview
     * in both themes, and over any document.
     */
    var showGrid = false
        set(value) {
            field = value
            invalidate()
        }

    /**
     * Rounded corner brackets at the detected quad's corners (scanner
     * redesign 2026-12-06, definitive reference): cream brackets
     * hugging the document instead of the full quad outline, like the
     * reference's frame. Default off — the crop screen (CropActivity)
     * uses CornerEditView, not this view, so it is unaffected either
     * way. The auto-scan progress fill still uses [colors].
     */
    var drawCornerBrackets = false
    /** Bracket colour (warm cream on the always-dark preview). Set from
     *  the app theme token by the caller; this default only covers a
     *  caller that never sets it. */
    var bracketColor: Int = 0xFFF5F0E6.toInt()

    private val bracketPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x99FFFFFF.toInt()
    }

    init {
        // set cropper style
        progressFillPaint.style = Paint.Style.FILL
        progressFillPaint.alpha = 100
        linePaint.style = Paint.Style.STROKE
        linePaint.strokeWidth = resources.displayMetrics.density * strokeWidth
        linePaint.strokeJoin = Paint.Join.ROUND
        linePaint.strokeCap = Paint.Cap.ROUND
        gridPaint.strokeWidth = resources.displayMetrics.density
        bracketPaint.strokeWidth = resources.displayMetrics.density * 3.5f
        setWillNotDraw(false)
    }
//    val imagePreviewBounds: RectF
//        get() {
//            // image container width to height ratio
//            val imageViewRatio: Float = imagePreviewWidth.toFloat() / imagePreviewHeight.toFloat()
//
//            // image width to height ratio
//            val imageRatio = width.toFloat() / height.toFloat()
//
//            var left = 0f
//            var top = 0f
//            var right = imagePreviewWidth.toFloat()
//            var bottom = imagePreviewHeight.toFloat()
//
//            if (imageRatio > imageViewRatio) {
//                // if the image is really wide, there's blank space at the top and bottom
//                val offset = (imagePreviewHeight - (imagePreviewWidth / imageRatio)) / 2
//                top += offset
//                bottom -= offset
//            } else {
//                // if the image is really tall, there's blank space at the left and right
//                // it's also possible that the image ratio matches the image container ratio
//                // in which case there's no blank space
//                val offset = (imagePreviewWidth - (imagePreviewHeight * imageRatio)) / 2
//                left += offset
//                right -= offset
//            }
//
//            return RectF(left, top, right, bottom)
//        }
//    /**
//     * Initially the image preview height is 0. This calculates the height by using the photo
//     * dimensions. It maintains the photo aspect ratio (we likely need to scale the photo down
//     * to fit the preview container).
//     *
//     * @param photo the original photo with a rectangular document
//     * @param screenWidth the device width
//     */
//    fun setImagePreviewBounds(photoWidth: Int, photoHeight: Int, screenWidth: Int, screenHeight: Int) {
//        // image width to height aspect ratio
//        val imageRatio = photoWidth.toFloat() / photoHeight.toFloat()
//
//        imagePreviewHeight = if (photoHeight > photoWidth) {
//            // if user takes the photo in portrait
//            (screenWidth.toFloat() / imageRatio).toInt()
//        } else {
//            // if user takes the photo in landscape
//            // if user takes the photo in landscape
//            (screenWidth.toFloat() * imageRatio).toInt()
//        }
//        imagePreviewWidth = screenWidth
//    }

    fun interpolatePoint(point1: Point, point2: Point, value: Float): Point {
        return Point(
            (point1.x + (value)*(point2.x - point1.x)).toInt(),
            (point1.y + (value)*(point2.y - point1.y)).toInt()
        )
    }

    @UiThread
    fun setQuadsAnimated(quads: List<List<Point>>?) {
        if (mAnimator != null) {
            mAnimator!!.removeAllListeners()
            mAnimator!!.cancel()
        }
        if (quads == null || this.mQuads == null || this.mQuads!!.isEmpty() || this.mQuads!!.size != quads.size) {
            this.mQuads = quads
            this.animationQuads = null
            this.startAnimationQuads = null
            invalidate()
            notifyScanState()
            return
        }
        startAnimationQuads = if (animationQuads != null)   animationQuads else  this.mQuads
        animationQuads = null
        this.mQuads = quads
        mAnimator = ValueAnimator.ofFloat(0.0f, 100.0f)
        mAnimator!!.setDuration(animationDuration)
        val endQuads = this.mQuads
        mAnimator!!.addUpdateListener { animation ->
            animationQuads = ArrayList()
            endQuads!!.forEachIndexed { index, quad ->
                val startAnimationQuad = startAnimationQuads!![index]
                val value = animation.animatedFraction
                val topLeftCorner = interpolatePoint(startAnimationQuad[0], quad[0], value)
                animationQuads!!.add(
                    listOf(
                        topLeftCorner,
                        interpolatePoint(startAnimationQuad[1], quad[1], value),
                        interpolatePoint(startAnimationQuad[2], quad[2], value),
                        interpolatePoint(startAnimationQuad[3], quad[3], value)
                    )
                )
            }
            invalidate()
        }
        mAnimator!!.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                super.onAnimationEnd(animation)
                animationQuads = null
                startAnimationQuads = null
                invalidate()
                notifyScanState()
            }
        })

        mAnimator!!.start()
    }

    /**
     * This gets called constantly, and we use it to update the cropper corners
     *
     * @param canvas the image preview canvas
     */
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // Gridlines first, in view coordinates: the quads below are
        // drawn translated + scaled to the FIT_CENTER image bounds, so
        // the grid must not share that transform.
        if (showGrid) {
            val thirdW = width / 3f
            val thirdH = height / 3f
            for (i in 1..2) {
                canvas.drawLine(thirdW * i, 0f, thirdW * i, height.toFloat(), gridPaint)
                canvas.drawLine(0f, thirdH * i, width.toFloat(), thirdH * i, gridPaint)
            }
        }
        val actualQuads = if (animationQuads != null)   animationQuads else  mQuads
        if (actualQuads !== null) {
            val verticalOffset = ((height - imageHeight*scale) / 2)
            val horizontalOffset = ((width - imageWidth*scale) / 2)

            canvas.translate(horizontalOffset, verticalOffset)
            canvas.scale(scale, scale)
            actualQuads.forEachIndexed { index, quad ->
                val hash = if (mQuads != null && mQuads!!.size > index) AutoScanHandler.getHash(
                    mQuads!![index]
                ) else null
                val progress = if (hash != null) autoScanProgress[hash] else null

                linePaint.color = colors[index.mod(colors.size)]
                if (progress != null) {
                    val alpha = progressFillPaint.alpha
                    progressFillPaint.color = linePaint.color
                    progressFillPaint.alpha = alpha
                    canvas.drawQuadSimpleProgress(
                        quad,
                        progress,
                        progressFillPaint
                    )
                }
                else  {
                    if (drawFill && fillPaint != null){
                        val alpha = fillPaint!!.alpha
                        fillPaint!!.color = linePaint.color
                        fillPaint!!.alpha = alpha
                        // draw fill quad
                        canvas.drawQuadSimple(
                            quad,
                            fillPaint!!
                        )
                    }
                }
                // Scanner redesign: cream corner brackets hugging the
                // detected document (definitive reference) instead of
                // the full outline. The auto-scan progress fill above
                // is untouched. Each arm is 20% of the shortest quad
                // edge, capped at 56dp on screen — the canvas is
                // scaled to the image, so the cap is divided by the
                // scale to stay 56dp on screen.
                if (drawCornerBrackets && quad.size == 4) {
                    bracketPaint.color = bracketColor
                    val density = resources.displayMetrics.density
                    val capPx = 56f * density / scale.coerceAtLeast(0.01f)
                    var minEdge = Float.MAX_VALUE
                    for (i in quad.indices) {
                        val a = quad[i]
                        val b = quad[(i + 1) % 4]
                        val dx = (b.x - a.x).toFloat()
                        val dy = (b.y - a.y).toFloat()
                        minEdge = minOf(minEdge, sqrt(dx * dx + dy * dy))
                    }
                    canvas.drawCornerBrackets(quad, bracketPaint, minOf(minEdge * 0.2f, capPx))
                } else {
                    // draw 4 corners and connecting lines
                    canvas.drawQuadSimple(
                        quad,
                        linePaint
                    )
                }

            }
        }

    }

    @UiThread
    fun updateProgress(hash: Long, i: Int) {
        if (i == 0 || i == 100) {
            autoScanProgress.remove(hash)
        } else {
            autoScanProgress[hash] = i
        }
        invalidate()
        notifyScanState()
    }
    fun replaceProgressHash(oldValue: Long, newValue:Long) {
        if (oldValue == null || newValue == null) {
            return;
        }
        if(autoScanProgress != null && autoScanProgress.containsKey(oldValue) && autoScanProgress[oldValue] != null) {
            autoScanProgress[newValue] = autoScanProgress[oldValue]!!
            // we don't remove as the MaxSizeHashMap will handle it
            // as AutoScanHandler process and this drawing are async
            // we might need to keep old values to ensure we find the progress
            // which is why we use MaxSizeHashMap
//            autoScanProgress.remove(oldValue)
        }
    }

}
