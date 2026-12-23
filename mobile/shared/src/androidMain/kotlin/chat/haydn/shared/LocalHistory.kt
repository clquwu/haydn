package chat.haydn.shared

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/** Older messages of a chat that the SDK keeps no history for: a group, or a chat restored from the backup. */
@Serializable
data class LocalHistory(
    /** Oldest first. */
    val pages: List<HistoryPage> = emptyList(),
    /** Messages in [pages] that were hidden on this phone. */
    val hiddenEventIds: List<String> = emptyList(),
)

@Serializable
data class HistoryPage(val file: String, val newestAtMs: Long, val inBackup: Boolean = false)

private const val KEPT_IN_STATE = 500
private const val HISTORY_PAGE_SIZE = 250
private const val MAX_DISAPPEARING_KEPT = 2_000

/** What stays in the saved state, and the older messages that move to pages, oldest first. */
internal class HistorySplit(val kept: List<BetaMessage>, val pages: List<List<BetaMessage>>)

/** Pages never change once written, so a message that still will stays in the state, and so does one that disappears. */
internal fun splitForHistory(messages: List<BetaMessage>): HistorySplit {
    if (messages.size < KEPT_IN_STATE + HISTORY_PAGE_SIZE) return HistorySplit(messages, emptyList())
    val (disappearing, others) = messages.partition { it.expiresAtMs != null }
    val settled = others.filterNot { it.isUnderway }.sortedBy { it.createdAtMs }
    val moved = settled.take((settled.size - KEPT_IN_STATE).coerceAtLeast(0) / HISTORY_PAGE_SIZE * HISTORY_PAGE_SIZE)
    val dropped = disappearing.filterNot { it.isUnderway }.dropLast(MAX_DISAPPEARING_KEPT)
    if (moved.isEmpty() && dropped.isEmpty()) return HistorySplit(messages, emptyList())
    val gone = (moved + dropped).mapTo(HashSet()) { it.eventIdHex }
    val quotesToForget = disappearing.mapTo(HashSet()) { it.eventIdHex }
    return HistorySplit(
        kept = messages.filterNot { it.eventIdHex in gone },
        pages = moved
            .map { if (it.replyToEventIdHex in quotesToForget) it.copy(replyPreviewText = null) else it }
            .chunked(HISTORY_PAGE_SIZE),
    )
}

internal val BetaMessage.isUnderway: Boolean
    get() = fromMe && (delivery == BetaDeliveryStatus.QUEUED_OFFLINE ||
        delivery == BetaDeliveryStatus.SENDING ||
        delivery == BetaDeliveryStatus.QUARANTINED_REVOKED)

/** Encrypted files next to the saved state. Each is bound to its chat and its own name. */
internal class HistoryPageFiles(private val dir: File, private val namespace: String) {
    private val json = Json { ignoreUnknownKeys = true }

    fun write(key: ByteArray, conversationId: String, messages: List<BetaMessage>): String {
        val name = "$PREFIX${PlatformCrypto.randomBytes(16).toHexLower()}$SUFFIX"
        val plain = json.encodeToString(messages).toByteArray(Charsets.UTF_8)
        try {
            FileOutputStream(File(dir, name)).use {
                it.write(PlatformCrypto.aes256GcmEncrypt(key, plain, aad(conversationId, name)))
                it.fd.sync()
            }
        } finally {
            plain.fill(0)
        }
        return name
    }

    /** Null when the file is missing or damaged. The other pages stay readable. */
    fun read(key: ByteArray, conversationId: String, name: String): List<BetaMessage>? {
        var plain: ByteArray? = null
        return try {
            plain = PlatformCrypto.aes256GcmDecrypt(key, File(dir, name).readBytes(), aad(conversationId, name))
            json.decodeFromString<List<BetaMessage>>(plain.toString(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        } finally {
            plain?.fill(0)
        }
    }

    fun deleteAllExcept(names: Set<String>) {
        dir.listFiles()?.forEach { if (it.name.startsWith(PREFIX) && it.name.endsWith(SUFFIX) && it.name !in names) it.delete() }
    }

    private fun aad(conversationId: String, name: String) = "$namespace|history|$conversationId|$name".toByteArray(Charsets.UTF_8)

    private companion object {
        const val PREFIX = "history."
        const val SUFFIX = ".enc"
    }
}

internal val PersistedBetaBundle.historyFiles: Set<String>
    get() = localHistory.values.flatMapTo(HashSet()) { chat -> chat.pages.map { it.file } }

internal fun PersistedBetaBundle.hiddenMessageIds(conversationId: String): Set<String> =
    (conversationMeta[conversationId]?.hiddenEventIds.orEmpty() + localHistory[conversationId]?.hiddenEventIds.orEmpty()).toSet()

/** Loads one more page into the open thread, the newest one that isn't there yet. Null when there is none. */
internal fun AndroidHaydnBetaController.loadNextHistoryPage(conversationId: String): List<BetaMessage>? {
    val page = bundle.localHistory[conversationId]?.pages?.lastOrNull { it.file !in loadedHistoryPages } ?: return null
    val messages = stateStore.readHistoryPage(conversationId, page.file).orEmpty()
    loadedHistoryPages += page.file
    hydratedOlderMessages[conversationId] = (messages + hydratedOlderMessages[conversationId].orEmpty())
        .distinctBy { it.eventIdHex }
        .sortedBy { it.createdAtMs }
    return messages
}
