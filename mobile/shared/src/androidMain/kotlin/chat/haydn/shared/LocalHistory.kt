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
    /** The file it was first written to, if that was another one. */
    val firstFile: String? = null,
) {
    /** Stays the same when the page is written again, which can happen with every save. */
    val name: String get() = firstFile ?: file

    fun writtenTo(file: String) = copy(file = file, firstFile = name)
}

internal const val KEPT_IN_STATE = 500
private const val HISTORY_PAGE_SIZE = 250
/** All chats together. The whole state is in memory several times while it is saved. */
private const val MOST_IN_STATE = 16_000_000L

/** What stays in the saved state, and the older messages that move to pages, oldest first. */
internal class HistorySplit(val kept: List<BetaMessage>, val pages: List<List<BetaMessage>>)

/** About as long as in the saved state. */
private val BetaMessage.length: Long
    get() = 500L + saved(text) + saved(voiceCaption) + saved(replyPreviewText) + saved(senderName) + saved(fileName) + saved(fileMimeType) +
        mediaMirrors.sumOf { it.length }

private fun saved(text: String?): Long = text?.savedLength ?: 0

private fun List<BetaMessage>.settledLength() = sumOf { if (it.isUnderway) 0L else it.length }

/** How long each chat can be, so that all of them fit into [most]. Only the longest have to give something up. */
private fun roomForEach(chats: List<BetaConversation>, most: Long): Long {
    val lengths = chats.map { it.messages.settledLength() }
    if (lengths.sum() <= most) return Long.MAX_VALUE
    var room = most
    while (lengths.sumOf { minOf(it, room) } > most) room /= 2
    return room
}

/**
 * The oldest messages of a chat that is longer than [room]. It gets well below that, so the next save has nothing to do. The
 * newest message always stays.
 */
private fun tooLong(messages: List<BetaMessage>, room: Long): Set<String> {
    if (room == Long.MAX_VALUE || messages.settledLength() <= room) return emptySet()
    val settled = messages.filterNot { it.isUnderway }.sortedBy { it.createdAtMs }
    var length = 0L
    val kept = settled.reversed().withIndex().takeWhile { (i, message) -> length += message.length; i == 0 || length <= room / 2 }.size
    return settled.dropLast(kept).mapTo(HashSet()) { it.eventIdHex }
}

/**
 * By their number, or because they are longer than [room]. A message in a page only changes by disappearing, so one that is
 * still being sent stays in the state.
 */
