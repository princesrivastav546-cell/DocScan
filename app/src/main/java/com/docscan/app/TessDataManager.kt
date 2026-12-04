package com.docscan.app

import android.content.Context
import com.akylas.documentscanner.NativeScanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection

/**
 * Provisions Tesseract language data for [NativeScanner.ocr].
 *
 * No .traineddata ships with the app: on first OCR use, eng.traineddata is
 * downloaded from tesseract-ocr/tessdata_fast (the "fast" models are ~4 MB
 * and accurate enough for printed documents on a low-end phone) into
 * <files>/tesseract/, the folder the native side expects as `dataPath`.
 * The file is written to a temp name and renamed, so a failed download never
 * leaves a corrupt traineddata behind.
 */
object TessDataManager {

    private const val LANG = "eng"
    private const val TESSDATA_URL =
        "https://github.com/tesseract-ocr/tessdata_fast/raw/main/eng.traineddata"

    fun tessdataDir(context: Context): File = NativeScanner.tessdataDir(context)

    fun traineddataFile(context: Context): File =
        File(tessdataDir(context), "$LANG.traineddata")

    fun isReady(context: Context): Boolean = traineddataFile(context).exists()

    /**
     * Download eng.traineddata if missing. [onProgress] gets 0..100, or -1
     * when the total size is unknown. Returns the traineddata file.
     * Throws on network / I/O failure — callers show the error, never fake it.
     */
    suspend fun ensureEnglish(
        context: Context,
        onProgress: (Int) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        val target = traineddataFile(context)
        if (target.exists()) return@withContext target
        val dir = tessdataDir(context)
        val tmp = File(dir, "$LANG.traineddata.tmp")
        var connection: HttpURLConnection? = null
        try {
            connection = java.net.URL(TESSDATA_URL).openConnection() as HttpURLConnection
            connection.connectTimeout = 15_000
            connection.readTimeout = 60_000
            connection.connect()
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                throw IllegalStateException("tessdata download failed: HTTP ${connection.responseCode}")
            }
            val total = connection.contentLengthLong
            var downloaded = 0L
            connection.inputStream.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        downloaded += n
                        if (total > 0) onProgress(((downloaded * 100) / total).toInt().coerceIn(0, 100))
                        else onProgress(-1)
                    }
                }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            onProgress(100)
            target
        } finally {
            connection?.disconnect()
            if (tmp.exists() && !target.exists()) tmp.delete()
        }
    }
}
