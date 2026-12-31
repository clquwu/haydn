package chat.haydn.shared

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

class SmallerPhoto(val bytes: ByteArray, val mimeType: String, val extension: String)

/** Looks the same and takes much less, with nothing but the picture in it. Null if [photo] is best sent as it is. */
suspend fun smallerPhoto(photo: ByteArray, mimeType: String): SmallerPhoto? = withContext(Dispatchers.Default) {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(photo, 0, photo.size, bounds)
    if (!canBeSmaller(photo, mimeType, bounds.outWidth, bounds.outHeight)) return@withContext null
    val bitmap = decodePhoto(photo, side = SMALLER_PHOTO_SIDE, isOwn = true) ?: return@withContext null
    try {
        // Otherwise newer phones add a second picture for bright screens.
        if (Build.VERSION.SDK_INT >= 34) bitmap.gainmap = null
        // A JPEG would be black where nothing is.
        val seeThrough = bitmap.hasAlpha() && bitmap.isSeeThrough()
        @Suppress("DEPRECATION")
        val format = if (!seeThrough) Bitmap.CompressFormat.JPEG
            else if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
        var smaller = ByteArray(0)
        // Nearly always the first one. The others are for what would be too large to send.
        for (quality in listOf(PHOTO_QUALITY, 70, 60)) {
            currentCoroutineContext().ensureActive()
            val fullColor = needsFullColor(photo)
            val better = if (seeThrough) null
                else PhotoWriter.jpeg(bitmap, quality - PHOTO_QUALITY + (if (fullColor) FULL_COLOR_QUALITY else JPEGLI_QUALITY), fullColor)
            smaller = better ?: ByteArrayOutputStream().also { check(bitmap.compress(format, quality, it)) }.toByteArray()
            if (smaller.size <= MAX_FILE_BYTES) break
        }
        if (!isWorthIt(photo.size, smaller.size)) null
        else if (seeThrough) SmallerPhoto(smaller, "image/webp", "webp") else SmallerPhoto(smaller, "image/jpeg", "jpg")
    } finally {
        bitmap.recycle()
    }
}

/** Many pictures could have see-through places and have none. */
private fun Bitmap.isSeeThrough(): Boolean {
    val row = IntArray(width)
    for (y in 0 until height) {
        getPixels(row, 0, width, 0, y, width, 1)
        if (row.any { it ushr 24 != 0xFF }) return true
    }
    return false
}
