package com.docscan.app

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tools tab: hub of every utility. Each card opens a real, working tool —
 * no placeholders.
 *
 * Hosted by [MainActivity]; the fragment instance is added once and
 * shown/hidden, never recreated on tab switches.
 */
class ToolsFragment : Fragment() {

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_tools, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val list = view.findViewById<LinearLayout>(R.id.tool_list)
        addTool(list, R.string.tools_convert, R.string.tools_convert_desc) {
            startActivity(ConvertActivity.intent(requireActivity()))
        }
        addTool(list, R.string.tools_resize, R.string.tools_resize_desc) {
            startActivity(ConvertActivity.intent(requireActivity(), preselectResize = true))
        }
        addTool(list, R.string.tools_pdf_export, R.string.tools_pdf_export_desc) {
            pickDocument { docId -> startActivity(PdfExportActivity.intent(requireActivity(), docId)) }
        }
        addTool(list, R.string.tools_pdf, R.string.tools_pdf_desc) {
            startActivity(PdfToolsActivity.intent(requireActivity()))
        }
        addTool(list, R.string.tools_batch, R.string.tools_batch_desc) {
            startActivity(BatchActivity.intent(requireActivity()))
        }
        addTool(list, R.string.tools_ocr, R.string.tools_ocr_desc) {
            pickDocument { docId -> startActivity(ReviewActivity.intent(requireActivity(), docId)) }
        }
        addTool(list, R.string.tool_collage, R.string.tools_collage_desc) {
            startActivity(CollageActivity.intent(requireActivity()))
        }
    }

    private fun addTool(list: LinearLayout, titleRes: Int, descRes: Int, onClick: () -> Unit) {
        val view = LayoutInflater.from(requireContext()).inflate(R.layout.item_tool, list, false)
        view.findViewById<TextView>(R.id.tool_title).setText(titleRes)
        view.findViewById<TextView>(R.id.tool_desc).setText(descRes)
        view.setOnClickListener { onClick() }
        list.addView(view)
        val divider = View(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                resources.getDimensionPixelSize(R.dimen.divider_height),
            )
            setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.divider_color))
        }
        list.addView(divider)
    }

    /** Small document picker used by tools that need a document first. */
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
}
