package chat.haydn.shared

import java.io.File
import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/*
 * What the user's real account does by itself has a clock of its own. If it asked for something each time a message comes, the
 * phone is unlocked or the network changes, its server would soon know which chats belong to it, by the time alone: chats are read
 * with accounts of their own, and at just these moments.
 *
 * So nothing of it is part of a round that reads or sends in a chat. Two questions stay open instead, also while the phone is
 * locked: whether there is news for the account, and whether its device list changed. They begin some minutes after a
 * connection does. What has to be signed is done when one of them says so, or at a random time.
 *
 * Only what a person waits for happens at once: making, deleting and restoring an account, setting or removing a username,
 * answering a request, a new device, "Save now" for a backup, and vouchers for a file when there are none left.
 */
internal class OwnClock(
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val random: Random = Random.Default,
    /** How long after a start or a break nothing happens yet. */
    private val firstAfterMs: () -> Long = { random.nextLong(START_AFTER_MS, START_WITHIN_MS) },
    /** Sees to the open questions. [mayAsk] is false while the phone is locked: nothing new is asked then. */
    private val keepOpen: suspend (mayAsk: Boolean) -> Unit,
    /** Everything else. It only asks for what is due. */
    private val turn: suspend () -> Unit,
    /** The first time is only waited for if this is false. */
    private val isUrgent: () -> Boolean = { false },
    /** The keys only work while the phone is unlocked. */
    private val isLocked: () -> Boolean = { false },
    /** Calls [hasNews] for as long as this runs. */
    private val listen: suspend () -> Unit = {},
) {
    private val news = MutableStateFlow(0)
    private var job: Job? = null
    private var usedAtMs: Long? = null
    private var unlockedAtMs: Long? = null
    private var watchers = 0
    private var waiting = 0
    /** Since when the phone is in use without a longer break, and the time of the first turn after that. */
    @Volatile var activeSinceMs: Long? = null
        private set

    /** Somebody looks for messages. That only keeps this going, and starts nothing. */
    fun touch() = synchronized(this) {
        val now = nowMs()
        usedAtMs = now
        if (activeSinceMs == null || !isUnlocked()) activeSinceMs = now
        unlockedAtMs = now
        begin()
    }

    /** While [wait] only waits for news of the chats, which can take hours. Otherwise the next message would start all this again. */
    suspend fun <T> whileWaiting(wait: suspend () -> T): T {
        synchronized(this) { touch(); waiting++ }
        try {
            return wait()
        } finally {
            synchronized(this) { waiting--; unlockedAtMs = nowMs(); usedAtMs = unlockedAtMs }
        }
    }

    /** For as long as a locked phone waits for messages, the open questions stay as they are. */
    suspend fun whileLocked(): Nothing {
        synchronized(this) { watchers++; begin() }
        try {
            awaitCancellation()
        } finally {
            synchronized(this) { watchers--; usedAtMs = nowMs() }
        }
    }

    private fun begin() {
        if (job?.isActive != true) job = scope.launch { run() }
    }

    /** A server says that there is something new for the account. */
    fun hasNews() = news.update { it + 1 }

    fun stop() = synchronized(this) {
        job?.cancel()
        job = null
        activeSinceMs = null
    }

    private fun isRecent(atMs: Long?) = atMs != null && nowMs() - atMs < UNUSED_MS

    private fun isUnlocked() = waiting > 0 || isRecent(unlockedAtMs)

    private suspend fun run() = coroutineScope {
        val listener = launch { listen() }
        var began: Long? = null
        var firstAtMs = 0L
        var wasLocked = false
        while (synchronized(this@OwnClock) { watchers > 0 || waiting > 0 || isRecent(usedAtMs) }) {
            val since = synchronized(this@OwnClock) { activeSinceMs.takeIf { isUnlocked() } }
            val locked = isLocked()
            // What became due while the phone was locked must not happen just after the unlock either.
            if (since != began || wasLocked && !locked && nowMs() >= firstAtMs) {
                began = since
                firstAtMs = nowMs() + firstAfterMs()
            }
            wasLocked = locked
            val seen = news.value
            val isTime = since != null && !locked && (nowMs() >= firstAtMs || isUrgent())
            attempt { keepOpen(isTime) }
            if (isTime) attempt { turn() }
            val pause = if (!locked && isUrgent()) random.nextLong(URGENT_AFTER_MS, LOOK_AFTER_MS) else random.nextLong(LOOK_AFTER_MS, LOOK_WITHIN_MS)
            // News that comes now has nothing to do with the start. What was there before waits for its time.
            val isNew = withTimeoutOrNull(pause) { news.first { it != seen } } != null
            if (isNew && since != null && !isLocked()) firstAtMs = minOf(firstAtMs, nowMs())
        }
        listener.cancel()
    }

    private suspend fun attempt(work: suspend () -> Unit) {
        try {
            work()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The next look tries again.
        }
    }

    companion object {
        const val START_AFTER_MS = 60_000L
        const val START_WITHIN_MS = 5 * 60_000L
        private const val URGENT_AFTER_MS = 10_000L
        private const val LOOK_AFTER_MS = 20_000L
        private const val LOOK_WITHIN_MS = 50_000L
        private const val UNUSED_MS = 180_000L
    }
}

