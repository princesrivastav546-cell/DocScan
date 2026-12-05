package com.docscan.app

import android.content.Context
import android.graphics.Bitmap
import com.akylas.documentscanner.NativeScanner
import org.json.JSONObject

/**
 * Runs the native Tesseract OCR on a page bitmap and returns the plain text.
 * Downloads the language data on first use (see [TessDataManager]) in the
 * language the user picked in Settings (English, Hindi, or English+Hindi).
 * Returns "" when no text is recognised — never throws for "no text".
 */
object OcrHelper {

    /**
     * OCR [bitmap]. [onDownloadProgress] gets 0..100 while the language data
     * downloads (only on first use), or -1 when the size is unknown.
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
