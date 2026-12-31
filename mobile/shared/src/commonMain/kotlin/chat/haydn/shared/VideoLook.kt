package chat.haydn.shared

import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/** What a chat shows of a video before it is loaded. It is inside of the message, so no server has it. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class VideoLook(
    val seconds: Int,
    /** A small picture as Base64. Null if the sender's phone couldn't make one. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val still: String? = null,
) {
    fun validate() {
        require(seconds in 0..MOST_SECONDS) { "invalid length of a video" }
        still?.let { require(it.length in 4..MOST_STILL_LENGTH && it.all { c -> c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "+/=" }) { "invalid picture of a video" } }
    }

    companion object {
        const val MOST_SECONDS = 7 * 86_400
        /** Together with everything else in the message it stays below 8 KB, the next smaller size a message can have. */
        const val MOST_STILL_BYTES = 4_200
        const val MOST_STILL_LENGTH = (MOST_STILL_BYTES + 2) / 3 * 4
    }
}

/** "0:07", "12:30" or "1:02:03". */
fun videoTime(seconds: Int): String {
    val (h, m, s) = Triple(seconds / 3600, seconds / 60 % 60, (seconds % 60).toString().padStart(2, '0'))
    return if (h > 0) "$h:${m.toString().padStart(2, '0')}:$s" else "$m:$s"
}

/** The same for a screen reader. */
fun spokenVideoTime(seconds: Int): String = listOf(seconds / 3600 to "hour", seconds / 60 % 60 to "minute", seconds % 60 to "second")
    .filter { it.first > 0 }.joinToString(" ") { (n, what) -> if (n == 1) "1 $what" else "$n ${what}s" }.ifEmpty { "0 seconds" }

/**
 * How the pictures of a video are written. [worth]: how many bits of H.264 look as good as one of these. Measured with the
 * same hardware writing real videos in both: 4.5 million of HEVC looked as good as 6 million of H.264, or better.
 */
internal enum class VideoKind(val worth: Double, /** Every phone from Android 9 on can play it. */ val playsEverywhere: Boolean) {
    H264(1.0, true), HEVC(4 / 3.0, true),
    /** With 10 bits for each color, or HDR. */
    HEVC_OTHER(4 / 3.0, false), OTHER(1.0, false);

    /** When it can't stay as it is anyway. */
    val rewritten get() = when (this) {
        H264 -> OTHER
        HEVC -> HEVC_OTHER
        else -> this
    }
}

/** 1 is "Main" with 8 bits, the one that every phone can play. [start] is what an encoder says about its format. Null if that isn't in there. */
internal fun hevcProfile(start: ByteArray): Int? {
    for (i in 0..start.size - 7) {
        val isUnit = start[i].toInt() == 0 && start[i + 1].toInt() == 0 && start[i + 2].toInt() == 1
        if (isUnit && (start[i + 3].toInt() shr 1 and 0x3f) == 33) return start[i + 6].toInt() and 0x1f
    }
    return null
}

/** How a video is made smaller. */
internal class VideoPlan(val width: Int, val height: Int, val bitsPerSecond: Int)

/**
 * Room for a video in a chat. One that is a bit too long for it with [BITS_PER_SECOND] gets fewer, so that it can wait on the
 * servers. If it still doesn't fit, it goes from phone to phone as good as it can be, or not at all if it [mustFit].
 */
class VideoRoom(val bytes: Long, val mustFit: Boolean)

/** All of these are for H.264. Measured with real videos at 1080p: 6 million look like the original, and with the 2 million at 720p from before everybody saw a difference. */
private const val BITS_PER_SECOND = 6_000_000L
/** Below this, fewer pixels look better. */
private const val BITS_FOR_1080 = 3_500_000L
private const val FEWEST_BITS = 3_000_000L
private const val FEWEST_BITS_TO_FIT = 1_800_000L
private const val SOUND_BITS = 200_000L

private fun bitsFor(seconds: Double, room: VideoRoom?, to: VideoKind): Long {
    if (room == null || seconds <= 0) return BITS_PER_SECOND
    // Encoders don't hit it exactly.
    val fits = ((room.bytes * 8 * 0.92 / seconds - SOUND_BITS) * to.worth).toLong()
    val fewest = if (room.mustFit) FEWEST_BITS_TO_FIT else FEWEST_BITS
    return if (fits >= fewest) min(BITS_PER_SECOND, fits) else if (room.mustFit) fewest else BITS_PER_SECOND
}

/** Null if it is small already. [bitsPerSecond] of the whole file, 0 if that isn't known. [to] is how the smaller one is written. */
internal fun videoPlan(
    width: Int, height: Int, bitsPerSecond: Long, from: VideoKind, seconds: Double = 0.0, room: VideoRoom? = null, to: VideoKind = VideoKind.H264,
): VideoPlan? {
    require(width > 0 && height > 0)
    val most = bitsFor(seconds, room, to)
    val has = (bitsPerSecond * from.worth).toLong()
    val (long, short) = if (most >= BITS_FOR_1080) 1920 to 1080 else 1280 to 720
    val scale = min(1.0, min(long.toDouble() / max(width, height), short.toDouble() / min(width, height)))
    fun side(length: Int) = max(16, (length * scale / 2 + 0.001).toInt() * 2)
    val (w, h) = side(width) to side(height)
    // Half of the pixels need more than half of the bits.
    val rate = min(most, (BITS_PER_SECOND * (w.toDouble() * h / (1920 * 1080)).pow(0.75)).toLong()).coerceAtLeast(300_000L)
    val fits = room == null || seconds <= 0 || bitsPerSecond * seconds / 8 <= room.bytes || !room.mustFit && most == BITS_PER_SECOND
    if (scale == 1.0 && from.playsEverywhere && fits && has in 1..rate * 3 / 2) return null
    // More than the original has can't make it any better.
    return VideoPlan(w, h, ((if (has > 0) min(rate, max(300_000L, has)) else rate) / to.worth).toInt())
}

/** Which frames stay when there are more than 30 in a second. */
internal class FrameChoice(private val apartUs: Long = 1_000_000L / 30 - 4_000) {
    private var lastUs = Long.MIN_VALUE
    /** Those before 0 were cut off by whoever trimmed the video. */
    fun keeps(atUs: Long): Boolean {
        if (atUs < 0 || lastUs != Long.MIN_VALUE && atUs - lastUs < apartUs) return false
        lastUs = atUs
        return true
    }
}
