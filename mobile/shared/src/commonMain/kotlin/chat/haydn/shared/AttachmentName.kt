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
