package chat.haydn.shared

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.modules.SerializersModule

const val MAX_VOICE_NOTE_MS = 30 * 60_000

/**
 * Versioned encrypted application event carried inside Coppice opaque payload bytes.
 * Never carries a trusted author claim — author identity is always resolved from
 * the authenticated Coppice member binding.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class HaydnEvent(
    val version: Int = HaydnConstants.EVENT_ENVELOPE_VERSION,
    @SerialName("event_id") val eventIdHex: String,
    @SerialName("created_at_ms") val createdAtMs: Long,
    @SerialName("expires_at_ms") val expiresAtMs: Long? = null,
    val kind: EventKind,
    /**
     * For a kind that came after the first release: set it when people miss something if their app can't show it.
     * An app that doesn't know the kind then says so. Without it, the event is skipped quietly.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val important: Boolean = false,
    /** The number of this message in the chat, among those of its sender. See [MessageCounts]. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val number: Long? = null,
    /** Instead of [number], for everything that nobody would miss: how many were numbered before. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("numbers_before") val numbersBefore: Long? = null,
    /** Up to which number the sender's phone has all messages of the other person. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val have: Long = 0,
) {
    fun validate() {
        require(version == HaydnConstants.EVENT_ENVELOPE_VERSION) {
            "Unsupported HaydnEvent version: $version"
        }
        require(eventIdHex.length == 32 && eventIdHex.all { it in '0'..'9' || it in 'a'..'f' }) {
            "event_id must be 32 lowercase hex chars"
        }
        require(eventIdHex != "0".repeat(32)) { "event_id must be non-zero" }
        // Audit R5-L02: match Rust unsigned timestamp bounds
        require(createdAtMs >= 0L) { "created_at_ms must be non-negative" }
        expiresAtMs?.let { require(it >= 0L) { "expires_at_ms must be non-negative" } }
        require((number ?: 1L) in 1..MOST_NUMBERS && (numbersBefore ?: 0L) in 0..MOST_NUMBERS && have in 0..MOST_NUMBERS) { "invalid number" }
        when (kind) {
            is EventKind.Unknown, is EventKind.Typing, is EventKind.HowFar -> Unit
            is EventKind.Text -> {
                val len = kind.body.encodeToByteArray().size
                require(len in 1..MAX_TEXT_BODY_BYTES) { "text body must be 1..$MAX_TEXT_BODY_BYTES bytes" }
                kind.replyToHex?.let { require(isNonZeroHex32(it)) { "invalid reply_to hex" } }
            }
            is EventKind.Reaction -> {
                require(isNonZeroHex32(kind.targetIdHex))
                kind.emoji?.let { require(it.isNotEmpty() && it.encodeToByteArray().size <= 32) }
            }
            is EventKind.Edit -> {
                require(isNonZeroHex32(kind.targetIdHex)) { "invalid edit" }
                require(kind.body.isNotBlank() && kind.body.encodeToByteArray().size <= MAX_TEXT_BODY_BYTES) { "text body must be 1..$MAX_TEXT_BODY_BYTES bytes" }
            }
            is EventKind.Delete -> require(isNonZeroHex32(kind.targetIdHex)) { "invalid deletion" }
            is EventKind.SendAgain -> require(kind.numbers.size in 1..MOST_ASKED && kind.numbers.all { it in 1..MOST_NUMBERS }) { "invalid question" }
            is EventKind.NotComing -> require(kind.numbers.size in 1..MOST_ASKED && kind.numbers.all { it in 1..MOST_NUMBERS }) { "invalid answer" }
            is EventKind.ReadReceipt -> require(isNonZeroHex32(kind.upToIdHex)) { "invalid read receipt" }
            is EventKind.VoiceNote -> {
                require(kind.durationMs in 1..MAX_VOICE_NOTE_MS) { "voice note duration out of bounds" }
                require(kind.waveform.size <= 256 && kind.waveform.all { it in 0..255 }) {
                    "voice note waveform out of bounds"
                }
                kind.caption?.let { require(it.encodeToByteArray().size <= 2048) }
                require(kind.sizeBytes in 1..EventKind.FileOffer.MAX_BYTES) { "invalid size of a voice note" }
                kind.objectRef.validate()
            }
            is EventKind.FileCard -> validate(kind)
            is EventKind.ViewOnce -> {
                validate(kind.photo)
                require(kind.photo.mimeType.startsWith("image/")) { "only photos can be viewed once" }
            }
            is EventKind.Opened -> require(isNonZeroHex32(kind.targetIdHex)) { "invalid opened photo" }
            is EventKind.CallOffer -> {
                require(isNonZeroHex32(kind.callIdHex))
                require(kind.sdp.isNotEmpty() && kind.sdp.encodeToByteArray().size <= MAX_TEXT_BODY_BYTES)
            }
            is EventKind.CallAnswer -> {
                require(isNonZeroHex32(kind.callIdHex))
                require(kind.sdp.isNotEmpty() && kind.sdp.encodeToByteArray().size <= MAX_TEXT_BODY_BYTES)
            }
            is EventKind.CallIce -> {
                require(isNonZeroHex32(kind.callIdHex))
                require(
                    kind.candidate.isNotEmpty() &&
                        kind.candidate.encodeToByteArray().size <= 4096 &&
                        kind.sdpMid.encodeToByteArray().size <= 128,
                )
            }
            is EventKind.FileOffer -> {
                require(isNonZeroHex32(kind.transferIdHex) && listOf(kind.objectId, kind.ciphertextSha256Hex).all(Regex("^[0-9a-f]{64}$")::matches)) { "invalid file offer" }
                require(kind.sizeBytes in 1..EventKind.FileOffer.MAX_BYTES) { "invalid size of an offered file" }
                require(kind.sdp.isNotEmpty() && kind.sdp.encodeToByteArray().size <= MAX_TEXT_BODY_BYTES)
            }
            is EventKind.FileAnswer -> {
                require(isNonZeroHex32(kind.transferIdHex))
                require(kind.sdp.encodeToByteArray().size <= MAX_TEXT_BODY_BYTES)
            }
            is EventKind.LargeFile -> {
                validateFile(kind.displayName, kind.mimeType, kind.sizeBytes, kind.caption)
                require(HEX64.matches(kind.fileId) && HEX64.matches(kind.keyHex) && kind.sizeBytes <= LargeFileFormat.MOST_BYTES) { "invalid large file" }
                require(if (kind.sizeBytes <= LargeFileFormat.MOST_ON_SERVERS) kind.listHash?.let(HEX64::matches) == true else kind.listHash == null) { "invalid list of a large file" }
                require(areFileServers(kind.servers)) { "invalid servers of a large file" }
                kind.video?.validate()
            }
            is EventKind.LargeFileStored -> require(HEX64.matches(kind.fileId) && kind.servers.isNotEmpty() && areFileServers(kind.servers)) { "invalid large file" }
            is EventKind.LargeFileWant -> require(HEX64.matches(kind.fileId) && kind.have.length <= LargeFileWantLimits.MOST_HEX && kind.have.all { it in '0'..'9' || it in 'a'..'f' }) { "invalid large file" }
            is EventKind.LargeFilePass -> require(HEX64.matches(kind.fileId) && areFileServers(listOf(kind.server))) { "invalid large file" }
            is EventKind.LargeFileLater -> require(HEX64.matches(kind.fileId) && kind.atMs > 0) { "invalid large file" }
            is EventKind.LargeFileReady -> require(HEX64.matches(kind.fileId)) { "invalid large file" }
            is EventKind.LargeFileGot -> require(HEX64.matches(kind.fileId)) { "invalid large file" }
            is EventKind.FileLost -> require(HEX64.matches(kind.fileId)) { "invalid file" }
            is EventKind.FileAgain -> require(HEX64.matches(kind.fileId) && kind.servers.isNotEmpty() && areFileServers(kind.servers)) { "invalid file" }
            is EventKind.LargeFileOffer -> {
                require(isNonZeroHex32(kind.transferIdHex) && HEX64.matches(kind.fileId)) { "invalid file offer" }
                require(kind.sdp.isNotEmpty() && kind.sdp.encodeToByteArray().size <= MAX_TEXT_BODY_BYTES)
            }
            is EventKind.CallEnd -> {
                require(isNonZeroHex32(kind.callIdHex))
                require(kind.reason.isNotEmpty() && kind.reason.encodeToByteArray().size <= 64)
            }
            is EventKind.DisappearingTimer -> require(DisappearingMessages.isValidTimer(kind.seconds)) {
                "invalid disappearing timer"
            }
            is EventKind.Profile -> require(
                kind.displayName == kind.displayName.trim() && kind.displayName.isNotEmpty() &&
                    DisplayNamePolicy.fits(kind.displayName) && kind.displayName.none(DisplayNamePolicy::isInvisibleControl) &&
                    (kind.picture?.length ?: 0) <= EventKind.Profile.MAX_PICTURE_LENGTH,
            ) { "invalid profile" }
            is EventKind.ChatServers -> require(kind.servers.size in 1..2 && kind.servers.all { it.length in 8..300 } && kind.revision > 0) {
                "invalid chat servers"
            }
            is EventKind.GroupKeys -> {
                require((listOf(kind.groupId, kind.key, kind.slot) + kind.boxes.flatMap { listOf(it.id, it.token) }).all(HEX64::matches)) { "invalid key of a group" }
                require(kind.boxes.size in 1..4 && kind.boxes.all { it.server.length in 8..300 && it.from >= 0 } && kind.number > 0 && kind.ownerKey.length in 1..200)
                require(kind.title.isNotBlank() && kind.title.encodeToByteArray().size <= 64)
                require(kind.older.orEmpty().let { older -> older.size <= GroupBoxFormat.MOST_OLDER_KEYS && older.all { HEX64.matches(it.key) && it.number in 1 until kind.number } }) { "invalid older key of a group" }
            }
            is EventKind.GroupAsk -> {
                require(HEX64.matches(kind.groupId) && kind.has?.let(HEX64::matches) != false)
                kind.list?.let { require(HEX64.matches(it.key) && it.number >= 0 && it.ownerKey.length in 1..200) }
            }
            is EventKind.GroupRing -> require(isNonZeroHex32(kind.callIdHex))
            is EventKind.GroupJoin -> require(isNonZeroHex32(kind.callIdHex))
        }
    }

    private fun isNonZeroHex32(s: String): Boolean =
        s.length == 32 && s.all { it in '0'..'9' || it in 'a'..'f' } && s != "0".repeat(32)

    fun encode(): ByteArray {
        validate()
        require(kind != EventKind.Unknown) { "an event needs a kind" }
        val encoded = EventJson.encodeToString(this).encodeToByteArray()
        return padEventJson(encoded)
    }

    private fun validate(kind: EventKind.FileCard) {
        validateFile(kind.displayName, kind.mimeType, kind.sizeBytes, kind.caption)
        // Phones have all of it in memory.
        require(kind.sizeBytes <= EventKind.FileOffer.MAX_BYTES && kind.width in 0..MOST_PIXELS_WIDE && kind.height in 0..MOST_PIXELS_WIDE) { "invalid size of a file" }
        kind.video?.validate()
        kind.objectRef.validate()
    }

    private fun validateFile(displayName: String, mimeType: String, sizeBytes: Long, caption: String?) {
        require(
            displayName.isNotEmpty() &&
                displayName != "." &&
                displayName.encodeToByteArray().size <= 255 &&
                !displayName.contains('/') &&
                !displayName.contains('\\') &&
                !displayName.contains('\u0000') &&
                !displayName.contains("..") &&
                displayName.none(DisplayNamePolicy::isInvisibleControl) &&
                mimeType.isNotEmpty() &&
                mimeType.encodeToByteArray().size <= 128 &&
                sizeBytes > 0,
        ) { "invalid file card metadata" }
        caption?.let { require(it.isNotBlank() && it.encodeToByteArray().size <= MAX_CAPTION_BYTES) { "invalid text with a file" } }
    }

    private fun areFileServers(servers: List<String>) = servers.size <= HaydnConstants.MAX_MEDIA_COPIES && servers.all { it.length in 8..300 }

    companion object {
        const val MAX_TEXT_BODY_BYTES: Int = 28 * 1024
        const val MAX_CAPTION_BYTES: Int = 8 * 1024
        private const val MOST_PIXELS_WIDE = 100_000
        const val MAX_TRANSPORT_EVENT_BYTES: Int = 32 * 1024
        private const val MOST_NUMBERS = 1L shl 48
        val EVENT_PAD_MAGIC: ByteArray = byteArrayOf(0x48, 0x50, 0x44, 0x31) // "HPD1"
        val EVENT_PAD_BUCKETS: IntArray = intArrayOf(512, 2048, 8192, MAX_TRANSPORT_EVENT_BYTES)

        private val HEX64 = Regex("^[0-9a-f]{64}$")
        internal val EventJson = Json {
            // Newer apps may say more. Refusing that would make their messages vanish here without a trace.
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
            serializersModule = SerializersModule {
                polymorphicDefaultDeserializer(EventKind::class) { EventKind.Unknown.serializer() }
            }
        }

        internal fun padEventJson(jsonBytes: ByteArray): ByteArray {
            val totalNeeded = 8 + jsonBytes.size
            val bucket = EVENT_PAD_BUCKETS.firstOrNull { it >= totalNeeded }
                ?: throw IllegalArgumentException(
                    // Line breaks and quotation marks take twice the room.
                    "text body must be shorter, these are ${jsonBytes.size} bytes",
                )
            val out = ByteArray(bucket)
            EVENT_PAD_MAGIC.copyInto(out, 0)
            val len = jsonBytes.size
            out[4] = ((len ushr 24) and 0xFF).toByte()
            out[5] = ((len ushr 16) and 0xFF).toByte()
            out[6] = ((len ushr 8) and 0xFF).toByte()
            out[7] = (len and 0xFF).toByte()
            jsonBytes.copyInto(out, 8)
            return out
        }

        private fun unpadEventJson(bytes: ByteArray): ByteArray {
            // Any other size would tell servers how long a message is.
            require(bytes.size in EVENT_PAD_BUCKETS && EVENT_PAD_MAGIC.indices.all { bytes[it] == EVENT_PAD_MAGIC[it] }) {
                "event (${bytes.size} B) isn't padded"
            }
            val jsonLen = ((bytes[4].toInt() and 0xFF) shl 24) or
                ((bytes[5].toInt() and 0xFF) shl 16) or
                ((bytes[6].toInt() and 0xFF) shl 8) or
                (bytes[7].toInt() and 0xFF)
            require(jsonLen in 1..bytes.size - 8) { "invalid padded event length" }
            val end = 8 + jsonLen
            for (i in end until bytes.size) {
                require(bytes[i] == 0.toByte()) { "non-zero event padding bytes" }
            }
            return bytes.copyOfRange(8, end)
        }

        fun decode(bytes: ByteArray): HaydnEvent {
            // Audit R8-L03: enforce shared 32 KiB transport ceiling BEFORE UTF-8/JSON parsing!
            require(bytes.size <= MAX_TRANSPORT_EVENT_BYTES) {
                "wire event (${bytes.size} B) exceeds transport ceiling ($MAX_TRANSPORT_EVENT_BYTES B)"
            }
            val jsonBytes = unpadEventJson(bytes)
            // Audit R5-L02: strict UTF-8 decoding (reject invalid byte sequences instead of U+FFFD replacement!)
            val json = EventJson.parseToJsonElement(jsonBytes.decodeToString(throwOnInvalidSequence = true)).jsonObject
            val known = runCatching { EventJson.decodeFromJsonElement<HaydnEvent>(json).also { it.validate() } }.getOrNull()
            return known ?: fromNewerApp(json)
        }

        /** These say nothing that people would miss. */
        private val QUIET_KINDS = setOf("reaction", "delivery_receipt", "read_receipt", "call_ice", "call_end", "profile", "delete", "typing", "opened", "send_again", "not_coming", "how_far", "group_ask", "group_join", "large_file_stored", "large_file_want", "large_file_ready", "large_file_got", "large_file_offer")

        /**
         * A later version, or values that this app doesn't know in a kind that it does know, like a new group action.
         * Nothing but its existence is shown.
         */
        private fun fromNewerApp(json: JsonObject): HaydnEvent {
            val kind = json["kind"]?.jsonObject?.get("type")?.jsonPrimitive?.content
            val shell = EventJson.decodeFromJsonElement<HaydnEvent>(
                JsonObject(json + mapOf("version" to JsonPrimitive(HaydnConstants.EVENT_ENVELOPE_VERSION), "kind" to JsonObject(mapOf("type" to JsonPrimitive("unknown")))))
            )
            return shell.copy(important = kind != null && kind !in QUIET_KINDS).also { it.validate() }
        }
    }
}

