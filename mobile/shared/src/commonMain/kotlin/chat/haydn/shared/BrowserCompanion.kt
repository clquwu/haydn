package chat.haydn.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** The private channel to one linked browser. Kept only in this phone's encrypted storage. */
@Serializable
data class BrowserLink(
    val channelKeyHex: String,
    val tokenHex: String,
    val relayUrl: String,
    /** Send requests already carried out, so a repeated request never sends twice. */
    val doneRequestIds: List<String> = emptyList(),
    /** Whether the browser has ever used this channel. Older links are not marked and count as used. */
    val used: Boolean = true,
)

/** What a linked browser asks the phone to do. */
@Serializable
data class BrowserRequest(
    val v: Int = 1,
    /** Chosen by the browser each time it opens. Answers carry it back. */
    val epoch: String,
    /** hello, ping, send or bye. */
    val type: String,
    val id: String = "",
    val chat: String = "",
    val text: String = "",
    val replyTo: String? = null,
    /** When it was asked, by the phone's clock. The server can hold a request back, but not for long. */
    val at: Long = 0L,
)

/** What the phone tells a linked browser. */
@Serializable
data class BrowserUpdate(
    val v: Int = 1,
    val epoch: String,
    /** Counts up by one within an epoch, so the browser notices a lost message. */
    val n: Long,
    /** chats, sent, pong or bye. */
    val type: String,
    val me: String = "",
    /** Every chat that the browser may see, newest first. */
    val order: List<String> = emptyList(),
    /** Only the IDs of the other chats that still exist, so the browser keeps what waits for them. */
    val locked: List<String> = emptyList(),
    /** Only the chats that changed. Each one replaces the browser's copy. */
    val chats: List<BrowserChat> = emptyList(),
    val id: String = "",
    val ok: Boolean = true,
    /** The phone's clock. */
    val now: Long = 0L,
)

@Serializable
data class BrowserChat(
    val id: String,
    val title: String,
    val group: Boolean,
    val canSend: Boolean,
    val unread: Int,
    val messages: List<BrowserMessage>,
)

@Serializable
data class BrowserMessage(
    val id: String,
    val mine: Boolean,
    val sender: String? = null,
    val text: String,
    val at: Long,
    val status: String? = null,
    val quote: String? = null,
    val reactions: List<String> = emptyList(),
    val notice: Boolean = false,
    /** Something the browser cannot open yet, such as a photo or voice note. */
    val attachment: Boolean = false,
    val expires: Long? = null,
    /** When the quoted message disappears. */
    @SerialName("quote_expires") val quoteExpires: Long? = null,
)

object BrowserCompanion {
    const val MAX_MESSAGES_PER_CHAT = 60
    /** Of its messages as they are sent. A character can take six bytes there. */
    const val MAX_CHAT_BYTES = 200_000
    /** What the relay takes in one message. */
    const val MAX_UPDATE_BYTES = 512 * 1024
    /** The relay holds 4 MB per browser, so a long list of chats goes out over several syncs. */
    const val MAX_UPDATES_AT_ONCE = 8
    const val MAX_REQUEST_AGE_MS = 10L * 60 * 1000
    private const val TO_PHONE = "haydn.companion.v1|to-phone"
    private const val TO_BROWSER = "haydn.companion.v1|to-browser"
    private val HEX_32 = Regex("^[0-9a-f]{32}$")
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private fun key(link: BrowserLink, direction: String): ByteArray = RecoveryBackupCrypto.hkdfSha256(
        ikm = link.channelKeyHex.hexToBytes(),
        salt = link.tokenHex.encodeToByteArray(),
        info = direction.encodeToByteArray(),
        length = 32,
    )

    private fun seal(link: BrowserLink, direction: String, body: String): ByteArray {
        val key = key(link, direction)
        return try {
            PlatformCrypto.aes256GcmEncrypt(key, body.encodeToByteArray(), direction.encodeToByteArray())
        } finally {
            key.fill(0)
        }
    }

    private fun open(link: BrowserLink, direction: String, bytes: ByteArray): String {
        val key = key(link, direction)
        return try {
            PlatformCrypto.aes256GcmDecrypt(key, bytes, direction.encodeToByteArray())
                .decodeToString(throwOnInvalidSequence = true)
        } finally {
            key.fill(0)
        }
    }

    fun sealUpdate(link: BrowserLink, update: BrowserUpdate) = seal(link, TO_BROWSER, json.encodeToString(update))
    fun openUpdate(link: BrowserLink, bytes: ByteArray): BrowserUpdate =
        json.decodeFromString(open(link, TO_BROWSER, bytes))
    fun sealRequest(link: BrowserLink, request: BrowserRequest) = seal(link, TO_PHONE, json.encodeToString(request))
    fun openRequest(link: BrowserLink, bytes: ByteArray): BrowserRequest =
        json.decodeFromString<BrowserRequest>(open(link, TO_PHONE, bytes)).also {
            require(it.v == 1 && HEX_32.matches(it.epoch)) { "Malformed browser request" }
            require(it.type != "send" || (HEX_32.matches(it.id) && it.text.isNotBlank())) { "Malformed browser send" }
        }

    /** Fingerprint of a chat as the browser sees it. */
    fun digest(chat: BrowserChat): String =
        PlatformCrypto.sha256(json.encodeToString(chat).encodeToByteArray()).toHexLower()

