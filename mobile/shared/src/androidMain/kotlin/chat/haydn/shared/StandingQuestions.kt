package chat.haydn.shared

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * One question for each chat that stays open. An answer only repeats that one, so the server never hears which chats belong
 * together. Whoever wants to know the marks gets the newest ones, because every change comes by itself.
 */
internal class StandingQuestions(
    private val scope: CoroutineScope,
    private val unusedMs: Long = 60_000L,
    private val pauseMs: () -> Long = { Random.nextLong(20_000L, 40_000L) },
    private val ask: suspend (server: String, ChangeQuestion) -> ChangeReply,
) {
    private class Server {
        val open = HashMap<List<String>, Job>()
        val marks = HashMap<String, ChangeMark>()
        /** It answered since the questions were asked. Before that, silence says nothing. */
        var isThere = false
        var failure: IOException? = null
    }

    private val servers = HashMap<String, Server>()
    /** Another number after each change to what is above. */
    private val changes = MutableStateFlow(0)
    private var users = 0
    private var goodbye: Job? = null

    /** The marks on [server] for all names of [units]. Each unit is a question of its own. What isn't in there is forgotten. */
    suspend fun marksOf(server: String, units: List<List<String>>): Map<String, ChangeMark> = used {
        val there = synchronized(this) { want(server, units) }
        val names = units.flatten()
        changes.first { synchronized(this) { there.failure != null || there.isThere && names.all { it in there.marks } } }
        synchronized(this) {
            there.failure?.let { throw it }
            names.associateWith { there.marks.getValue(it) }
        }
    }

    /** Returns true once [server] has other marks than [known], and false when it doesn't answer any more. */
    suspend fun awaitOther(server: String, known: Map<String, ChangeMark>): Boolean = used {
        fun there() = servers[server]?.takeIf { it.failure == null }
        changes.first { synchronized(this) { there().let { it == null || known.any { (name, mark) -> it.marks[name] != mark } } } }
        synchronized(this) { there() != null }
    }

    /** Runs [look] after each change, and never returns. */
    suspend fun eachChange(look: () -> Unit): Nothing = changes.collect { look() }

    /** What [server] said last, or nothing if it doesn't answer. */
    fun newest(server: String): Map<String, ChangeMark> = synchronized(this) { servers[server]?.takeIf { it.failure == null && it.isThere }?.marks?.toMap().orEmpty() }

    fun stop() = synchronized(this) {
        servers.values.forEach { fail(it, IOException("Nobody asks anything")) }
        servers.clear()
        changes.update { it + 1 }
    }

    private suspend fun <T> used(block: suspend () -> T): T {
        synchronized(this) { users++; goodbye?.cancel() }
        try {
            return block()
        } finally {
            synchronized(this) {
                if (--users == 0) goodbye = scope.launch { delay(unusedMs); stopIfUnused() }
            }
        }
    }

    private fun stopIfUnused() = synchronized(this) { if (users == 0) stop() }

    private fun want(server: String, units: List<List<String>>): Server {
        val before = servers[server]
        val there = if (before != null && before.failure == null) before else Server().also { new ->
            // What was known still counts. Only the first question has to show that the server is there again.
            before?.let { new.marks += it.marks }
            servers[server] = new
        }
        val wanted = units.toSet()
        (there.open.keys - wanted).toList().forEach { there.open.remove(it)?.cancel() }
        there.marks.keys.retainAll(units.flatten().toSet())
        for (unit in units) if (unit !in there.open) {
            val shows = !there.isThere && there.open.isEmpty()
            there.open[unit] = scope.launch { keepAsking(server, there, unit, atOnce = shows) }
        }
        return there
    }

    private suspend fun keepAsking(server: String, there: Server, names: List<String>, atOnce: Boolean) {
        var wantsAnswer = atOnce
        try {
            while (true) {
                val known = if (wantsAnswer) null else synchronized(this) { names.mapNotNull { there.marks[it] } }.takeIf { it.size == names.size && it.distinctBy { mark -> mark.since }.size == 1 }
                val reply = ask(server, ChangeQuestion(names, known?.first()?.since, known.orEmpty().map { it.number }, HoldTimes.MOST_SECONDS))
                if (reply.marks.size != names.size) throw IOException("Not an answer to the question")
                currentCoroutineContext().ensureActive()
                wantsAnswer = false
                synchronized(this) {
                    names.zip(reply.marks) { name, mark -> there.marks[name] = ChangeMark(server, reply.since, mark) }
                    there.isThere = true
                }
                changes.update { it + 1 }
                // It has no room to wait, so the same question would come right back.
                if (!reply.waits) delay(pauseMs())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: StackOverflowError) {
            synchronized(this) { fail(there, IOException("The answer can't be read", e)) }
            changes.update { it + 1 }
        } catch (e: Exception) {
            synchronized(this) { fail(there, e as? IOException ?: IOException(e)) }
            changes.update { it + 1 }
        }
    }

    private fun fail(there: Server, why: IOException) {
        if (there.failure != null) return
        there.failure = why
        there.open.values.forEach { it.cancel() }
        there.open.clear()
    }
}

/** About nothing, so that a server in between can't count the chats. The names are made up, and nothing ever happens there. */
internal suspend fun askAboutNothing(random: () -> String, ask: suspend (ChangeQuestion) -> ChangeReply) {
    val name = listOf(random())
    var known: ChangeReply? = null
    while (true) {
        try {
            val reply = ask(ChangeQuestion(name, known?.since, known?.marks.orEmpty(), HoldTimes.MOST_SECONDS))
            known = reply
            if (!reply.waits) delay(Random.nextLong(20_000L, 40_000L))
        } catch (e: CancellationException) {
            throw e
        } catch (_: StackOverflowError) {
            delay(Random.nextLong(20_000L, 40_000L))
        } catch (_: Exception) {
            delay(Random.nextLong(20_000L, 40_000L))
        }
    }
}
