package com.docscan.app

import android.content.Context
import com.akylas.documentscanner.NativeScanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection

/**
 * Provisions Tesseract language data for [NativeScanner.ocr].
 *
 * No .traineddata ships with the app: on first OCR use, the needed
 * traineddata file(s) are downloaded from tesseract-ocr/tessdata_fast
 * (the "fast" models are ~4 MB and accurate enough for printed documents
 * on a low-end phone) into <files>/tesseract/, the folder the native side
 * expects as `dataPath`. Downloads are validated (size check against the
 * server's content length, plus a sane minimum size) and written to a temp
 * name and renamed, so a failed or truncated download never leaves a
 * corrupt traineddata behind — and a corrupt file is re-downloaded.
 */
object TessDataManager {

    /** Languages the app can OCR, as Tesseract language codes. */
    val SUPPORTED_LANGUAGES = listOf("eng", "hin", "eng+hin")

    private const val TESSDATA_BASE_URL =
        "https://github.com/tesseract-ocr/tessdata_fast/raw/main/"

    /** A real traineddata file is megabytes; anything smaller is truncated. */
    private const val MIN_TRAINEDDATA_BYTES = 100_000L

    /** Serialises concurrent downloads so two callers never race on one .tmp file. */
    private val downloadMutex = Mutex()

    fun tessdataDir(context: Context): File = NativeScanner.tessdataDir(context)

    fun traineddataFile(context: Context, lang: String = "eng"): File =
        File(tessdataDir(context), "$lang.traineddata")

    fun isReady(context: Context, lang: String = "eng"): Boolean {
        val file = traineddataFile(context, lang)
        return file.exists() && file.length() >= MIN_TRAINEDDATA_BYTES
    }

    /**
     * Download eng.traineddata if missing. [onProgress] gets 0..100, or -1
     * when the total size is unknown. Returns the traineddata file.
     * Throws on network / I/O failure — callers show the error, never fake it.
     */
    suspend fun ensureEnglish(
        context: Context,
        onProgress: (Int) -> Unit = {},
    ): File = ensureLanguage(context, "eng", onProgress)

    /**
     * Download [lang]'s traineddata if missing or corrupt. [lang] is a
     * single Tesseract code ("eng" or "hin"). Returns the traineddata file.
     */
    suspend fun ensureLanguage(
        context: Context,
        lang: String,
        onProgress: (Int) -> Unit = {},
    ): File = downloadMutex.withLock {
        withContext(Dispatchers.IO) {
            val target = traineddataFile(context, lang)
            // A too-small file is a truncated download from an earlier run:
            // drop it and fetch a fresh copy instead of trusting it.
            if (target.exists() && target.length() < MIN_TRAINEDDATA_BYTES) target.delete()
            if (target.exists()) return@withContext target
            download(context, lang, target, onProgress)
        }
    }

    /**
     * Ensure every language in [langs] is downloaded (used for combined
     * codes such as "eng+hin"). Returns the tessdata folder (the native
     * dataPath). Progress restarts per file.
     */
    suspend fun ensureLanguages(
        context: Context,
        langs: List<String>,
        onProgress: (Int) -> Unit = {},
    ): File {
        langs.forEach { ensureLanguage(context, it, onProgress) }
        return tessdataDir(context)
    }

    private fun download(
        context: Context,
        lang: String,
        target: File,
        onProgress: (Int) -> Unit,
    ): File {
        val dir = tessdataDir(context)
        val tmp = File(dir, "$lang.traineddata.tmp")
        var connection: HttpURLConnection? = null
        try {
            connection =
                java.net.URL(TESSDATA_BASE_URL + "$lang.traineddata").openConnection() as HttpURLConnection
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
            // Validate before trusting the file: the byte count must match
            // the server's content length (when known) and the file must be
            // a sane size — a short read that ends cleanly is still corrupt.
            if (total > 0 && downloaded != total) {
                throw IllegalStateException(
                    "tessdata download was incomplete ($downloaded of $total bytes), please try again",
                )
            }
            if (tmp.length() < MIN_TRAINEDDATA_BYTES) {
                throw IllegalStateException(
                    "tessdata download was incomplete (${tmp.length()} bytes), please try again",
                )
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            onProgress(100)
            return target
        } finally {
            connection?.disconnect()
            if (tmp.exists() && !target.exists()) tmp.delete()
        }
    }
}