    /**
     * The chats a browser may see. Locked chats stay on the phone, and so does anything hidden or expired.
     * [reactions] by chat and message come before those kept with the message, as on the phone.
     */
    fun chatsFor(
        state: HaydnAppState,
        nowMs: Long,
        reactions: Map<String, Map<String, Map<String, String>>> = emptyMap(),
    ): List<BrowserChat> = BrowserChats().of(state, nowMs, reactions).map { it.shown }

    /** [chat] without what has expired. [reactions] are by message. */
    internal fun toBrowser(chat: BetaConversation, reactions: Map<String, Map<String, String>>?): BrowserChat {
        var room = MAX_CHAT_BYTES
        val expiry = chat.messages.filter { it.expiresAtMs != null }.associate { it.eventIdHex to it.expiresAtMs }
        val newest = chat.messages.asReversed().asSequence()
            .filter { !it.hiddenLocally }
            .take(MAX_MESSAGES_PER_CHAT)
            .map { toBrowser(it, it.reactions.changedBy(reactions?.get(it.eventIdHex)), it.replyExpiresAtMs ?: expiry[it.replyToEventIdHex]) }
            .takeWhile { room -= json.encodeToString(it).encodeToByteArray().size + 1; room > 0 }
            .toList()
        return BrowserChat(
            id = chat.id,
            title = chat.title,
            group = chat.isGroup,
            canSend = !chat.isReadOnlyArchive && chat.trustStatus != BetaTrustStatus.KEY_CHANGED,
            unread = chat.unreadCount,
            messages = newest.asReversed(),
        )
    }

    /** Splits changed chats into updates small enough for one relay message each, and stops after [most]. Every update also names all chats in [ids]. */
    fun batches(chats: List<BrowserChat>, ids: List<String> = emptyList(), most: Int = Int.MAX_VALUE): List<List<BrowserChat>> {
        val room = minOf(MAX_CHAT_BYTES, MAX_UPDATE_BYTES - 2_000 - json.encodeToString(ids).length)
        val out = mutableListOf<MutableList<BrowserChat>>()
        var size = 0
        for (chat in chats) {
            val bytes = json.encodeToString(chat).encodeToByteArray().size + 1
            if (out.isEmpty() || size + bytes > room) {
                if (out.size == most) break
                out += mutableListOf<BrowserChat>()
                size = 0
            }
            out.last() += chat
            size += bytes
        }
        return out
    }

    private fun toBrowser(m: BetaMessage, reactions: Map<String, String>, quoteExpires: Long?): BrowserMessage {
        val attachment = if (m.voiceDurationMs != null) "Voice note" else m.imageLabel() ?: m.fileName
        return BrowserMessage(
            id = m.eventIdHex,
            mine = m.fromMe,
            sender = m.senderName,
            text = m.summary().takeIf { m.isDeleted } ?: attachment ?: m.text.orEmpty(),
            at = m.createdAtMs,
            status = if (!m.fromMe || m.isNotice) null else when (m.delivery) {
                BetaDeliveryStatus.SENT_TO_RELAY, BetaDeliveryStatus.DELIVERED_TO_DEVICE, null -> "Sent"
                BetaDeliveryStatus.SENT_TO_SOME -> m.sentToSomeLabel()
                BetaDeliveryStatus.SENDING, BetaDeliveryStatus.QUEUED_OFFLINE -> "Sending"
                else -> "Not sent"
            },
            quote = m.replyPreviewText,
            reactions = reactions.values.toList(),
            notice = m.isNotice,
            attachment = attachment != null,
            expires = m.expiresAtMs,
            quoteExpires = quoteExpires.takeIf { m.replyPreviewText != null },
        )
    }
}

/** What browsers see of each chat, made again only for a chat that changed. */
internal class BrowserChats {
    class Entry(private val from: BetaConversation, private val reactions: Map<String, Map<String, String>>?, nowMs: Long) {
        private val current = from.withoutExpired(nowMs) ?: from
        private val untilMs = current.messages.asSequence().flatMap { sequenceOf(it.expiresAtMs, it.replyExpiresAtMs) }
            .filterNotNull().filter { it > nowMs }.minOrNull() ?: Long.MAX_VALUE
        val lastAtMs = current.messages.lastOrNull()?.createdAtMs ?: 0L
        val shown = BrowserCompanion.toBrowser(current, reactions)
        val digest by lazy { BrowserCompanion.digest(shown) }

        fun isFor(chat: BetaConversation, reactions: Map<String, Map<String, String>>?, nowMs: Long) =
            nowMs < untilMs && from == chat && this.reactions == reactions
    }

    private var entries: Map<String, Entry> = emptyMap()

    /** See [BrowserCompanion.chatsFor]. */
    fun of(state: HaydnAppState, nowMs: Long, reactions: Map<String, Map<String, Map<String, String>>>): List<Entry> {
        entries = state.conversations.filter { !it.isLocked && !it.groupOnly && !it.isNotes }.associate { chat ->
            chat.id to (entries[chat.id]?.takeIf { it.isFor(chat, reactions[chat.id], nowMs) } ?: Entry(chat, reactions[chat.id], nowMs))
        }
        return entries.values.sortedByDescending { it.lastAtMs }
    }

    fun clear() {
        entries = emptyMap()
    }
}
