package com.docscan.app

import android.app.Activity
import androidx.appcompat.app.AppCompatDelegate

/**
 * Ultra Premium theme engine (Phase 2): applies the persisted theme
 * mode (system / light / dark) and accent colour to an activity.
 *
 * Called as the FIRST line of every activity's onCreate, before
 * super.onCreate — AppCompat reads the night mode and the theme while
 * super.onCreate runs, so a later call would be too late (and would
 * need a recreate to take effect). Every activity calls it, not just
 * MainActivity: on a cold process restore Android recreates the top
 * activity directly, without going through MainActivity first.
 *
 * - Night mode is process-global (AppCompatDelegate static); calling
 *   setDefaultNightMode with the already-active mode is a no-op, so
 *   calling this from every activity is safe.
 * - The accent is a full theme (Theme.DocScan.Accent.*) applied via
 *   setTheme, so it also covers cold-launched detail activities.
 *   The accent colours are night-qualified resources, so each accent
 *   adapts to the light/dark theme.
 */
object ThemeHelper {

    /** Apply the saved theme mode + accent to [activity]. */
    fun applyTheme(activity: Activity) {
        val mode = when (Settings.themeMode(activity)) {
            Settings.ThemeMode.LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            Settings.ThemeMode.DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(mode)
        activity.setTheme(
            when (Settings.accentColor(activity)) {
                Settings.AccentColor.SAGE -> R.style.Theme_DocScan_Accent_Sage
                Settings.AccentColor.TERRACOTTA -> R.style.Theme_DocScan_Accent_Terracotta
                else -> R.style.Theme_DocScan_Accent_Olive
            }
        )
    }
}
