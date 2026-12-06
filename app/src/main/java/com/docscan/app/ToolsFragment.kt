package com.docscan.app

import android.content.res.ColorStateList
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputEditText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * Tools tab: dashboard of every utility, grouped in categories and
 * searchable. Each card opens a real, working tool — no placeholders.
 *
 * Presentation only: every launch path is identical to the old plain list
 * (same activities, same intents, same document picker). The PDF sub-tools
 * (merge, split, rotate, compress, reorder, watermark) all open
 * PdfToolsActivity, the one screen that contains them — each card passes
 * its tool key via PdfToolsActivity.intent(activity, tool), so the
 * activity shows only that tool's section.
 *
 * Hosted by [MainActivity]; the fragment instance is added once and
 * shown/hidden, never recreated on tab switches.
 */
class ToolsFragment : Fragment() {

    private var adapter: ToolAdapter? = null
    private var grid: RecyclerView? = null
    private var emptyStateView: TextView? = null
    /** Built once: ToolDef onClick lambdas evaluate requireActivity() at
     *  click time, so storing the sections is safe. */
    private var sections: List<ToolSection> = emptyList()
    private var currentQuery: String = ""

    /** Recompute the rows for [currentQuery] and submit them, updating
     *  the empty state. Used by the search watcher and after a favourite
     *  toggle (the Favorites section appears/disappears with it). */
    private fun refreshRows() {
        val toolAdapter = adapter ?: return
        val rows = rowsFor(sections, currentQuery)
        toolAdapter.submitRows(rows)
        val noMatch = rows.isEmpty()
        grid?.visibility = if (noMatch) View.GONE else View.VISIBLE
        emptyStateView?.let { emptyState ->
            emptyState.visibility = if (noMatch) View.VISIBLE else View.GONE
            if (noMatch) {
                emptyState.text = getString(R.string.tools_no_results, currentQuery.trim())
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_tools, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        sections = buildSections()
        val toolGrid = view.findViewById<RecyclerView>(R.id.tool_grid)
        val emptyState = view.findViewById<TextView>(R.id.empty_state)
        val toolAdapter = ToolAdapter { key ->
            Settings.toggleFavoriteTool(requireContext(), key)
            refreshRows()
        }
        adapter = toolAdapter
        grid = toolGrid
        emptyStateView = emptyState

        val layoutManager = GridLayoutManager(requireContext(), SPAN_COUNT)
        layoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int =
                if (toolAdapter.getItemViewType(position) == ToolAdapter.TYPE_HEADER) {
                    SPAN_COUNT
                } else {
                    1
                }
        }
        toolGrid.layoutManager = layoutManager
        toolGrid.adapter = toolAdapter
        toolAdapter.submitRows(rowsFor(sections, query = ""))

        view.findViewById<TextInputEditText>(R.id.search_input)
            .addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(
                    s: CharSequence?,
                    start: Int,
                    count: Int,
                    after: Int,
                ) {
                }

                override fun onTextChanged(
                    s: CharSequence?,
                    start: Int,
                    before: Int,
                    count: Int,
                ) {
                }

                override fun afterTextChanged(s: Editable?) {
                    currentQuery = s?.toString().orEmpty()
                    refreshRows()
                }
            })
    }

    override fun onDestroyView() {
        grid?.adapter = null
        grid = null
        adapter = null
        emptyStateView = null
        super.onDestroyView()
    }

    /** The full tool inventory, grouped exactly as the dashboard shows it. */
    private fun buildSections(): List<ToolSection> = listOf(
        ToolSection(
            R.string.tools_section_image,
            listOf(
                ToolDef(
                    "convert",
                    R.string.tools_convert,
                    R.string.tools_convert_desc,
                    R.drawable.ic_tool_convert,
                ) {
                    startActivity(ConvertActivity.intent(requireActivity()))
                },
                ToolDef(
                    "resize",
                    R.string.tools_resize,
                    R.string.tools_resize_desc,
                    R.drawable.ic_tool_resize,
                ) {
                    startActivity(ConvertActivity.intent(requireActivity(), preselectResize = true))
                },
                ToolDef(
                    "compress_image",
                    R.string.tools_compress_image,
                    R.string.tools_compress_image_desc,
                    R.drawable.ic_tool_compress,
                ) {
                    startActivity(
                        ConvertActivity.intent(
                            requireActivity(),
                            preselectMode = ConvertActivity.MODE_COMPRESS,
                        ),
                    )
                },
                ToolDef(
                    "image_to_pdf",
                    R.string.tools_image_to_pdf,
                    R.string.tools_image_to_pdf_desc,
                    R.drawable.ic_tool_image_pdf,
                ) {
                    startActivity(
                        ConvertActivity.intent(
                            requireActivity(),
                            preselectMode = ConvertActivity.MODE_IMAGE_TO_PDF,
                        ),
                    )
                },
                ToolDef(
                    "collage",
                    R.string.tool_collage,
                    R.string.tools_collage_desc,
                    R.drawable.ic_tool_collage,
                ) {
                    startActivity(CollageActivity.intent(requireActivity()))
                },
            ),
        ),
        ToolSection(
            R.string.tools_section_pdf,
            listOf(
                ToolDef(
                    "merge_pdf",
                    R.string.merge_pdfs,
                    R.string.tools_merge_pdf_desc,
                    R.drawable.ic_tool_merge,
                ) {
                    startActivity(PdfToolsActivity.intent(requireActivity(), PdfToolsActivity.TOOL_MERGE))
                },
                ToolDef(
                    "split_pdf",
                    R.string.split_pdf,
                    R.string.tools_split_pdf_desc,
                    R.drawable.ic_tool_split,
                ) {
                    startActivity(PdfToolsActivity.intent(requireActivity(), PdfToolsActivity.TOOL_SPLIT))
                },
                ToolDef(
                    "rotate_pdf",
                    R.string.tools_rotate_pdf,
                    R.string.tools_rotate_pdf_desc,
                    R.drawable.ic_tool_rotate,
                ) {
                    startActivity(PdfToolsActivity.intent(requireActivity(), PdfToolsActivity.TOOL_ROTATE))
                },
                ToolDef(
                    "compress_pdf",
                    R.string.compress_pdf,
                    R.string.tools_compress_pdf_desc,
                    R.drawable.ic_tool_compress_pdf,
                ) {
                    startActivity(PdfToolsActivity.intent(requireActivity(), PdfToolsActivity.TOOL_COMPRESS))
                },
                ToolDef(
                    "reorder_pages",
                    R.string.tools_reorder_pages,
                    R.string.tools_reorder_pages_desc,
                    R.drawable.ic_tool_reorder,
                ) {
                    startActivity(PdfToolsActivity.intent(requireActivity(), PdfToolsActivity.TOOL_REORDER))
                },
                ToolDef(
                    "watermark_pdf",
                    R.string.watermark_pdf,
                    R.string.tools_watermark_pdf_desc,
                    R.drawable.ic_tool_watermark,
                ) {
                    startActivity(PdfToolsActivity.intent(requireActivity(), PdfToolsActivity.TOOL_WATERMARK))
                },
                ToolDef(
                    "pdf_to_image",
                    R.string.tools_pdf_to_image,
                    R.string.tools_pdf_to_image_desc,
                    R.drawable.ic_tool_pdf_to_image,
                ) {
                    startActivity(PdfToolsActivity.intent(requireActivity(), PdfToolsActivity.TOOL_PDF_TO_IMAGE))
                },
                ToolDef(
                    "pdf_export",
                    R.string.tools_pdf_export,
                    R.string.tools_pdf_export_desc,
                    R.drawable.ic_tool_export_pdf,
                ) {
                    pickDocument { docId ->
                        startActivity(PdfExportActivity.intent(requireActivity(), docId))
                    }
                },
            ),
        ),
        ToolSection(
            R.string.tools_section_document,
            listOf(
                ToolDef(
                    "batch",
                    R.string.tools_batch,
                    R.string.tools_batch_desc,
                    R.drawable.ic_tool_batch,
                ) {
                    startActivity(BatchActivity.intent(requireActivity()))
                },
            ),
        ),
        ToolSection(
            R.string.tools_section_ocr,
            listOf(
                ToolDef(
                    "ocr",
                    R.string.tools_ocr,
                    R.string.tools_ocr_desc,
                    R.drawable.ic_tool_ocr,
                ) {
                    pickDocument { docId ->
                        Settings.recordRecentTool(requireContext(), "ocr")
                        startActivity(ReviewActivity.intent(requireActivity(), docId))
                    }
                },
            ),
        ),
    )

    /**
     * Flattens [sections] into adapter rows for [query]. A section header
     * is included only when at least one of its tools matches, so a search
     * never shows an empty category. Matching is case-insensitive over
     * title and description.
     *
     * With a blank query, Favorites (starred tools, in stored order) and
     * Recently used (the Phase 3 recent_tools list) are prepended before
     * the categories — each hidden when empty. During a search both are
     * omitted, so a card never appears twice in the results.
     */
    private fun rowsFor(sections: List<ToolSection>, query: String): List<ToolRow> {
        val needle = query.trim().lowercase(Locale.getDefault())
        val rows = mutableListOf<ToolRow>()
        if (needle.isEmpty()) {
            val keyToTool = sections.flatMap { it.tools }.associateBy { it.key }
            val favorites = Settings.favoriteTools(requireContext())
                .mapNotNull { keyToTool[it] }
            if (favorites.isNotEmpty()) {
                rows.add(ToolRow.Header(R.string.home_favorites_title))
                for (tool in favorites) rows.add(ToolRow.Card(tool))
            }
            val recent = Settings.recentTools(requireContext())
                .mapNotNull { keyToTool[it] }
            if (recent.isNotEmpty()) {
                rows.add(ToolRow.Header(R.string.home_recent_tools_title))
                for (tool in recent) rows.add(ToolRow.Card(tool))
            }
        }
        for (section in sections) {
            val matches = if (needle.isEmpty()) {
                section.tools
            } else {
                section.tools.filter { tool ->
                    getString(tool.titleRes).lowercase(Locale.getDefault()).contains(needle) ||
                        getString(tool.descRes).lowercase(Locale.getDefault()).contains(needle)
                }
            }
            if (matches.isEmpty()) continue
            rows.add(ToolRow.Header(section.titleRes))
            for (tool in matches) rows.add(ToolRow.Card(tool))
        }
        return rows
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

    private data class ToolSection(
        @StringRes val titleRes: Int,
        val tools: List<ToolDef>,
    )

    private data class ToolDef(
        val key: String,
        @StringRes val titleRes: Int,
        @StringRes val descRes: Int,
        @DrawableRes val iconRes: Int,
        val onClick: () -> Unit,
    )

    private sealed interface ToolRow {
        data class Header(@StringRes val titleRes: Int) : ToolRow
        data class Card(val tool: ToolDef) : ToolRow
    }

    private class ToolAdapter(
        private val onFavoriteToggle: (String) -> Unit,
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var rows: List<ToolRow> = emptyList()

        fun submitRows(newRows: List<ToolRow>) {
            rows = newRows
            notifyDataSetChanged()
        }

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int = when (rows[position]) {
            is ToolRow.Header -> TYPE_HEADER
            is ToolRow.Card -> TYPE_CARD
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == TYPE_HEADER) {
                HeaderViewHolder(inflater.inflate(R.layout.item_tools_section, parent, false))
            } else {
                CardViewHolder(inflater.inflate(R.layout.item_tool, parent, false), onFavoriteToggle)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is ToolRow.Header -> (holder as HeaderViewHolder).bind(row.titleRes)
                is ToolRow.Card -> (holder as CardViewHolder).bind(row.tool)
            }
        }

        private class HeaderViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val title: TextView = view.findViewById(R.id.section_title)

            fun bind(@StringRes titleRes: Int) {
                title.setText(titleRes)
            }
        }

        private class CardViewHolder(
            view: View,
            private val onFavoriteToggle: (String) -> Unit,
        ) : RecyclerView.ViewHolder(view) {
            private val card: MaterialCardView = view as MaterialCardView
            private val icon: ImageView = view.findViewById(R.id.tool_icon)
            private val title: TextView = view.findViewById(R.id.tool_title)
            private val desc: TextView = view.findViewById(R.id.tool_desc)
            private val favorite: ImageButton = view.findViewById(R.id.btn_tool_favorite)
            private var tool: ToolDef? = null

            init {
                // Record the launch before opening the tool, so the Home
                // Recently-used-tools section learns from every dashboard
                // launch (including launches from a search result).
                card.setOnClickListener {
                    // Fix-all: OCR is recorded only after a document is
                    // actually picked (inside its own action) — a
                    // failed/empty pick is not a launch.
                    tool?.let { if (it.key != "ocr") Settings.recordRecentTool(itemView.context, it.key) }
                    tool?.onClick?.invoke()
                }
                // The star is its own clickable view: tapping it toggles
                // the favourite without launching the tool (it never
                // triggers the card's onClick).
                favorite.setOnClickListener {
                    tool?.let { onFavoriteToggle(it.key) }
                }
            }

            fun bind(tool: ToolDef) {
                this.tool = tool
                icon.setImageResource(tool.iconRes)
                title.setText(tool.titleRes)
                desc.setText(tool.descRes)
                card.contentDescription = itemView.context.getString(tool.titleRes)
                // The star is dashboard-only: Home's RecentToolsAdapter
                // inflates this same layout but never touches the button,
                // so it stays GONE there (its XML default).
                val isFavorite = Settings.isFavoriteTool(itemView.context, tool.key)
                favorite.visibility = View.VISIBLE
                // The star drawable's baked fillColor is overridden by
                // this runtime tint: amber when favourited, muted otherwise.
                favorite.imageTintList = ColorStateList.valueOf(
                    itemView.context.getColor(
                        if (isFavorite) R.color.favorite_star else R.color.text_secondary,
                    ),
                )
                favorite.contentDescription = itemView.context.getString(
                    if (isFavorite) R.string.unfavorite else R.string.favorite,
                )
            }
        }

        companion object {
            const val TYPE_HEADER = 0
            const val TYPE_CARD = 1
        }
    }

    private companion object {
        const val SPAN_COUNT = 2
    }
}