internal fun splitForHistory(messages: List<BetaMessage>, room: Long = Long.MAX_VALUE): HistorySplit {
    val tooLong = tooLong(messages, room)
    if (tooLong.isEmpty()) {
        if (messages.size < KEPT_IN_STATE + HISTORY_PAGE_SIZE) return HistorySplit(messages, emptyList())
        // Every save comes by here, so nothing is sorted before there is enough for a page.
        val settledDisappearing = messages.count { it.expiresAtMs != null && !it.isUnderway }
        val settledOthers = messages.count { it.expiresAtMs == null && !it.isUnderway }
        if (maxOf(settledDisappearing, settledOthers) < KEPT_IN_STATE + HISTORY_PAGE_SIZE) return HistorySplit(messages, emptyList())
    }
    val (disappearing, others) = messages.partition { it.expiresAtMs != null }
    // Pages of their own, because those are written again whenever something in them disappears.
    val pages = listOf(others, disappearing).flatMap { list ->
        val settled = list.filterNot { it.isUnderway }.sortedBy { it.createdAtMs }
        val tooMany = (settled.size - KEPT_IN_STATE).coerceAtLeast(0) / HISTORY_PAGE_SIZE * HISTORY_PAGE_SIZE
        settled.take(maxOf(tooMany, settled.count { it.eventIdHex in tooLong })).chunked(HISTORY_PAGE_SIZE)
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
    most: Long = MOST_IN_STATE,
    write: (conversationId: String, messages: List<BetaMessage>) -> String,
): PersistedBetaBundle {
    val history = localHistory.toMutableMap()
    val reactions = reactionIndex.toMutableMap()
    val room = roomForEach(appState.conversations, most)
    val chats = appState.conversations.map { chat ->
        val split = splitForHistory(chat.messages, room)
        if (chat.id !in history && chat.messages.size < KEPT_IN_STATE && (chat.messages.size >= HISTORY_PAGE_SIZE || split.pages.isNotEmpty())) {
            // What came after its first message is all here. With more messages, that can't be told from what an earlier version left.
            chat.messages.mapNotNull { it.coppiceCursor }.minOrNull()?.let { history[chat.id] = LocalHistory(sdkUpTo = it - 1) }
        }
        if (split.pages.isEmpty()) return@map chat
        val before = history[chat.id] ?: LocalHistory(sdkUpTo = conversationMeta[chat.id]?.messageCursor ?: 0L)
        val now = reactions[chat.id].orEmpty()
        val pages = split.pages.map { page ->
            val messages = page.map { message -> now[message.eventIdHex]?.let { message.copy(reactions = message.reactions.changedBy(it)) } ?: message }
            pageOf(write(chat.id, messages), messages)
        }
        if (now.isNotEmpty()) reactions[chat.id] = now - split.pages.flatMapTo(HashSet()) { page -> page.map { it.eventIdHex } }
        history[chat.id] = before.copy(pages = (before.pages + pages).sortedBy { it.newestAtMs })
        chat.copy(messages = split.kept)
    }
    return copy(appState = appState.copy(conversations = chats), localHistory = history, reactionIndex = reactions)
}

/**
 * Writes changed reactions into the pages of their messages once too many wait in the list, so that none gets lost. What is
 * left belongs to no message here, and most of that is made up, so only the newest stays. [waiting] says how
 * many changes of a chat were kept for a page that couldn't be read. The pages are read again after a restart or once
 * [MAX_REACTIONS_APART] more have come, not with every save.
 */
internal fun PersistedBetaBundle.withReactionsInPages(
    read: (conversationId: String, file: String) -> List<BetaMessage>?,
    write: (conversationId: String, messages: List<BetaMessage>) -> String,
    waiting: MutableMap<String, Int> = mutableMapOf(),
    rewritten: (old: String, new: String) -> Unit = { _, _ -> },
): PersistedBetaBundle {
    var next = this
    for ((chat, changes) in reactionIndex) {
        if (changes.size <= MAX_REACTIONS_APART) continue
        val recent = appState.conversations.firstOrNull { it.id == chat }?.messages.orEmpty().mapTo(HashSet()) { it.eventIdHex }
        val older = changes.filterKeys { it !in recent }.toMutableMap()
        if (older.size <= MAX_REACTIONS_APART + (waiting[chat] ?: 0)) continue
        var allRead = true
        val history = localHistory[chat]?.let { local ->
            local.copy(
                pages = local.pages.map { page ->
                    val messages = read(chat, page.file)
                    if (messages == null) allRead = false
                    if (messages == null || messages.none { it.eventIdHex in older }) return@map page
                    val changed = messages.map { it.copy(reactions = it.reactions.changedBy(older.remove(it.eventIdHex))) }
                    page.writtenTo(write(chat, changed).also { rewritten(page.file, it) })
                },
            )
        }
        // They may belong to a page that can be read again later.
        val left = older.keys.toList().takeLast(if (allRead) MAX_REACTIONS_APART / 2 else 2 * MAX_REACTIONS_APART).toSet()
        if (allRead) waiting -= chat else waiting[chat] = left.size
        next = next.copy(
            localHistory = if (history == null) next.localHistory else next.localHistory + (chat to history),
            reactionIndex = next.reactionIndex + (chat to changes.filterKeys { it in recent || it in left }),
        )
    }
    return next
}

/** A message in the state, or among the [older] ones that are loaded, by chat. */
private fun PersistedBetaBundle.loadedMessage(conversationId: String, id: String, older: Map<String, List<BetaMessage>>): BetaMessage? =
    appState.conversations.firstOrNull { it.id == conversationId }?.messages?.firstOrNull { it.eventIdHex == id }
        ?: older[conversationId]?.firstOrNull { it.eventIdHex == id }

/** The message that a reply to [id] quotes. */
internal fun PersistedBetaBundle.quotedMessage(
    conversationId: String,
    id: String?,
    older: Map<String, List<BetaMessage>>,
    nowMs: Long = PlatformCrypto.nowEpochMillis(),
): BetaMessage? = id?.let { loadedMessage(conversationId, it, older) }
    ?.takeUnless { it.hiddenLocally || it.isExpired(nowMs) || it.eventIdHex in hiddenMessageIds(conversationId) }

internal fun PersistedBetaBundle.withReaction(
    conversationId: String,
    target: String,
    actor: String,
    emoji: String?,
    older: Map<String, List<BetaMessage>>,
): PersistedBetaBundle {
    val reactions = reactionIndex[conversationId].orEmpty()
        .withReaction(target, actor, emoji, before = loadedMessage(conversationId, target, older)?.reactions)
    return copy(reactionIndex = reactionIndex + (conversationId to reactions))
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
    val expired = mutableMapOf<String, MutableSet<String>>()
    val next = history.mapValues { (chat, local) ->
        if (local.pages.none { it.isDue(nowMs) }) return@mapValues local
        val pages = local.pages.mapNotNull { page ->
            val messages = (if (page.isDue(nowMs)) read(chat, page.file) else null) ?: return@mapNotNull page
            val (gone, left) = messages.partition { it.isExpired(nowMs) }
            gone.mapTo(expired.getOrPut(chat) { mutableSetOf() }) { it.eventIdHex }
            if (left.isEmpty()) null
            else page.writtenTo(write(chat, left).also { rewritten(page.file, it) }).copy(expiresAtMs = left.firstDeadline())
        }
        local.copy(pages = pages, hiddenEventIds = local.hiddenEventIds - expired[chat].orEmpty())
    }
    return next to expired
}

private fun HistoryPage.isDue(nowMs: Long) = expiresAtMs?.let { it <= nowMs } == true

internal val BetaMessage.isUnderway: Boolean
    get() = fromMe && (delivery == BetaDeliveryStatus.QUEUED_OFFLINE || delivery == BetaDeliveryStatus.SENDING || copiesWaiting)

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

internal fun PersistedBetaBundle.withOpenChat(conversationId: String) = copy(
    appState = appState.copy(
        activeConversationId = conversationId,
        realCoppiceEncryptionActive = appState.conversations.any { it.id == conversationId && it.isLocalCoppiceBacked },
    ),
)

/** [open] is on the screen, also when the disk still has the chat before it. Nothing may go to that one by mistake. */
internal fun PersistedBetaBundle.stillOpen(open: String?): PersistedBetaBundle =
    if (open == null || open == appState.activeConversationId || appState.conversations.none { it.id == open }) this else withOpenChat(open)

/** Only the [open] chats keep their older messages in memory. Another one loads them again when somebody scrolls up. */
internal fun forgetOtherChats(
    open: Set<String>,
    history: Map<String, LocalHistory>,
    messages: MutableMap<String, List<BetaMessage>>,
    cursors: MutableMap<String, Long>,
    loadedPages: MutableSet<String>,
) {
    messages.keys.retainAll(open)
    cursors.keys.retainAll(open)
    loadedPages.retainAll(open.flatMapTo(HashSet()) { chat -> history[chat]?.pages.orEmpty().map { it.file } })
}

/** Remembers what the screen shows of each chat, because most changes are in another chat or in a Space. */
internal class ShownChats {
    private class Entry(val from: List<Any?>, val chat: BetaConversation, val untilMs: Long)

    private var entries: Map<String, Entry> = emptyMap()

    /** Calls [build] for a chat when something that it is made [from] has changed, and when something in it disappears. */
    fun of(
        chats: List<BetaConversation>,
        nowMs: Long,
        from: (BetaConversation) -> List<Any?>,
        build: (BetaConversation) -> BetaConversation,
    ): List<BetaConversation> {
        entries = chats.associate { chat ->
            val parts = from(chat)
            chat.id to (entries[chat.id]?.takeIf { nowMs < it.untilMs && it.from == parts } ?: entry(parts, build(chat), nowMs))
        }
        return entries.values.map { it.chat }
    }

    private fun entry(from: List<Any?>, built: BetaConversation, nowMs: Long): Entry {
        // Never show an expired message, even before the next sync deletes it.
        val shown = built.withoutExpired(nowMs) ?: built
        return Entry(from, shown, shown.nextDeadlineMs)
    }

    fun clear() {
        entries = emptyMap()
    }
}

/**
 * For a search. Null when [file] can't be read now. After a second try it counts as damaged, so that the rest stays within
 * reach. It stays in [unread] until it can be read.
 */
internal fun readOrSkip(file: String, unread: MutableSet<String>, read: (file: String) -> List<BetaMessage>?): List<BetaMessage>? =
    read(file)?.also { unread -= file } ?: if (unread.add(file)) null else emptyList()

/** How many rows one step of a search reads from the SDK. */
internal const val SDK_ROWS = 32

/**
 * For a search: up to [SDK_ROWS] messages after [cursor] that only the SDK has, up to the row [upTo]. [read] also returns where
 * the next ones begin, and throws when it can't. Like a page, they are tried once more and then skipped. [SearchStep.next] is a row.
 */
internal fun sdkStep(chat: String, cursor: Long, upTo: Long, unread: MutableSet<String>, read: () -> Pair<List<BetaMessage>, Long>): SearchStep {
    val key = "sdk|$chat"
    var next = cursor + SDK_ROWS
    val messages = readOrSkip(key, unread) {
        // Without any progress, the last rows are gone.
        runCatching(read).getOrNull()?.also { next = if (it.second > cursor) it.second else upTo }?.first
    } ?: return SearchStep(null, cursor)
    return SearchStep(messages, next, incomplete = key in unread)
}

/** The pages a search reads next: the first one after [at], and any others that end at the same time. */
internal fun List<HistoryPage>.nextAfter(at: Long): List<HistoryPage> {
    val next = filter { it.newestAtMs > at }.minOfOrNull { it.newestAtMs } ?: return emptyList()
    return filter { it.newestAtMs == next }
}

/** Some older messages, and where the next ones begin. [messages] is null when they weren't read, and [incomplete] if some are damaged. */
internal class SearchStep(val messages: List<BetaMessage>?, val next: Long, val incomplete: Boolean = false)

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

internal class LoadedPage(val file: String, val messages: List<BetaMessage>)

/**
 * The newest page that isn't [loaded]. One that can't be read doesn't keep the older ones out of reach. It still counts as
 * not loaded, so it is tried again the next time.
 */
internal fun List<HistoryPage>.loadNext(loaded: Set<String>, read: (file: String) -> List<BetaMessage>?): LoadedPage? =
    asReversed().asSequence().filter { it.file !in loaded }.firstNotNullOfOrNull { page -> read(page.file)?.let { LoadedPage(page.file, it) } }

/** These messages and those of older [pages], the newest page first. Messages with the same time stay in the order of their page. */
internal fun List<BetaMessage>.withOlder(pages: List<List<BetaMessage>>): List<BetaMessage> =
    (pages.asReversed().flatten() + this).distinctBy { it.eventIdHex }.sortedBy { it.createdAtMs }

/** Loads the next older page into the open thread. True if there was one. */
internal fun AndroidHaydnBetaController.loadHistoryPage(conversationId: String): Boolean {
    val next = bundle.localHistory[conversationId]?.pages.orEmpty()
        .loadNext(loadedHistoryPages) { stateStore.readHistoryPage(conversationId, it) } ?: return false
    loadedHistoryPages += next.file
    hydratedOlderMessages[conversationId] = hydratedOlderMessages[conversationId].orEmpty().withOlder(listOf(next.messages))
    return true
}
