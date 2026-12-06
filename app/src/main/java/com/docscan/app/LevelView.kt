package com.docscan.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Bubble level for the scanner (Phase 4 Push 2): a small circle with a
 * dot that drifts toward the phone's low side and centres when the phone
 * is level over the document. Display-only — never clickable, never
 * blocks the capture button or the auto-scan quad (it lives in the top
 * chrome, above the preview).
 *
 * The dot marks the LOW side: lift that edge until the dot centres and
 * turns green. The ring is green while level (< 4°) and amber while
 * tilted (≥ 4°) — never red, so it never reads as an error (round-11
 * fix); full dot deflection is reached at 12° — a small tilt already
 * skews the perspective, so the indicator saturates early on purpose.
 * The activity hides this view when the phone is more than 45° from
 * flat (not a tabletop scan) or when the device has no accelerometer.
 */
class LevelView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    companion object {
        /** Within this tilt the phone counts as level (green). */
        const val LEVEL_DEGREES = 4f
        /** Beyond this tilt the phone counts as tilted (amber). */
        const val TILTED_DEGREES = 10f
        /** Tilt at which the dot reaches the circle's edge. */
        const val FULL_DEFLECTION_DEGREES = 12f
        /** Phone further than this from flat is not a tabletop scan —
         *  the activity hides the view instead of showing a
         *  permanently red indicator (e.g. scanning a wall). */
        const val HIDDEN_BEYOND_DEGREES = 45f

        private val FULL_DEFLECTION_SIN =
            sin(Math.toRadians(FULL_DEFLECTION_DEGREES.toDouble())).toFloat()
    }

    private val successColor = ContextCompat.getColor(context, R.color.success)
    private val warningColor = ContextCompat.getColor(context, R.color.warning)

    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1.5f
    }
    private val targetPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    /** Normalised in-plane gravity components (ax/g, ay/g) + tilt. */
    private var tiltX = 0f
    private var tiltY = 0f
    private var tiltDegrees = 0f

    private fun stateColor(): Int = when {
        tiltDegrees < LEVEL_DEGREES -> successColor
        tiltDegrees < TILTED_DEGREES -> warningColor
        // Round-11 fix: beyond 10° used to be red (error) — the big red
        // ring read as an error. Tilted is amber now, like slightly tilted.
        else -> warningColor
    }

    /**
     * Feed one smoothed accelerometer sample: [normalisedX] / [normalisedY]
     * are the in-plane gravity components divided by g, [degrees] is the
     * tilt magnitude from flat. Called on the main thread (the listener
     * is registered from onResume).
     */
    fun setTilt(normalisedX: Float, normalisedY: Float, degrees: Float) {
        tiltX = normalisedX
        tiltY = normalisedY
        tiltDegrees = degrees
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val color = stateColor()
        val cx = width / 2f
        val cy = height / 2f
        val density = resources.displayMetrics.density
        val radius = min(width, height) / 2f - density * 3f
        // Outer ring + faint centre target.
        circlePaint.color = color
        circlePaint.alpha = 220
        canvas.drawCircle(cx, cy, radius, circlePaint)
        targetPaint.color = color
        targetPaint.alpha = 90
        canvas.drawCircle(cx, cy, density * 1.5f, targetPaint)
        // The dot: direction is the low side — in view coordinates the
        // in-plane gravity component is (tiltX, -tiltY) (device +Y points
        // at the top edge; view +y points down). Deflection is
        // sin(tilt) / sin(12°), clamped, so it saturates at 12°.
        val magnitude = sqrt(tiltX * tiltX + tiltY * tiltY)
        val deflection = (magnitude / FULL_DEFLECTION_SIN).coerceIn(0f, 1f)
        val dotRadius = density * 4.5f
        val maxOffset = (radius - dotRadius - density * 2f).coerceAtLeast(0f)
        val dx: Float
        val dy: Float
        if (magnitude > 0.001f) {
            dx = tiltX / magnitude * deflection * maxOffset
            dy = -tiltY / magnitude * deflection * maxOffset
        } else {
            dx = 0f
            dy = 0f
        }
        dotPaint.color = color
        canvas.drawCircle(cx + dx, cy + dy, dotRadius, dotPaint)
    }
}
