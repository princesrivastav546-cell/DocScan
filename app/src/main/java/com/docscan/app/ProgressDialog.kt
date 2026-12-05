package com.docscan.app

import android.content.Context
import android.view.LayoutInflater
import android.widget.TextView
import androidx.appcompat.app.AlertDialog

/**
 * Shared blocking progress dialog: spinner + message, not cancellable.
 * For long operations (PDF export, sharing a PDF as a file) so the screen
 * never looks frozen with no feedback (U-05/U-27/U-28 groundwork).
 * Callers must dismiss the returned dialog, in `finally`.
 */
object ProgressDialog {

    fun show(context: Context, title: String, message: String): AlertDialog {
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_progress, null)
        view.findViewById<TextView>(R.id.progress_message).text = message
        return AlertDialog.Builder(context)
            .setTitle(title)
            .setView(view)
            .setCancelable(false)
            .create()
            .also { it.show() }
    }
}
