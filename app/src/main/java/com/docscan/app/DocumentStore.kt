package com.docscan.app

import android.content.Context
import android.graphics.Bitmap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/** One page of a scanned document (a JPEG file inside the document folder). */
data class Page(val fileName: String, val createdAt: Long)

/** A multi-page scanned document stored under filesDir/scans/<id>/. */
data class ScannedDocument(
    val id: String,
    var name: String,
    val createdAt: Long,
    var updatedAt: Long,
    val pages: MutableList<Page>,
    var folder: String = "",
    var favorite: Boolean = false,
    var trashed: Boolean = false,
    var trashedAt: Long = 0L,
)

/**
 * File-based document store (Phase 1). No database yet — each document is a
 * folder with a small manifest.json and page_001.jpg, page_002.jpg, …
 * All functions do blocking I/O: call them from Dispatchers.IO.
 */
object DocumentStore {

    private const val ROOT = "scans"
    private const val MANIFEST = "manifest.json"

    /**
     * Monotonic mutation counter, bumped on every write (create, page add /
     * replace / delete / move, rename, favourite, folder, trash, restore,
     * permanent delete). List screens compare it with the version they last
     * loaded and skip re-reading the manifests when nothing changed, so a
     * tab switch never re-reads documents or re-requests thumbnails for
     * unchanged data.
     */
    @Volatile
    var version = 0L
        private set

    private fun bumpVersion() {
        version++
    }

    fun rootDir(context: Context): File = File(context.filesDir, ROOT).also { it.mkdirs() }

    fun docDir(context: Context, docId: String): File = File(rootDir(context), docId)

    fun pageFile(context: Context, docId: String, fileName: String): File =
        File(docDir(context, docId), fileName)

