package chat.haydn.shared

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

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
    // Every save comes by here, so nothing is sorted before there is enough for a page.
    val settledDisappearing = messages.count { it.expiresAtMs != null && !it.isUnderway }
    val settledOthers = messages.count { it.expiresAtMs == null && !it.isUnderway }
    if (maxOf(settledDisappearing, settledOthers) < KEPT_IN_STATE + HISTORY_PAGE_SIZE) return HistorySplit(messages, emptyList())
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
    val reactions = reactionIndex.toMutableMap()
    val chats = appState.conversations.map { chat ->
        if (chat.id !in history && chat.messages.size in HISTORY_PAGE_SIZE until KEPT_IN_STATE) {
            // What came after its first message is all here. With more messages, that can't be told from what an earlier version left.
            chat.messages.mapNotNull { it.coppiceCursor }.minOrNull()?.let { history[chat.id] = LocalHistory(sdkUpTo = it - 1) }
        }
        val split = splitForHistory(chat.messages)
        if (split.pages.isEmpty()) return@map chat
        val before = history[chat.id] ?: LocalHistory(sdkUpTo = conversationMeta[chat.id]?.messageCursor ?: 0L)
        val now = reactions[chat.id].orEmpty()
        val pages = split.pages.map { page ->
            val messages = page.map { message -> now[message.eventIdHex]?.let { message.copy(reactions = it) } ?: message }
            pageOf(write(chat.id, messages), messages)
        }
        if (now.isNotEmpty()) reactions[chat.id] = now.withPaged(split.pages.flatMapTo(HashSet()) { page -> page.map { it.eventIdHex } })
        history[chat.id] = before.copy(pages = (before.pages + pages).sortedBy { it.newestAtMs })
        chat.copy(messages = split.kept)
    }
    return copy(appState = appState.copy(conversations = chats), localHistory = history, reactionIndex = reactions)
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
    rewritten: (old: String, new: String) -> Unit = { _, _ -> },
): Pair<Map<String, LocalHistory>, Map<String, Set<String>>> {
    val expired = mutableMapOf<String, Set<String>>()
    val next = history.mapValues { (chat, local) ->
        if (local.pages.none { it.isDue(nowMs) }) return@mapValues local
        val pages = local.pages.mapNotNull { page ->
            val messages = (if (page.isDue(nowMs)) read(chat, page.file) else null) ?: return@mapNotNull page
            val (gone, left) = messages.partition { it.isExpired(nowMs) }
            expired[chat] = expired[chat].orEmpty() + gone.map { it.eventIdHex }
            if (left.isEmpty()) null
            else page.copy(file = write(chat, left).also { rewritten(page.file, it) }, expiresAtMs = left.firstDeadline())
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

    /** True for a page that isn't one of [used]. */
    fun isLeftOver(name: String, used: Set<String>): Boolean = name.startsWith(PREFIX) && name.endsWith(SUFFIX) && name !in used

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

/** Only the open [chat] keeps its older messages in memory. Another one loads them again when somebody scrolls up. */
internal fun forgetOtherChats(
    chat: String,
    history: LocalHistory?,
    messages: MutableMap<String, List<BetaMessage>>,
    cursors: MutableMap<String, Long>,
    loadedPages: MutableSet<String>,
) {
    messages.keys.retainAll(setOf(chat))
    cursors.keys.retainAll(setOf(chat))
    loadedPages.retainAll(history?.pages.orEmpty().mapTo(HashSet()) { it.file })
}

/** For a search. Null when it can't be read now. After a second try it counts as damaged, so that the rest stays within reach. */
internal fun AndroidHaydnBetaController.historyPage(conversationId: String, file: String): List<BetaMessage>? =
    stateStore.readHistoryPage(conversationId, file) ?: if (unreadHistoryPages.add(file)) null else emptyList()

/** The pages a search reads next: the first one after [at], and any others that end at the same time. */
internal fun List<HistoryPage>.nextAfter(at: Long): List<HistoryPage> {
    val next = filter { it.newestAtMs > at }.minOfOrNull { it.newestAtMs } ?: return emptyList()
    return filter { it.newestAtMs == next }
}

/** Some older messages, and where the next ones begin. [messages] is null when they weren't read. */
internal class SearchStep(val messages: List<BetaMessage>?, val next: Long)

/**
 * Reads the older messages of a chat one [step] at a time. Each step takes the lock on its own, so nothing has to wait for a
 * whole search, and one that nobody needs any more ends. Returns where to go on later, or null once everything was read.
 */
internal suspend fun readInSteps(
    start: Long,
    maxSteps: Int,
    enough: () -> Boolean,
    step: suspend (at: Long, read: Boolean) -> SearchStep?,
    found: (List<BetaMessage>) -> Unit,
): Long? {
    var at = start
    var steps = 0
    while (true) {
        val part = step(at, steps++ < maxSteps && !enough()) ?: return null
        found(part.messages.orEmpty())
        if (part.next <= at) return at
        at = part.next
    }
}

/** What [loadPages] read. [reached] means that the wanted message is in it. */
internal class LoadedPages(val messages: List<BetaMessage>, val files: List<String>, val reached: Boolean)

/**
 * Reads the pages that aren't [loaded], newest first, up to one with a message that is [wanted]. One that can't be read
 * doesn't keep the older ones out of reach. It still counts as not loaded, so it is tried again the next time.
 */
internal fun List<HistoryPage>.loadPages(
    loaded: Set<String>,
    read: (file: String) -> List<BetaMessage>?,
    wanted: (BetaMessage) -> Boolean,
): LoadedPages {
    val found = mutableListOf<BetaMessage>()
    val files = mutableListOf<String>()
    for (page in asReversed()) {
        if (page.file in loaded) continue
        val messages = read(page.file) ?: continue
        files += page.file
        found += messages
        if (messages.any(wanted)) return LoadedPages(found, files, reached = true)
    }
    return LoadedPages(found, files, reached = false)
}

/** Loads the next older pages into the open thread, up to one with a message that is [wanted]. True if there was one. */
internal fun AndroidHaydnBetaController.loadHistoryPages(conversationId: String, wanted: (BetaMessage) -> Boolean): Boolean {
    val next = bundle.localHistory[conversationId]?.pages.orEmpty()
        .loadPages(loadedHistoryPages, { stateStore.readHistoryPage(conversationId, it) }, wanted)
    loadedHistoryPages += next.files
    if (next.messages.isNotEmpty()) {
        hydratedOlderMessages[conversationId] = (next.messages + hydratedOlderMessages[conversationId].orEmpty())
            .distinctBy { it.eventIdHex }
            .sortedBy { it.createdAtMs }
    }
    return next.reached
}