@Serializable
sealed class EventKind {
    /** From a newer app. Never sent. */
    @Serializable
    @SerialName("unknown")
    data object Unknown : EventKind()

    @Serializable
    @SerialName("text")
    data class Text(
        val body: String,
        @SerialName("reply_to") val replyToHex: String? = null,
        /** In a group, the account that sent the message, because two members can use the same ID. */
        @SerialName("reply_to_sender") val replyToSender: String? = null,
    ) : EventKind()

    @Serializable
    @SerialName("reaction")
    data class Reaction(
        @SerialName("target_id") val targetIdHex: String,
        val emoji: String? = null,
        /** The same as [Text.replyToSender]. */
        @SerialName("target_sender") val targetSender: String? = null,
    ) : EventKind()

    /** Somebody is writing. Always with a time when it ends. */
    @Serializable
    @SerialName("typing")
    data object Typing : EventKind()

    /** Nothing but the numbers that every event has. If it [asks], the other phone should answer with the same. */
    @Serializable
    @SerialName("how_far")
    data class HowFar(val asks: Boolean = false) : EventKind()

    /** These messages of the other person never came. */
    @Serializable
    @SerialName("send_again")
    data class SendAgain(val numbers: List<Long>) : EventKind()

    /** Nobody has to wait for these: they were taken back or deleted, disappeared, or are still waiting on the sender's phone. */
    @Serializable
    @SerialName("not_coming")
    data class NotComing(val numbers: List<Long>) : EventKind()

