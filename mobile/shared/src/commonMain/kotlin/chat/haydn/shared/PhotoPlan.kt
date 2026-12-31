package chat.haydn.shared

/** What phones usually make has 4,032. Measured with real photos: with [PHOTO_QUALITY] it looks like the original, also when zoomed in. */
internal const val SMALLER_PHOTO_SIDE = 4096
internal const val PHOTO_QUALITY = 80
/** The same quality from [PhotoWriter], measured with nine photos. */
internal const val JPEGLI_QUALITY = 84
/** For a picture whose colors are saved in full. Without that, thin red letters are blurred, whatever the quality is. */
internal const val FULL_COLOR_QUALITY = 80
/** Below this there is little to gain. */
internal const val SMALL_PHOTO_BYTES = 600 * 1024

/** Whether making a photo smaller is worth a try. GIFs and animations would stand still afterwards. */
internal fun canBeSmaller(photo: ByteArray, mimeType: String, width: Int, height: Int): Boolean = when {
    width <= 0 || height <= 0 -> false
    mimeType.lowercase() !in setOf("image/jpeg", "image/jpg", "image/png", "image/webp") -> false
    isAnimatedPicture(photo) -> false
    else -> maxOf(width, height) > SMALLER_PHOTO_SIDE || photo.size > SMALL_PHOTO_BYTES
}

/** An animated WebP or PNG. Both say so near their beginning. */
internal fun isAnimatedPicture(photo: ByteArray): Boolean {
    fun says(at: Int, text: String) = at >= 0 && at + text.length <= photo.size && text.indices.all { photo[at + it].toInt() == text[it].code }
    if (says(0, "RIFF") && says(8, "WEBP")) return says(12, "VP8X") && photo.size > 20 && photo[20].toInt() and 0x02 != 0
    if (!says(1, "PNG")) return false
    var at = 8
    while (at + 8 <= photo.size && !says(at + 4, "IDAT")) {
        if (says(at + 4, "acTL")) return true
        val length = (0..3).fold(0L) { all, i -> (all shl 8) or (photo[at + i].toLong() and 0xFF) }
        if (length > photo.size - at) return false
        at += length.toInt() + 12
    }
    return false
}

/** A photo that isn't much smaller only lost quality. Also one that went through this before. */
internal fun isWorthIt(before: Int, after: Int): Boolean = after < before * 3L / 4

/** Cameras save colors at half the size. Screenshots and drawings aren't JPEGs, and have them in full. */
internal fun needsFullColor(photo: ByteArray): Boolean = !isJpeg(photo, 0)

private fun isJpeg(photo: ByteArray, at: Int) = photo.size > at + 1 && photo[at].toInt() and 0xFF == 0xFF && photo[at + 1].toInt() and 0xFF == 0xD8

/** Whether [bytes] hold a picture of this size with four bytes for each point, and [stride] bytes for each row. The library asks the same. */
internal fun isSoundPicture(width: Int, height: Int, stride: Int, bytes: Int): Boolean =
    width in 1..16_384 && height in 1..16_384 && stride >= width * 4 && stride.toLong() * height <= bytes

/** The color profile in a JPEG. Null if there is none, or not all of it. */
internal fun jpegProfile(jpeg: ByteArray): ByteArray? {
    fun byte(at: Int) = jpeg[at].toInt() and 0xFF
    if (!isJpeg(jpeg, 0)) return null
    val name = "ICC_PROFILE".encodeToByteArray() + 0
    val parts = mutableMapOf<Int, ByteArray>()
    var count = 0
    var at = 2
    while (at + 4 <= jpeg.size && byte(at) == 0xFF && byte(at + 1) != 0xDA) {
        val end = at + 2 + (byte(at + 2) shl 8) + byte(at + 3)
        if (end < at + 4 || end > jpeg.size) return null
        val start = at + 4 + name.size + 2
        if (byte(at + 1) == 0xE2 && start <= end && name.indices.all { jpeg[at + 4 + it] == name[it] }) {
            parts[byte(start - 2)] = jpeg.copyOfRange(start, end)
            count = byte(start - 1)
        }
        at = end
    }
    if (count == 0 || (1..count).any { it !in parts }) return null
    return (1..count).fold(ByteArray(0)) { all, i -> all + parts.getValue(i) }
}
