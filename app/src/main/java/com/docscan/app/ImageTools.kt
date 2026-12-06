package com.docscan.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.os.Build
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.CRC32
import kotlin.math.roundToInt

/** Output image formats for the converter. */
enum class ImageFormat(val extension: String, val mime: String) {
    JPEG("jpg", "image/jpeg"),
    PNG("png", "image/png"),
    WEBP("webp", "image/webp"),
}

/** Result of a convert / resize / compress operation. */
data class ImageOpResult(
    val outFile: File,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val quality: Int = 0,
    val scale: Float = 1f,
)

/**
 * Image tools: format conversion, resize (pixels / percent), compress to a
 * target file size, DPI stamping (JPEG JFIF / PNG pHYs) and watermarks.
 * All functions do blocking I/O: call from Dispatchers.IO.
 */
object ImageTools {

    fun compressFormat(format: ImageFormat): Bitmap.CompressFormat = when (format) {
        ImageFormat.JPEG -> Bitmap.CompressFormat.JPEG
        ImageFormat.PNG -> Bitmap.CompressFormat.PNG
        ImageFormat.WEBP -> if (Build.VERSION.SDK_INT >= 30) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
    }

    private fun encode(bitmap: Bitmap, format: ImageFormat, quality: Int): ByteArray =
        ByteArrayOutputStream().also { out ->
            bitmap.compress(compressFormat(format), quality.coerceIn(1, 100), out)
        }.toByteArray()

    /** Decode [file] for editing, longest edge at most [maxDim] px. */
    fun loadBitmap(context: Context, file: File, maxDim: Int = 4000): Bitmap? =
        Bitmaps.loadForEdit(context, file.absolutePath, maxDim)