    /** A photo that the other person can open one time. An app that doesn't know this kind says so, instead of keeping the photo. */
    @Serializable
    @SerialName("view_once")
    data class ViewOnce(val photo: FileCard) : EventKind()

    /** One of those was opened, so its sender doesn't need to keep anything of it either. */
    @Serializable
    @SerialName("opened")
    data class Opened(@SerialName("target_id") val targetIdHex: String) : EventKind()

    /** Another text for a message of the same sender. The latest one counts. */
    @Serializable
    @SerialName("edit")
    data class Edit(@SerialName("target_id") val targetIdHex: String, val body: String) : EventKind()

    /** Takes a message of the same sender away from everyone in the chat. */
    @Serializable
    @SerialName("delete")
    data class Delete(@SerialName("target_id") val targetIdHex: String) : EventKind()

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    @SerialName("voice_note")
    data class VoiceNote(
        @SerialName("duration_ms") val durationMs: Int,
        val waveform: List<Int>,
        @SerialName("size_bytes") val sizeBytes: Long,
        @SerialName("object_ref") val objectRef: EncryptedMediaRef,
        val caption: String? = null,
        /** See [FileCard.comesLater]. */
        @SerialName("comes_later") @EncodeDefault(EncodeDefault.Mode.NEVER) val comesLater: Boolean = false,
    ) : EventKind() {
        val file: ChatFile get() = objectRef.run { ChatFile(objectId, keyHex, ciphertextSha256Hex, sizeBytes, mirrors) }
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    @SerialName("file_card")
    data class FileCard(
        @SerialName("display_name") val displayName: String,
        @SerialName("mime_type") val mimeType: String,
        @SerialName("size_bytes") val sizeBytes: Long,
        @SerialName("object_ref") val objectRef: EncryptedMediaRef,
        /** Of a photo, so that its place has the right shape before it is there. */
        @EncodeDefault(EncodeDefault.Mode.NEVER) val width: Int = 0,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val height: Int = 0,
        /** What was written with it. */
        @EncodeDefault(EncodeDefault.Mode.NEVER) val caption: String? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val video: VideoLook? = null,
        /** No server had it yet and the other phone wasn't there. It waits on the sender's phone and comes like a [LargeFile]. */
        @SerialName("comes_later") @EncodeDefault(EncodeDefault.Mode.NEVER) val comesLater: Boolean = false,
    ) : EventKind() {
        val file: ChatFile get() = objectRef.run { ChatFile(objectId, keyHex, ciphertextSha256Hex, sizeBytes, mirrors, width, height) }
    }

    @Serializable
    @SerialName("call_offer")
    data class CallOffer(
        @SerialName("call_id") val callIdHex: String,
        val video: Boolean,
        @SerialName("relay_only") val relayOnly: Boolean,
        val sdp: String,
    ) : EventKind()

    @Serializable
    @SerialName("call_answer")
    data class CallAnswer(
        @SerialName("call_id") val callIdHex: String,
        val video: Boolean,
        @SerialName("relay_only") val relayOnly: Boolean,
        val sdp: String,
    ) : EventKind()

    @Serializable
    @SerialName("call_ice")
    data class CallIce(
        @SerialName("call_id") val callIdHex: String,
        @SerialName("sdp_mid") val sdpMid: String,
        @SerialName("sdp_mline_index") val sdpMlineIndex: Int,
        val candidate: String,
    ) : EventKind()

    @Serializable
    @SerialName("call_end")
    data class CallEnd(
        @SerialName("call_id") val callIdHex: String,
        val reason: String,
    ) : EventKind()

    /** The sender wants to give the other phone an encrypted file without a server. Its key follows with the message, and the list in the file proves what it is. */
    @Serializable
    @SerialName("file_offer")
    data class FileOffer(
        @SerialName("transfer_id") val transferIdHex: String,
        @SerialName("object_id") val objectId: String,
        @SerialName("size_bytes") val sizeBytes: Int,
        @SerialName("ciphertext_sha256_hex") val ciphertextSha256Hex: String,
        val sdp: String,
    ) : EventKind() {
        companion object {
            /** As much as a server takes. */
            const val MAX_BYTES = 8 * 1024 * 1024
        }
    }

    /** A file over 7 MB, see `LargeFiles.kt`. Its parts are on [servers], or come from the sender's phone. */
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    @SerialName("large_file")
    data class LargeFile(
        @SerialName("file_id") val fileId: String,
        @SerialName("display_name") val displayName: String,
        @SerialName("mime_type") val mimeType: String,
        @SerialName("size_bytes") val sizeBytes: Long,
        @SerialName("key_hex") val keyHex: String,
        /** The SHA-256 of the list in its first part. Only a file that is too large for servers has none. */
        @SerialName("list_hash") @EncodeDefault(EncodeDefault.Mode.NEVER) val listHash: String? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val servers: List<String> = emptyList(),
        @EncodeDefault(EncodeDefault.Mode.NEVER) val caption: String? = null,
        /** For a video. */
        @EncodeDefault(EncodeDefault.Mode.NEVER) val video: VideoLook? = null,
    ) : EventKind()

    /** The servers have it now, too. */
    @Serializable
    @SerialName("large_file_stored")
    data class LargeFileStored(@SerialName("file_id") val fileId: String, val servers: List<String>) : EventKind()

    /**
     * The other phone may offer the file now. With [relay] only through a server, because this person hides their IP address.
     * [have]: one bit for each piece that is already here, in hex.
     */
    @Serializable
    @SerialName("large_file_want")
    data class LargeFileWant(
        @SerialName("file_id") val fileId: String,
        val relay: Boolean = false,
        @EncodeDefault(EncodeDefault.Mode.NEVER) val have: String = "",
    ) : EventKind()

    /** The missing pieces are on their way through [server], because one of the two hides their IP address. */
    @Serializable
    @SerialName("large_file_pass")
    data class LargeFilePass(@SerialName("file_id") val fileId: String, val server: String) : EventKind()

    /** The servers pass on no more for this phone today. It goes on at [atMs]. */
    @Serializable
    @SerialName("large_file_later")
    data class LargeFileLater(@SerialName("file_id") val fileId: String, @SerialName("at_ms") val atMs: Long) : EventKind()

    /** The answer to a wish that is no longer new: this phone is there now. */
    @Serializable
    @SerialName("large_file_ready")
    data class LargeFileReady(@SerialName("file_id") val fileId: String) : EventKind()

    /** No server has this file any more. Whoever sent it may bring it again, see [SendAgain]. */
    @Serializable
    @SerialName("file_lost")
    data class FileLost(@SerialName("file_id") val fileId: String) : EventKind()

    /** These servers have it again. */
    @Serializable
    @SerialName("file_again")
    data class FileAgain(@SerialName("file_id") val fileId: String, val servers: List<String>) : EventKind()

    /** It is whole on the other phone, so nobody has to keep it for them. */
    @Serializable
    @SerialName("large_file_got")
    data class LargeFileGot(@SerialName("file_id") val fileId: String) : EventKind()

    /** Connection details for the pieces that are missing. The answer is a [FileAnswer]. */
    @Serializable
    @SerialName("large_file_offer")
    data class LargeFileOffer(
        @SerialName("transfer_id") val transferIdHex: String,
        @SerialName("file_id") val fileId: String,
        val sdp: String,
    ) : EventKind()

    /** An empty [sdp] means not now: the file should go over the servers. */
    @Serializable
    @SerialName("file_answer")
    data class FileAnswer(@SerialName("transfer_id") val transferIdHex: String, val sdp: String) : EventKind()

    /** Applies to messages sent after it. 0 turns the timer off. */
    @Serializable
    @SerialName("disappearing_timer")
    data class DisappearingTimer(val seconds: Int) : EventKind()

    /** The sender's new name. */
    @Serializable
    @SerialName("profile")
    data class Profile(
        @SerialName("display_name") val displayName: String,
        /**
         * A small picture in base64, empty for none any more. Null says nothing about it. It fits into a message of the same
         * size as a longer text, so servers can't tell that it is one.
         */
        val picture: String? = null,
    ) : EventKind() {
        companion object {
            /** With a name and everything around it, the event still fits into 8 KB. */
            const val MAX_PICTURE_BYTES = 5_700
            const val MAX_PICTURE_LENGTH = (MAX_PICTURE_BYTES + 2) / 3 * 4
        }
    }

    /**
     * The sender has read everything up to this message of the other person. Only in chats between two people, and only while
     * they have read receipts on.
     */
    @Serializable
    @SerialName("read_receipt")
    data class ReadReceipt(@SerialName("up_to_id") val upToIdHex: String) : EventKind()

    /**
     * From the chat's owner: the first server and, if there is one, the second. Both can change, for example when a
     * server is gone for good. The highest [revision] counts.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    @SerialName("chat_servers")
    data class ChatServers(
        val servers: List<String>,
        val revision: Long = 1,
        /** Not about the servers, but about the other way that this chat can go. */
        @EncodeDefault(EncodeDefault.Mode.NEVER) val quilibrium: QuilibriumWord? = null,
    ) : EventKind()

