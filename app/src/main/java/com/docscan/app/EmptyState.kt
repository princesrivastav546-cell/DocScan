package com.docscan.app

import android.view.View
import android.widget.ImageView
import android.widget.TextView

/**
 * Shared centred empty-state (layout/empty_state.xml): a title + message
 * that overlays the list area, so it renders in the middle of the screen
 * instead of below the empty RecyclerView (U-01). Used by Home, Review
 * and the Documents tab.
 *
 * Phase 4 Push 4: an optional per-state icon ([iconRes]) — the Documents
 * tab passes one per state (folder / search / check); callers that pass
 * none render exactly as before (icon stays GONE).
 */
object EmptyState {

    fun show(root: View, title: String, message: String, iconRes: Int? = null) {
        val iconView = root.findViewById<ImageView>(R.id.empty_icon)
        if (iconRes != null) {
            iconView.setImageResource(iconRes)
            iconView.visibility = View.VISIBLE
        } else {
            iconView.visibility = View.GONE
        }
        root.findViewById<TextView>(R.id.empty_title).text = title
        val messageView = root.findViewById<TextView>(R.id.empty_message)
        messageView.text = message
        messageView.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
        root.visibility = View.VISIBLE
    }

    fun hide(root: View) {
        root.visibility = View.GONE
    }
}
