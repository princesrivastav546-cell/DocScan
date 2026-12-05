package com.docscan.app

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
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
 * Home tab: big Scan button, Import from gallery, and the list of recent
 * documents (newest first). Tap a document to review its pages; long-press
 * to rename or delete it.
 *
 * Hosted by [MainActivity] alongside the other tabs; the fragment instance
 * is added once and shown/hidden, never recreated on tab switches. The list
 * reloads only when [DocumentStore.version] changed since the last load, so
 * switching tabs (or returning from a detail screen with no changes) never
 * re-reads the manifests or re-requests thumbnails.
 */
class HomeFragment : Fragment() {

    private lateinit var recycler: RecyclerView
    private lateinit var emptyState: View
    private lateinit var adapter: DocListAdapter

    /** [DocumentStore.version] the list was last loaded at (-1 = never). */
    private var lastLoadedVersion = -1L
    /** Version a load currently in flight started at (null = no load running). */
    private var loadingVersion: Long? = null
    /** Monotonic load id; only the newest load may submit its results. */
    private var loadGen = 0

    /** One gallery pick: the display name shown to the user + the cached
     *  copy (null when the copy failed, so the failure can be reported by
     *  name instead of failing the whole import silently). */
    private data class CopiedImport(val displayName: String, val file: File?)