    /**
     * From the owner of a group, for one member: everything to read and write in it. The list of members is
     * the first thing in the boxes.
     */
    @Serializable
    @SerialName("group_keys")
    data class GroupKeys(
        @SerialName("group_id") val groupId: String,
        val title: String,
        val number: Long,
        val key: String,
        /** Only this member and the owner know it, see [GroupBoxFormat]. */
        val slot: String,
        @SerialName("owner_key") val ownerKey: String,
        val people: Int,
        val boxes: List<Box>,
        val vault: String? = null,
        /** Says which admin of the vault's Space the group's owner is, see [ChatIdentity.vaultTranscript]. A [WhoIAm] as text. */
        @SerialName("vault_admin") val vaultAdmin: String? = null,
        /** For a phone that was away while the key changed. */
        val older: List<Older>? = null,
        /** The member's phone says with [GroupAsk] that it has this slot, so that the one before can go. */
        val confirm: Boolean? = null,
        /** The maker goes on with the group after a restore. Whoever left it before doesn't come back with this. */
        val again: Boolean? = null,
    ) : EventKind() {
        /** [from]: everything up to this message is from before this member came. */
        @Serializable
        data class Box(val server: String, val id: String, val token: String, val from: Long = 0)

        @Serializable
        data class Older(val number: Long, val key: String)
    }

