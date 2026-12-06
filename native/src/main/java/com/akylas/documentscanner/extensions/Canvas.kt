package com.akylas.documentscanner

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.sqrt

/**
 * Rounded corner brackets at a quad's corners (scanner redesign
 * 2026-12-06, definitive reference): two short arms hugging each
 * corner instead of the full quad outline — the reference's cream
 * frame. [armPx] is the arm length in the canvas's (scaled) units,
 * already capped by the caller. The paint's caps/joins are round, so
 * each corner reads as one smooth bracket.
 */
fun Canvas.drawCornerBrackets(
    points: List<Point>,
    paint: Paint,
    armPx: Float,
) {
    if (points.size != 4 || armPx <= 0f) return
    val path = Path()
    for (i in points.indices) {
        val corner = points[i]
        val armPrev = pointToward(corner, points[(i + 3) % 4], armPx)
        val armNext = pointToward(corner, points[(i + 1) % 4], armPx)
        path.moveTo(corner.x.toFloat(), corner.y.toFloat())
        path.lineTo(armPrev.x.toFloat(), armPrev.y.toFloat())
        path.moveTo(corner.x.toFloat(), corner.y.toFloat())
        path.lineTo(armNext.x.toFloat(), armNext.y.toFloat())
    }
    drawPath(path, paint)
}

private fun pointToward(from: Point, to: Point, distance: Float): Point {
    val dx = (to.x - from.x).toFloat()
    val dy = (to.y - from.y).toFloat()
    val len = sqrt(dx * dx + dy * dy)
    if (len <= 0f) return Point(from.x, from.y)
    val t = (distance / len).coerceAtMost(1f)
    return Point((from.x + dx * t).toInt(), (from.y + dy * t).toInt())
}

/**
 * This draws a quad (used to draw cropper). It draws 4 circles and
 * 4 connecting lines
 *
 * @param quad 4 corners
 * @param paint quad style (color, thickness for example)
 */
fun Canvas.drawQuadSimple(
    points:  List<Point>,
    paint: Paint,
) {
    val path = Path()
//    val points = quad.cornersList
    path.moveTo(points[0].x.toFloat(), points[0].y.toFloat())
    for (i in 1 until points.size) {
        path.lineTo(points[i].x.toFloat(), points[i].y.toFloat())
    }
    // path.lineTo(points[0].x.toFloat(), points[0].y.toFloat())
    path.close()
    drawPath(path, paint)
}
/**
 * This draws a quad (used to draw cropper). It draws 4 circles and
 * 4 connecting lines
 *
 * @param quad 4 corners
 * @param paint quad style (color, thickness for example)
 */
fun Canvas.drawQuadSimpleProgress(
    points:  List<Point>,
    progress: Int,
    paint: Paint,
) {
    val path = Path()
//    val points = quad.cornersList
    path.moveTo(points[0].x.toFloat(), points[0].y.toFloat())
    for (i in 1 until points.size) {
        path.lineTo(points[i].x.toFloat(), points[i].y.toFloat())
    }
    path.close()
    if (progress in 1..100) {
        save()
        val bounds = RectF()
        var ratio = progress / 100.0f;
        path.computeBounds(bounds, false)
        bounds.set(bounds.left, bounds.bottom - ratio* (bounds.bottom - bounds.top ), bounds.right, bounds.bottom )
        clipRect(bounds)
        drawPath(path, paint)
        restore()
    } else {
        drawPath(path, paint)
    }

}