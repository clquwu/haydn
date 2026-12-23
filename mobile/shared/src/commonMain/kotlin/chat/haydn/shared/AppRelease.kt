package chat.haydn.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A release of this app, as the signed release file describes it. */
@Serializable
data class AppRelease(
    @SerialName("version_code") val versionCode: Long,
    val version: String,
    /** Older apps than this should not be used any more. */
    @SerialName("min_version_code") val minVersionCode: Long = 0,
    @SerialName("made_at_ms") val madeAtMs: Long,
    val file: String,
    val size: Long,
    val sha256: String,
    val notes: String = "",
    /** Servers to try after the user's own ones. */
    val servers: List<String> = emptyList(),
) {
    fun isNeededFor(installed: Long): Boolean = installed < minVersionCode

    /**
     * When a phone starts to offer it. Spread over a day, so not everyone downloads at once.
     * [seed] is any number that stays the same on one phone.
     */
    fun offeredFromMs(seed: Long): Long = madeAtMs + (seed xor versionCode * 0x5DEECE66DL).mod(SPREAD_MS)

    /** When this phone offers it. "Later" for one release doesn't put off a newer one that is needed. */
    fun offeredFromMs(seed: Long, installed: Long, laterUntilMs: Long, laterVersion: Long): Long {
        val needed = isNeededFor(installed)
        return maxOf(if (needed) 0 else offeredFromMs(seed), if (needed && laterVersion != versionCode) 0 else laterUntilMs)
    }

    companion object {
        const val SPREAD_MS: Long = 24 * 3_600_000L
        const val MAX_BYTES: Long = 400L * 1024 * 1024
        private val json = Json { ignoreUnknownKeys = true }
        private val FILE = Regex("[a-z0-9][a-z0-9.-]{0,79}")
        private val HASH = Regex("[0-9a-f]{64}")

        /** Reads a release file whose signature was already checked. Null if it makes no sense. */
        fun parse(text: String): AppRelease? = runCatching { json.decodeFromString<AppRelease>(text) }.getOrNull()?.takeIf {
            it.versionCode > 0 && it.minVersionCode <= it.versionCode && it.size in 1..MAX_BYTES &&
                FILE.matches(it.file) && HASH.matches(it.sha256)
        }
    }
}