    /** Convert [srcFile] to [format] at [quality] (1-100, ignored for PNG). */
    fun convertImage(
        context: Context,
        srcFile: File,
        format: ImageFormat,
        quality: Int,
        outFile: File,
        maxDim: Int = 4000,
    ): ImageOpResult {
        val bitmap = loadBitmap(context, srcFile, maxDim)
            ?: throw IllegalStateException("Could not load ${srcFile.name}")
        try {
            val bytes = encode(bitmap, format, quality)
            FileOutputStream(outFile).use { it.write(bytes) }
            return ImageOpResult(outFile, bytes.size.toLong(), bitmap.width, bitmap.height, quality)
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Resize to [targetW] x [targetH] px. When [keepAspect] is true, the
     * image is fitted inside that box (one side may end up smaller).
     */
    fun resizeToPixels(
        context: Context,
        srcFile: File,
        targetW: Int,
        targetH: Int,
        keepAspect: Boolean,
        outFile: File,
        format: ImageFormat = ImageFormat.JPEG,
        quality: Int = 92,
    ): ImageOpResult {
        require(targetW > 0 && targetH > 0) { "Target size must be positive" }
        val bitmap = loadBitmap(context, srcFile)
            ?: throw IllegalStateException("Could not load ${srcFile.name}")
        try {
            val (w, h) = if (keepAspect) {
                val scale = minOf(targetW.toFloat() / bitmap.width, targetH.toFloat() / bitmap.height)
                ((bitmap.width * scale).roundToInt().coerceAtLeast(1) to
                    (bitmap.height * scale).roundToInt().coerceAtLeast(1))
            } else {
                targetW to targetH
            }
            val scaled = Bitmap.createScaledBitmap(bitmap, w, h, true)
            val bytes = encode(scaled, format, quality)
            if (scaled !== bitmap) scaled.recycle()
            FileOutputStream(outFile).use { it.write(bytes) }
            return ImageOpResult(outFile, bytes.size.toLong(), w, h, quality)
        } finally {
            bitmap.recycle()
        }
    }

    /** Resize by [percent] (1-500) of the original size. */
    fun resizeByPercent(
        context: Context,
        srcFile: File,
        percent: Int,
        outFile: File,
        format: ImageFormat = ImageFormat.JPEG,
        quality: Int = 92,
    ): ImageOpResult {
        require(percent in 1..500) { "Percent must be 1-500" }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(srcFile.absolutePath, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Could not read ${srcFile.name}" }
        val w = (bounds.outWidth * percent / 100f).roundToInt().coerceAtLeast(1)
        val h = (bounds.outHeight * percent / 100f).roundToInt().coerceAtLeast(1)
        return resizeToPixels(context, srcFile, w, h, keepAspect = false, outFile, format, quality)
    }

    /**
     * Compress [srcFile] so the result is at most [targetBytes], in [format]
     * (JPEG and WEBP shrink by quality steps, PNG — which has no lossy
     * quality — shrinks by downscaling). Binary-searches quality, then scales
     * the image down in steps if the target is still out of reach. Returns
     * what was actually achieved — callers must show the real size, never
     * the requested one.
     */
    fun compressToTargetSize(
        context: Context,
        srcFile: File,
        targetBytes: Long,
        outFile: File,
        format: ImageFormat = ImageFormat.JPEG,
    ): ImageOpResult {
        require(targetBytes > 0) { "Target size must be positive" }
        var cur = loadBitmap(context, srcFile)
            ?: throw IllegalStateException("Could not load ${srcFile.name}")
        var result: ByteArray? = null
        var usedQuality = 92
        var usedScale = 1f
        try {
            for (round in 0 until 6) {
                var q = 92
                while (q >= 25) {
                    val bytes = encode(cur, format, q)
                    if (bytes.size <= targetBytes) {
                        result = bytes
                        usedQuality = q
                        break
                    }
                    q -= 7
                }
                if (result != null) break
                // Still too big even at quality 25 — scale down and retry.
                val w = (cur.width * 0.8f).roundToInt().coerceAtLeast(100)
                val h = (cur.height * 0.8f).roundToInt().coerceAtLeast(100)
                if (w >= cur.width && h >= cur.height) break
                val scaled = Bitmap.createScaledBitmap(cur, w, h, true)
                cur.recycle()
                cur = scaled
                usedScale *= 0.8f
                usedQuality = 25
            }
            val bytes = result ?: encode(cur, format, 25).also { usedQuality = 25 }
            FileOutputStream(outFile).use { it.write(bytes) }
            return ImageOpResult(outFile, bytes.size.toLong(), cur.width, cur.height, usedQuality, usedScale)
        } finally {
            cur.recycle()
        }
    }

    /**
     * Stamp [dpi] into a JPEG file's JFIF header (patches the existing APP0
     * segment, or inserts one). Returns false when the file is not a JPEG
     * or the header could not be written.
     */
    fun setJpegDpi(file: File, dpi: Int): Boolean {
        if (dpi !in 1..1200) return false
        return try {
            val bytes = file.readBytes()
            if (bytes.size < 4 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return false
            var pos = 2
            var app0Start = -1
            while (pos + 4 <= bytes.size) {
                if (bytes[pos] != 0xFF.toByte()) break
                val marker = bytes[pos + 1].toInt() and 0xFF
                if (marker == 0xD8 || marker == 0x01) {
                    pos += 2
                    continue
                }
                if (marker == 0xDA) break // start of scan — header ends here
                val len = ((bytes[pos + 2].toInt() and 0xFF) shl 8) or (bytes[pos + 3].toInt() and 0xFF)
                if (marker == 0xE0 && len >= 16 && pos + 9 <= bytes.size &&
                    bytes[pos + 4] == 'J'.code.toByte() && bytes[pos + 5] == 'F'.code.toByte()
                ) {
                    app0Start = pos
                    break
                }
                pos += 2 + len
            }
            if (app0Start >= 0) {
                val data = app0Start + 4
                bytes[data + 7] = 1 // units: dots per inch
                bytes[data + 8] = (dpi shr 8).toByte()
                bytes[data + 9] = (dpi and 0xFF).toByte()
                bytes[data + 10] = (dpi shr 8).toByte()
                bytes[data + 11] = (dpi and 0xFF).toByte()
                file.writeBytes(bytes)
                true
            } else {
                val seg = byteArrayOf(
                    0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10,
                    'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 0,
                    0x01, 0x01, 0x01,
                    (dpi shr 8).toByte(), (dpi and 0xFF).toByte(),
                    (dpi shr 8).toByte(), (dpi and 0xFF).toByte(),
                    0, 0,
                )
                val out = ByteArray(2 + seg.size + bytes.size - 2)
                out[0] = bytes[0]
                out[1] = bytes[1]
                seg.copyInto(out, 2)
                bytes.copyInto(out, 2 + seg.size, 2)
                file.writeBytes(out)
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Stamp [dpi] into a PNG file's pHYs chunk (replaces it if present,
     * inserts it before the first IDAT chunk otherwise).
     */
    fun setPngDpi(file: File, dpi: Int): Boolean {
        if (dpi !in 1..1200) return false
        return try {
            val bytes = file.readBytes()
            if (bytes.size < 33) return false
            val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            if (!bytes.copyOfRange(0, 8).contentEquals(sig)) return false
            val ppm = (dpi * 39.3701).roundToInt()
            val chunk = buildPhysChunk(ppm)
            var pos = 8
            while (pos + 8 <= bytes.size) {
                val len = ((bytes[pos].toInt() and 0xFF) shl 24) or
                    ((bytes[pos + 1].toInt() and 0xFF) shl 16) or
                    ((bytes[pos + 2].toInt() and 0xFF) shl 8) or
                    (bytes[pos + 3].toInt() and 0xFF)
                val type = String(bytes, pos + 4, 4, Charsets.US_ASCII)
                if (type == "pHYs") {
                    chunk.copyInto(bytes, pos)
                    file.writeBytes(bytes)
                    return true
                }
                if (type == "IDAT") {
                    val out = ByteArray(bytes.size + chunk.size)
                    bytes.copyInto(out, 0, 0, pos)
                    chunk.copyInto(out, pos)
                    bytes.copyInto(out, pos + chunk.size, pos)
                    file.writeBytes(out)
                    return true
                }
                pos += 12 + len
            }
            false
        } catch (e: Exception) {
            false
        }
    }

    /** A 21-byte pHYs chunk (length 9) for [ppm] pixels per metre. */
    private fun buildPhysChunk(ppm: Int): ByteArray {
        val data = ByteArray(9)
        data[0] = (ppm shr 24).toByte()
        data[1] = (ppm shr 16).toByte()
        data[2] = (ppm shr 8).toByte()
        data[3] = ppm.toByte()
        data[4] = data[0]
        data[5] = data[1]
        data[6] = data[2]
        data[7] = data[3]
        data[8] = 1 // unit: metre
        val crc = CRC32()
        crc.update("pHYs".toByteArray(Charsets.US_ASCII))
        crc.update(data)
        val crcVal = crc.value.toInt()
        val out = ByteArray(21)
        out[0] = 0
        out[1] = 0
        out[2] = 0
        out[3] = 9
        "pHYs".toByteArray(Charsets.US_ASCII).copyInto(out, 4)
        data.copyInto(out, 8)
        out[17] = (crcVal shr 24).toByte()
        out[18] = (crcVal shr 16).toByte()
        out[19] = (crcVal shr 8).toByte()
        out[20] = crcVal.toByte()
        return out
    }

    /** Diagonal semi-transparent text watermark over a copy of [src].
     *  Warm theme (Theme Push 2): [typeface] is the bundled Roboto Bold
     *  (passed by ConvertActivity) — without it the watermark renders in
     *  the phone's font. Null keeps the old system-bold fallback. */
    fun applyTextWatermark(
        src: Bitmap, text: String, alpha: Int = 90, typeface: Typeface? = null,
    ): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val paint = Paint().apply {
            color = Color.WHITE
            this.alpha = alpha.coerceIn(0, 255)
            isAntiAlias = true
            this.typeface = typeface
                ?: android.graphics.Typeface.create(
                    android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD,
                )
            textAlign = Paint.Align.CENTER
            setShadowLayer(4f, 2f, 2f, Color.BLACK)
        }
        // Shrink the font until the (diagonally drawn) text fits the image
        // instead of running off the edge; truncate with an ellipsis if even
        // the smallest readable size is too wide.
        val maxWidth = 0.85f * kotlin.math.hypot(src.width.toFloat(), src.height.toFloat())
        var textSize = src.width * 0.09f
        var shown = text
        paint.textSize = textSize
        while (textSize > 10f && paint.measureText(shown) > maxWidth) {
            textSize *= 0.9f
            paint.textSize = textSize
        }
        while (shown.length > 1 && paint.measureText(shown) > maxWidth) {
            shown = shown.dropLast(1)
        }
        if (shown != text && shown.length > 1) shown = shown.dropLast(1) + "…"
        canvas.save()
        canvas.rotate(-30f, src.width / 2f, src.height / 2f)
        canvas.drawText(shown, src.width / 2f, src.height / 2f, paint)
        canvas.restore()
        return out
    }

    /** Small image watermark in the bottom-right corner of a copy of [src]. */
    fun applyImageWatermark(src: Bitmap, mark: Bitmap, alpha: Int = 128): Bitmap {
        val out = src.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val targetW = (src.width * 0.25f).toInt().coerceAtLeast(1)
        val scale = targetW.toFloat() / mark.width
        val targetH = (mark.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(mark, targetW, targetH, true)
        val paint = Paint().apply { this.alpha = alpha.coerceIn(0, 255) }
        val left = (src.width - targetW - src.width * 0.03f)
        val top = (src.height - targetH - src.height * 0.03f)
        canvas.drawBitmap(scaled, left, top, paint)
        if (scaled !== mark) scaled.recycle()
        return out
    }
}