    /**
     * Gallery import, multi-select. One image keeps the current flow
     * (CropActivity first, then Review); several images become the pages
     * of ONE new document, opened in Review directly, where each page can
     * still be previewed, rotated, resized, retaken or cropped. A file
     * that fails to copy or decode is skipped and named to the user —
     * never the whole import, and never claimed as imported.
     */
    private val importLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        lifecycleScope.launch {
            val ctx = requireContext()
            // Application context for toasts / IO: this launch uses the
            // fragment scope, which survives a rotation (unlike
            // viewLifecycleOwner), so the activity context may be dead by
            // the time the IO finishes — and every step below re-checks
            // isAdded before touching the fragment or its launchers.
            val appCtx = ctx.applicationContext
            val copied = withContext(Dispatchers.IO) { uris.map { copyUriToCache(appCtx, it) } }
            if (!isAdded) return@launch
            val ok = copied.filter { it.file != null }
            if (ok.isEmpty()) {
                Toast.makeText(appCtx, R.string.error_import_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            if (uris.size == 1) {
                val single = ok[0].file
                if (single == null) {
                    Toast.makeText(appCtx, R.string.error_import_failed, Toast.LENGTH_LONG).show()
                    return@launch
                }
                cropLauncher.launch(CropActivity.intent(requireActivity(), single.absolutePath))
                return@launch
            }
            val failed = copied.filter { it.file == null }.map { it.displayName }.toMutableList()
            val doc = withContext(Dispatchers.IO) {
                var created: ScannedDocument? = null
                for (item in ok) {
                    val file = item.file ?: continue
                    // One page at a time, EXIF rotation honoured, longest
                    // edge capped — the bitmap is recycled after each page
                    // so a 10-photo import never holds 10 full bitmaps.
                    val bmp = Bitmaps.loadForEdit(appCtx, file.absolutePath, 4000)
                    if (bmp == null) {
                        failed.add(item.displayName)
                        continue
                    }
                    try {
                        if (created == null) created = DocumentStore.createDocument(appCtx)
                        DocumentStore.addPage(appCtx, created, bmp)
                    } catch (e: Exception) {
                        failed.add(item.displayName)
                    } finally {
                        bmp.recycle()
                    }
                }
                // Every page failed: do not leave an empty document behind.
                if (created != null && created.pages.isEmpty()) {
                    DocumentStore.deleteDocument(appCtx, created.id)
                    null
                } else {
                    created
                }
            }
            if (doc == null) {
                Toast.makeText(appCtx, R.string.error_import_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            if (!isAdded) return@launch
            if (failed.isNotEmpty()) {
                Toast.makeText(
                    appCtx,
                    getString(
                        R.string.import_multi_partial,
                        doc.pages.size, uris.size, failed.joinToString(", "),
                    ),
                    Toast.LENGTH_LONG,
                ).show()
            } else {
                Toast.makeText(
                    appCtx,
                    getString(R.string.import_multi_done, doc.pages.size),
                    Toast.LENGTH_SHORT,
                ).show()
            }
            startActivity(ReviewActivity.intent(requireActivity(), doc.id))
        }
    }

    /** Copy one gallery Uri into cache, keeping its display name for error
     *  reports. Same pattern as ConvertActivity/BatchActivity. */
    private fun copyUriToCache(ctx: Context, uri: Uri): CopiedImport {
        var displayName = "image"
        var ext = ".jpg"
        return try {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (cursor.moveToFirst() && nameIdx >= 0) {
                    val name = cursor.getString(nameIdx) ?: ""
                    if (name.isNotEmpty()) displayName = name
                    if (name.contains(".")) ext = "." + name.substringAfterLast(".").take(5)
                }
            }
            val out = File(ctx.cacheDir, "import_${System.currentTimeMillis()}_${(0..9999).random()}$ext")
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(out).use { output -> input.copyTo(output) }
            }
            if (out.exists() && out.length() > 0) CopiedImport(displayName, out)
            else CopiedImport(displayName, null)
        } catch (e: Exception) {
            CopiedImport(displayName, null)
        }
    }

    private val cropLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val docId = result.data?.getStringExtra(CropActivity.EXTRA_RESULT_DOC_ID)
            if (docId != null) startActivity(ReviewActivity.intent(requireActivity(), docId))
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_home, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        recycler = view.findViewById(R.id.doc_list)
        emptyState = view.findViewById(R.id.empty_state)
        recycler.layoutManager = LinearLayoutManager(requireContext())
        adapter = DocListAdapter(false,
            onOpen = { doc -> startActivity(ReviewActivity.intent(requireActivity(), doc.id)) },
            onLongPress = { doc -> showDocMenu(doc) },
        )
        recycler.adapter = adapter

        // Per-row overflow menu (R.id.doc_overflow): the button lives in
        // the shared row layouts but is GONE unless wired here, so the
        // Documents tab is unaffected. Wiring happens on attach because
        // the adapter (shared, owned elsewhere) binds rows, not this
        // fragment; the position is resolved at click time, so recycling
        // can never open the menu for the wrong document.
        recycler.addOnChildAttachStateChangeListener(
            object : RecyclerView.OnChildAttachStateChangeListener {
                override fun onChildViewAttachedToWindow(view: View) {
                    val overflow = view.findViewById<View>(R.id.doc_overflow) ?: return
                    overflow.visibility = View.VISIBLE
                    overflow.setOnClickListener {
                        val pos = recycler.getChildAdapterPosition(view)
                        if (pos != RecyclerView.NO_POSITION) {
                            showDocMenu(adapter.currentList[pos].doc)
                        }
                    }
                }

                override fun onChildViewDetachedFromWindow(view: View) = Unit
            },
        )

        view.findViewById<MaterialButton>(R.id.btn_scan).setOnClickListener {
            startActivity(ScannerActivity.intent(requireActivity()))
        }
        view.findViewById<MaterialButton>(R.id.btn_import).setOnClickListener {
            importLauncher.launch(arrayOf("image/*"))
        }
        // Header settings shortcut: the toolbar stays hidden on Home, so
        // this gear is the only way to reach Settings from this tab.
        view.findViewById<ImageButton>(R.id.btn_home_settings).setOnClickListener {
            (requireActivity() as MainActivity).openSettingsTab()
        }
        // Quick tools are MaterialCardViews now (redesign 2026-12-05),
        // not MaterialButtons — same ids, same destinations.
        view.findViewById<View>(R.id.btn_convert).setOnClickListener {
            startActivity(ConvertActivity.intent(requireActivity()))
        }
        view.findViewById<View>(R.id.btn_pdf_tools).setOnClickListener {
            startActivity(PdfToolsActivity.intent(requireActivity()))
        }
        view.findViewById<View>(R.id.btn_collage).setOnClickListener {
            startActivity(CollageActivity.intent(requireActivity()))
        }
        // OCR is not a standalone screen: pick a document and open it in
        // Review, exactly like the Tools dashboard's OCR card — the user
        // then taps Review's OCR button to extract the text.
        view.findViewById<View>(R.id.btn_ocr).setOnClickListener {
            pickDocument { docId ->
                startActivity(ReviewActivity.intent(requireActivity(), docId))
            }
        }
    }

