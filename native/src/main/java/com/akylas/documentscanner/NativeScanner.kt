package com.akylas.documentscanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Point
import com.akylas.documentscanner.utils.FunctionCallback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONArray
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Clean coroutine wrapper over [CustomImageAnalysisCallback]'s JNI-backed static
 * helpers. Prefer these over calling the companion's callback-based methods
 * directly; they run the (blocking) native calls on [Dispatchers.Default] and
 * parse the JSON the C++ returns into typed results. See docs/JNI-API.md for
 * the exact wire formats.
 *
 * Buffer handling:
 * - Bitmap path: the native side copies the bitmap's pixels into a cv::Mat
 *   (`bitmap_to_mat`); the caller's bitmap is NOT recycled here.
 * - Live-camera path: [CustomImageAnalysisCallback.analyze] hands the camera's
 *   YUV_420_888 planes to `nativeBufferScanJSON` in place via
 *   `GetDirectBufferAddress` — no bitmap is created at all. That is the path
 *   the scanner UI (Phase 1) must use; never convert frames to Bitmap first.
 * - Crop path: [crop] allocates the output bitmap itself, sized from the quad's
 *   edge lengths, and passes it to `nativeCrop`, which writes into it.
 */
object NativeScanner {

    /** One detected document quad, in source-image pixel coordinates. */
    data class Quad(
        val topLeft: Point,
        val topRight: Point,
        val bottomRight: Point,
        val bottomLeft: Point,
    ) {
        fun toList(): List<Point> = listOf(topLeft, topRight, bottomRight, bottomLeft)
    }

    private fun parseQuads(json: String): List<Quad> {
        val outer = JSONArray(json)
        val result = ArrayList<Quad>(outer.length())
        for (i in 0 until outer.length()) {
            val quad = outer.getJSONArray(i)
            fun pt(index: Int): Point {
                val p = quad.getJSONArray(index)
                return Point(p.getInt(0), p.getInt(1))
            }
            // Native order is top-left, top-right, bottom-right, bottom-left
            // (see DocumentDetector::sortPoints / native_crop).
            result.add(Quad(pt(0), pt(1), pt(2), pt(3)))
        }
        return result
    }

    private fun quadToJson(quad: Quad): String {
        val points = quad.toList().joinToString(",") { "[${it.x},${it.y}]" }
        return "[$points]"
    }

    /**
     * Detect document corners in [bitmap].
     *
     * @param shrunkImageHeight detection runs on a copy shrunk to this height
     *   (default 500). Pass 0 when the caller already resized the image: the
     *   native side then lowers its median blur (9 -> 3) because a pre-resized
     *   image is blurrier.
     * @param imageRotation rotation of the image in degrees (0/90/180/270).
     * @param scale extra multiplier applied to the returned coordinates.
     * @param options JSON for the detector tunables (see docs/JNI-API.md):
     *   areaScaleMinFactor, expectedAreaFactor, expectedMaxCosine,
     *   expectedOptimalMaxCosine, minDistanceFromBorderFactor,
     *   contoursApproxEpsilonFactor, borderSize. Null = defaults.
     * @return quads sorted by area, largest first; empty when nothing is found.
     */
    suspend fun scanDocument(
        bitmap: Bitmap,
        shrunkImageHeight: Double = 500.0,
        imageRotation: Int = 0,
        scale: Double = 1.0,
        options: String? = null,
    ): List<Quad> = withContext(Dispatchers.Default) {
        val json = CustomImageAnalysisCallback.getJSONDocumentCornersSync(
            bitmap, shrunkImageHeight, imageRotation, scale, options
        )
        if (json.isBlank()) emptyList() else parseQuads(json)
    }

