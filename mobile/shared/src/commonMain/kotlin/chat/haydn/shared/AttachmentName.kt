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
    if (extension == null) return name.take(80).ifBlank { "attachment.bin" }
    val base = when {
        name.isBlank() || name.equals("attachment.bin", true) || name.equals("file.bin", true) -> "photo"
        name.endsWith(".bin", true) -> name.dropLast(4)
        '.' in name -> return name.take(80)
        else -> name
    }
    return base.take(79 - extension.length) + "." + extension
}
