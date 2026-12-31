package chat.haydn.shared

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.concurrent.thread

private const val STILL_SIDE = 240

/** Reads bytes that somebody else still needs. */
internal class LentBytes(private val bytes: ByteArray) : MediaDataSource() {
    override fun getSize() = bytes.size.toLong()
    override fun close() = Unit
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position !in bytes.indices) return -1
        val count = minOf(size, bytes.size - position.toInt())
        System.arraycopy(bytes, position.toInt(), buffer, offset, count)
        return count
    }
}

/** What the message says about a video. Null if this phone can't read it. */
internal fun videoLook(video: ByteArray): VideoLook? = look { setDataSource(LentBytes(video)) }

fun videoLook(video: VideoFile): VideoLook? = look { setDataSource(video.descriptor, 0, video.size) }

private fun look(open: MediaMetadataRetriever.() -> Unit): VideoLook? = retrieving(STILL_SIDE, open, { seconds() }) { seconds, frame, _ ->
    val still = frame?.let { picture ->
        @Suppress("DEPRECATION")
        val webp = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
        listOf(60, 40, 25, 10, 0).firstNotNullOfOrNull { quality ->
            ByteArrayOutputStream().also { picture.compress(webp, quality, it) }.toByteArray().takeIf { it.size in 1..VideoLook.MOST_STILL_BYTES }
        }.also { picture.recycle() }
    }
    VideoLook(seconds, still?.let { Base64.encodeToString(it, Base64.NO_WRAP) })
}

/** One that the user chose. Without a [still] if it took too long. */
class ChosenVideo(val still: Bitmap?, val seconds: Int, val hadPlace: Boolean)

/** Null if this phone can't read it. */
fun chosenVideo(context: Context, video: Uri): ChosenVideo? = retrieving(
    512, { setDataSource(context, video) }, { seconds() to (extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION) != null) },
) { (seconds, hadPlace), frame, isLate -> if (frame == null && !isLate) null else ChosenVideo(frame, seconds, hadPlace) }

/** [make] gets what [read] found and a picture, or null and whether it was only too slow. Null if this phone can't read the video. */
private fun <K : Any, T> retrieving(
    side: Int, open: MediaMetadataRetriever.() -> Unit, read: MediaMetadataRetriever.() -> K, make: (known: K, frame: Bitmap?, isLate: Boolean) -> T?,
): T? = withoutWaitingLong(work = { know: (K) -> Unit ->
    val retriever = MediaMetadataRetriever()
    try {
        retriever.open()
        know(retriever.read())
        retriever.frame(side)
    } finally {
        runCatching { retriever.release() }
    }
}, make = make)

/** An HDR video can take an old phone much longer, or forever. Then the video goes on without a picture. */
private const val LONGEST_STILL_MS = 5_000L

/**
 * [work] first says what it knows quickly, and then returns what may take long. Nothing can stop Android once it looks for a
 * picture. So [work] has a thread of its own, which may end later than everything else and has to clean up itself.
 */
internal fun <K : Any, S : Any, T> withoutWaitingLong(
    longestMs: Long = LONGEST_STILL_MS, work: (know: (K) -> Unit) -> S?, make: (known: K, slow: S?, isLate: Boolean) -> T?,
): T? {
    val known = CompletableFuture<K?>()
    val slow = CompletableFuture<S?>()
    thread(name = "haydn-video-still") {
        try {
            slow.complete(work { known.complete(it) })
        } catch (_: Exception) {
        } finally {
            // Does nothing if they are known.
            known.complete(null)
            slow.complete(null)
        }
    }
    val found = known.get() ?: return null
    var isLate = false
    val result = try {
        slow.get(longestMs, TimeUnit.MILLISECONDS)
    } catch (_: TimeoutException) {
        isLate = true
        null
    }
    return runCatching { make(found, result, isLate) }.getOrNull()
}

private fun MediaMetadataRetriever.number(key: Int) = extractMetadata(key)?.toLongOrNull() ?: 0L

private fun MediaMetadataRetriever.seconds() =
    ((number(MediaMetadataRetriever.METADATA_KEY_DURATION) + 500) / 1000).coerceIn(0, VideoLook.MOST_SECONDS.toLong()).toInt()

/** The very first one is often black. */
private fun MediaMetadataRetriever.frame(side: Int): Bitmap? {
    val width = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
    val height = number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
    if (width !in 1..16_384 || height !in 1..16_384) return null
    val atUs = minOf(1_000L, number(MediaMetadataRetriever.METADATA_KEY_DURATION) / 3) * 1000
    // It turns the picture first and keeps its shape, so both sides may be the same.
    return getScaledFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, side, side)
}