    /**
     * A member's phone misses the key of a group and asks its owner. If it [has] a slot by that name, the owner's phone only
     * answers when there is a newer one.
     */
    @Serializable
    @SerialName("group_ask")
    data class GroupAsk(
        @SerialName("group_id") val groupId: String,
        val has: String? = null,
        /** This phone isn't in the group any more. */
        val left: Boolean? = null,
        /** For the maker after a restore: the newest list of members from their phone before. */
        val list: OldList? = null,
    ) : EventKind() {
        @Serializable
        data class OldList(val message: String, val key: String, val number: Long, val ownerKey: String, val statement: String, val proof: String)
    }

    /**
     * A call in a group begins. Nobody knows yet who will come, so there is nothing to connect to in it:
     * whoever answers says so with [GroupJoin], and everybody who is in the call offers them a connection.
     */
    @Serializable
    @SerialName("group_ring")
    data class GroupRing(@SerialName("call_id") val callIdHex: String, @SerialName("relay_only") val relayOnly: Boolean) : EventKind()

    @Serializable
    @SerialName("group_join")
    data class GroupJoin(@SerialName("call_id") val callIdHex: String) : EventKind()

}

@Serializable
data class EncryptedMediaRef(
    @SerialName("object_id") val objectId: String,
    @SerialName("key_hex") val keyHex: String,
    /** Of the list that the file begins with, see `FilePieces.kt`. Each piece is checked against that list before it is decrypted. */
    @SerialName("ciphertext_sha256_hex") val ciphertextSha256Hex: String,
    val mirrors: List<String> = emptyList(),
) {
    fun validate() {
        require(isHex64(objectId)) { "media object_id must be 64 lowercase hex chars" }
        require(isHex64(keyHex)) { "media key_hex must be 64 lowercase hex chars" }
        require(isHex64(ciphertextSha256Hex)) { "media ciphertext_sha256_hex must be 64 lowercase hex chars" }
        require(mirrors.size <= HaydnConstants.MAX_MEDIA_COPIES) { "media mirrors list cannot exceed 4 entries" }
        for (url in mirrors) {
            require(isValidOperatorOriginUrl(url)) { "invalid media mirror URL" }
        }
    }

    private fun isHex64(s: String): Boolean =
        s.length == 64 && s.all { it in '0'..'9' || it in 'a'..'f' }
}

