package com.docscan.app

import android.content.Context

/**
 * Simple user preferences (SharedPreferences): defaults for PDF export,
 * JPEG quality and the document list layout. Read on the UI thread is fine;
 * writes are apply() (async).
 */
object Settings {

    private const val PREFS = "docscan_prefs"
    private const val KEY_PDF_SIZE = "pdf_size"
    private const val KEY_PDF_LANDSCAPE = "pdf_landscape"
    private const val KEY_PDF_MARGIN = "pdf_margin_pt"
    private const val KEY_JPEG_QUALITY = "jpeg_quality"
    private const val KEY_GRID_VIEW = "grid_view"
    private const val KEY_OCR_LANG = "ocr_lang"
    private const val KEY_AUTO_SCAN_DEFAULT = "auto_scan_default"
    private const val KEY_FLASH_DEFAULT = "flash_default"
    private const val KEY_PDF_COMPRESS_QUALITY = "pdf_compress_quality"
    private const val KEY_THEME_MODE = "theme_mode"
    private const val KEY_ACCENT_COLOR = "accent_color"
    private const val KEY_RECENT_TOOLS = "recent_tools"
    private const val MAX_RECENT_TOOLS = 4
    private const val KEY_FAVORITE_TOOLS = "favorite_tools"

    /** Tool keys removed from the app (2026-12-07): "Compress image" and
     *  "Image to PDF" were redundant — Convert already outputs PDF and
     *  Resize & compress already compresses. Stored recents/favourites
     *  with these keys are dropped on read, so the tools can never
     *  reappear on any surface. */
    private val REMOVED_TOOL_KEYS = setOf("compress_image", "image_to_pdf")

    /** App theme: follow the system, or force light / dark. */
    enum class ThemeMode { SYSTEM, LIGHT, DARK }

    /** Accent colour: a small fixed set — no arbitrary colour picker.
         Warm accents (2026-12-06): Olive is the default. */
    enum class AccentColor { OLIVE, SAGE, TERRACOTTA }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun pdfPageSize(context: Context): PdfPageSize = runCatching {
        PdfPageSize.valueOf(prefs(context).getString(KEY_PDF_SIZE, "A4") ?: "A4")
    }.getOrDefault(PdfPageSize.A4)

    fun setPdfPageSize(context: Context, size: PdfPageSize) {
        prefs(context).edit().putString(KEY_PDF_SIZE, size.name).apply()
    }

    fun pdfLandscape(context: Context): Boolean =
        prefs(context).getBoolean(KEY_PDF_LANDSCAPE, false)

    fun setPdfLandscape(context: Context, landscape: Boolean) {
        prefs(context).edit().putBoolean(KEY_PDF_LANDSCAPE, landscape).apply()
    }

    fun pdfMarginPt(context: Context): Int =
        prefs(context).getInt(KEY_PDF_MARGIN, 36)

    fun setPdfMarginPt(context: Context, marginPt: Int) {
        prefs(context).edit().putInt(KEY_PDF_MARGIN, marginPt.coerceIn(0, 144)).apply()
    }

    fun jpegQuality(context: Context): Int =
        prefs(context).getInt(KEY_JPEG_QUALITY, 92)

    fun setJpegQuality(context: Context, quality: Int) {
        prefs(context).edit().putInt(KEY_JPEG_QUALITY, quality.coerceIn(10, 100)).apply()
    }

    fun gridView(context: Context): Boolean =
        prefs(context).getBoolean(KEY_GRID_VIEW, false)

    fun setGridView(context: Context, grid: Boolean) {
        prefs(context).edit().putBoolean(KEY_GRID_VIEW, grid).apply()
    }

    fun ocrLanguage(context: Context): String {
        val stored = prefs(context).getString(KEY_OCR_LANG, "eng") ?: "eng"
        // Only codes TessDataManager can provision are valid; anything else
        // (e.g. from an older build) falls back to English.
        return if (stored in TessDataManager.SUPPORTED_LANGUAGES) stored else "eng"
    }

    fun setOcrLanguage(context: Context, lang: String) {
        val valid = if (lang in TessDataManager.SUPPORTED_LANGUAGES) lang else "eng"
        prefs(context).edit().putString(KEY_OCR_LANG, valid).apply()
    }

