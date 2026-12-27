package chat.haydn.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A file of a post, as its hub knows it: the ID is the hash of what the hub has, and [info] is a [SpaceFileInfo]. */
@Serializable
data class SpacePostFile(val id: String, val size: Long, val info: String = "")

/** What the author's phone notes about a file. Whoever can read the channel can read this too, and so can the hub. */
@Serializable
data class SpaceFileInfo(
    val key: String,
    val name: String = "",
    val mime: String = "",
    val bytes: Long = 0,
    @SerialName("voice_ms") val voiceMs: Int? = null,
    /** A small copy of a photo, which is another file of the same post. */
    val preview: Preview? = null,
) {
    @Serializable
    data class Preview(val id: String, val key: String)

    fun encode(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val HASH = Regex("[0-9a-f]{64}")

        /** Null if another phone wrote something else there. */
        fun of(file: SpacePostFile): SpaceFileInfo? = runCatching { json.decodeFromString(serializer(), file.info) }.getOrNull()?.takeIf {
            HASH.matches(file.id) && HASH.matches(it.key) && it.bytes >= 0 && (it.voiceMs ?: 1) in 1..MAX_VOICE_MS
        }?.let { info -> if (info.preview?.run { HASH.matches(id) && HASH.matches(key) } == false) info.copy(preview = null) else info }

        private const val MAX_VOICE_MS = 30 * 60 * 1000
    }
}

/** A channel, where a chat's ID is expected: files and voice notes are chosen, sent and opened in the same way. */
data class SpaceChat(val spaceId: String, val channelId: String) {
    val id: String get() = "$PREFIX$spaceId:$channelId"

    companion object {
        private const val PREFIX = "space:"

        fun of(id: String): SpaceChat? {
            if (!id.startsWith(PREFIX)) return null
            val parts = id.removePrefix(PREFIX).split(':')
            return if (parts.size == 2 && parts.none { it.isEmpty() }) SpaceChat(parts[0], parts[1]) else null
        }
    }
}

/** The file of a post, as a chat would have it. Haydn sends one with each post. */
fun List<SpacePostFile>.attached(eventId: String, atMs: Long, fromMe: Boolean = false): BetaMessage? = firstNotNullOfOrNull { file ->
    val info = SpaceFileInfo.of(file) ?: return@firstNotNullOfOrNull null
    val message = BetaMessage(eventId, fromMe = fromMe, senderName = null, createdAtMs = atMs, timeLabel = "")
    if (info.voiceMs != null) message.copy(voiceDurationMs = info.voiceMs, voiceObjectIdHex = file.id, voiceKeyHex = info.key, voiceSha256Hex = file.id)
    else message.copy(
        fileName = safeAttachmentName(info.name), fileMimeType = info.mime.take(128), fileSizeLabel = sizeLabel(info.bytes),
        // Then nothing looks for a preview like those in chats. [previewOf] has this one.
        isSmallPhoto = true, fileObjectIdHex = file.id, fileKeyHex = info.key, fileSha256Hex = file.id,
    )
}

/** The same message with the small copy of its photo, for the list. */
fun List<SpacePostFile>.previewOf(attached: BetaMessage): BetaMessage {
    val preview = firstOrNull { it.id == attached.fileObjectIdHex }?.let(SpaceFileInfo::of)?.preview?.takeIf { small -> any { it.id == small.id } }
    return if (preview == null) attached else attached.copy(fileObjectIdHex = preview.id, fileSha256Hex = preview.id, fileKeyHex = preview.key)
}

/** For a line about the message, such as in a quote. */
fun BetaMessage.attachmentLabel(): String = if (voiceDurationMs != null) "Voice note" else imageLabel() ?: fileName ?: "File"
