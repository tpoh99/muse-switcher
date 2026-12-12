package com.fallahibagaskara.museswitcher

/**
 * Pure helpers for group-chat attachments and WebView downloads.
 * No Android types, so they are unit-tested on the JVM.
 */

/** One file the user attached to a group-chat message. Bytes live only
 *  in memory for the round; the message stores the name only. */
data class GroupAttachment(
    val name: String,
    val mimeType: String,
    val base64: String,
    val sizeBytes: Long
)

object FileLogic {
    /** Attachments ride into the page as base64 in a JS string, so keep
     *  them modest; bigger files go through the account page itself. */
    const val MAX_ATTACHMENT_BYTES = 10L * 1024 * 1024
    /** Downloads are fetched in-page and chunked back; cap runaway files. */
    const val MAX_DOWNLOAD_BYTES = 100L * 1024 * 1024

    /** A safe file name for Downloads: no path separators, no leading
     *  dots, never empty. */
    fun safeFileName(raw: String?): String {
        var name = (raw ?: "").substringAfterLast('/').substringAfterLast('\\').trim()
        name = name.replace(Regex("[\\u0000-\\u001F<>:\"|?*]"), "_")
        name = name.trimStart('.').trim()
        if (name.isEmpty()) name = "download"
        if (name.length > 120) {
            val dot = name.lastIndexOf('.')
            name = if (dot > 0) {
                val ext = name.substring(dot).take(12)
                name.substring(0, 120 - ext.length) + ext
            } else name.substring(0, 120)
        }
        return name
    }

    fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${(bytes / 102.4).toInt() / 10.0} KB"
        else -> "${(bytes / (102.4 * 1024)).toInt() / 10.0} MB"
    }

    /** URLs mentioned in a reply, for "open / download" buttons. */
    fun extractUrls(text: String): List<String> =
        Regex("https?://[^\\s<>\"')\\]]+").findAll(text)
            .map { it.value.trimEnd('.', ',', ';', ':') }
            .distinct().take(4).toList()
}
