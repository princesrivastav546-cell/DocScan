package com.docscan.app

/** Human-readable file sizes, e.g. 850 B, 1.2 MB. */
object FormatUtils {

    fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return "%.1f KB".format(kb)
        val mb = kb / 1024.0
        if (mb < 1024) return "%.1f MB".format(mb)
        return "%.1f GB".format(mb / 1024.0)
    }

    /** Parse "500", "500KB", "2MB" into bytes. Null when unparseable. */
    fun parseSize(text: String): Long? {
        val t = text.trim().lowercase()
        if (t.isEmpty()) return null
        return try {
            when {
                t.endsWith("mb") -> (t.removeSuffix("mb").trim().toDouble() * 1024 * 1024).toLong()
                t.endsWith("kb") -> (t.removeSuffix("kb").trim().toDouble() * 1024).toLong()
                t.endsWith("b") -> t.removeSuffix("b").trim().toDouble().toLong()
                else -> (t.toDouble() * 1024).toLong() // bare number = KB
            }.takeIf { it > 0 }
        } catch (e: Exception) {
            null
        }
    }
}
