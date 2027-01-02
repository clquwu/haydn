package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/**
 * Whether the device lists of the user and of their contacts are still the ones this phone has.
 *
 * Before each message both have to be checked. Fetching both right then would tell the server which two accounts belong to a
 * chat, by the time alone. So there is a question for each account that stays open on the shared connection, like those about
 * chats: always about one account, begun at a random time, and nothing is asked when a message goes out.
 *
 * What a server said counts while all of this is true. Otherwise the list is fetched, as without all this:
 * - the question is still open, and was answered since the connection began
 * - something came from this server a moment ago. If not, a question about nothing shows whether the connection still works
 * - the answer itself, which only the server can seal, isn't too old. So whoever passes it on can't hold back news for long
 *
 * A new contact is on the list from the start, with the time planned for the first question. If somebody had to look whether that time
 * has come, it would be when the phone is unlocked or a message goes out. So this question waits, stays open and is said again by itself,
 * also while the phone is locked and nobody asks for the others.
 */
internal class RecordWatch(
    private val scope: CoroutineScope,
    private val nowMs: () -> Long,
    private val random: Random = Random.Default,
    /** How long a question waits before it begins. All at once would tell the server that they are on the same phone. */
    private val startsAfterMs: () -> Long = { random.nextLong(LATEST_START_MS) },
    /** A good moment to see whether a planned time has come, at the latest after two minutes. */
    private val awaitTurn: suspend () -> Unit = { delay(random.nextLong(20_000L, 60_000L)) },
    /** When [server] may first hear of a new contact, on the clock of [nowMs]. Null if it may at any time. */
    private val plannedAtMs: (server: String, account: String) -> Long? = { _, _ -> null },
    private val ask: suspend (server: String, ChangeQuestion) -> ChangeReply,
) {
    private class Watch {
        val begin = CompletableDeferred<Unit>()
        /** Until then it waits for its time. */
        var beginsAtMs = Long.MAX_VALUE
        var hasBegun = false
        /** About a new contact, at the planned time. */
        var isPlanned = false
        var job: Job? = null
        /** What the server said last, perhaps on an earlier connection. */
        var mark: Long? = null
        var since = ""
        var isOpen = false
        var failures = 0
        var provenAtMs: Long? = null
        var dueAtMs = 0L
    }

    private class Server {
        val watches = LinkedHashMap<String, Watch>()
        var most = MOST_AT_FIRST
        var heardAtMs: Long? = null
        var proof: Deferred<Boolean>? = null
        var renewedAtMs: Long? = null
    }

    private val servers = HashMap<String, Server>()
    private val changes = MutableStateFlow(0)
    private var goodbye: Job? = null

    /**
     * From now on [accounts] are watched on [server], at most [most] of them, the first ones first. Call this again and again. With
     * [renews], the servers are also asked to say again what is about to get too old.
     */
    fun watch(server: String, accounts: List<String>, most: Int, renews: Boolean = true) {
        val due = synchronized(this) {
            touch()
            val there = servers.getOrPut(server) { Server() }
            there.most = most.coerceAtLeast(0)
            val wanted = accounts.distinct().take(there.most)
            (there.watches.keys - wanted.toSet()).toList().forEach { there.watches.remove(it)?.job?.cancel() }
            val now = nowMs()
            for (account in wanted) {
                val watch = begin(server, there, account)
                if (watch.isPlanned && watch.isOpen && plannedAtMs(server, account) == null) {
                    watch.isPlanned = false
                    // Not right now, because this can be an unlock.
                    watch.dueAtMs = maxOf(watch.dueAtMs, now + startsAfterMs())
                }
            }
            // Several at once now and then, so that they don't wake the radio one by one. Planned ones have their own turn, see [touch].
            if (!renews || there.renewedAtMs?.let { now - it < RENEW_PAUSE_MS } == true) emptyList()
            else there.watches.filterValues { it.isOpen && !it.isPlanned && now >= it.dueAtMs }.toList().also { if (it.isNotEmpty()) there.renewedAtMs = now }
        }
        // One after the other, because a server only takes so many questions at once.
        if (due.isNotEmpty()) scope.launch { for ((account, watch) in due.shuffled(random)) renew(server, account, watch) }
    }

    /** The mark of the list of [account] on [server] right now. Null if only fetching the list helps. */
    suspend fun markNow(server: String, account: String): Long? {
        val watch: Watch
        val failures: Int
        synchronized(this) {
            touch()
            val there = servers.getOrPut(server) { Server() }
            if (account !in there.watches && there.watches.size >= there.most) return null
            watch = begin(server, there, account)
            failures = watch.failures
        }
        watch.begin.complete(Unit)
        withTimeoutOrNull(ANSWER_MS) { changes.first { synchronized(this@RecordWatch) { watch.isOpen || watch.failures != failures } } }
        val isOld = synchronized(this) {
            if (!watch.isOpen) return null
            nowMs() - (watch.provenAtMs ?: return null) > OLDEST_MS
        }
        if (isOld && !renew(server, account, watch) || !isThere(server)) return null
        return synchronized(this) { watch.mark.takeIf { watch.isOpen } }
    }

    /** What [server] said in the last minutes, also when the connection broke since. Not enough for sending something. */
    fun markLately(server: String, account: String): Long? = synchronized(this) {
        val watch = servers[server]?.watches?.get(account)
        watch?.mark?.takeIf { watch.provenAtMs?.let { nowMs() - it <= OLDEST_MS } == true }
    }

    /** Whether [account] has its place on [server], and its question only waits for its time. Then [awaitMark] tells what comes. */
    fun isOnItsWay(server: String, account: String): Boolean = synchronized(this) { servers[server]?.watches?.get(account)?.let { it.job != null && !it.isOpen } == true }

    /** Somebody is about to send something, so it shouldn't have to wait for this then. */
    fun proveSoon(server: String) {
        val isTime = synchronized(this) { servers[server]?.let { it.watches.values.any { watch -> watch.isOpen } && !heardWithin(it, STILL_THERE_MS / 2) } == true }
        if (isTime) scope.launch { isThere(server) }
    }

    /** A sealed answer to any question came from [server]. */
    fun heard(server: String) = synchronized(this) { servers[server]?.heardAtMs = nowMs() }

    /** Every mark of [server] that is known, by account. */
    fun marks(server: String): Map<String, Long> = synchronized(this) {
        servers[server]?.watches.orEmpty().mapNotNull { (account, watch) -> watch.mark?.let { account to it } }.toMap()
    }

    /** The question about [account] is answered and still open, so a change would be heard at once. */
    fun isOpen(server: String, account: String): Boolean = synchronized(this) { servers[server]?.watches?.get(account)?.isOpen == true }

    fun provenAgeMs(server: String, account: String): Long =
        synchronized(this) { servers[server]?.watches?.get(account)?.provenAtMs?.let { nowMs() - it } ?: Long.MAX_VALUE }

    /** Runs [look] after each change, and never returns. */
    suspend fun eachChange(look: () -> Unit): Nothing = changes.collect { look() }

    /** Returns once [isNews] is true for a mark of [server]. */
    suspend fun awaitMark(server: String, isNews: (account: String, mark: Long) -> Boolean) {
        changes.first { marks(server).any { (account, mark) -> isNews(account, mark) } }
    }

    fun stop() = synchronized(this) {
        goodbye?.cancel()
        servers.values.forEach { there -> there.watches.values.forEach { it.job?.cancel(); it.failures++ }; there.proof?.cancel() }
        servers.clear()
        changes.update { it + 1 }
    }

    private fun touch() {
        goodbye?.cancel()
        goodbye = scope.launch {
            launch { delay(UNUSED_MS); if (!keepPlanned()) stop() }
            // In deep sleep the clocks of waiting coroutines stand still. It waits first, because this begins with a use of the phone.
            while (hasPlanned()) { awaitTurn(); doWhatIsDue() }
        }
    }

    /** Ends all questions but the planned ones. False if there is none. */
    private fun keepPlanned(): Boolean = synchronized(this) {
        for (there in servers.values) there.watches.values.removeAll { watch ->
            val goes = !watch.isPlanned || watch.job == null
            if (goes) { watch.job?.cancel(); watch.failures++ }
            goes
        }
        changes.update { it + 1 }
        servers.values.any { it.watches.isNotEmpty() }
    }

    private fun hasPlanned(): Boolean = synchronized(this) { servers.values.any { there -> there.watches.values.any { it.isPlanned && it.job != null } } }

    /** Begins planned questions whose time has come, and has open ones said again, so that neither happens at an unlock. */
    private fun doWhatIsDue() {
        val due = synchronized(this) {
            val now = nowMs()
            servers.flatMap { (server, there) ->
                there.watches.filterValues { it.isPlanned && it.job != null }.mapNotNull { (account, watch) ->
                    if (!watch.hasBegun && now >= watch.beginsAtMs) watch.begin.complete(Unit)
                    if (watch.isOpen && now >= watch.dueAtMs) {
                        watch.dueAtMs = now + RENEW_PAUSE_MS // not twice while the answer is on its way
                        Triple(server, account, watch)
                    } else null
                }
            }
        }
        // Not in [goodbye], which the next use cancels.
        if (due.isNotEmpty()) scope.launch { for ((server, account, watch) in due.shuffled(random)) renew(server, account, watch) }
    }

    private fun heardWithin(there: Server, ms: Long) = there.heardAtMs?.let { nowMs() - it <= ms } == true

    /** Under the lock. */
    private fun begin(server: String, there: Server, account: String): Watch {
        val before = there.watches[account]
        if (before?.job != null) return before
        val watch = Watch().also {
            it.mark = before?.mark
            it.provenAtMs = before?.provenAtMs
            it.failures = before?.failures ?: 0
            it.isPlanned = plannedAtMs(server, account) != null
        }
        there.watches[account] = watch
        watch.job = scope.launch { keepAsking(server, there, account, watch) }
        return watch
    }

    private suspend fun keepAsking(server: String, there: Server, account: String, watch: Watch) {
        try {
            awaitBegin(server, account, watch)
            synchronized(this) { watch.hasBegun = true }
            while (true) {
                // The first answer has to come right away. Silence says nothing.
                val question = synchronized(this) {
                    if (watch.isOpen) ChangeQuestion(emptyList(), watch.since, listOfNotNull(watch.mark), HoldTimes.MOST_SECONDS, account)
                    else ChangeQuestion(emptyList(), waitSeconds = HoldTimes.MOST_SECONDS, list = account)
                }
                val reply = ask(server, question)
                note(there, watch, reply)
                if (!reply.waits) delay(random.nextLong(20_000L, 40_000L))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: StackOverflowError) {
            failed(there)
        } catch (_: Exception) {
            failed(there)
        }
    }

    private suspend fun awaitBegin(server: String, account: String, watch: Watch) {
        var atMs = plannedAtMs(server, account)?.takeIf { it > nowMs() } ?: (nowMs() + startsAfterMs())
        while (true) {
            synchronized(this) { watch.beginsAtMs = atMs }
            withTimeoutOrNull(atMs - nowMs()) { watch.begin.await() }
            if (watch.begin.isCompleted) return
            // What was missed while the app was closed has another time by now.
            atMs = plannedAtMs(server, account)?.takeIf { it > nowMs() } ?: return
        }
    }

    private fun note(there: Server, watch: Watch, reply: ChangeReply) {
        synchronized(this) {
            val now = nowMs()
            val mark = reply.marks.singleOrNull() ?: throw IOException("Not an answer to the question")
            there.heardAtMs = now
            watch.mark = mark
            watch.since = reply.since
            watch.isOpen = true
            watch.provenAtMs = now
            watch.dueAtMs = now + random.nextLong(RENEW_AFTER_MS, RENEW_AFTER_MS * 3 / 2)
        }
        changes.update { it + 1 }
    }

    /** They all use the same connection. */
    private fun failed(there: Server) {
        synchronized(this) {
            there.heardAtMs = null
            for (watch in there.watches.values) {
                // It hasn't used the connection yet.
                if (watch.isPlanned && !watch.hasBegun) continue
                watch.isOpen = false
                watch.failures++
                watch.job?.cancel()
                watch.job = null
            }
        }
        changes.update { it + 1 }
    }

    /** Has it said again, sealed, while the open question goes on. */
    private suspend fun renew(server: String, account: String, watch: Watch): Boolean {
        val there = synchronized(this) { servers[server]?.takeIf { it.watches[account] === watch } } ?: return false
        return try {
            val reply = withTimeoutOrNull(ANSWER_MS) { ask(server, ChangeQuestion(emptyList(), list = account)) } ?: throw IOException("No answer")
            if (synchronized(this) { !watch.isOpen }) return false
            note(there, watch, reply)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: StackOverflowError) {
            failed(there)
            false
        } catch (_: Exception) {
            failed(there)
            false
        }
    }

    private suspend fun isThere(server: String): Boolean {
        val proof = synchronized(this) {
            val there = servers[server] ?: return false
            if (heardWithin(there, STILL_THERE_MS)) return true
            there.proof?.takeIf { it.isActive } ?: scope.async {
                try {
                    // A name that nobody uses, so this says nothing about anybody.
                    val nothing = PlatformCrypto.randomBytes(32).toHexLower()
                    checkNotNull(withTimeoutOrNull(ANSWER_MS) { ask(server, ChangeQuestion(listOf(nothing))) })
                    heard(server)
                    true
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed(there)
                    false
                }
            }.also { there.proof = it }
        }
        return try {
            proof.await()
        } catch (_: CancellationException) {
            // Either nobody asks any more, or whoever waits here was cancelled.
            currentCoroutineContext().ensureActive()
            false
        }
    }

    companion object {
        /** The server doesn't know the account. */
        const val NOT_HERE = 1L

        /** The mark of the list with this digest, as `list_mark` in changes.rs works it out. */
        fun markOf(digestHex: String): Long = (digestHex.take(16).toULong(16).toLong() and Long.MAX_VALUE).coerceAtLeast(2)

        /** Before the first [watch], when somebody sends something right after opening the app. */
        private const val MOST_AT_FIRST = 8
        private const val LATEST_START_MS = 60_000L
        private const val STILL_THERE_MS = 15_000L
        private const val ANSWER_MS = 5_000L
        private const val RENEW_AFTER_MS = 8 * 60_000L
        private const val RENEW_PAUSE_MS = 4 * 60_000L
        const val OLDEST_MS = 20 * 60_000L
        private const val UNUSED_MS = 180_000L
    }
}
