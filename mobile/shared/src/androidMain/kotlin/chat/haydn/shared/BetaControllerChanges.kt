package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/*
 * Looking at every chat takes several requests for each. So the app first asks each server one question about all of
 * them, and then only looks at the chats that changed. A server can't hide more this way than before, and everything is
 * looked at once in a while all the same.
 */

/** How long the servers are believed before everything is looked at again. */
internal const val FULL_LOOK_MS = 30_000L
private const val ASK_AGAIN_MS = 10 * 60_000L
/** A server refuses more than 512. */
private const val NAMES_PER_QUESTION = 500

/** The newest marks: [chats] by group ID, and one for the own account from each server. [silent] servers didn't answer. */
internal data class News(val chats: Map<String, ChangeMark>, val account: Map<String, ChangeMark>, val silent: Set<String> = emptySet())

/** What is remembered between two rounds. Only touched inside `serializedTx`. */
internal class ChangeMemory {
    val watch = ChangeWatch()
    val names = mutableMapOf<String, ChangeName>()
    /** Servers with an older version, and when they were asked. */
    val cannotTell = mutableMapOf<String, Long>()
    /** What the last round knew before it looked. Null if it couldn't ask. */
    var last: News? = null
        set(value) {
            changedSince = value != field
            field = value
        }
    /** Whether [last] is something else than in the round before. */
    var changedSince = true
        private set
    /** Chats where the last look brought something and didn't get to the end. */
    val hasMore = mutableSetOf<String>()

    fun looked(chat: String, finished: Boolean, broughtSomething: Boolean) {
        if (!finished && broughtSomething) hasMore += chat else hasMore -= chat
    }
}

private class Question(val server: String, val relay: HttpRelayClient, val name: ChangeName?, val chats: List<String>)

