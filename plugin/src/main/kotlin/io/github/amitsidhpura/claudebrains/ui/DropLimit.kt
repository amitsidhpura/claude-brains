package io.github.amitsidhpura.claudebrains.ui

import java.util.Locale

/**
 * The per-file cap for drag-dropped attachments (6.2), and what the user is told when a file is
 * over it. The cap protects the JVM and the JS bridge from an accidental ISO drop; it is generous
 * against the API's own image limits. A skipped file is always named: no silent caps.
 */
internal object DropLimit {
    const val MAX_BYTES = 25L * 1024 * 1024

    fun tooLarge(bytes: Long): Boolean = bytes > MAX_BYTES

    const val TITLE = "File too large to attach"

    /** Balloon text (HTML) for the skipped files, one line each, then the limit. */
    fun message(skipped: List<Pair<String, Long>>): String =
        skipped.joinToString("<br>") { (name, bytes) -> "${escape(name)} (${size(bytes)})" } +
            "<br>The limit for a dropped file is ${MAX_BYTES / MB} MB."

    /** Binary units like the page's fmtSize, rounded UP: a file just over the cap must not read "25.0 MB". */
    private fun size(bytes: Long): String {
        val gb = bytes >= MB * 1024
        val tenths = Math.ceil(bytes * 10.0 / (if (gb) MB * 1024 else MB)) / 10
        return String.format(Locale.ROOT, "%.1f %s", tenths, if (gb) "GB" else "MB")
    }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    private const val MB = 1024L * 1024
}
