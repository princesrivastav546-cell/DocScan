package com.docscan.app

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.widget.EditText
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

/**
 * Home screen: big Scan button, Import from gallery, and the list of recent
 * documents (newest first). Tap a document to review its pages; long-press
 * to rename or delete it.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var recycler: RecyclerView
    private lateinit var emptyState: View
    private lateinit var adapter: DocListAdapter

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
        setSupportActionBar(findViewById(R.id.toolbar))
        title = getString(R.string.app_name)

        recycler = findViewById(R.id.doc_list)
        emptyState = findViewById(R.id.empty_state)
        recycler.layoutManager = LinearLayoutManager(this)
        adapter = DocListAdapter(false,
            onOpen = { doc -> startActivity(ReviewActivity.intent(this@MainActivity, doc.id)) },
            onLongPress = { doc -> showDocMenu(doc) },
        )
        recycler.adapter = adapter

        findViewById<MaterialButton>(R.id.btn_scan).setOnClickListener {
            startActivity(ScannerActivity.intent(this))
        }
        findViewById<MaterialButton>(R.id.btn_import).setOnClickListener {
            importLauncher.launch("image/*")
        }
        findViewById<MaterialButton>(R.id.btn_convert).setOnClickListener {
            startActivity(ConvertActivity.intent(this))
        }
        findViewById<MaterialButton>(R.id.btn_pdf_tools).setOnClickListener {
            startActivity(PdfToolsActivity.intent(this))
        }
        NavHelper.bind(this, findViewById(R.id.bottom_nav), R.id.nav_home)
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                DocumentStore.listDocuments(this@MainActivity).map { doc ->
                    val first = doc.pages.firstOrNull()
                    val thumbFile = first?.let {
                        DocumentStore.pageFile(this@MainActivity, doc.id, it.fileName)
                    }
                    DocItem(doc, thumbFile)
                }
            }
            adapter.submitList(items)
            if (items.isEmpty()) {
                EmptyState.show(
                    emptyState,
                    getString(R.string.empty_docs_title),
                    getString(R.string.empty_docs_message),
                )
            } else {
                EmptyState.hide(emptyState)
            }
        }
    }

    private fun showDocMenu(doc: ScannedDocument) {
        val options = arrayOf(
            getString(R.string.rename),
            getString(R.string.export_pdf),
            getString(R.string.share),
            if (doc.favorite) getString(R.string.unfavorite) else getString(R.string.favorite),
            getString(R.string.move_to_folder),
            getString(R.string.delete),
        )
        AlertDialog.Builder(this)
            .setTitle(doc.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showRename(doc)
                    1 -> startActivity(PdfExportActivity.intent(this, doc.id))
                    2 -> shareAsPdf(doc)
                    3 -> toggleFavorite(doc)
                    4 -> showMoveToFolder(doc)
                    5 -> confirmTrash(doc)
                }
            }
            .show()
    }

    private fun toggleFavorite(doc: ScannedDocument) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                DocumentStore.setFavorite(this@MainActivity, doc, !doc.favorite)
            }
            reload()
        }
    }

    private fun showMoveToFolder(doc: ScannedDocument) {
        lifecycleScope.launch {
            val folders = withContext(Dispatchers.IO) {
                DocumentStore.listFolders(this@MainActivity)
            }
            val items = (folders + getString(R.string.new_folder)).toTypedArray()
            AlertDialog.Builder(this@MainActivity)
                .setTitle(R.string.move_to_folder)
                .setItems(items) { _, which ->
                    if (which < folders.size) {
                        moveToFolder(doc, folders[which])
                    } else {
                        val input = EditText(this@MainActivity)
                        AlertDialog.Builder(this@MainActivity)
                            .setTitle(R.string.new_folder)
                            .setView(input)
                            .setPositiveButton(R.string.save) { _, _ ->
                                val name = input.text.toString().trim()
                                if (name.isNotEmpty()) moveToFolder(doc, name)
                            }
                            .setNegativeButton(R.string.cancel, null)
                            .show()
                    }
                }
                .show()
        }
    }

    private fun moveToFolder(doc: ScannedDocument, folder: String) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                DocumentStore.moveToFolder(this@MainActivity, doc, folder)
            }
            reload()
        }
    }

    private fun shareAsPdf(doc: ScannedDocument) {
        val progress = ProgressDialog.show(
            this, getString(R.string.share), getString(R.string.pdf_creating),
        )
        lifecycleScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val out = DocumentStore.uniqueExportFile(this@MainActivity, doc.name, "pdf")
                    val pages = doc.pages.map { DocumentStore.pageFile(this@MainActivity, doc.id, it.fileName) }
                    PdfTools.imagesToPdf(
                        this@MainActivity, pages, out,
                        PdfOptions(
                            pageSize = Settings.pdfPageSize(this@MainActivity),
                            landscape = Settings.pdfLandscape(this@MainActivity),
                            marginPt = Settings.pdfMarginPt(this@MainActivity),
                            jpegQuality = Settings.jpegQuality(this@MainActivity),
                        ),
                    )
                    out
                }
                progress.dismiss()
                ShareHelper.shareFile(this@MainActivity, file, "application/pdf", doc.name)
            } catch (e: Exception) {
                progress.dismiss()
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.error_pdf_failed, e.message ?: ""),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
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

    private fun confirmTrash(doc: ScannedDocument) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_doc_title)
            .setMessage(getString(R.string.delete_doc_message, doc.name))
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DocumentStore.trashDocument(this@MainActivity, doc)
                    }
                    Toast.makeText(this@MainActivity, R.string.moved_to_trash, Toast.LENGTH_SHORT).show()
                    reload()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