    /**
     * Perspective-correct crop of [bitmap] to [quad], with optional post
     * [transforms] (pipe-separated, see docs/JNI-API.md — e.g. "whitepaper",
     * "enhance", "color_100_40_5_0"). Returns a fresh ARGB_8888 bitmap sized
     * from the quad's edge lengths. Caller owns (and must recycle) the result.
     */
    suspend fun crop(
        bitmap: Bitmap,
        quad: Quad,
        transforms: String = "",
    ): Bitmap = withContext(Dispatchers.Default) {
        // cropDocumentSync allocates the output bitmap itself (sized from the
        // quad's edge lengths) and, with no save folder, returns the cropped
        // bitmaps as an Object array.
        val quadsJson = "[${quadToJson(quad)}]"
        val result = CustomImageAnalysisCallback.cropDocumentSync(
            bitmap, quadsJson, transforms, null, null, "jpg", 100
        ) as? Array<*>
            ?: throw IllegalStateException("Crop returned no image")
        return result.firstOrNull() as? Bitmap
            ?: throw IllegalStateException("Crop returned no image")
    }

    /** Dominant colours of [bitmap] as "#RRGGBB" strings (default: 5 colours). */
    suspend fun colorPalette(
        bitmap: Bitmap,
        shrunkImageHeight: Double = 100.0,
        colorsFilterDistanceThreshold: Int = 20,
        nbColors: Int = 5,
        /** ColorSpace enum: 0 HSV, 1 HSL, 2 BGR (default), 3 Lab. */
        colorPalette: Int = 2,
    ): List<String> = withContext(Dispatchers.Default) {
        val json = CustomImageAnalysisCallback.getColorPaletteSync(
            bitmap, shrunkImageHeight, colorsFilterDistanceThreshold, nbColors, colorPalette
        )
        val arr = JSONArray(json)
        List(arr.length()) { arr.getString(it) }
    }

    /**
     * OCR [bitmap] with Tesseract (native). See docs/JNI-API.md for the
     * options JSON and for how tessdata is provisioned.
     *
     * @param options JSON: dataPath (folder holding `<lang>.traineddata`),
     *   language (e.g. "eng", "eng+hin"), dpi, oem, pageSegMode,
     *   iteratorLevel, rotation, trim, adapThresholdBlockSize, adapThresholdC,
     *   detectContours, textDetectDilate, textMorphologyEx1/Ex2.
     * @return the raw OCR result JSON:
     *   {"text": "...", "blocks": [{"box": {"x","y","width","height"}, "text",
     *   "confidence", ...}], "imageWidth", "imageHeight"}.
     *   Empty string when no text was found (the native side retries once on
     *   the inverted image before giving up).
     */
    suspend fun ocr(
        bitmap: Bitmap,
        options: String = "",
        onProgress: ((Int) -> Unit)? = null,
    ): String = suspendCancellableCoroutine { cont ->
        val progress = onProgress?.let {
            object : CustomImageAnalysisCallback.FunctionCallbackProgress {
                override fun onProgress(progress: Int) = it(progress)
            }
        }
        CustomImageAnalysisCallback.ocrDocument(bitmap, object : FunctionCallback {
            override fun onResult(e: Exception?, result: Any?) {
                if (e != null) cont.resumeWithException(e)
                else cont.resume(result as? String ?: "")
            }
        }, options, progress)
    }

    /**
     * Read a QR/barcode from [bitmap]. Returns the raw JSON array
     * `[{"text","format","ecLevel","orientation","isMirrored","isInverted",
     * "position": [[x,y] x4]}]`, or "[]" when nothing is found.
     * Returns null when the build has no ZXing support (WITH_QRCODE off —
     * the skeleton default). See docs/JNI-API.md.
     */
    suspend fun readQRCode(
        bitmap: Bitmap,
        options: String = "",
        scale: Double = 1.0,
    ): String? = withContext(Dispatchers.Default) {
        CustomImageAnalysisCallback.readQRCodeSync(bitmap, options, scale)
    }

    /** Folder that must hold `<lang>.traineddata` for OCR; create + fill in Phase 1. */
    fun tessdataDir(context: Context): java.io.File =
        java.io.File(context.filesDir, "tesseract").also { it.mkdirs() }
}
