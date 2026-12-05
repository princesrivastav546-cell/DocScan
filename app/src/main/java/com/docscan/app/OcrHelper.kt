package com.docscan.app

import android.content.Context
import android.graphics.Bitmap
import com.akylas.documentscanner.NativeScanner
import org.json.JSONObject

/**
 * Runs the native Tesseract OCR on a page bitmap and returns the plain text.
 * The language data is bundled inside the APK and copied to local storage
 * on first use (see [TessDataManager]) in the language the user picked in
 * Settings (English, Hindi, or English+Hindi). OCR works fully offline —
 * no download and no network access of any kind.
 * Returns "" when no text is recognised — never throws for "no text".
 */
object OcrHelper {

    /**
     * OCR [bitmap]. [onDownloadProgress] gets -1 while the bundled
     * language data is being prepared on first use (there is no download
     * any more, so no percentage is reported).
     */
    suspend fun ocrBitmap(
        context: Context,
        bitmap: Bitmap,
        onDownloadProgress: (Int) -> Unit = {},
    ): String {
        val language = Settings.ocrLanguage(context)
        val dir = TessDataManager.ensureLanguages(
            context,
            language.split("+"),
            onDownloadProgress,
        )
        val options = JSONObject()
            .put("dataPath", dir.absolutePath)
            .put("language", language)
            .put("trim", true)
            .toString()
        val json = NativeScanner.ocr(bitmap, options)
        if (json.isBlank()) return ""
        return try {
            JSONObject(json).optString("text", "")
        } catch (e: Exception) {
            ""
        }
    }
}
