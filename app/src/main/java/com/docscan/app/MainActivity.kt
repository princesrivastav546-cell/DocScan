package com.docscan.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.bottomnavigation.BottomNavigationView

/**
 * Single host activity for all four tabs (Home / Documents / Tools /
 * Settings). Each tab is a [androidx.fragment.app.Fragment] added ONCE in
 * [onCreate] and then shown/hidden on tab switches — never replaced,
 * never re-inflated.
 *
 * This replaces the old one-activity-per-tab design, where every tab tap
 * ran startActivity (a whole new activity + a freshly inflated nav bar per
 * tab), every tab switch re-ran onResume reloads, and Back walked the
 * activity back stack like the pages of a book. Now:
 * - the bottom nav bar lives in this activity's layout and is created once;
 * - a tab switch is a show/hide transaction: no new activity, no
 *   re-inflation, no data reload (fragments reload only when
 *   [DocumentStore.version] changed);
 * - Back from Documents/Tools/Settings returns to Home; Back on Home
 *   exits the app — it never steps through previously visited tabs.
 * Detail screens (Scanner / Crop / Review / Convert / PDF tools / Batch)
 * stay separate activities on top of this one and return with finish().
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG_HOME = "tab_home"
        private const val TAG_DOCUMENTS = "tab_documents"
        private const val TAG_TOOLS = "tab_tools"
        private const val TAG_SETTINGS = "tab_settings"
        private const val KEY_TAB = "current_tab"

        /** Deep-link extra: the tab to show on launch (one of the
         *  R.id.nav_* ids). The scanner's clock/history button uses it
         *  to open the Documents tab (recent scans). */
        const val EXTRA_TAB = "tab"

        /** Intent that opens MainActivity on the Documents tab — the
         *  scanner history button's destination. singleTop + CLEAR_TOP
         *  so the existing MainActivity is reused, never duplicated
         *  (MainActivity is singleTop in the manifest). */
        fun intentToDocuments(activity: Activity): Intent =
            Intent(activity, MainActivity::class.java).apply {
                putExtra(EXTRA_TAB, R.id.nav_documents)
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
    }

    private var currentTab = R.id.nav_home
    private lateinit var navView: BottomNavigationView
    private lateinit var toolbar: MaterialToolbar

    override fun onCreate(savedInstanceState: Bundle?) {
        ThemeHelper.applyTheme(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        toolbar = findViewById(R.id.toolbar)
        setSupportActionBar(toolbar)

        val fm = supportFragmentManager
        if (savedInstanceState == null) {
            // First launch: add all four tabs once, show only Home.
            val home = HomeFragment()
            val documents = DocumentsFragment()
            val tools = ToolsFragment()
            val settings = SettingsFragment()
            fm.beginTransaction()
                .add(R.id.fragment_container, home, TAG_HOME)
                .add(R.id.fragment_container, documents, TAG_DOCUMENTS)
                .add(R.id.fragment_container, tools, TAG_TOOLS)
                .add(R.id.fragment_container, settings, TAG_SETTINGS)
                .hide(documents)
                .hide(tools)
                .hide(settings)
                .commit()
            currentTab = R.id.nav_home
        } else {
            // Rotation / process restore: FragmentManager already restored
            // the fragments and their shown/hidden state; just recover
            // which tab was visible.
            currentTab = savedInstanceState.getInt(KEY_TAB, R.id.nav_home)
        }
        title = titleFor(currentTab)
        updateToolbar(currentTab)

        navView = findViewById(R.id.bottom_nav)
        // Set the selection before attaching the listener so this does not
        // fire a (harmless but pointless) tab switch on launch/restore.
        navView.selectedItemId = currentTab
        navView.setOnItemSelectedListener { item ->
            // Theme Push 2: the middle slot is the Scan FAB's spacer —
            // tapping it (or the FAB) opens the scanner without switching
            // tabs. Returning false leaves the selection on the current
            // tab, so the active-indicator pill never lands on the spacer.
            if (item.itemId == R.id.nav_scan) {
                startActivity(ScannerActivity.intent(this))
                return@setOnItemSelectedListener false
            }
            if (item.itemId == currentTab) return@setOnItemSelectedListener true
            showTab(item.itemId)
            true
        }
        // Theme Push 2: the big raised circular Scan button in the centre
        // of the bottom nav — same destination as Home's Scan button.
        findViewById<View>(R.id.fab_scan).setOnClickListener {
            startActivity(ScannerActivity.intent(this))
        }
        // Scanner history button deep-link (redesign 2026-12-06): open
        // on the Documents tab when launched with EXTRA_TAB.
        handleTabExtra(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (currentTab != R.id.nav_home) {
                    showTab(R.id.nav_home)
                } else {
                    // Home is the root: let the press finish the activity
                    // (exit the app) instead of stepping through tabs.
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleTabExtra(intent)
    }

    /** Honour [EXTRA_TAB] (scanner history button): show the requested
     *  tab. In onCreate the fragments are only added by commit(), so
     *  run pending transactions first — showTab looks the fragment up
     *  by tag and would miss it otherwise. */
    private fun handleTabExtra(intent: Intent) {
        val tab = intent.getIntExtra(EXTRA_TAB, -1)
        if (tab == R.id.nav_home || tab == R.id.nav_documents ||
            tab == R.id.nav_tools || tab == R.id.nav_settings
        ) {
            supportFragmentManager.executePendingTransactions()
            showTab(tab)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, currentTab)
    }

    /** Switch to the Settings tab (used by the Home header's settings
     *  shortcut). Public so fragments can request a tab switch. */
    fun openSettingsTab() {
        showTab(R.id.nav_settings)
    }

    /** Show [tabId] by showing its fragment and hiding the current one. */
    private fun showTab(tabId: Int) {
        if (tabId == currentTab) return
        val fm = supportFragmentManager
        val toShow = fm.findFragmentByTag(tagFor(tabId)) ?: return
        val toHide = fm.findFragmentByTag(tagFor(currentTab)) ?: return
        // Phase 7 Polish: a 150ms crossfade (the short animation token)
        // so tab switches feel smooth instead of snapping instantly.
        fm.beginTransaction()
            .setCustomAnimations(R.anim.tab_fade_in, R.anim.tab_fade_out)
            .hide(toHide).show(toShow).commit()
        currentTab = tabId
        title = titleFor(tabId)
        updateToolbar(tabId)
        // Re-selecting the tapped item is a no-op for the listener: the
        // guard at its top returns early because it already equals
        // currentTab, so this cannot recurse or double-switch.
        navView.selectedItemId = tabId
    }

    /**
     * Home has its own in-fragment "Welcome" header, so the native
     * toolbar is hidden there to leave exactly one header on screen.
     * The other three tabs keep the toolbar with their title.
     */
    private fun updateToolbar(tabId: Int) {
        toolbar.visibility = if (tabId == R.id.nav_home) View.GONE else View.VISIBLE
    }

    private fun tagFor(tabId: Int): String = when (tabId) {
        R.id.nav_documents -> TAG_DOCUMENTS
        R.id.nav_tools -> TAG_TOOLS
        R.id.nav_settings -> TAG_SETTINGS
        else -> TAG_HOME
    }

    private fun titleFor(tabId: Int): String = when (tabId) {
        R.id.nav_documents -> getString(R.string.documents_title)
        R.id.nav_tools -> getString(R.string.tools_title)
        R.id.nav_settings -> getString(R.string.settings_title)
        else -> getString(R.string.app_name)
    }
}