    private fun readManifest(dir: File): ScannedDocument? {
        val file = File(dir, MANIFEST)
        if (!file.exists()) return null
        return try {
            val json = JSONObject(file.readText())
            val pages = mutableListOf<Page>()
            val arr = json.optJSONArray("pages") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                pages.add(Page(p.optString("file"), p.optLong("createdAt")))
            }
            ScannedDocument(
                id = json.optString("id", dir.name),
                name = json.optString("name", dir.name),
                createdAt = json.optLong("createdAt", dir.lastModified()),
                updatedAt = json.optLong("updatedAt", dir.lastModified()),
                pages = pages,
                folder = json.optString("folder", ""),
                favorite = json.optBoolean("favorite", false),
                trashed = json.optBoolean("trashed", false),
                trashedAt = json.optLong("trashedAt", 0L),
            )
        } catch (e: Exception) {
            null
        }
    }

    private fun writeManifest(context: Context, doc: ScannedDocument) {
        val dir = docDir(context, doc.id)
        dir.mkdirs()
        val pages = JSONArray()
        doc.pages.forEach { pages.put(JSONObject().put("file", it.fileName).put("createdAt", it.createdAt)) }
        val json = JSONObject()
            .put("id", doc.id)
            .put("name", doc.name)
            .put("createdAt", doc.createdAt)
            .put("updatedAt", doc.updatedAt)
            .put("folder", doc.folder)
            .put("favorite", doc.favorite)
            .put("trashed", doc.trashed)
            .put("trashedAt", doc.trashedAt)
            .put("pages", pages)
        // Atomic write: write the full manifest to a temp file first, then
        // rename it over the live one, so a crash mid-write can never leave
        // a torn manifest behind (a torn manifest hides the document).
        val tmp = File(dir, "$MANIFEST.tmp")
        tmp.writeText(json.toString())
        if (!tmp.renameTo(File(dir, MANIFEST))) {
            tmp.copyTo(File(dir, MANIFEST), overwrite = true)
            tmp.delete()
        }
        bumpVersion()
    }

    fun defaultName(): String =
        "Scan " + SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())

    fun createDocument(context: Context, name: String = defaultName()): ScannedDocument {
        val now = System.currentTimeMillis()
        val doc = ScannedDocument(UUID.randomUUID().toString(), name, now, now, mutableListOf())
        writeManifest(context, doc)
        return doc
    }

    fun loadDocument(context: Context, docId: String): ScannedDocument? {
        val dir = docDir(context, docId)
        if (!dir.isDirectory) return null
        return readManifest(dir)
    }

    /** Newest first. Trashed documents are excluded unless [includeTrashed]. */
    fun listDocuments(context: Context, includeTrashed: Boolean = false): List<ScannedDocument> {
        val root = rootDir(context)
        val docs = mutableListOf<ScannedDocument>()
        root.listFiles()?.forEach { dir ->
            if (dir.isDirectory) readManifest(dir)?.let { docs.add(it) }
        }
        return docs.filter { includeTrashed || !it.trashed }.sortedByDescending { it.updatedAt }
    }

    /** All trashed documents, newest trashed first. */
    fun listTrashed(context: Context): List<ScannedDocument> =
        listDocuments(context, includeTrashed = true)
            .filter { it.trashed }.sortedByDescending { it.trashedAt }

    /** All favourite documents, newest first. */
    fun listFavorites(context: Context): List<ScannedDocument> =
        listDocuments(context).filter { it.favorite }

    /** Case-insensitive name search over non-trashed documents. */
    fun searchDocuments(context: Context, query: String): List<ScannedDocument> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return listDocuments(context)
        return listDocuments(context).filter { it.name.lowercase().contains(q) }
    }

    /** Distinct non-empty folder names, sorted. */
    fun listFolders(context: Context): List<String> =
        listDocuments(context, includeTrashed = true)
            .map { it.folder.trim() }.filter { it.isNotEmpty() }.distinct().sorted()

    /** Total on-disk size of a document (pages + manifest). */
    fun docSizeBytes(context: Context, doc: ScannedDocument): Long {
        val dir = docDir(context, doc.id)
        var total = 0L
        dir.listFiles()?.forEach { total += it.length() }
        return total
    }

    private fun nextPageFileName(doc: ScannedDocument): String {
        var max = 0
        doc.pages.forEach { p ->
            val n = p.fileName.removePrefix("page_").removeSuffix(".jpg").toIntOrNull()
            if (n != null && n > max) max = n
        }
        return "page_%03d.jpg".format(max + 1)
    }

    /** Save [bitmap] as a new page (JPEG, quality 92) and return its file name. */
    fun addPage(context: Context, doc: ScannedDocument, bitmap: Bitmap): String {
        val fileName = nextPageFileName(doc)
        FileOutputStream(File(docDir(context, doc.id), fileName)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
        doc.pages.add(Page(fileName, System.currentTimeMillis()))
        doc.updatedAt = System.currentTimeMillis()
        writeManifest(context, doc)
        return fileName
    }

    /** Overwrite the page at [index] with [bitmap]. */
    fun replacePage(context: Context, doc: ScannedDocument, index: Int, bitmap: Bitmap) {
        require(index in doc.pages.indices)
        val fileName = doc.pages[index].fileName
        val dir = docDir(context, doc.id)
        // Atomic replace: write to a temp file first, then rename over the
        // original, so a failed write never destroys the existing page.
        val tmp = File(dir, "$fileName.tmp")
        FileOutputStream(tmp).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
        }
        if (!tmp.renameTo(File(dir, fileName))) {
            tmp.copyTo(File(dir, fileName), overwrite = true)
            tmp.delete()
        }
        doc.pages[index] = Page(fileName, System.currentTimeMillis())
        doc.updatedAt = System.currentTimeMillis()
        writeManifest(context, doc)
    }

    fun deletePage(context: Context, doc: ScannedDocument, index: Int) {
        require(index in doc.pages.indices)
        File(docDir(context, doc.id), doc.pages[index].fileName).delete()
        doc.pages.removeAt(index)
        doc.updatedAt = System.currentTimeMillis()
        writeManifest(context, doc)
    }

    fun movePage(context: Context, doc: ScannedDocument, from: Int, to: Int) {
        require(from in doc.pages.indices && to in doc.pages.indices)
        val page = doc.pages.removeAt(from)
        doc.pages.add(to, page)
        doc.updatedAt = System.currentTimeMillis()
        writeManifest(context, doc)
    }

    fun renameDocument(context: Context, doc: ScannedDocument, newName: String) {
        doc.name = newName.trim().ifEmpty { doc.name }
        doc.updatedAt = System.currentTimeMillis()
        writeManifest(context, doc)
    }

    fun setFavorite(context: Context, doc: ScannedDocument, favorite: Boolean) {
        doc.favorite = favorite
        doc.updatedAt = System.currentTimeMillis()
        writeManifest(context, doc)
    }

    fun moveToFolder(context: Context, doc: ScannedDocument, folder: String) {
        doc.folder = folder.trim()
        doc.updatedAt = System.currentTimeMillis()
        writeManifest(context, doc)
    }

    /** Move to trash (recoverable). */
    fun trashDocument(context: Context, doc: ScannedDocument) {
        doc.trashed = true
        doc.trashedAt = System.currentTimeMillis()
        doc.updatedAt = System.currentTimeMillis()
        writeManifest(context, doc)
    }

    /** Restore a trashed document. */
    fun restoreDocument(context: Context, doc: ScannedDocument) {
        doc.trashed = false
        doc.trashedAt = 0L
        doc.updatedAt = System.currentTimeMillis()
        writeManifest(context, doc)
    }

    /** Permanently delete a document and all its pages. Cannot be undone. */
    fun deleteDocument(context: Context, docId: String) {
        docDir(context, docId).deleteRecursively()
        bumpVersion()
    }

    /** Total on-disk size of all trashed documents (shown in Settings). */
    fun trashSizeBytes(context: Context): Long =
        listTrashed(context).sumOf { docSizeBytes(context, it) }

    /** Permanently delete every trashed document. Returns how many were deleted. */
    fun deleteAllTrashed(context: Context): Int {
        val trashed = listTrashed(context)
        trashed.forEach { deleteDocument(context, it.id) }
        return trashed.size
    }

    /** Directory for exported files (PDFs, converted images). */
    fun exportsDir(context: Context): File = File(context.filesDir, "exports").also { it.mkdirs() }

    /** A unique output file inside [exportsDir], e.g. "Scan 2026-12-05.pdf". */
    fun uniqueExportFile(context: Context, baseName: String, extension: String): File {
        val safe = baseName.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().ifEmpty { "DocScan" }
        var file = File(exportsDir(context), "$safe.$extension")
        var n = 2
        while (file.exists()) {
            file = File(exportsDir(context), "$safe ($n).$extension")
            n++
        }
        return file
    }
}