/** Null when no server can be reached or one can't tell. Then everything has to be looked at. */
internal suspend fun AndroidHaydnBetaController.askWhatChanged(): News? {
    val questions = serializedTx { changeQuestions() } ?: return null
    return try {
        val first = askAll(questions)
        val silent = questions.filter { first[it] == null }
        if (silent.size == questions.size) return null
        val down = silent.map { it.server }.toSet()
        // The second servers of its chats know the same.
        val instead = questions.filter { it.server !in down }.mapNotNull { other ->
            val chats = silent.flatMap { it.chats }
                .filter { name -> bundle.conversationMeta[quilibriumMemory.channels[name] ?: name]?.secondOperatorUrl == other.server }
            if (chats.isEmpty()) null else Question(other.server, other.relay, changeMemory.names["${bundle.appState.meAccountIdHex}|${other.server}"], chats)
        }
        val second = askAll(instead).values
        News(
            chats = (first.values + second).flatMap { it?.chats.orEmpty().entries }.associate { it.key to it.value },
            account = first.values.flatMap { it?.account.orEmpty().entries }.associate { it.key to it.value },
            silent = down,
        )
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
}

private fun AndroidHaydnBetaController.changeQuestions(): List<Question>? {
    val app = bundle.appState
    if (!app.isOnboarded || app.storageInitState != StorageInitState.READY || !app.relayConnected || stateStore.needsReload) return null
    val chats = watchedChats().groupBy { it.originOperatorUrl.trim().trimEnd('/') }
    val servers = app.relayUrls.map { it.trim().trimEnd('/') } + bundle.chatServers(includeArchived = false)
    val now = PlatformCrypto.nowEpochMillis()
    if (chats.keys.any { it !in servers } || servers.any { now - (changeMemory.cannotTell[it] ?: 0L) in 0 until ASK_AGAIN_MS }) return null
    quilibriumMemory.channels = quilibriumChannels(chats.values.flatten())
    return servers.distinct().map { server ->
        val names = chats[server].orEmpty().map { it.groupIdHex }
        Question(server, relayClientForChat(server), changeMemory.names["${app.meAccountIdHex}|$server"], names + quilibriumMemory.channels.filterValues { it in names }.keys)
    }
}

/** Chats that can still change. */
private fun AndroidHaydnBetaController.watchedChats(): List<ConversationCryptoMeta> {
    val archived = bundle.appState.conversations.filter { it.isReadOnlyArchive }.map { it.id }.toSet()
    return bundle.conversationMeta.values.filter { it.groupIdHex !in archived }
}

/** Null for servers that don't answer. */
private suspend fun AndroidHaydnBetaController.askAll(questions: List<Question>): Map<Question, News?> = coroutineScope {
    questions.map { async { it to try { ask(it) } catch (_: IOException) { null } } }.awaitAll().toMap()
}

private suspend fun AndroidHaydnBetaController.ask(question: Question): News {
    var name = question.name ?: askForName(question)
    repeat(2) {
        val names = listOf(name.name) + question.chats
        val replies = names.chunked(NAMES_PER_QUESTION).map { part ->
            question.relay.askWhatChanged(part, question.server).also { check(it.marks.size == part.size) { "Not an answer to the question" } }
        }
        if (replies.all { it.since == name.since }) {
            val marks = names.zip(replies.flatMap { it.marks }.map { ChangeMark(question.server, name.since, it) })
            return News(chats = marks.drop(1).toMap(), account = marks.take(1).toMap())
        }
        // It was restarted, and has new names since.
        name = askForName(question)
    }
    error("This server keeps restarting")
}

private suspend fun AndroidHaydnBetaController.askForName(question: Question): ChangeName = serializedTx {
    val name = question.relay.changeName(question.server, proofSigner("GET", "/v1/changes/name"))
    if (name == null) {
        changeMemory.cannotTell[question.server] = PlatformCrypto.nowEpochMillis()
        error("This server has an older version")
    }
    changeMemory.names["${bundle.appState.meAccountIdHex}|${question.server}"] = name
    name
}

/** The chats to look at now, or null for everything. */
internal fun AndroidHaydnBetaController.chatsWithNews(news: News): List<String>? {
    val now = PlatformCrypto.nowEpochMillis()
    return if (now - lastFullHousekeepingAtMs !in 0 until FULL_LOOK_MS) null else chatsWithNews(news, now)
}

private fun AndroidHaydnBetaController.chatsWithNews(news: News, now: Long): List<String>? {
    if (bundle.appState.lastError != null || hasAccountWork(now)) return null
    if (news.account.any { (name, mark) -> changeMemory.watch.hasNews(name, mark) }) return null
    return watchedChats().map { it.groupIdHex }.filter { chat ->
        val mark = news.chats[chat]
        mark == null || changeMemory.watch.hasNews(chat, mark) || quilibriumHasNews(chat, news) || bundle.canStillSend(chat, ::isConversationFenced) ||
            // A sync does nothing in a stopped chat.
            !isConversationFenced(chat) &&
            (chat in bundle.chatsWithOldName || chat in bundle.chatsToTellRead || chat in bundle.chatsToTellMuted || bundle.conversationMeta[chat]?.let { serversNeedWork(it) || quilibriumNeedsWork(it) } == true)
    }
}

private class HeldChanges(val server: String, val relay: HttpRelayClient, val names: List<String>, val since: String, val marks: List<Long>)

/**
 * After [AndroidHaydnBetaController.syncNow]: returns once there is news for another round, or after a minute or so. False when
 * the servers can't tell or this phone has something left to do, so the next round shouldn't take that long. Returns at once
 * after a round that found something, because it may have made another step possible.
 */
suspend fun AndroidHaydnBetaController.awaitNews(
    /** Also returns once this phone has something to do itself. In an open app that can happen at any time. */
    lookEveryMs: Long? = null,
): Boolean {
    val (held, lookAgain) = serializedTx { changesToHold().let { it to (it == null && needsSecondLook()) } }
    val questions = held ?: return lookAgain
    return channelFlow {
        if (lookEveryMs != null) launch {
            do delay(lookEveryMs) while (serializedTx { changesToHold() != null && !readsOpenChatNow() })
            send(true)
        }
        for (question in questions) launch {
            send(
                try {
                    val reply = holdForNews { question.relay.awaitChanges(question.names, question.server, question.since, question.marks, it) }
                    reply.waits || reply.since != question.since || reply.marks != question.marks
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                },
            )
        }
    }.first()
}

private fun AndroidHaydnBetaController.needsSecondLook(): Boolean = changeMemory.last?.let { last ->
    last.silent.isEmpty() && (last.chats + last.account).any { (name, mark) -> changeMemory.watch.needsOnlySecondLook(name, mark) }
} == true

private fun AndroidHaydnBetaController.changesToHold(): List<HeldChanges>? {
    val last = changeMemory.last ?: return null
    // A linked browser can ask for something at any time.
    if (bundle.browserLinks.isNotEmpty() || state.value.accountDeletion != null || quilibriumMemory.stopped.isNotEmpty()) return null
    val now = PlatformCrypto.nowEpochMillis()
    if (last.silent.isEmpty()) {
        if (chatsWithNews(last, now)?.isEmpty() != true) return null
    } else {
        // Something always stays undone then, and is tried again in the next round. Two rounds without anything new have to do.
        if (changeMemory.changedSince || hasAccountWork(now) ||
            last.chats.keys.any { it in changeMemory.hasMore || bundle.canStillSend(it, ::isConversationFenced) }
        ) return null
    }
    return changeQuestions()?.filter { it.server !in last.silent }?.flatMap { question ->
        val name = question.name ?: return null
        // With the chats that it answered for instead of another server.
        val chats = last.chats.filterValues { it.server == question.server }
        val marks = mapOf(name.name to last.account[name.name]) + chats
        // Otherwise it was restarted, or there is a new chat.
        if (marks.values.any { it?.since != name.since } || !chats.keys.containsAll(question.chats)) return null
        marks.mapValues { it.value!!.number }.inQuestions().map { (names, numbers) ->
            HeldChanges(question.server, question.relay, names, name.since, numbers)
        }
    }?.takeIf { it.size <= MOST_HELD }
}

/** Names and their marks, in as many questions as a server needs to take them. */
internal fun Map<String, Long>.inQuestions(): List<Pair<List<String>, List<Long>>> =
    entries.chunked(NAMES_PER_QUESTION).map { part -> part.map { it.key } to part.map { it.value } }

/** Something waits to be sent that another round could send. */
internal fun PersistedBetaBundle.canStillSend(chat: String, isFenced: (String) -> Boolean): Boolean =
    !isFenced(chat) && outboxDrafts[chat].orEmpty().any { it.status == "queued" || it.status == "prepared" }

/** Something isn't sent, also when it was stopped for good. */
internal fun AndroidHaydnBetaController.hasUnsent(chat: String): Boolean =
    bundle.outboxDrafts[chat].orEmpty().any { it.status != "uploaded" && it.status != "abandoned" }

/** Something about the account or a new chat that this phone itself still has to do. An answer from others is news. */
private fun AndroidHaydnBetaController.hasAccountWork(nowMs: Long): Boolean =
    hasUnfinishedRequests(nowMs) ||
        bundle.pendingOutgoingInvites.values.any { !it.submitted && !it.isExpired(nowMs) } ||
        bundle.heldInviteRequests.values.any { it.notBeforeSecs <= nowMs / 1000L } ||
        bundle.pendingOutgoingHandles.values.any { it.isToSend(nowMs) } ||
        bundle.appState.activeDeviceLinkSession != null

/** Nobody can accept it any more, but an answer from before that can still be there. */
internal fun PendingOutgoingInvite.isExpired(nowMs: Long): Boolean = expiresAtMs in 1..nowMs

/** By then a server has deleted the answer too. */
internal fun PendingOutgoingInvite.isOver(nowMs: Long): Boolean = expiresAtMs > 0L && nowMs > expiresAtMs + 30L * 86_400_000L + 60_000L

internal const val SEND_REQUEST_FOR_MS = 30L * 86_400_000L
private val REQUEST_ID = Regex("^[0-9a-f]{64}$")

/** A server keeps a request by username for 30 days, so after that there is no use in sending it. */
internal fun PendingOutgoingHandleRequest.isToSend(nowMs: Long): Boolean =
    !submitted && nowMs >= retryAfterMs && nowMs - createdAtMs <= SEND_REQUEST_FOR_MS && introProofJson.isNotBlank() && REQUEST_ID.matches(requestId)

/** Its username isn't there right now. It may come back, but nobody has to ask all the time. */
internal fun PendingOutgoingHandleRequest.triedInVain(nowMs: Long) = copy(retryAfterMs = nowMs + 6L * 3_600_000L)
