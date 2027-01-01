package chat.haydn.shared

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.util.Log
import java.io.ByteArrayOutputStream

/** Writes progressive JPEGs with jpegli: about a sixth smaller than Android's, and a blurry picture is there long before the
 * whole file. Only writes. Photos of other people are opened by Android. See core/haydn-photo. */
internal object PhotoWriter {
    @Volatile internal var logs = false
    private fun say(text: String, error: Throwable? = null) {
        if (logs) Log.w("HaydnPhoto", text, error)
    }

    private val isLoaded by lazy {
        runCatching { System.loadLibrary("haydn_photo") }.onFailure { say("No library for photos, Android writes them", it) }.isSuccess
    }

    /** Null if it doesn't work here. Then Android has to write the photo. */
    fun jpeg(bitmap: Bitmap, quality: Int, fullColor: Boolean): ByteArray? {
        if (!isLoaded || !isSound(bitmap)) return null
        val written = runCatching { write(bitmap, bitmap.allocationByteCount, quality, fullColor, requireNotNull(profile(bitmap.colorSpace)) { "no color profile" }) }
            .onFailure { say("A photo couldn't be written, Android writes it", it) }.getOrNull()
        return written?.takeIf { it.isPictureOf(bitmap.width, bitmap.height) }.also { if (it == null) say("Android writes this photo") }
    }

    private fun isSound(bitmap: Bitmap): Boolean = !bitmap.isRecycled && bitmap.config == Bitmap.Config.ARGB_8888 &&
        isSoundPicture(bitmap.width, bitmap.height, bitmap.rowBytes, bitmap.allocationByteCount)

    private fun ByteArray.isPictureOf(width: Int, height: Int): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(this, 0, size, bounds)
        return bounds.outWidth == width && bounds.outHeight == height
    }

    /** What the colors mean, for photos with more than the usual ones. Android only gives it away inside a JPEG. Empty for sRGB, null if unknown. */
    private fun profile(space: ColorSpace?): ByteArray? {
        if (space == null || space.isSrgb) return ByteArray(0)
        val dot = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888, false, space)
        val jpeg = ByteArrayOutputStream().also { check(dot.compress(Bitmap.CompressFormat.JPEG, 90, it)) }.toByteArray()
        return jpegProfile(jpeg)
    }

    private external fun write(bitmap: Bitmap, bytes: Int, quality: Int, fullColor: Boolean, profile: ByteArray): ByteArray?
}