/** What is known about the user's own list and account. The marks are kept until another one comes. */
internal class OwnMemory(private val nowMs: () -> Long, private val random: Random = Random.Default) {
    /** By server, whether something happened for the account, from whichever question said so. */
    val marks = java.util.concurrent.ConcurrentHashMap<String, ChangeMark>()
    /** Per server, the name under which it marks that. */
    val names = java.util.concurrent.ConcurrentHashMap<String, ChangeName>()
    @Volatile private var confirmedAtMs: Long? = null
    @Volatile private var fetchAgainAtMs = 0L
    /** When requests and usernames are looked at even if no server speaks of news. */
    @Volatile private var lookAtMs = 0L
    @Volatile private var lookBlindAtMs = 0L
    /** How many looks in a row weren't finished, what the servers had said before the last of them, and when to try again. */
    @Volatile private var failed = 0
    @Volatile private var failedMarks: Map<String, ChangeMark> = emptyMap()
    @Volatile private var tryAtMs = 0L
    @Volatile private var requestMarks: Map<String, ChangeMark> = emptyMap()
    /** What the last turn couldn't do. */
    @Volatile var issues: List<String> = emptyList()

    /** A server said, or the list itself showed, that the phone has the newest one. */
    fun confirmed(ageMs: Long = 0) {
        confirmedAtMs = maxOf(confirmedAtMs ?: Long.MIN_VALUE, nowMs() - ageMs)
        fetchAgainAtMs = nowMs() + random.nextLong(FETCH_AFTER_MS, FETCH_WITHIN_MS)
    }

    fun isTimeToFetch() = nowMs() >= fetchAgainAtMs

    /**
     * Whether what was said counts for reading and sending. After a start it isn't asked right away, so [activeSinceMs] counts as
     * well: the clock comes to it within minutes. The contacts of a removed phone don't wait for that, they check for themselves.
     */
    fun isListConfirmed(activeSinceMs: Long?): Boolean = ageMs(activeSinceMs) in 0..RecordWatch.OLDEST_MS

    fun ageMs(activeSinceMs: Long?): Long = listOfNotNull(confirmedAtMs, activeSinceMs).maxOrNull()?.let { nowMs() - it } ?: Long.MAX_VALUE

    fun isTimeToLook() = nowMs() >= lookAtMs

    /** The same while a server can't say whether there is news. */
    fun isTimeToLookBlind() = nowMs() >= lookBlindAtMs

    /** Whether something that waits can be tried, or whether [mark] says anything that the last look didn't fail with. */
    fun isTimeToTry(server: String? = null, mark: ChangeMark? = null) = nowMs() >= tryAtMs || mark != null && failedMarks[server] != mark

    /**
     * After a look, with the [marks] from before it. While looks fail, the next ones wait longer each time. A server can refuse
     * something for ever, for example to remove a username, and the account would ask it all day.
     */
    fun looked(finished: Boolean, marks: Map<String, ChangeMark>) {
        failed = if (finished) 0 else failed + 1
        failedMarks = if (finished) emptyMap() else marks
        tryAtMs = if (finished) 0 else nowMs() + (random.nextLong(TRY_AFTER_MS, TRY_WITHIN_MS) shl (failed - 1).coerceAtMost(TRY_DOUBLED))
        lookBlindAtMs = maxOf(tryAtMs, nowMs() + random.nextLong(BLIND_AFTER_MS, BLIND_WITHIN_MS))
        lookAtMs = if (finished) nowMs() + random.nextLong(LOOK_AFTER_MS, LOOK_WITHIN_MS) else tryAtMs
    }

