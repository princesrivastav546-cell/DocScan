package com.docscan.app

import android.os.Bundle
import androidx.activity.ComponentActivity

/**
 * TEMPORARY skeleton home screen.
 *
 * This activity exists only so the skeleton builds and launches; it proves the
 * :app module, the manifest and the :native dependency wire up. It will be
 * replaced by the real home / scanner UI in Phase 1 — do not build on it.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
    }
}