    override fun onResume() {
        super.onResume()
        reloadIfDirty()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) reloadIfDirty()
    }

    /** Reload only when the store changed since the last load. */
    private fun reloadIfDirty() {
        if (!::adapter.isInitialized) return
        if (DocumentStore.version == lastLoadedVersion) return
        // A load for exactly this version is already running: its results
        // are fresh, so don't start a second one.
        if (loadingVersion == DocumentStore.version) return
        reload()
    }

    private fun reload() {
        val gen = ++loadGen
        val loadVersion = DocumentStore.version
        loadingVersion = loadVersion
        val ctx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val items = withContext(Dispatchers.IO) {
                    DocumentStore.listDocuments(ctx).map { doc ->
                        val first = doc.pages.firstOrNull()
                        val thumbFile = first?.let {
                            DocumentStore.pageFile(ctx, doc.id, it.fileName)
                        }
                        DocItem(doc, thumbFile)
                    }
                }
                // Only the newest load submits: an older one finishing
                // after a newer one must not overwrite fresher data.
                if (!isAdded || gen != loadGen) return@launch
                // Stamp the version this load actually read, not the
                // current one: a mutation during the read leaves the
                // version behind, so the next check reloads again.
                lastLoadedVersion = loadVersion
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
            } finally {
                if (gen == loadGen) loadingVersion = null
            }
        }
    }

    /** Small document picker for tools that need a document first
     *  (OCR). Same pattern as ToolsFragment's picker: list the
     *  documents by name + page count, open the picked one. */
    private fun pickDocument(onPick: (String) -> Unit) {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val docs = withContext(Dispatchers.IO) {
                DocumentStore.listDocuments(ctx.applicationContext)
            }
            if (!isAdded) return@launch
            if (docs.isEmpty()) {
                Toast.makeText(ctx, R.string.empty_docs_text, Toast.LENGTH_LONG).show()
                return@launch
            }
            val names = docs.map { "${it.name} (${it.pages.size})" }.toTypedArray()
            AlertDialog.Builder(ctx)
                .setTitle(R.string.pick_document_title)
                .setItems(names) { _, which -> onPick(docs[which].id) }
                .show()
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
        AlertDialog.Builder(requireContext())
            .setTitle(doc.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showRename(doc)
                    1 -> startActivity(PdfExportActivity.intent(requireActivity(), doc.id))
                    2 -> shareAsPdf(doc)
                    3 -> toggleFavorite(doc)
                    4 -> showMoveToFolder(doc)
                    5 -> confirmTrash(doc)
                }
            }
            .show()
    }

    private fun toggleFavorite(doc: ScannedDocument) {
        val ctx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                DocumentStore.setFavorite(ctx, doc, !doc.favorite)
            }
            reload()
        }
    }

    private fun showMoveToFolder(doc: ScannedDocument) {
        val ctx = requireContext()
        viewLifecycleOwner.lifecycleScope.launch {
            val folders = withContext(Dispatchers.IO) {
                DocumentStore.listFolders(ctx.applicationContext)
            }
            if (!isAdded) return@launch
            val items = (folders + getString(R.string.new_folder)).toTypedArray()
            AlertDialog.Builder(ctx)
                .setTitle(R.string.move_to_folder)
                .setItems(items) { _, which ->
                    if (which < folders.size) {
                        moveToFolder(doc, folders[which])
                    } else {
                        // Labelled for TalkBack (A-06): the dialog title
                        // alone does not label the field.
                        val input = EditText(ctx).apply {
                            hint = getString(R.string.new_folder)
                        }
                        AlertDialog.Builder(ctx)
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
        val ctx = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                DocumentStore.moveToFolder(ctx, doc, folder)
            }
            reload()
        }
    }

    private fun shareAsPdf(doc: ScannedDocument) {
        val ctx = requireContext()
        val progress = ProgressDialog.show(
            ctx, getString(R.string.share), getString(R.string.pdf_creating),
        )
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    val appCtx = ctx.applicationContext
                    val out = DocumentStore.uniqueExportFile(appCtx, doc.name, "pdf")
                    val pages = doc.pages.map { DocumentStore.pageFile(appCtx, doc.id, it.fileName) }
                    PdfTools.imagesToPdf(
                        appCtx, pages, out,
                        PdfOptions(
                            pageSize = Settings.pdfPageSize(appCtx),
                            landscape = Settings.pdfLandscape(appCtx),
                            marginPt = Settings.pdfMarginPt(appCtx),
                            jpegQuality = Settings.jpegQuality(appCtx),
                        ),
                    )
                    out
                }
                progress.dismiss()
                ShareHelper.shareFile(ctx, file, "application/pdf", doc.name)
            } catch (e: Exception) {
                progress.dismiss()
                Toast.makeText(
                    ctx,
                    getString(R.string.error_pdf_failed, e.message ?: ""),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun showRename(doc: ScannedDocument) {
        val ctx = requireContext()
        val input = EditText(ctx).apply {
            setText(doc.name)
            // Labelled for TalkBack (A-06).
            hint = getString(R.string.rename)
        }
        AlertDialog.Builder(ctx)
            .setTitle(R.string.rename)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    val appCtx = ctx.applicationContext
                    viewLifecycleOwner.lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            DocumentStore.renameDocument(appCtx, doc, name)
                        }
                        reload()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmTrash(doc: ScannedDocument) {
        val ctx = requireContext()
        AlertDialog.Builder(ctx)
            .setTitle(R.string.delete_doc_title)
            .setMessage(getString(R.string.delete_doc_message, doc.name))
            .setPositiveButton(R.string.delete) { _, _ ->
                val appCtx = ctx.applicationContext
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        DocumentStore.trashDocument(appCtx, doc)
                    }
                    Toast.makeText(ctx, R.string.moved_to_trash, Toast.LENGTH_SHORT).show()
                    reload()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}