    /** Whether a server spoke of news since every server was last asked for requests by username. */
    fun hasNewsOfRequests(): Boolean = marks.any { (server, mark) -> requestMarks[server] != mark }

    /** Every server said which requests there are, and [before] that, whether there was news. */
    fun sawRequests(before: Map<String, ChangeMark>) {
        requestMarks = before
    }

    fun forget() {
        requestMarks = emptyMap()
        marks.clear()
        names.clear()
        confirmedAtMs = null
        fetchAgainAtMs = 0
        lookAtMs = 0
        lookBlindAtMs = 0
        failed = 0
        failedMarks = emptyMap()
        tryAtMs = 0
        issues = emptyList()
    }

    private companion object {
        const val FETCH_AFTER_MS = 8 * 60_000L
        const val FETCH_WITHIN_MS = 12 * 60_000L
        const val TRY_AFTER_MS = 60_000L
        const val TRY_WITHIN_MS = 2 * 60_000L
        /** Up to one or two hours. */
        const val TRY_DOUBLED = 6
        const val BLIND_AFTER_MS = 5 * 60_000L
        const val BLIND_WITHIN_MS = 10 * 60_000L
        const val LOOK_AFTER_MS = 3 * 3_600_000L
        const val LOOK_WITHIN_MS = 8 * 3_600_000L
    }
}

/**
 * Marks of device lists that led to nothing new although the server that gave them was asked for the list. Otherwise a server
 * that always gives a wrong one would make this phone name its account before each message. It could hide a change just as
 * well with the right mark. Another mark is news again.
 */
internal class VainMarks(private val nowMs: () -> Long) {
    private class Vain(val mark: Long, val had: Long, val atMs: Long)
    private val marks = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, Vain>()

    /** [had] is the mark of the list that this phone has, also after it was fetched. */
    fun note(server: String, account: String, mark: Long, had: Long) {
        if (mark == had) marks.remove(server to account) else marks[server to account] = Vain(mark, had, nowMs())
    }

    fun isVain(server: String, account: String, mark: Long, has: Long): Boolean = marks[server to account].let {
        it != null && it.mark == mark && it.had == has && (mark != ASK_FOR_IT || nowMs() - it.atMs in 0 until PAUSE_MS)
    }

    private companion object {
        /** The server has something to say about the account that a mark can't, for example that it was deleted. */
        const val ASK_FOR_IT = 0L
        const val PAUSE_MS = 5 * 60_000L
    }
}

/**
 * When the signed list changes, the app can choose another server for the user by itself. That one refuses everything that the
 * account signs until it has the account's record, so the record goes there first. If a server doesn't take it, the next tries wait
 * longer each time.
 */
internal class MissingRecords(private val nowMs: () -> Long, private val random: Random = Random.Default) {
    private class Tries(val failed: Int, val againAtMs: Long)
    private val tries = java.util.concurrent.ConcurrentHashMap<String, Tries>()

    /** Runs [send] for each of the [missing] servers whose time has come, or for all if somebody waits. Returns those that have it now. */
    suspend fun bring(missing: Set<String>, someoneWaits: Boolean, send: suspend (server: String) -> Unit): Set<String> = missing.filterTo(HashSet()) { server ->
        val before = tries[server]
        if (!someoneWaits && before != null && nowMs() < before.againAtMs) return@filterTo false
        try {
            send(server)
            tries -= server
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            val failed = (before?.failed ?: 0) + 1
            tries[server] = Tries(failed, nowMs() + (random.nextLong(AGAIN_AFTER_MS, AGAIN_WITHIN_MS) shl (failed - 1).coerceAtMost(DOUBLED)))
            false
        }
    }

    fun forget() = tries.clear()

    private companion object {
        const val AGAIN_AFTER_MS = 30_000L
        const val AGAIN_WITHIN_MS = 60_000L
        /** Up to one or two hours. */
        const val DOUBLED = 7
    }
}