/**
 * Audit R8-M13: single canonical origin normalizer across Android/KMP (matching `haydn-relay`):
 * lowercases scheme + host, trims trailing `/`, strips ONLY the scheme-appropriate default port
 * (`:443` for https, `:80` for http), and returns `null` if invalid under [allowLanHttp].
 */
fun canonicalizeOperatorOriginUrl(raw: String, allowLanHttp: Boolean = false): String? {
    val trimmed = raw.trim().trimEnd('/')
    // Audit Codex R14-L01: strictly require printable ASCII BEFORE lowercasing so Unicode case-folding
    // (e.g. U+212A Kelvin sign -> 'k') cannot diverge from Rust's `to_ascii_lowercase()`!
    if (trimmed.isEmpty() ||
        trimmed.length > 128 ||
        !trimmed.all { it.code in 0x20..0x7E } ||
        trimmed.contains('?') ||
        trimmed.contains('#') ||
        trimmed.contains('@')
    ) {
        return null
    }
    val lower = trimmed.lowercase()
    val (https, rest) = when {
        lower.startsWith("https://") -> true to lower.removePrefix("https://")
        lower.startsWith("http://") -> false to lower.removePrefix("http://")
        else -> return null
    }
    if (rest.contains('/')) return null
    val host: String
    val portStr: String?
    if (rest.startsWith('[')) {
        val closeIdx = rest.indexOf(']')
        if (closeIdx <= 1) return null
        val ipv6Body = rest.substring(1, closeIdx)
        if (!isValidIpv6Literal(ipv6Body)) return null
        val after = rest.substring(closeIdx + 1)
        portStr = when {
            after.isEmpty() -> null
            after.startsWith(':') -> after.substring(1)
            else -> return null
        }
        host = "[$ipv6Body]"
    } else {
        if (rest.contains('[') || rest.contains(']')) return null
        val colonIdx = rest.lastIndexOf(':')
        if (colonIdx >= 0) {
            if (rest.indexOf(':') != colonIdx) return null
            host = rest.substring(0, colonIdx)
            portStr = rest.substring(colonIdx + 1)
        } else {
            host = rest
            portStr = null
        }
    }
    val port = if (portStr != null) {
        // Audit Codex R12-L01: require strictly unsigned ASCII decimal port digits (reject +443, -1, etc.)
        if (!isUnsignedAsciiDigits(portStr, 5)) return null
        val p = portStr.toIntOrNull() ?: return null
        if (p !in 1..65535) return null
        p
    } else null
    if (host.isEmpty() || host.startsWith('.') || host.endsWith('.') || host.contains("..")) return null
    val hostAllowed = if (https) {
        if (host.startsWith('[')) {
            true
        } else {
            val labels = host.split('.')
            val allLabelsValid = labels.all { lbl ->
                lbl.isNotEmpty() && lbl.length <= 63 &&
                    !lbl.startsWith('-') && !lbl.endsWith('-') &&
                    lbl.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
            }
            if (!allLabelsValid) {
                false
            } else if (labels.last().all { it in '0'..'9' }) {
                // Audit Codex R12-L01: all-numeric TLD MUST be a valid 4-octet IPv4 literal (reject 999.999.999.999, -1.2.3.4)
                labels.size == 4 && labels.all { isUnsignedAsciiDigits(it, 3) && (it.toIntOrNull()?.let { n -> n in 0..255 } == true) }
            } else {
                true
            }
        }
    } else if (host == "10.0.2.2" || host == "127.0.0.1" || host == "localhost") {
        // Audit Codex R9-M14: matches Android debug network_security_config.xml exact cleartext host allowlist!
        true
    } else if (allowLanHttp) {
        if (host.startsWith('[')) {
            val inner = host.substring(1, host.length - 1)
            val firstGroup = inner.substringBefore(':').toIntOrNull(16)
            firstGroup != null && (firstGroup in 0xFC00..0xFDFF || firstGroup in 0xFE80..0xFEBF)
        } else {
            val octets = host.split('.')
            octets.size == 4 && octets[0] == "192" && octets[1] == "168" &&
                octets[2].toIntOrNull()?.let { it in 0..255 } == true &&
                octets[3].toIntOrNull()?.let { it in 0..255 } == true
        }
    } else false
    if (!hostAllowed) return null
    val defaultPort = if (https) 443 else 80
    val scheme = if (https) "https" else "http"
    return if (port != null && port != defaultPort) "$scheme://$host:$port" else "$scheme://$host"
}

