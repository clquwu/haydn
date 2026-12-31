package chat.haydn.shared

/** Match the send dialog to the file card, even when the picker only returns a media ID. */
fun attachmentDisplayName(displayName: String?, mimeType: String): String {
    val name = displayName.orEmpty()
        .filterNot { it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' || it == '\u200E' || it == '\u200F' }
        .replace('/', '_').replace('\\', '_').replace("..", "_")
        .trim().trimEnd('.')
    val extension = when (mimeType.substringBefore(';').trim().lowercase()) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "image/heic" -> "heic"
        "image/heif" -> "heif"
        "image/avif" -> "avif"
        else -> null
    }
    if (extension == null) return name.shortFileName().ifBlank { "attachment.bin" }
    val base = when {
        name.isBlank() || name.equals("attachment.bin", true) || name.equals("file.bin", true) -> "photo"
        // Everybody's chat would take it for a GIF and couldn't show it.
        name.endsWith(".bin", true) || (extension != "gif" && name.endsWith(".gif", true)) -> name.dropLast(4).ifBlank { "photo" }
        '.' in name -> return name.shortFileName()
        else -> name
    }
    return "$base.$extension".shortFileName()
}

/** At most 80 characters. The ending stays, or the file wouldn't open any more. */
internal fun String.shortFileName(): String {
    if (length <= 80) return this
    val ending = substringAfterLast('.', "").takeIf { it.length in 1..10 }?.let { ".$it" }.orEmpty()
    return take(80 - ending.length).dropLastWhile { it.isHighSurrogate() || it == '.' } + ending
}

/** A name that somebody else chose, or that is about to be sent: no folders, and nothing that hides its real ending. */
internal fun safeAttachmentName(displayName: String): String {
    val cleaned = buildString {
        for (ch in displayName) {
            val code = ch.code
            val isBidi = code in 0x202A..0x202E || code in 0x2066..0x2069 || code == 0x200E || code == 0x200F
            val isCtrl = code < 0x20 || code == 0x7F
            when {
                ch == '/' || ch == '\\' -> append('_')
                isBidi || isCtrl -> Unit
                else -> append(ch)
            }
        }
    }.replace("..", "_").trim().shortFileName().truncateUtf8Bytes(255)
    return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "file.bin" else cleaned
}

fun fileSizeLabel(bytes: Long): String = sizeLabel(bytes)

internal fun sizeLabel(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    bytes < 1000L * 1024 * 1024 -> ((bytes * 10 + 512 * 1024) / (1024 * 1024)).let { "${it / 10}.${it % 10} MB" }
    else -> (bytes * 10 / (1024L * 1024 * 1024)).let { "${it / 10}.${it % 10} GB" }
}