/** Before anything that the account signs for its own servers. */
internal suspend fun AndroidHaydnBetaController.bringOwnRecord(someoneWaits: Boolean = false) {
    if (bundle.ownRecordMissingOn.isEmpty()) return
    val own = bundle.appState.relayUrls
    val done = missingRecords.bring(bundle.ownRecordMissingOn, someoneWaits) { server ->
        backfillAccountHistoryToOperators(
            accountIdHex = bundle.appState.meAccountIdHex, targetUrls = listOf(server), donorUrls = own,
            extraKnownStatements = listOfNotNull(bundle.myLatestStatementJson), requireAllDestinations = true, through = own,
        )
    }
    if (done.isNotEmpty()) commitBundle(bundle.copy(ownRecordMissingOn = bundle.ownRecordMissingOn - done))
}

/** Most tests on phones would wait for minutes. The one for this doesn't write the file. */
internal fun AndroidHaydnBetaController.isInAHurry() = testBuild && File(appContext.filesDir, "records-soon").exists()

/** With no chat yet, there is nothing that a time could be compared with. */
internal fun AndroidHaydnBetaController.ownStartsAfterMs(): Long =
    if (bundle.conversationMeta.isEmpty() || isInAHurry()) 0 else Random.nextLong(OwnClock.START_AFTER_MS, OwnClock.START_WITHIN_MS)

private fun AndroidHaydnBetaController.ownServers() = bundle.appState.relayUrls.map { it.trim().trimEnd('/') }.distinct()

/**
 * Something that the user asked for a moment ago, or that a restore has to find out before anything else about usernames works.
 * If it takes longer, it waits for the account's own times like everything else. Otherwise a server that refuses it, or says
 * nothing, or shows a username that was given up long ago, could make the account ask again after each unlock. A username that a
 * server lost is never urgent.
 */
internal fun PersistedBetaBundle.hasUrgentOwnWork(nowMs: Long = PlatformCrypto.nowEpochMillis()): Boolean =
    nowMs - askedOwnAccountAtMs in 0 until URGENT_FOR_MS &&
        (ownRecordMissingOn.isNotEmpty() || pendingHandlePublications.any { !it.isPutBack } || pendingHandleRemovals.isNotEmpty() || !handleDiscoveryReconciled || unblocksToTell.isNotEmpty())

private const val URGENT_FOR_MS = 15 * 60_000L

/** The same, or something about usernames that isn't urgent, or isn't any more. */
internal fun PersistedBetaBundle.waitsForUsername(nowMs: Long = PlatformCrypto.nowEpochMillis()): Boolean =
    hasUsernameToSend(nowMs) || pendingHandleRemovals.isNotEmpty() || !handleDiscoveryReconciled

/** Keeps both questions open on each of the user's own servers that takes them. See [OwnClock]. */
internal suspend fun AndroidHaydnBetaController.keepOwnQuestions(mayAsk: Boolean) {
    val app = bundle.appState
    val me = app.meAccountIdHex
    if (me.isEmpty() || !app.isOnboarded || state.value.accountDeletion != null) return
    for (server in ownServers()) {
        if (!relayClientForChat(server).hasLineTo(server)) continue
        ownWatch.watch(server, listOf(me), most = 1, renews = mayAsk)
        // Its connection began at a time of its own, so this can go along.
        if (ownWatch.markLately(server, me) == null || !ownWatch.isOpen(server, me)) continue
        val known = ownAccount.names[server]
        val name = known?.name ?: if (mayAsk) askForOwnName(server) else continue
        val mark = withTimeoutOrNull(ANSWER_MS) { ownNews.marksOf(server, listOf(listOf(name))) }?.get(name) ?: continue
        // It was restarted, and has another name since.
        if (known != null && mark.since != known.since) ownAccount.names.remove(server, known) else noteOwnMark(server, mark)
    }
}

private const val ANSWER_MS = 10_000L

private suspend fun AndroidHaydnBetaController.askForOwnName(server: String): String {
    val relay = relayClientForChat(server)
    val (me, proof) = serializedTx { bundle.appState.meAccountIdHex to proofSigner("GET", "/v1/changes/name", me = null)(relay.originAuthority(server)) }
    val name = relay.changeName(server) { proof }
    // Another account can have been restored meanwhile.
    if (bundle.appState.meAccountIdHex != me) throw IOException("Another account")
    ownAccount.names[server] = name
    return name.name
}

