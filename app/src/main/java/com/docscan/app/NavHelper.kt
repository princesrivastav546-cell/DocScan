package com.docscan.app

import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.bottomnavigation.BottomNavigationView

/**
 * Shared bottom navigation (Home / Documents / Tools / Settings).
 * Activities include bottom_nav.xml and call [bind] with their own tab id.
 * Navigation reuses the existing activity instance when it is already in
 * the back stack, so tabs never pile up duplicates.
 */
object NavHelper {

    fun bind(activity: AppCompatActivity, navView: BottomNavigationView, current: Int) {
        navView.selectedItemId = current
        navView.setOnItemSelectedListener { item ->
            if (item.itemId == current) return@setOnItemSelectedListener true
            val intent = when (item.itemId) {
                R.id.nav_home -> Intent(activity, MainActivity::class.java)
                R.id.nav_documents -> Intent(activity, DocumentsActivity::class.java)
                R.id.nav_tools -> Intent(activity, ToolsActivity::class.java)
                R.id.nav_settings -> Intent(activity, SettingsActivity::class.java)
                else -> return@setOnItemSelectedListener false
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            activity.startActivity(intent)
            true
        }
    }
}
