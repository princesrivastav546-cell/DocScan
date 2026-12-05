package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Tools tab: hub of every utility. Each card opens a real, working tool —
 * no placeholders.
 */
class ToolsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_tools)
        setSupportActionBar(findViewById(R.id.toolbar))
        title = getString(R.string.tools_title)
        NavHelper.bind(this, findViewById(R.id.bottom_nav), R.id.nav_tools)

        val list = findViewById<LinearLayout>(R.id.tool_list)
        addTool(list, R.string.tools_convert, R.string.tools_convert_desc) {
            startActivity(ConvertActivity.intent(this))
        }
        addTool(list, R.string.tools_resize, R.string.tools_resize_desc) {
            startActivity(ConvertActivity.intent(this, preselectResize = true))
        }
        addTool(list, R.string.tools_pdf_export, R.string.tools_pdf_export_desc) {
            pickDocument { docId -> startActivity(PdfExportActivity.intent(this, docId)) }
        }
        addTool(list, R.string.tools_pdf, R.string.tools_pdf_desc) {
            startActivity(PdfToolsActivity.intent(this))
        }
        addTool(list, R.string.tools_batch, R.string.tools_batch_desc) {
            startActivity(BatchActivity.intent(this))
        }
        addTool(list, R.string.tools_ocr, R.string.tools_ocr_desc) {
            pickDocument { docId -> startActivity(ReviewActivity.intent(this, docId)) }
        }
    }

    private fun addTool(list: LinearLayout, titleRes: Int, descRes: Int, onClick: () -> Unit) {
        val view = LayoutInflater.from(this).inflate(R.layout.item_tool, list, false)
        view.findViewById<TextView>(R.id.tool_title).setText(titleRes)
        view.findViewById<TextView>(R.id.tool_desc).setText(descRes)
        view.setOnClickListener { onClick() }
        list.addView(view)
        val divider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                resources.getDimensionPixelSize(R.dimen.divider_height),
            )
            setBackgroundColor(ContextCompat.getColor(this@ToolsActivity, R.color.divider_color))
        }
        list.addView(divider)
    }

    /** Small document picker used by tools that need a document first. */
    private fun pickDocument(onPick: (String) -> Unit) {
        lifecycleScope.launch {
            val docs = withContext(Dispatchers.IO) {
                DocumentStore.listDocuments(this@ToolsActivity)
            }
            if (docs.isEmpty()) {
                Toast.makeText(this@ToolsActivity, R.string.empty_docs_text, Toast.LENGTH_LONG).show()
                return@launch
            }
            val names = docs.map { "${it.name} (${it.pages.size})" }.toTypedArray()
            AlertDialog.Builder(this@ToolsActivity)
                .setTitle(R.string.pick_document_title)
                .setItems(names) { _, which -> onPick(docs[which].id) }
                .show()
        }
    }

    companion object {
        fun intent(activity: Activity): Intent = Intent(activity, ToolsActivity::class.java)
    }
}
