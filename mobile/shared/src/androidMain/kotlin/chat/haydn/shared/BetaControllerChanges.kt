package chat.haydn.shared

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/*
 * Looking at every chat takes several requests for each. So the app first asks each server one question about all of
 * them, and then only looks at the chats that changed. A server can't hide more this way than before, and everything is
 * looked at once in a while all the same.
 */

/** How long the servers are believed before everything is looked at again. */
internal const val FULL_LOOK_MS = 30_000L
private const val ASK_BESIDE_MS = 3_000L
private const val ASK_AGAIN_MS = 10 * 60_000L
/** A server refuses more than 512. */
private const val NAMES_PER_QUESTION = 500

/**
 * The newest marks: [chats] by group ID, and [account] for those of open invites and requests. [own] is for the user's own account,
 * by server, only where one question has to be about everything. [silent] servers didn't answer.
 */
internal data class News(
    val chats: Map<String, ChangeMark>, val account: Map<String, ChangeMark>, val silent: Set<String> = emptySet(), val own: Map<String, ChangeMark> = emptyMap(),
)

/** What is remembered between two rounds. Only touched inside `serializedTx`. */
internal class ChangeMemory {
    val watch = ChangeWatch()
    val names = mutableMapOf<String, ChangeName>()
    /**
     * By contact, what the server of the chat said about their device list when it was fetched last. Such a server can stay
     * behind another one, and that is no news. Only for deciding when to look, never for whether something may be sent.
     */
    val fetchedLists = mutableMapOf<String, Long>()
    /** By contact in [archivedMembers], when their list may be looked at again, if nobody keeps it up to date by itself. */
    val nextTryOfListMs = mutableMapOf<String, Long>()
    /** What the last round knew before it looked, and what it read beside that. Null if it couldn't ask. */
    var last: News? = null
    private var asked: News? = null
    /** Whether the servers said something else than in the round before. */
    var changedSince = true
        private set
    /** Chats where the last look brought something and didn't get to the end. */
    val hasMore = mutableSetOf<String>()
    /** By chat, when its other server was last read because a message was missing. */
    val lookedForLostAtMs = mutableMapOf<String, Long>()
    /** During a slow round, when servers without open questions are asked again. */
    @Volatile var askBesideAtMs = 0L
    /** Chats where the last look took long and led to nothing. */
    val slow = mutableSetOf<String>()

    /** What the servers said in this round. */
    fun begins(news: News?) {
        changedSince = news != asked
        asked = news
        last = if (news == null) null else last?.takeIf { it.chats.keys == news.chats.keys }?.let { news.copy(chats = news.chats.withNewer(it.chats)) } ?: news
    }

    fun looked(chat: String, finished: Boolean, broughtSomething: Boolean) {
        if (!finished && broughtSomething) hasMore += chat else hasMore -= chat
    }
}

/** Marks only grow, as long as the server doesn't restart. */
internal fun Map<String, ChangeMark>.withNewer(other: Map<String, ChangeMark>): Map<String, ChangeMark> = mapValues { (name, mark) ->
    other[name]?.takeIf { it.server == mark.server && it.since == mark.since && it.number > mark.number } ?: mark
}

/**
 * The accounts of open invites and requests, where the answers to them arrive. Before them the user's own, which is null, but
 * only if nobody is in between: the server knows then anyway that all of this is one phone. Otherwise see [OwnClock].
 */
private class Question(
    val server: String, val relay: HttpRelayClient, val accounts: List<ChatAccount?>, val chats: List<String>,
    /** The accounts whose device lists are watched there, see [RecordWatch]. */
    val lists: List<String> = emptyList(),
)

private fun AndroidHaydnBetaController.nameOf(question: Question, account: ChatAccount?) =
    "${account?.accountIdHex ?: bundle.appState.meAccountIdHex}|${question.server}"

/** Of invites that nobody used yet, and of requests without an answer. */
internal fun PersistedBetaBundle.accountsThatWait(server: String): List<ChatAccount> =
    (publishedInviteOffers.values.map { it.originOperatorUrl to it.me } + pendingOutgoingInvites.values.map { it.originOperatorUrl to it.me } +
        pendingOutgoingHandles.values.map { it.originOperatorUrl to it.askedBy })
        .mapNotNull { (at, account) -> account.takeIf { at.trim().trimEnd('/') == server } }.distinctBy { it.accountIdHex }

