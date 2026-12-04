package com.docscan.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import com.akylas.documentscanner.utils.ImageUtil
import java.io.File

/** Small bitmap helpers shared by the scanner, crop and review screens. */
object Bitmaps {

    /**
     * Load [path] as a bitmap whose longest edge is at most [maxDim] px,
     * honouring EXIF rotation. One bitmap is used for both display and the
     * native crop, so the detected quad is already in this bitmap's space.
     */
    fun loadForEdit(context: Context, path: String, maxDim: Int = 3000): Bitmap? {
        return try {
            ImageUtil.readBitmapFromFile(context, path, "{\"maxSize\":$maxDim}")
        } catch (e: Exception) {
            null
        }
    }

    /** Downsampled thumbnail of [file] (longest edge ~[maxDim] px). */
    fun decodeThumbnail(file: File, maxDim: Int = 400): Bitmap? {
        if (!file.exists()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / sample > maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(file.absolutePath, opts)
    }

    /** Rotate [src] clockwise by [degrees] (0/90/180/270). Recycles [src]. */
    fun rotate(src: Bitmap, degrees: Float): Bitmap {
        if (degrees == 0f) return src
        val matrix = Matrix().apply { postRotate(degrees) }
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, matrix, true)
        if (out != src) src.recycle()
        return out
    }
}
