package chat.haydn.shared

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Older messages of a chat, which would make the saved state too large. */
@Serializable
data class LocalHistory(
    /** Oldest first. */
    val pages: List<HistoryPage> = emptyList(),
    /** Messages in [pages] that were hidden on this phone. */
    val hiddenEventIds: List<String> = emptyList(),
    /** Earlier versions left older messages only in the SDK. Those are up to this cursor, among others that are here too. */
    val sdkUpTo: Long = 0L,
)

@Serializable
data class HistoryPage(
    val file: String,
    val newestAtMs: Long,
    val inBackup: Boolean = false,
    /** When the first message in it disappears. */
    val expiresAtMs: Long? = null,
)

internal const val KEPT_IN_STATE = 500
private const val HISTORY_PAGE_SIZE = 250

/** What stays in the saved state, and the older messages that move to pages, oldest first. */
internal class HistorySplit(val kept: List<BetaMessage>, val pages: List<List<BetaMessage>>)

/** A message in a page only changes by disappearing, so one that is still being sent stays in the state. */
internal fun splitForHistory(messages: List<BetaMessage>): HistorySplit {
    if (messages.size < KEPT_IN_STATE + HISTORY_PAGE_SIZE) return HistorySplit(messages, emptyList())
    val (disappearing, others) = messages.partition { it.expiresAtMs != null }
    // Pages of their own, because those are written again whenever something in them disappears.
    val pages = listOf(others, disappearing).flatMap { list ->
        val settled = list.filterNot { it.isUnderway }.sortedBy { it.createdAtMs }
        settled.take((settled.size - KEPT_IN_STATE).coerceAtLeast(0) / HISTORY_PAGE_SIZE * HISTORY_PAGE_SIZE).chunked(HISTORY_PAGE_SIZE)
    }
    if (pages.isEmpty()) return HistorySplit(messages, emptyList())
    val gone = pages.flatten().mapTo(HashSet()) { it.eventIdHex }
    val quotesToForget = disappearing.mapTo(HashSet()) { it.eventIdHex }
    return HistorySplit(
        kept = messages.filterNot { it.eventIdHex in gone },
        pages = pages.map { page ->
            page.map { if (it.replyExpiresAtMs != null || it.replyToEventIdHex in quotesToForget) it.copy(replyPreviewText = null) else it }
        },
    )
}

/** Moves what makes the state too large to pages, which [write] saves. */
internal fun PersistedBetaBundle.withOlderMessagesInPages(
    write: (conversationId: String, messages: List<BetaMessage>) -> String,
): PersistedBetaBundle {
    val history = localHistory.toMutableMap()
    val chats = appState.conversations.map { chat ->
        val split = splitForHistory(chat.messages)
        if (split.pages.isEmpty()) return@map chat
        val before = history[chat.id] ?: LocalHistory(sdkUpTo = conversationMeta[chat.id]?.messageCursor ?: 0L)
        val pages = split.pages.map { pageOf(write(chat.id, it), it) }
        history[chat.id] = before.copy(pages = (before.pages + pages).sortedBy { it.newestAtMs })
        chat.copy(messages = split.kept)
    }
    return copy(appState = appState.copy(conversations = chats), localHistory = history)
}

private fun List<BetaMessage>.firstDeadline(): Long? = mapNotNull { it.expiresAtMs }.minOrNull()

internal fun pageOf(file: String, messages: List<BetaMessage>) =
    HistoryPage(file, newestAtMs = messages.last().createdAtMs, expiresAtMs = messages.firstDeadline())

/** Writes pages again without what has disappeared by [nowMs]. Also returns what that was, by chat. */
internal fun expireHistoryPages(
    history: Map<String, LocalHistory>,
    nowMs: Long,
    read: (conversationId: String, file: String) -> List<BetaMessage>?,
    write: (conversationId: String, messages: List<BetaMessage>) -> String,
): Pair<Map<String, LocalHistory>, Map<String, Set<String>>> {
    val expired = mutableMapOf<String, Set<String>>()
    val next = history.mapValues { (chat, local) ->
        if (local.pages.none { it.isDue(nowMs) }) return@mapValues local
        val pages = local.pages.mapNotNull { page ->
            val messages = (if (page.isDue(nowMs)) read(chat, page.file) else null) ?: return@mapNotNull page
            val (gone, left) = messages.partition { it.isExpired(nowMs) }
            expired[chat] = expired[chat].orEmpty() + gone.map { it.eventIdHex }
            if (left.isEmpty()) null else page.copy(file = write(chat, left), expiresAtMs = left.firstDeadline())
        }
        local.copy(pages = pages, hiddenEventIds = local.hiddenEventIds - expired[chat].orEmpty())
    }
    return next to expired
}

private fun HistoryPage.isDue(nowMs: Long) = expiresAtMs?.let { it <= nowMs } == true

internal val BetaMessage.isUnderway: Boolean
    get() = fromMe && (delivery == BetaDeliveryStatus.QUEUED_OFFLINE ||
        delivery == BetaDeliveryStatus.SENDING ||
        delivery == BetaDeliveryStatus.QUARANTINED_REVOKED || copiesWaiting)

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

/** Null when it can't be read now. After a second try it counts as damaged, so that the rest stays within reach. */
internal fun AndroidHaydnBetaController.historyPage(conversationId: String, file: String): List<BetaMessage>? =
    stateStore.readHistoryPage(conversationId, file) ?: if (unreadHistoryPages.add(file)) null else emptyList()

/** Loads the next older pages into the open thread, up to one with a message that is [wanted]. True if there was one. */
internal fun AndroidHaydnBetaController.loadHistoryPages(conversationId: String, wanted: (BetaMessage) -> Boolean): Boolean {
    val found = mutableListOf<BetaMessage>()
    var reached = false
    try {
        for (page in bundle.localHistory[conversationId]?.pages.orEmpty().asReversed()) {
            if (page.file in loadedHistoryPages) continue
            val messages = historyPage(conversationId, page.file) ?: throw IOException("Older messages can’t be read right now.")
            loadedHistoryPages += page.file
            found += messages
            reached = messages.any(wanted)
            if (reached) break
        }
    } finally {
        if (found.isNotEmpty()) {
            hydratedOlderMessages[conversationId] = (found + hydratedOlderMessages[conversationId].orEmpty())
                .distinctBy { it.eventIdHex }
                .sortedBy { it.createdAtMs }
        }
    }
    return reached
}
