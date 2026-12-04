package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Home screen: big Scan button, Import from gallery, and the list of recent
 * documents (newest first). Tap a document to review its pages; long-press
 * to rename or delete it.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var recycler: RecyclerView
    private lateinit var emptyView: TextView

    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                try {
                    val out = File(cacheDir, "import_${System.currentTimeMillis()}.jpg")
                    contentResolver.openInputStream(uri)?.use { input ->
                        FileOutputStream(out).use { output -> input.copyTo(output) }
                    }
                    out
                } catch (e: Exception) {
                    null
                }
            }
            if (file == null || !file.exists()) {
                Toast.makeText(this@MainActivity, R.string.error_import_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            cropLauncher.launch(CropActivity.intent(this@MainActivity, file.absolutePath))
        }
    }

    private val cropLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val docId = result.data?.getStringExtra(CropActivity.EXTRA_RESULT_DOC_ID)
            if (docId != null) startActivity(ReviewActivity.intent(this, docId))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        title = getString(R.string.app_name)

        recycler = findViewById(R.id.doc_list)
        emptyView = findViewById(R.id.empty_docs)
        recycler.layoutManager = LinearLayoutManager(this)

        findViewById<MaterialButton>(R.id.btn_scan).setOnClickListener {
            startActivity(ScannerActivity.intent(this))
        }
        findViewById<MaterialButton>(R.id.btn_import).setOnClickListener {
            importLauncher.launch("image/*")
        }
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private data class DocItem(val doc: ScannedDocument, val thumb: Bitmap?)

    private fun reload() {
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                DocumentStore.listDocuments(this@MainActivity).map { doc ->
                    val first = doc.pages.firstOrNull()
                    val thumb = first?.let {
                        Bitmaps.decodeThumbnail(DocumentStore.pageFile(this@MainActivity, doc.id, it.fileName))
                    }
                    DocItem(doc, thumb)
                }
            }
            emptyView.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            recycler.adapter = DocAdapter(items,
                onOpen = { doc -> startActivity(ReviewActivity.intent(this, doc.id)) },
                onLongPress = { doc -> showDocMenu(doc) },
            )
        }
    }

    private fun showDocMenu(doc: ScannedDocument) {
        val options = arrayOf(
            getString(R.string.rename),
            getString(R.string.delete),
        )
        AlertDialog.Builder(this)
            .setTitle(doc.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showRename(doc)
                    1 -> confirmDelete(doc)
                }
            }
            .show()
    }

    private fun showRename(doc: ScannedDocument) {
        val input = EditText(this).apply { setText(doc.name) }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            DocumentStore.renameDocument(this@MainActivity, doc, name)
                        }
                        reload()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmDelete(doc: ScannedDocument) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_doc_title)
            .setMessage(getString(R.string.delete_doc_message, doc.name))
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DocumentStore.deleteDocument(this@MainActivity, doc.id)
                    }
                    reload()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private class DocAdapter(
        private val items: List<DocItem>,
        private val onOpen: (ScannedDocument) -> Unit,
        private val onLongPress: (ScannedDocument) -> Unit,
    ) : RecyclerView.Adapter<DocAdapter.Holder>() {

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val thumb: ImageView = view.findViewById(R.id.doc_thumb)
            val name: TextView = view.findViewById(R.id.doc_name)
            val meta: TextView = view.findViewById(R.id.doc_meta)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_document, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            holder.thumb.setImageBitmap(item.thumb)
            holder.name.text = item.doc.name
            val date = SimpleDateFormat("dd MMM yyyy, HH:mm", Locale.getDefault())
                .format(Date(item.doc.updatedAt))
            holder.meta.text = holder.itemView.context.getString(
                R.string.doc_meta, item.doc.pages.size, date,
            )
            holder.itemView.setOnClickListener { onOpen(item.doc) }
            holder.itemView.setOnLongClickListener {
                onLongPress(item.doc)
                true
            }
        }
    }
}