/** Strict origin URL check supporting bracketed IPv6 and blocking host-prefix bypasses (Audit M-07 / R7-M15 / R8-M13). */
fun isValidOperatorOriginUrl(raw: String, allowLanHttp: Boolean = false): Boolean =
    canonicalizeOperatorOriginUrl(raw, allowLanHttp) != null

/**
 * Audit Codex R9-M14 / R10-M16: explicit media-mirror publication eligibility policy (distinct from local operator config).
 * Normalizes numeric IPv4 & IPv6 literals before scope classification so expanded IPv6 loopback (`0:0:0:0:0:0:0:1`),
 * IPv4-mapped IPv6 (`::ffff:127.0.0.1`), multicast, RFC1918, ULA, and link-local addresses are NEVER leaked!
 * Release builds publish ONLY globally routable `https://` mirrors; debug builds may also publish
 * the exact loopback test hosts (`10.0.2.2`, `127.0.0.1`, `localhost`) for single-host emulator/adb-reverse tests.
 */
fun isShareableMediaMirrorUrl(raw: String, allowDebugLoopback: Boolean = false): Boolean {
    val canonical = canonicalizeOperatorOriginUrl(raw, allowLanHttp = false) ?: return false
    val isHttps = canonical.startsWith("https://")
    val afterScheme = canonical.substringAfter("://")
    val host = if (afterScheme.startsWith('[')) {
        afterScheme.substring(0, afterScheme.indexOf(']') + 1)
    } else {
        afterScheme.substringBefore(':')
    }
    if (!isHttps) {
        return allowDebugLoopback && (host == "10.0.2.2" || host == "127.0.0.1" || host == "localhost")
    }
    val lowerHost = host.lowercase()
    val isDebugLoopback = lowerHost == "127.0.0.1" || lowerHost == "10.0.2.2" || lowerHost == "localhost"
    if (isDebugLoopback) return allowDebugLoopback
    if (lowerHost.endsWith(".localhost") || lowerHost.endsWith(".local") || lowerHost.endsWith(".internal")) {
        return false
    }
    if (isNonPublicIpHost(lowerHost)) return false
    return true
}