/** Null when no server can be reached. Then everything has to be looked at. If a server takes long, [soFar] hears what the others said. */
internal suspend fun AndroidHaydnBetaController.askWhatChanged(soFar: suspend (News) -> Unit): News? {
    val questions = serializedTx { changeQuestions() } ?: return null
    if (questions.isEmpty()) return News(emptyMap(), emptyMap())
    return try {
        val first = askTogether(questions, ::ask) { answers ->
            soFar(News(answers.values.flatMap { it.chats.entries }.associate { it.key to it.value }, answers.values.flatMap { it.account.entries }.associate { it.key to it.value }))
        }
        val silent = questions.filter { first[it] == null }
        if (silent.size == questions.size) return null
        val down = silent.map { it.server }.toSet()
        // The second servers of its chats know the same.
        val instead = questions.filter { it.server !in down }.mapNotNull { other ->
            val chats = silent.flatMap { it.chats }
                .filter { name -> bundle.conversationMeta[quilibriumMemory.channels[name] ?: name]?.secondOperatorUrl == other.server }
            if (chats.isEmpty()) null else Question(other.server, other.relay, other.accounts, other.chats + chats, other.lists)
        }
        val second = askTogether(instead, ::ask).values
        News(
            chats = (first.values + second).flatMap { it?.chats.orEmpty().entries }.associate { it.key to it.value },
            account = first.values.flatMap { it?.account.orEmpty().entries }.associate { it.key to it.value },
            silent = down,
            own = first.values.flatMap { it?.own.orEmpty().entries }.associate { it.key to it.value },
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
    val mine = app.relayUrls.map { it.trim().trimEnd('/') }
    val servers = mine + bundle.chatServers(includeArchived = false)
    if (chats.keys.any { it !in servers }) return null
    quilibriumMemory.channels = quilibriumChannels(chats.values.flatten())
    val boxes = bundle.boxesByServer().filterKeys(::mayContact)
    return servers.distinct().map { server ->
        val names = chats[server].orEmpty().map { it.groupIdHex }
        val channels = quilibriumMemory.channels.filterValues { it in names }.keys
        val relay = relayClientForChat(server)
        // Somebody else's server doesn't know the user. It would refuse the whole question, and learn whose chats these are.
        val own = if (server !in mine || relay.hasLineTo(server)) emptyList() else listOf(null)
        Question(server, relay, own + bundle.accountsThatWait(server), names + channels + boxes[server].orEmpty(), listsToWatch(server, chats[server].orEmpty()))
    }.filter { it.accounts.isNotEmpty() || it.chats.isNotEmpty() } +
        (boxes - servers.toSet()).map { (server, names) -> Question(server, relayClientForChat(server), emptyList(), names, listsToWatch(server, emptyList())) }
}

/** Chats that can still change. */
private fun AndroidHaydnBetaController.watchedChats(): List<ConversationCryptoMeta> {
    val archived = bundle.appState.conversations.filter { it.isReadOnlyArchive }.map { it.id }.toSet()
    return bundle.conversationMeta.values.filter { it.groupIdHex !in archived }
}

private suspend fun AndroidHaydnBetaController.ask(question: Question): News {
    suspend fun askForNames(known: Boolean) = question.accounts.map { account ->
        changeMemory.names[nameOf(question, account)].takeIf { known } ?: askForName(question, account)
    }
    var own = askForNames(known = true)
    repeat(2) {
        val names = own.map { it.name } + question.chats
        val since = own.firstOrNull()?.since
        marksOneByOne(question, own.map { it.name })?.let { marks ->
            if (own.all { it.since == since } && marks.values.all { it.since == (since ?: marks.values.first().since) }) {
                return question.news(own, marks)
            }
            own = askForNames(known = false)
            return@repeat
        }
        val replies = names.chunked(NAMES_PER_QUESTION).map { part ->
            question.relay.askWhatChanged(part, question.server).also { check(it.marks.size == part.size) { "Not an answer to the question" } }
        }
        val told = since ?: replies.first().since
        if (own.all { it.since == since } && replies.all { it.since == told }) {
            return question.news(own, names.zip(replies.flatMap { it.marks }.map { ChangeMark(question.server, told, it) }).toMap())
        }
        // It was restarted, and has new names since.
        own = askForNames(known = false)
    }
    error("This server keeps restarting")
}

/**
 * What the servers of the [known] marks say now. Where questions stay open, every change comes by itself. Others are asked, and
 * none that is silent holds up the rest.
 */
internal suspend fun AndroidHaydnBetaController.newestMarks(known: Map<String, ChangeMark>): Map<String, ChangeMark> {
    val now = SystemClock.elapsedRealtime()
    val asksNow = now >= changeMemory.askBesideAtMs
    if (asksNow) changeMemory.askBesideAtMs = now + ASK_BESIDE_MS
    val answers = askTogether(known.values.map { it.server }.distinct(), { server ->
        val relay = relayClientForChat(server)
        if (relay.hasLineTo(server)) standingQuestions.newest(server)
        else if (!asksNow) emptyMap()
        else known.filterValues { it.server == server }.keys.chunked(NAMES_PER_QUESTION).flatMap { names ->
            val reply = relay.askWhatChanged(names, server)
            names.zip(reply.marks) { name, mark -> name to ChangeMark(server, reply.since, mark) }
        }.toMap()
    })
    return answers.values.filterNotNull().fold(emptyMap()) { all, some -> all + some }
}

/** [names] are those of its accounts, in the same order. */
private fun Question.news(names: List<ChangeName>, marks: Map<String, ChangeMark>): News {
    val (own, waiting) = accounts.zip(names).partition { (account, _) -> account == null }
    return News(
        chats = chats.associateWith { marks.getValue(it) }, account = waiting.associate { (_, name) -> name.name to marks.getValue(name.name) },
        own = own.associate { (_, name) -> server to marks.getValue(name.name) },
    )
}

/** With a question for each chat, so that the server can't tell which ones belong together. Null if nobody is in between. */
private suspend fun AndroidHaydnBetaController.marksOneByOne(question: Question, own: List<String>): Map<String, ChangeMark>? {
    if (!question.relay.hasLineTo(question.server)) return null
    val units = own.map { listOf(it) } + question.chats.oneByOne { quilibriumMemory.channels[it] ?: it }
    return standingQuestions.marksOf(question.server, units).also {
        // Chats go first. For whoever finds no place, the list is fetched before each message.
        recordWatch.watch(question.server, question.lists, QUESTIONS_AT_ONCE - units.size)
    }
}

/** What one phone asks on one connection at the same time, for each of the two kinds of questions. The rest is left free. */
internal const val QUESTIONS_AT_ONCE = 60

/** The names of each chat together. Somebody with more chats than questions has several in one, always the same ones. */
internal fun List<String>.oneByOne(chatOf: (String) -> String): List<List<String>> {
    val chats = distinct().groupBy(chatOf)
    val most = QUESTIONS_AT_ONCE - 10
    if (chats.size <= most) return chats.values.toList()
    return chats.entries.groupBy { (chat, _) -> Math.floorMod(chat.hashCode(), most) }.values.map { some -> some.flatMap { it.value } }
}

private suspend fun AndroidHaydnBetaController.askForName(question: Question, account: ChatAccount?): ChangeName {
    // Only signing needs the turn. A server that doesn't answer would hold up everything else.
    val (key, proof) = serializedTx {
        nameOf(question, account) to proofSigner("GET", "/v1/changes/name", me = account)(question.relay.originAuthority(question.server))
    }
    val name = question.relay.changeName(question.server) { proof }
    // Another account can have been restored meanwhile.
    serializedTx { if (nameOf(question, account) == key) changeMemory.names[key] = name }
    return name
}

/** The chats to look at now, or null for everything. */
internal fun AndroidHaydnBetaController.chatsWithNews(news: News): List<String>? {
    val now = PlatformCrypto.nowEpochMillis()
    return if (now - lastFullHousekeepingAtMs !in 0 until FULL_LOOK_MS) null else chatsWithNews(news, now)
}

private fun AndroidHaydnBetaController.chatsWithNews(news: News, now: Long): List<String>? {
    if (bundle.appState.lastError.let { it != null && it != ownError } || hasAccountWork(now)) return null
    if (news.account.any { (name, mark) -> changeMemory.watch.hasNews(name, mark) } || archivedMembersHaveNews()) return null
    val chats = watchedChats()
    val lists = chats.map { it.originOperatorUrl.trim().trimEnd('/') }.distinct().associateWith(recordWatch::marks)
    return chats.filter { meta ->
        hasWork(meta.groupIdHex, news) || !isConversationFenced(meta.groupIdHex) && hasNewList(meta.peerAccountIdHex, lists.getValue(meta.originOperatorUrl.trim().trimEnd('/')))
    }.map { it.groupIdHex }
}

private fun AndroidHaydnBetaController.hasWork(chat: String, news: News): Boolean {
    val mark = news.chats[chat]
    return mark == null || changeMemory.watch.hasNews(chat, mark) || quilibriumHasNews(chat, news) || bundle.canStillSend(chat, ::isConversationFenced) ||
        // A sync does nothing in a stopped chat.
        !isConversationFenced(chat) &&
        (countsNeedWork(chat) || bundle.owesProfileNow(chat) || chat in bundle.chatsToTellRead || bundle.conversationMeta[chat]?.let { serversNeedWork(it) || canReadLeftServer(it) || quilibriumMayWorkNow(it) } == true)
}

/** Those where a server has something new, or that have something to send. The rest of the round looks at everything else. */
internal fun AndroidHaydnBetaController.chatsToReadFirst(news: News): List<String> = watchedChats().map { it.groupIdHex }.filter { chat ->
    val mark = news.chats[chat] ?: return@filter false
    !isConversationFenced(chat) && (changeMemory.watch.hasNews(chat, mark) || bundle.canStillSend(chat, ::isConversationFenced))
}

/** Nothing happened in this chat since it was read, and nothing waits in it. */
internal fun AndroidHaydnBetaController.isQuiet(chat: String): Boolean {
    val news = changeMemory.last ?: return false
    return bundle.conversationMeta[chat]?.enrollmentComplete == true && !hasUnsent(chat) && !hasWork(chat, news)
}

private class HeldChanges(
    val server: String, val relay: HttpRelayClient, val names: List<String>, val since: String, val marks: List<Long>,
    /** The marks of device lists that are no news, by account. */
    val lists: Map<String, Set<Long>>,
) {
    /** Returns once something is different, or after a minute or so. */
    suspend fun await(controller: AndroidHaydnBetaController): Boolean {
        if (!relay.hasLineTo(server)) {
            val reply = controller.holdForNews { relay.awaitChanges(names, server, since, marks, it) }
            return reply.waits || reply.since != since || reply.marks != marks
        }
        // These questions are open all the time. This only listens for the answers.
        val known = names.zip(marks) { name, mark -> name to ChangeMark(server, since, mark) }.toMap()
        return withTimeoutOrNull(Random.nextLong(30_000L, 120_000L)) {
            channelFlow {
                launch { send(controller.standingQuestions.awaitOther(server, known)) }
                launch { controller.recordWatch.awaitMark(server) { account, mark -> lists[account]?.contains(mark) == false }; send(true) }
            }.first()
        } ?: true
    }
}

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
    return ownClock.whileWaiting { channelFlow {
        // Nothing to hear about yet.
        if (questions.isEmpty()) launch { delay(Random.nextLong(30_000L, 120_000L)); send(true) }
        if (lookEveryMs != null) launch {
            do {
                delay(lookEveryMs)
                // Has its own pauses, which are shorter than the wait for news can be.
                keepSpaceHubsInStep()
            } while (serializedTx { changesToHold() != null && !readsOpenChatNow() } && postsWaitMs() != 0L)
            send(true)
        }
        // The servers of chats know nothing about those of Spaces.
        postsWaitMs()?.let { launch { delay(it); send(true) } }
        for (question in questions) launch {
            send(
                try {
                    question.await(this@awaitNews)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    false
                },
            )
        }
    }.first() }
}

private fun AndroidHaydnBetaController.needsSecondLook(): Boolean = changeMemory.last?.let { last ->
    last.silent.isEmpty() && (last.chats + last.account).any { (name, mark) -> changeMemory.watch.needsOnlySecondLook(name, mark) }
} == true

private fun AndroidHaydnBetaController.changesToHold(): List<HeldChanges>? {
    val last = changeMemory.last ?: return null
    // A linked browser can ask for something at any time.
    if (bundle.browserLinks.isNotEmpty() || state.value.accountDeletion != null || quilibriumMemory.stopped.isNotEmpty()) return null
    val now = PlatformCrypto.nowEpochMillis()
    if (groupsHaveWork()) return null
    if (last.silent.isEmpty()) {
        if (chatsWithNews(last, now)?.isEmpty() != true || groupsWithNews(last).isNotEmpty()) return null
    } else {
        // Something always stays undone then, and is tried again in the next round. Two rounds without anything new have to do.
        if (changeMemory.changedSince || hasAccountWork(now) ||
            last.chats.keys.any { it in changeMemory.hasMore || bundle.canStillSend(it, ::isConversationFenced) }
        ) return null
    }
    return changeQuestions()?.filter { it.server !in last.silent }?.flatMap { question ->
        val own = question.accounts.map { changeMemory.names[nameOf(question, it)] ?: return null }
        val since = own.firstOrNull()?.since ?: question.chats.firstOrNull()?.let { last.chats[it] }?.since ?: return null
        // With the chats that it answered for instead of another server.
        val chats = last.chats.filterValues { it.server == question.server }
        val marks = question.accounts.zip(own).associate { (account, name) -> name.name to if (account == null) last.own[question.server] else last.account[name.name] } + chats
        // Otherwise it was restarted, or there is a new chat.
        if (own.any { it.since != since } || marks.values.any { it?.since != since } || !chats.keys.containsAll(question.chats)) return null
        val lists = listsThatAreNoNews(question)
        marks.mapValues { it.value!!.number }.inQuestions().map { (names, numbers) ->
            HeldChanges(question.server, question.relay, names, since, numbers, lists)
        }
    }?.takeIf { it.size <= MOST_HELD }
}

/** What this phone has, and what the last round already saw and couldn't settle. */
private fun AndroidHaydnBetaController.listsThatAreNoNews(question: Question): Map<String, Set<Long>> {
    val marks = recordWatch.marks(question.server)
    return question.lists.associateWith { contact ->
        setOfNotNull(RecordWatch.NOT_HERE, marks[contact], bundle.peerStatementsJson[contact]?.let { expectedMark(contact) })
    }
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
    hasUnfinishedRequests() ||
        bundle.pendingOutgoingInvites.values.any { !it.submitted && !it.isExpired(nowMs) } ||
        bundle.heldInviteRequests.values.any { it.notBeforeSecs <= nowMs / 1000L } ||
        bundle.pendingOutgoingHandles.values.any { it.isToSend(nowMs) } ||
        bundle.appState.activeDeviceLinkSession != null

/** Nobody can accept it any more, but an answer from before that can still be there. */
internal fun PendingOutgoingInvite.isExpired(nowMs: Long): Boolean = expiresAtMs <= nowMs

/** By then a server has deleted the answer too. */
internal fun PendingOutgoingInvite.isOver(nowMs: Long): Boolean = nowMs > expiresAtMs + 30L * 86_400_000L + 60_000L

internal const val SEND_REQUEST_FOR_MS = 30L * 86_400_000L
private val REQUEST_ID = Regex("^[0-9a-f]{64}$")

/** A server keeps a request by username for 30 days, so after that there is no use in sending it. */
internal fun PendingOutgoingHandleRequest.isToSend(nowMs: Long): Boolean =
    !submitted && nowMs >= retryAfterMs && nowMs - createdAtMs <= SEND_REQUEST_FOR_MS && introProofJson.isNotBlank() && REQUEST_ID.matches(requestId)

/** Its username isn't there right now. It may come back, but nobody has to ask all the time. */
internal fun PendingOutgoingHandleRequest.triedInVain(nowMs: Long) = copy(retryAfterMs = nowMs + 6L * 3_600_000L)