    /** Scanner starts with auto-scan on unless the user turned it off. */
    fun autoScanDefault(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_SCAN_DEFAULT, true)

    fun setAutoScanDefault(context: Context, autoScan: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_SCAN_DEFAULT, autoScan).apply()
    }

    /** Scanner starts with the flash off unless the user turned it on. */
    fun flashDefault(context: Context): Boolean =
        prefs(context).getBoolean(KEY_FLASH_DEFAULT, false)

    fun setFlashDefault(context: Context, flash: Boolean) {
        prefs(context).edit().putBoolean(KEY_FLASH_DEFAULT, flash).apply()
    }

    /**
     * Default image quality for PDF compression (PDF Tools). Default 70
     * matches the compress SeekBar's shipped position (progress 60 + 10).
     */
    fun pdfCompressQuality(context: Context): Int =
        prefs(context).getInt(KEY_PDF_COMPRESS_QUALITY, 70)

    fun setPdfCompressQuality(context: Context, quality: Int) {
        prefs(context).edit().putInt(KEY_PDF_COMPRESS_QUALITY, quality.coerceIn(10, 100)).apply()
    }

    /**
     * App theme. Default SYSTEM: existing users (no pref stored) keep
     * seeing what they see today — on a dark-mode phone the app renders
     * dark. The theme UI lands in Phase 6; the engine reads this now.
     */
    fun themeMode(context: Context): ThemeMode = runCatching {
        ThemeMode.valueOf(prefs(context).getString(KEY_THEME_MODE, "SYSTEM") ?: "SYSTEM")
    }.getOrDefault(ThemeMode.SYSTEM)

    fun setThemeMode(context: Context, mode: ThemeMode) {
        prefs(context).edit().putString(KEY_THEME_MODE, mode.name).apply()
    }

    /** Accent colour. Default OLIVE (the warm primary in both themes).
         A stored value from an older build (BLUE/TEAL/GREEN) falls back
         to OLIVE via the runCatching default. */
    fun accentColor(context: Context): AccentColor = runCatching {
        AccentColor.valueOf(prefs(context).getString(KEY_ACCENT_COLOR, "OLIVE") ?: "OLIVE")
    }.getOrDefault(AccentColor.OLIVE)

    fun setAccentColor(context: Context, accent: AccentColor) {
        prefs(context).edit().putString(KEY_ACCENT_COLOR, accent.name).apply()
    }

    /**
     * Recently used tools, most recent first, capped at [MAX_RECENT_TOOLS].
     * Stored as a comma-separated list of stable tool keys (the keys in
     * ToolsFragment's ToolDef + "pdf_tools" for Home's PDF-tools card).
     * SharedPreferences only — no new database.
     */
    fun recentTools(context: Context): List<String> {
        val stored = prefs(context).getString(KEY_RECENT_TOOLS, "") ?: ""
        return stored.split(",").filter { it.isNotEmpty() && it !in REMOVED_TOOL_KEYS }.take(MAX_RECENT_TOOLS)
    }

    /** Record a tool launch: most recent first, de-duplicated, capped. */
    fun recordRecentTool(context: Context, key: String) {
        if (key.isEmpty()) return
        val updated = (listOf(key) + recentTools(context)).distinct().take(MAX_RECENT_TOOLS)
        prefs(context).edit().putString(KEY_RECENT_TOOLS, updated.joinToString(",")).apply()
    }

    /**
     * Favourite tools, most recently favourited first, NO cap (at most
     * 15 dashboard tools exist). Same comma-separated SharedPreferences
     * pattern as [recentTools] — no new database.
     */
    fun favoriteTools(context: Context): List<String> {
        val stored = prefs(context).getString(KEY_FAVORITE_TOOLS, "") ?: ""
        return stored.split(",").filter { it.isNotEmpty() && it !in REMOVED_TOOL_KEYS }
    }

    fun isFavoriteTool(context: Context, key: String): Boolean =
        key.isNotEmpty() && key in favoriteTools(context)

    /** Favour: prepend. Unfavour: remove. Order is most-recently-favourited first. */
    fun toggleFavoriteTool(context: Context, key: String) {
        if (key.isEmpty()) return
        val current = favoriteTools(context)
        val updated = if (key in current) current - key else listOf(key) + current
        prefs(context).edit().putString(KEY_FAVORITE_TOOLS, updated.joinToString(",")).apply()
    }
}