/** Audit Codex R10-M16: numeric IPv4/IPv6 normalization & non-public scope classification (zero string-spelling gaps!). */
private fun isNonPublicIpHost(host: String): Boolean {
    if (host.startsWith('[')) {
        val inner = host.substring(1, host.length - 1).lowercase()
        val groups = parseIpv6Groups(inner) ?: return true // Unparseable IPv6 fails closed!
        // Unspecified (::) or Loopback (::1 in ANY spelling, e.g. 0:0:0:0:0:0:0:1 or 0000::0001)
        val allZeroPrefix = (0..6).all { groups[it] == 0 }
        if (allZeroPrefix && (groups[7] == 0 || groups[7] == 1)) return true
        // IPv4-mapped (::ffff:a.b.c.d) or IPv4-compatible (::a.b.c.d)
        val isV4Mapped = (0..4).all { groups[it] == 0 } && groups[5] == 0xFFFF
        val isV4Compat = (0..5).all { groups[it] == 0 } && (groups[6] != 0 || groups[7] > 1)
        if (isV4Mapped || isV4Compat) {
            val a = (groups[6] ushr 8) and 0xFF
            val b = groups[6] and 0xFF
            val c = (groups[7] ushr 8) and 0xFF
            val d = groups[7] and 0xFF
            return isNonPublicIpv4(a, b, c, d)
        }
        val g0 = groups[0]
        val g1 = groups[1]
        // Documentation range 2001:db8::/32 (RFC 3849 — Audit Codex R11-L06)
        if (g0 == 0x2001 && g1 == 0x0DB8) return true
        // ULA (fc00::/7), link-local (fe80::/10), deprecated site-local (fec0::/10), multicast (ff00::/8)
        if (g0 in 0xFC00..0xFDFF) return true
        if (g0 in 0xFE80..0xFEBF) return true
        if (g0 in 0xFEC0..0xFEFF) return true
        if ((g0 and 0xFF00) == 0xFF00) return true
        return false
    }
    val octets = host.split('.')
    if (octets.size == 4 && octets.all { isUnsignedAsciiDigits(it, 3) && (it.toIntOrNull()?.let { n -> n in 0..255 } == true) }) {
        return isNonPublicIpv4(
            octets[0].toInt(),
            octets[1].toInt(),
            octets[2].toInt(),
            octets[3].toInt(),
        )
    }
    return false
}

private fun isUnsignedAsciiDigits(s: String, maxLen: Int): Boolean =
    s.isNotEmpty() && s.length <= maxLen && s.all { it in '0'..'9' }

private fun isUnsignedAsciiHex(s: String, maxLen: Int): Boolean =
    s.isNotEmpty() && s.length <= maxLen && s.all { it in '0'..'9' || it in 'a'..'f' }

private fun isNonPublicIpv4(a: Int, b: Int, c: Int, d: Int): Boolean {
    if (a == 0 || a == 10 || a == 127) return true
    if (a == 100 && b in 64..127) return true // CGNAT 100.64.0.0/10
    if (a == 169 && b == 254) return true // Link-local 169.254.0.0/16
    if (a == 172 && b in 16..31) return true // RFC1918 172.16.0.0/12
    if (a == 192 && b == 168) return true // RFC1918 192.168.0.0/16
    if (a == 192 && b == 0 && c == 0) return true // IETF protocol assignments 192.0.0.0/24
    if (a == 198 && b in 18..19) return true // Benchmarking 198.18.0.0/15
    if (a >= 224) return true // Multicast (224.0.0.0/4) & Reserved/Broadcast (240.0.0.0/4)
    return false
}

/** Parse a normalized IPv6 literal (with optional `::` compression and optional embedded IPv4 tail) into 8 x 16-bit groups. */
private fun parseIpv6Groups(addr: String): IntArray? {
    val lower = addr.lowercase()
    if (lower.isEmpty() || lower.length > 45 || !lower.contains(':')) return null
    if (lower.contains(":::")) return null
    val normalized = if (lower.contains('.')) {
        val lastColon = lower.lastIndexOf(':')
        if (lastColon < 0) return null
        val v4Part = lower.substring(lastColon + 1)
        val octets = v4Part.split('.')
        if (octets.size != 4) return null
        val nums = octets.map {
            if (!isUnsignedAsciiDigits(it, 3)) return null
            it.toIntOrNull() ?: return null
        }
        if (nums.any { it !in 0..255 }) return null
        val hi = ((nums[0] shl 8) or nums[1]).toString(16)
        val lo = ((nums[2] shl 8) or nums[3]).toString(16)
        lower.substring(0, lastColon + 1) + "$hi:$lo"
    } else lower
    val halves = normalized.split("::")
    if (halves.size > 2) return null
    val left = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
    val right = if (halves.size == 2 && halves[1].isNotEmpty()) halves[1].split(':') else emptyList()
    val total = left.size + right.size
    if (halves.size == 1 && total != 8) return null
    if (halves.size == 2 && total >= 8) return null
    val out = IntArray(8)
    var idx = 0
    for (g in left) {
        if (!isUnsignedAsciiHex(g, 4)) return null
        val v = g.toIntOrNull(16) ?: return null
        out[idx++] = v
    }
    val zeros = 8 - total
    idx += zeros
    for (g in right) {
        if (!isUnsignedAsciiHex(g, 4)) return null
        val v = g.toIntOrNull(16) ?: return null
        out[idx++] = v
    }
    return if (idx == 8) out else null
}

private fun isValidIpv6Literal(addr: String): Boolean = parseIpv6Groups(addr) != null
