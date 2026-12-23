package chat.haydn.shared

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

private const val PREVIEW_SIDE = 640
private const val PREVIEW_BYTES = 50 * 1024
private const val PREVIEW_FROM_BYTES = 150 * 1024
private const val MAX_PIXELS = 220_000_000L
private const val LARGE_SIDE = 4096

/**
 * Where the small copy of a photo is, and its key. Both follow from the photo's own key, so the message says
 * nothing about it: apps that don't know previews load the whole photo, and the server can't tell that the two belong together.
 */
internal class PreviewAddress(photoKey: ByteArray) {
    private val secret = RecoveryBackupCrypto.hkdfSha256(photoKey, ByteArray(0), "haydn.photo-preview.v1".encodeToByteArray(), 64)
    val idHex: String = secret.copyOfRange(0, 32).toHexLower()
    val key: ByteArray = secret.copyOfRange(32, 64).also { secret.fill(0) }

    companion object {
        /**
         * The id of a photo that has this preview. Everybody in a group knows the key, so without this one of them
         * could show the others a false preview of somebody else's photo.
         */
        fun photoIdHex(photoKey: ByteArray, sealedPreview: ByteArray): String =
            PlatformCrypto.sha256("haydn.photo-with-preview.v1".encodeToByteArray() + photoKey + PlatformCrypto.sha256(sealedPreview)).toHexLower()
    }
}

/** Decodes a photo the right way up, no larger than [side]. */
fun decodePhoto(bytes: ByteArray, size: Int = bytes.size, side: Int): Bitmap? =
    decodePhoto(ImageDecoder.createSource(ByteBuffer.wrap(bytes, 0, size)), side)

private fun decodePhoto(source: ImageDecoder.Source, side: Int): Bitmap? = runCatching {
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val (width, height) = info.size.width to info.size.height
        require(width.toLong() * height <= MAX_PIXELS)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = maxOf(width, height)
        if (longest > side) {
            decoder.setTargetSize((width.toLong() * side / longest).toInt().coerceAtLeast(1), (height.toLong() * side / longest).toInt().coerceAtLeast(1))
        }
    }
}.getOrNull()

internal fun hasNoPreview(photoBytes: Long): Boolean = photoBytes < PREVIEW_FROM_BYTES

/** Older apps don't say when a preview is missing. Then it is looked for once. */
internal fun EventKind.FileCard.hasNoPreview(): Boolean = noPreview || hasNoPreview(sizeBytes)

/** A copy of about 50 KB. Null for a photo that is small anyway, or can't be read. */
internal fun photoPreview(photo: ByteArray): ByteArray? {
    if (hasNoPreview(photo.size.toLong())) return null
    val bitmap = decodePhoto(photo, side = PREVIEW_SIDE) ?: return null
    @Suppress("DEPRECATION")
    val webp = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
    return try {
        listOf(80, 60, 40, 20).firstNotNullOfOrNull { quality -> bitmap.compressed(webp, quality).takeIf { it.size <= PREVIEW_BYTES } }
    } finally {
        bitmap.recycle()
    }
}

/** Some phones save photos as HEIC. Not everybody's phone can show it, and its hidden details can't be removed safely. */
internal fun isHeif(bytes: ByteArray, mimeType: String): Boolean =
    mimeType.lowercase() in setOf("image/heic", "image/heif", "image/avif") && bytes.size >= 12 && bytes.copyOfRange(4, 8).decodeToString() == "ftyp"

/** The same photo as a JPEG with nothing but the picture in it. */
internal fun heifToJpeg(bytes: ByteArray, maxBytes: Int): ByteArray =
    toJpeg(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), maxBytes)

/** Large cameras make photos that are too large to send. This one fits, and still fills any screen. */
fun photoThatFits(resolver: ContentResolver, photo: Uri, maxBytes: Int): ByteArray = toJpeg(ImageDecoder.createSource(resolver, photo), maxBytes)

private fun toJpeg(source: ImageDecoder.Source, maxBytes: Int): ByteArray {
    val bitmap = requireNotNull(decodePhoto(source, LARGE_SIDE)) { "This image can't be read." }
    return try {
        requireNotNull(listOf(90, 80, 65).firstNotNullOfOrNull { quality -> bitmap.compressed(Bitmap.CompressFormat.JPEG, quality).takeIf { it.size <= maxBytes } }) { HaydnErrorCopy.LARGE_FILE }
    } finally {
        bitmap.recycle()
    }
}

private fun Bitmap.compressed(format: Bitmap.CompressFormat, quality: Int): ByteArray =
    ByteArrayOutputStream().also { check(compress(format, quality, it)) }.toByteArray()