internal fun AndroidHaydnBetaController.noteOwnMark(server: String, mark: ChangeMark) {
    if (ownAccount.marks.put(server, mark) != mark) ownClock.hasNews()
}

/** Tells the clock about each change. Runs for as long as something is asked. */
internal suspend fun AndroidHaydnBetaController.hearOwnNews() = coroutineScope {
    launch {
        ownWatch.eachChange {
            val me = bundle.appState.meAccountIdHex
            if (ownServers().any { server -> ownWatch.marks(server)[me]?.let { isNewOwnList(server, it) } == true }) ownClock.hasNews()
        }
    }
    launch {
        ownNews.eachChange {
            for ((server, name) in ownAccount.names) ownNews.newest(server)[name.name]?.takeIf { it.since == name.since }?.let { noteOwnMark(server, it) }
        }
    }
}

private fun AndroidHaydnBetaController.isNewOwnList(server: String, mark: Long): Boolean {
    val me = bundle.appState.meAccountIdHex
    val has = expectedMark(me) ?: return false
    return mark != has && !vainMarks.isVain(server, me, mark, has)
}

/**
 * Before a chat is read or something is sent. Usually this asks nothing: the open question says at once when the list changes, for
 * example because this phone was removed, and then the list is fetched as fast as ever.
 */
internal suspend fun AndroidHaydnBetaController.checkOwnList() {
    if (bundle.pendingOwnAccountStatements.isEmpty() && ownAccount.isListConfirmed(ownClock.activeSinceMs)) {
        val me = bundle.appState.meAccountIdHex
        // A server without the list was restored. That is for the clock to mend.
        if (ownServers().none { server -> ownWatch.marks(server)[me]?.let { it != RecordWatch.NOT_HERE && isNewOwnList(server, it) } == true }) return
    }
    fetchOwnList()
}

internal suspend fun AndroidHaydnBetaController.fetchOwnList() {
    val me = bundle.appState.meAccountIdHex
    // From before, so that a change in between is still news. Each of these has to answer, or it fails.
    val marks = relayClientForOwnRecord().serversForRecords().mapNotNull { server -> ownWatch.marks(server)[me]?.let { server to it } }
    refreshOwnStatementsStrict()
    ownAccount.confirmed()
    expectedMark(me)?.let { has -> for ((server, mark) in marks) vainMarks.note(server, me, mark, has) }
}

/** The clock's own look at the list. True if it is the newest. */
internal suspend fun AndroidHaydnBetaController.lookAtOwnList(hasNews: Boolean) {
    val me = bundle.appState.meAccountIdHex
    val servers = relayClientForOwnRecord().serversForRecords()
    val has = expectedMark(me)
    val said = servers.map { server -> ownWatch.markLately(server, me).takeIf { ownWatch.isOpen(server, me) }?.takeIf { it == has || !isNewOwnList(server, it) } }
    if (has != null && bundle.pendingOwnAccountStatements.isEmpty() && said.isNotEmpty() && said.all { it != null }) return ownAccount.confirmed(ageMs = servers.maxOf { ownWatch.provenAgeMs(it, me) })
    val isNew = servers.any { server -> ownWatch.marks(server)[me]?.let { isNewOwnList(server, it) } == true }
    if (isNew || hasNews || ownAccount.isTimeToFetch() || bundle.pendingOwnAccountStatements.isNotEmpty()) fetchOwnList()
}

/** For as long as this phone is locked and waits for messages. See [OwnClock.whileLocked]. */
suspend fun AndroidHaydnBetaController.watchAccountWhileLocked(): Nothing = ownClock.whileLocked()

/**
 * For a phone that only looks for messages now and then. It has no open questions, and its process may stop right after this. So
 * about each fourth time, some minutes after the chats, it also looks at what is due for the account.
 */
suspend fun AndroidHaydnBetaController.tendAccountInBackground() {
    if (Random.nextInt(4) != 0) return
    delay(ownStartsAfterMs())
    ownTurn()
}

/** Another account, or none. */
internal fun AndroidHaydnBetaController.forgetOwnAccount() {
    keyForLateLists.forget()
    ownClock.stop()
    shortUses.stop()
    foundRequests = null
    aheadMemory.clear()
    missingRecords.forget()
    ownNews.stop()
    ownWatch.stop()
    ownAccount.forget()
    ownError = null
}
