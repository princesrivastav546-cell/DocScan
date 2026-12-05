package com.docscan.app

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import java.io.File

/**
 * Sharing and saving exported files. Everything goes through FileProvider
 * (no file:// URIs) or MediaStore Downloads on Android 10+.
 */
object ShareHelper {

    private fun uriFor(context: Context, file: File): Uri =
        FileProvider.getUriForFile(
            context,
            context.packageName + ".fileprovider",
            file,
        )

    /** Share one file (PDF, image, …) with the system share sheet. */
    fun shareFile(context: Context, file: File, mime: String, title: String = file.name) {
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uriFor(context, file))
                putExtra(Intent.EXTRA_SUBJECT, title)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, title))
        } catch (e: Exception) {
            Toast.makeText(context, R.string.share_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /** Share several files of the same type. */
    fun shareFiles(context: Context, files: List<File>, mime: String, title: String) {
        if (files.isEmpty()) return
        try {
            val uris = ArrayList(files.map { uriFor(context, it) })
            val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mime
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, title))
        } catch (e: Exception) {
            Toast.makeText(context, R.string.share_failed, Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Copy [srcFile] into the public Downloads/DocScan folder (Android 10+).
     * Returns the content Uri, or null on failure. On Android 9 and below
     * this is unsupported — callers should offer the share sheet instead.
     */
    @RequiresApi(Build.VERSION_CODES.Q)
    fun saveToDownloads(context: Context, srcFile: File, displayName: String, mime: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, displayName)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/DocScan",
            )
        }
        val uri = try {
            context.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values,
            )
        } catch (e: Exception) {
            null
        } ?: return null
        return try {
            val out = context.contentResolver.openOutputStream(uri)
                ?: run {
                    // No stream: delete the row we just inserted instead of
                    // leaving an empty file in Downloads.
                    runCatching { context.contentResolver.delete(uri, null, null) }
                    return null
                }
            out.use { srcFile.inputStream().use { it.copyTo(out) } }
            uri
        } catch (e: Exception) {
            // Copy failed midway: delete the half-written Downloads entry.
            runCatching { context.contentResolver.delete(uri, null, null) }
            null
        }
    }

    /** Open [file] in another app (PDF viewer, gallery, …). False if none. */
    fun openFile(context: Context, file: File, mime: String): Boolean {
        return try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uriFor(context, file), mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            Toast.makeText(context, R.string.error_no_app, Toast.LENGTH_SHORT).show()
            false
        }
    }
}
