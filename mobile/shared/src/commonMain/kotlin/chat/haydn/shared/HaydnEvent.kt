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
        when (kind) {
            is EventKind.Unknown, is EventKind.Typing -> Unit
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
            is EventKind.ReadReceipt -> require(isNonZeroHex32(kind.upToIdHex)) { "invalid read receipt" }
            is EventKind.MutedGroups -> require(kind.groups.size <= EventKind.MutedGroups.MOST && kind.groups.all { it.length == 64 }) {
                "invalid muted groups"
            }
            is EventKind.VoiceNote -> {
                require(kind.durationMs in 1..MAX_VOICE_NOTE_MS) { "voice note duration out of bounds" }
                require(kind.waveform.size <= 256 && kind.waveform.all { it in 0..255 }) {
                    "voice note waveform out of bounds"
                }
                kind.caption?.let { require(it.encodeToByteArray().size <= 2048) }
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
            is EventKind.GroupSync -> {
                val hex64 = Regex("^[0-9a-f]{64}$")
                require(hex64.matches(kind.groupId)) { "group_id must be 64 lowercase hex chars" }
                require(kind.action in setOf("create", "message", "call", "call_join", "introduce", "leave")) {
                    "invalid group_sync action"
                }
                kind.title?.let { require(it.trim().isNotEmpty() && it.encodeToByteArray().size <= 64) }
                kind.ownerAccount?.let { require(hex64.matches(it)) }
                require(kind.memberAccounts.size <= 8 && kind.memberNames.size <= 8)
                require(kind.memberAccounts.all { hex64.matches(it) })
                kind.payloadJson?.let { require(it.encodeToByteArray().size <= MAX_TEXT_BODY_BYTES) }
            }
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
        require(
            kind.displayName.isNotEmpty() &&
                kind.displayName != "." &&
                kind.displayName.encodeToByteArray().size <= 255 &&
                !kind.displayName.contains('/') &&
                !kind.displayName.contains('\\') &&
                !kind.displayName.contains('\u0000') &&
                !kind.displayName.contains("..") &&
                kind.displayName.none(DisplayNamePolicy::isInvisibleControl) &&
                kind.mimeType.isNotEmpty() &&
                kind.mimeType.encodeToByteArray().size <= 128 &&
                kind.sizeBytes > 0,
        ) { "invalid file card metadata" }
        kind.caption?.let { require(it.isNotBlank() && it.encodeToByteArray().size <= MAX_CAPTION_BYTES) { "invalid text with a file" } }
        kind.objectRef.validate()
    }

    companion object {
        const val MAX_TEXT_BODY_BYTES: Int = 28 * 1024
        const val MAX_CAPTION_BYTES: Int = 8 * 1024
        const val MAX_TRANSPORT_EVENT_BYTES: Int = 32 * 1024
        val EVENT_PAD_MAGIC: ByteArray = byteArrayOf(0x48, 0x50, 0x44, 0x31) // "HPD1"
        val EVENT_PAD_BUCKETS: IntArray = intArrayOf(512, 2048, 8192, MAX_TRANSPORT_EVENT_BYTES)

        private val EventJson = Json {
            // Newer apps may say more. Refusing that would make their messages vanish here without a trace.
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
            serializersModule = SerializersModule {
                polymorphicDefaultDeserializer(EventKind::class) { EventKind.Unknown.serializer() }
            }
        }

        private fun padEventJson(jsonBytes: ByteArray): ByteArray {
            val totalNeeded = 8 + jsonBytes.size
            val bucket = EVENT_PAD_BUCKETS.firstOrNull { it >= totalNeeded }
                ?: throw IllegalArgumentException(
                    "encoded event (${jsonBytes.size} B) exceeds transport ceiling ($MAX_TRANSPORT_EVENT_BYTES B)",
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
            if (bytes.size >= 8 &&
                bytes[0] == EVENT_PAD_MAGIC[0] &&
                bytes[1] == EVENT_PAD_MAGIC[1] &&
                bytes[2] == EVENT_PAD_MAGIC[2] &&
                bytes[3] == EVENT_PAD_MAGIC[3]
            ) {
                require(bytes.size in EVENT_PAD_BUCKETS) {
                    "padded event size (${bytes.size} B) is not a canonical bucket"
                }
                val jsonLen = ((bytes[4].toInt() and 0xFF) shl 24) or
                    ((bytes[5].toInt() and 0xFF) shl 16) or
                    ((bytes[6].toInt() and 0xFF) shl 8) or
                    (bytes[7].toInt() and 0xFF)
                val end = 8 + jsonLen
                require(jsonLen > 0 && end <= bytes.size) { "invalid padded event length" }
                for (i in end until bytes.size) {
                    require(bytes[i] == 0.toByte()) { "non-zero event padding bytes" }
                }
                return bytes.copyOfRange(8, end)
            }
            return bytes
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
        private val QUIET_KINDS = setOf("reaction", "delivery_receipt", "read_receipt", "call_ice", "call_end", "profile", "delete", "typing", "opened")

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

    /** A photo that the other person can open one time. Older apps say that they can't show it, instead of keeping it. */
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

    @Serializable
    @SerialName("voice_note")
    data class VoiceNote(
        @SerialName("duration_ms") val durationMs: Int,
        val waveform: List<Int>,
        @SerialName("object_ref") val objectRef: EncryptedMediaRef,
        val caption: String? = null,
    ) : EventKind()

    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    @SerialName("file_card")
    data class FileCard(
        @SerialName("display_name") val displayName: String,
        @SerialName("mime_type") val mimeType: String,
        @SerialName("size_bytes") val sizeBytes: Long,
        @SerialName("object_ref") val objectRef: EncryptedMediaRef,
        /** A photo whose preview isn't on any server, so nobody needs to look for it. */
        @SerialName("no_preview") @EncodeDefault(EncodeDefault.Mode.NEVER) val noPreview: Boolean = false,
        /** What was written with it. */
        @EncodeDefault(EncodeDefault.Mode.NEVER) val caption: String? = null,
    ) : EventKind()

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

    /** Applies to messages sent after it. 0 turns the timer off. */
    /** The sender wants to give the other phone an encrypted file without a server. Its key follows with the message. Older apps skip it. */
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

    @Serializable
    @SerialName("file_answer")
    data class FileAnswer(@SerialName("transfer_id") val transferIdHex: String, val sdp: String) : EventKind()

    @Serializable
    @SerialName("disappearing_timer")
    data class DisappearingTimer(val seconds: Int) : EventKind()

    /** The sender's new name. Apps from before December 2026 skip it. */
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
     * they have read receipts on. Older apps skip it.
     */
    @Serializable
    @SerialName("read_receipt")
    data class ReadReceipt(@SerialName("up_to_id") val upToIdHex: String) : EventKind()

    /**
     * All groups with both people in them whose messages shouldn't wake the sender's locked phone. It couldn't tell which
     * group they are for. Older apps skip it and wake the phone.
     */
    @Serializable
    @SerialName("muted_groups")
    data class MutedGroups(val groups: List<String>) : EventKind() {
        companion object { const val MOST = 100 }
    }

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
        /** Not about the servers, but older apps would show anything new as a message that they can't read. */
        @EncodeDefault(EncodeDefault.Mode.NEVER) val quilibrium: QuilibriumWord? = null,
    ) : EventKind()

    @Serializable
    @SerialName("group_sync")
    data class GroupSync(
        @SerialName("group_id") val groupId: String,
        val action: String, // "create" | "message" | "call" | "call_join" | "introduce" | "leave"
        val title: String? = null,
        @SerialName("owner_account") val ownerAccount: String? = null,
        @SerialName("member_accounts") val memberAccounts: List<String> = emptyList(),
        @SerialName("member_names") val memberNames: List<String> = emptyList(),
        @SerialName("payload_json") val payloadJson: String? = null,
        /** The vault that a new group is for, see [SpaceVaultBindingPolicy.vaultId]. Older apps only look at the title. */
        val vault: String? = null,
    ) : EventKind()
}

@Serializable
data class EncryptedMediaRef(
    val transport: String,
    @SerialName("object_id") val objectId: String,
    @SerialName("key_hex") val keyHex: String,
    @SerialName("ciphertext_sha256_hex") val ciphertextSha256Hex: String,
    @SerialName("expires_at_ms") val expiresAtMs: Long? = null,
    val mirrors: List<String> = emptyList(),
) {
    fun validate() {
        require(transport == "iroh" || transport == "relay" || transport == "sia") {
            "media transport must be iroh, relay, or sia"
        }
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

/**
 * Coarse fixed-size bucket padding for client-encrypted media blobs (voice notes & files)
 * so relays/Sia operators cannot fingerprint exact attachment lengths.
 * Wire format: `"HMB1"` (4B) || big-endian plaintext length (4B) || plaintext || zero-padding.
 * Legacy unpadded blobs pass through unchanged on unpad, also when they begin with the same letters.
 */
object MediaBlobPadding {
    val MAGIC: ByteArray = byteArrayOf(0x48, 0x4D, 0x42, 0x31) // "HMB1"
    // Buckets stay strictly below the 8 MiB relay blob cap (including 12B nonce + 16B GCM tag)
    val BUCKETS: IntArray = intArrayOf(
        64 * 1024,
        256 * 1024,
        1024 * 1024,
        4 * 1024 * 1024,
        7_800_000,
    )

    fun pad(plaintext: ByteArray): ByteArray {
        val needed = 8 + plaintext.size
        val bucket = BUCKETS.firstOrNull { it >= needed }
            ?: throw IllegalArgumentException("Media payload (${plaintext.size} B) exceeds maximum padded bucket.")
        val out = ByteArray(bucket)
        MAGIC.copyInto(out, 0)
        val len = plaintext.size
        out[4] = ((len ushr 24) and 0xFF).toByte()
        out[5] = ((len ushr 16) and 0xFF).toByte()
        out[6] = ((len ushr 8) and 0xFF).toByte()
        out[7] = (len and 0xFF).toByte()
        plaintext.copyInto(out, 8)
        return out
    }

    fun unpad(bytes: ByteArray): ByteArray {
        if (bytes.size in BUCKETS &&
            bytes[0] == MAGIC[0] &&
            bytes[1] == MAGIC[1] &&
            bytes[2] == MAGIC[2] &&
            bytes[3] == MAGIC[3]
        ) {
            val len = ((bytes[4].toInt() and 0xFF) shl 24) or
                ((bytes[5].toInt() and 0xFF) shl 16) or
                ((bytes[6].toInt() and 0xFF) shl 8) or
                (bytes[7].toInt() and 0xFF)
            if (len in 0..bytes.size - 8 && (8 + len until bytes.size).all { bytes[it] == 0.toByte() }) {
                return bytes.copyOfRange(8, 8 + len)
            }
        }
        return bytes
    }
}
