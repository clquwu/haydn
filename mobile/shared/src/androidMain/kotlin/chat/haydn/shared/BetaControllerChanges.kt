package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/*
 * Looking at every chat takes several requests for each. So the app first asks each server one question about all of
 * them, and then only looks at the chats that changed. A server can't hide more this way than before, and everything is
 * looked at once in a while all the same.
 */

/** How long the servers are believed before everything is looked at again. */
internal const val FULL_LOOK_MS = 30_000L
private const val ASK_AGAIN_MS = 10 * 60_000L

/** The newest marks: [chats] by group ID, and one for the own account from each server. */
internal class News(val chats: Map<String, ChangeMark>, val account: Map<String, ChangeMark>)

/** What is remembered between two rounds. Only touched inside `serializedTx`. */
internal class ChangeMemory {
    val watch = ChangeWatch()
    val names = mutableMapOf<String, ChangeName>()
    /** Servers with an older version, and when they were asked. */
    val cannotTell = mutableMapOf<String, Long>()
}

private class Question(val server: String, val relay: HttpRelayClient, val name: ChangeName?, val chats: List<String>)

/** Null when a server can't be reached or can't tell. Then everything has to be looked at. */
internal suspend fun AndroidHaydnBetaController.askWhatChanged(): News? {
    val questions = serializedTx { changeQuestions() } ?: return null
    return try {
        val answers = coroutineScope { questions.map { async { askEither(it) } }.awaitAll() }
        News(
            chats = answers.flatMap { it.chats.entries }.associate { it.key to it.value },
            account = answers.flatMap { it.account.entries }.associate { it.key to it.value },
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
    return servers.distinct().map { server ->
        Question(server, relayClientForChat(server), changeMemory.names["${app.meAccountIdHex}|$server"], chats[server].orEmpty().map { it.groupIdHex })
    }
}

/** Chats that can still change. */
private fun AndroidHaydnBetaController.watchedChats(): List<ConversationCryptoMeta> {
    val archived = bundle.appState.conversations.filter { it.isReadOnlyArchive }.map { it.id }.toSet()
    return bundle.conversationMeta.values.filter { it.groupIdHex !in archived }
}

/** When a server doesn't answer, the second servers of its chats know the same. */
private suspend fun AndroidHaydnBetaController.askEither(question: Question): News = try {
    ask(question)
} catch (e: IOException) {
    val chats = question.chats.groupBy { bundle.conversationMeta[it]?.secondOperatorUrl.orEmpty() }
    if (chats.isEmpty() || "" in chats) throw e
    val answers = chats.map { (second, ids) ->
        ask(Question(second, relayClientForChat(second), changeMemory.names["${bundle.appState.meAccountIdHex}|$second"], ids))
    }
    News(answers.flatMap { it.chats.entries }.associate { it.key to it.value }, emptyMap())
}

private suspend fun AndroidHaydnBetaController.ask(question: Question): News {
    var name = question.name ?: askForName(question)
    repeat(2) {
        val names = listOf(name.name) + question.chats
        val replies = names.chunked(500).map { part ->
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
    val app = bundle.appState
    if (now - lastFullHousekeepingAtMs !in 0 until FULL_LOOK_MS || app.lastError != null || hasAccountWork(now)) return null
    if (news.account.any { (name, mark) -> changeMemory.watch.hasNews(name, mark) }) return null
    return watchedChats().map { it.groupIdHex }.filter { chat ->
        val mark = news.chats[chat]
        mark == null || changeMemory.watch.hasNews(chat, mark) || hasUnsent(chat) || chat in bundle.chatsWithOldName ||
            bundle.conversationMeta[chat]?.let { secondServerIsOff(it) } == true
    }
}

internal fun AndroidHaydnBetaController.hasUnsent(chat: String): Boolean =
    bundle.outboxDrafts[chat].orEmpty().any { it.status != "uploaded" && it.status != "abandoned" }

/** Something about the account or a new chat that this phone itself still has to do. An answer from others is news. */
private fun AndroidHaydnBetaController.hasAccountWork(nowMs: Long): Boolean =
    hasUnfinishedRequests(nowMs) ||
        bundle.pendingOutgoingInvites.values.any { !it.submitted || (it.expiresAtMs in 1..nowMs) } ||
        bundle.heldInviteRequests.values.any { it.notBeforeSecs <= nowMs / 1000L } ||
        bundle.pendingOutgoingHandles.values.any { !it.submitted && it.retryAfterMs <= nowMs } ||
        bundle.appState.activeDeviceLinkSession != null
