package com.docscan.app

import android.content.Context
import com.akylas.documentscanner.NativeScanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Provisions Tesseract language data for [NativeScanner.ocr].
 *
 * The .traineddata files ship INSIDE the APK, under
 * app/src/main/assets/tessdata/ (eng.traineddata + hin.traineddata, the
 * "fast" models from tesseract-ocr/tessdata_fast), and are copied into
 * <files>/tesseract/ — the folder the native side expects as `dataPath` —
 * on first OCR use. OCR therefore works fully offline: no download, no
 * network access, and no INTERNET permission is needed at all.
 *
 * Previously the files were downloaded from GitHub on first OCR use.
 * That download was the root cause of the "internet permission not
 * guaranteed" OCR failure: the app declares no INTERNET permission in
 * the manifest, so the download could never succeed, and offline the
 * request failed outright — the network exception surfaced to the user
 * as the OCR error. Nothing here touches the network any more.
 */
object TessDataManager {

    /** Languages the app can OCR, as Tesseract language codes. */
    val SUPPORTED_LANGUAGES = listOf("eng", "hin", "eng+hin")

    /** Folder inside the APK assets holding the bundled traineddata. */
    private const val ASSET_DIR = "tessdata"

    /** A real traineddata file is megabytes; anything smaller is truncated. */
    private const val MIN_TRAINEDDATA_BYTES = 100_000L

    /** Serialises concurrent copies so two callers never race on one .tmp file. */
    private val copyMutex = Mutex()

    fun tessdataDir(context: Context): File = NativeScanner.tessdataDir(context)

    fun traineddataFile(context: Context, lang: String = "eng"): File =
        File(tessdataDir(context), "$lang.traineddata")

    fun isReady(context: Context, lang: String = "eng"): Boolean {
        val file = traineddataFile(context, lang)
        return file.exists() && file.length() >= MIN_TRAINEDDATA_BYTES
    }

    /**
     * Copy eng.traineddata from the APK assets if missing. [onProgress]
     * gets -1 while the local copy runs (there is no download any more,
     * so no percentage is reported). Returns the traineddata file.
     * Throws when the bundled language data is missing or corrupt —
     * callers show the error, never fake it.
     */
    suspend fun ensureEnglish(
        context: Context,
        onProgress: (Int) -> Unit = {},
    ): File = ensureLanguage(context, "eng", onProgress)

    /**
     * Copy [lang]'s traineddata from the APK assets if missing or corrupt.
     * [lang] is a single Tesseract code ("eng" or "hin"). Returns the
     * traineddata file.
     */
    suspend fun ensureLanguage(
        context: Context,
        lang: String,
        onProgress: (Int) -> Unit = {},
    ): File = copyMutex.withLock {
        withContext(Dispatchers.IO) {
            val target = traineddataFile(context, lang)
            // A too-small file is a truncated copy from an earlier run:
            // drop it and copy a fresh one instead of trusting it.
            if (target.exists() && target.length() < MIN_TRAINEDDATA_BYTES) target.delete()
            if (target.exists()) return@withContext target
            copyFromAssets(context, lang, target, onProgress)
        }
    }

    /**
     * Ensure every language in [langs] is available locally (used for
     * combined codes such as "eng+hin"). Returns the tessdata folder
     * (the native dataPath).
     */
    suspend fun ensureLanguages(
        context: Context,
        langs: List<String>,
        onProgress: (Int) -> Unit = {},
    ): File {
        langs.forEach { ensureLanguage(context, it, onProgress) }
        return tessdataDir(context)
    }

    /**
     * Copy one bundled traineddata file from the APK assets into the
     * tessdata folder. Written to a temp name and renamed, so a failed
     * or truncated copy never leaves a corrupt traineddata behind — and
     * a corrupt file is re-copied on the next attempt.
     */
    private fun copyFromAssets(
        context: Context,
        lang: String,
        target: File,
        onProgress: (Int) -> Unit,
    ): File {
        val dir = tessdataDir(context)
        if (!dir.exists()) dir.mkdirs()
        val tmp = File(dir, "$lang.traineddata.tmp")
        // No download happens: -1 means "preparing local data", which
        // the caller shows as indeterminate progress.
        onProgress(-1)
        try {
            context.assets.open("$ASSET_DIR/$lang.traineddata").use { input ->
                FileOutputStream(tmp).use { out -> input.copyTo(out) }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw IllegalStateException(
                context.getString(R.string.ocr_language_data_missing, lang),
                e,
            )
        }
        // Validate before trusting the file: it must be a sane size — a
        // short copy that ends cleanly is still corrupt.
        if (tmp.length() < MIN_TRAINEDDATA_BYTES) {
            tmp.delete()
            throw IllegalStateException(
                context.getString(R.string.ocr_language_data_missing, lang),
            )
        }
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
        return target
    }
}
