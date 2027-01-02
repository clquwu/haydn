package chat.haydn.shared

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer

/** For faces and icons of Spaces. Haydn itself makes them with 256 pixels on a side or less. */
const val MOST_ICON_PIXELS = 1_000_000L
private const val LARGE_SIDE = 4096

/** Decodes a photo the right way up, no larger than [side]. */
fun decodePhoto(bytes: ByteArray, size: Int = bytes.size, side: Int, mostPixels: Long = Long.MAX_VALUE, isOwn: Boolean = false): Bitmap? =
    if (!PhotoLimits.allows(bytes, size)) null
    else decodePhoto(ImageDecoder.createSource(ByteBuffer.wrap(bytes, 0, size)), side, mostPixels, isOwn) { ByteArrayInputStream(bytes, 0, size) }

private fun decodePhoto(source: ImageDecoder.Source, side: Int, mostPixels: Long = Long.MAX_VALUE, isOwn: Boolean = false, open: () -> InputStream): Bitmap? = runCatching {
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val (width, height) = info.size.width to info.size.height
        require(width.toLong() * height <= minOf(mostPixels, PhotoLimits.mostPoints(info.mimeType, info.isAnimated, isOwn)))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val longest = maxOf(width, height)
        val part = partFor(longest, side)
        if (part > 1) decoder.setTargetSampleSize(part)
        else if (longest > side) {
            decoder.setTargetSize((width.toLong() * side / longest).toInt().coerceAtLeast(1), (height.toLong() * side / longest).toInt().coerceAtLeast(1))
        }
    }
}.getOrNull() ?: if (Build.VERSION.SDK_INT < 29) decodeSideways(side, mostPixels, open) else null

/** 2 for half the size, 3 for a third, if that comes close to [side]. Android then never has the photo in a larger size in its memory. */
private fun partFor(longest: Int, side: Int): Int {
    val part = (longest + side - 1) / side
    return if (longest / part >= side * 9 / 10) part else 1
}

/** Android 9 can't make a JPEG smaller that is saved sideways, and phones save most photos like that. */
private fun decodeSideways(side: Int, mostPixels: Long, open: () -> InputStream): Bitmap? = runCatching {
    val head = ByteArray(256 * 1024)
    val read = open().use { stream ->
        var at = 0
        while (at < head.size) at += stream.read(head, at, head.size - at).takeIf { it > 0 } ?: break
        at
    }
    val rotation = ExifStripper.jpegRotation(head.copyOf(read))
    require(rotation in 5..8)
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open().use { BitmapFactory.decodeStream(it, null, options) }
    val longest = maxOf(options.outWidth, options.outHeight)
    require(longest > 0 && options.outWidth.toLong() * options.outHeight <= minOf(mostPixels, PhotoLimits.MOST_STILL_POINTS))
    options.inJustDecodeBounds = false
    // It only knows 2, 4, 8 and so on.
    options.inSampleSize = Integer.highestOneBit(partFor(longest, side).takeIf { it.countOneBits() == 1 && it > 1 } ?: (longest / side)).coerceAtLeast(1)
    val saved = requireNotNull(open().use { BitmapFactory.decodeStream(it, null, options) })
    val scale = minOf(1f, side.toFloat() / maxOf(saved.width, saved.height))
    val turn = Matrix().apply {
        setScale(if (rotation == 5 || rotation == 7) -scale else scale, scale)
        postRotate(if (rotation == 6 || rotation == 7) 90f else 270f)
    }
    Bitmap.createBitmap(saved, 0, 0, saved.width, saved.height, turn, true).also { if (it !== saved) saved.recycle() }
}.getOrNull()

/** Some phones save photos as HEIC. Not everybody's phone can show it, and its hidden details can't be removed safely. */
fun isHeif(bytes: ByteArray, mimeType: String): Boolean =
    mimeType.lowercase() in setOf("image/heic", "image/heif", "image/avif") && bytes.size >= 12 && bytes.copyOfRange(4, 8).decodeToString() == "ftyp"

/** The same photo as a JPEG with nothing but the picture in it. */
fun heifToJpeg(bytes: ByteArray, maxBytes: Int): ByteArray =
    toJpeg(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), maxBytes) { ByteArrayInputStream(bytes) }

/** Large cameras make photos that are too large to send. This one fits, and still fills any screen. */
fun photoThatFits(resolver: ContentResolver, photo: Uri, maxBytes: Int): ByteArray =
    toJpeg(ImageDecoder.createSource(resolver, photo), maxBytes) { requireNotNull(resolver.openInputStream(photo)) }

private fun toJpeg(source: ImageDecoder.Source, maxBytes: Int, open: () -> InputStream): ByteArray {
    val bitmap = requireNotNull(decodePhoto(source, LARGE_SIDE, isOwn = true, open = open)) { "This image can't be read." }
    return try {
        requireNotNull(listOf(90, 80, 65).firstNotNullOfOrNull { quality -> bitmap.compressed(Bitmap.CompressFormat.JPEG, quality).takeIf { it.size <= maxBytes } }) { HaydnErrorCopy.LARGE_FILE }
    } finally {
        bitmap.recycle()
    }
}

private fun Bitmap.compressed(format: Bitmap.CompressFormat, quality: Int): ByteArray =
    ByteArrayOutputStream().also { check(compress(format, quality, it)) }.toByteArray()

private const val ICON_SIDE = 256

/** The middle of a picture as a small square, with nothing but the picture in it. */
fun squareIcon(picture: ByteArray): ByteArray = smallSquare(picture, listOf(ICON_SIDE), MAX_SPACE_ICON_BYTES)

/** Small enough for a message. */
fun profilePicture(picture: ByteArray): ByteArray = smallSquare(picture, listOf(192, 160, 128, 96), EventKind.Profile.MAX_PICTURE_BYTES)

/** Finds the highest quality in [low]..[high] for which [encode] returns a result that fits, via binary search. */
internal fun pickBestQuality(low: Int = 30, high: Int = 85, encode: (Int) -> ByteArray?): ByteArray? {
    var lo = low
    var hi = high
    var best: ByteArray? = null
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        val candidate = encode(mid)
        if (candidate != null) {
            best = candidate
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return best
}

private fun smallSquare(picture: ByteArray, sides: List<Int>, mostBytes: Int): ByteArray {
    val whole = requireNotNull(decodePhoto(picture, side = 1024, isOwn = true)) { "This image can't be read." }
    val side = minOf(whole.width, whole.height)
    val square = Bitmap.createBitmap(whole, (whole.width - side) / 2, (whole.height - side) / 2, side, side)
    @Suppress("DEPRECATION")
    val webp = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
    return try {
        sides.firstNotNullOf { size ->
            val small = Bitmap.createScaledBitmap(square, size, size, true)
            pickBestQuality(30, 85) { quality -> small.compressed(webp, quality).takeIf { it.size <= mostBytes } }
                .also { if (small !== square) small.recycle() }
        }
    } finally {
        setOf(whole, square).forEach { it.recycle() }
    }
}
