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
)

/**
 * File-based document store (Phase 1). No database yet — each document is a
 * folder with a small manifest.json and page_001.jpg, page_002.jpg, …
 * All functions do blocking I/O: call them from Dispatchers.IO.
 */
object DocumentStore {

    private const val ROOT = "scans"
    private const val MANIFEST = "manifest.json"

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
            .put("pages", pages)
        File(dir, MANIFEST).writeText(json.toString())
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

    /** Newest first. */
    fun listDocuments(context: Context): List<ScannedDocument> {
        val root = rootDir(context)
        val docs = mutableListOf<ScannedDocument>()
        root.listFiles()?.forEach { dir ->
            if (dir.isDirectory) readManifest(dir)?.let { docs.add(it) }
        }
        return docs.sortedByDescending { it.updatedAt }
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
        FileOutputStream(File(docDir(context, doc.id), fileName)).use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 92, out)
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

    fun deleteDocument(context: Context, docId: String) {
        docDir(context, docId).deleteRecursively()
    }
}
