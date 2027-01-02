package chat.haydn.shared

import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/*
 * Many small questions over one connection to the server that passes them on. Each is about one chat only, so the server
 * that answers can't tell which chats are on the same phone. The other half is services/haydn-relay/src/questions.rs in
 * haydn-nodes.
 */

/**
 * [server] doesn't take questions this way. Nothing falls back to one question about all chats then: a server could say so only
 * to see which ones share a phone.
 */
internal class NoLineException(val server: String) : IOException("This server doesn’t take questions about one chat at a time")

/** What the server in between passed back. Only with 200 there is an answer, and only this phone can open it. */
internal class LineAnswer(val code: Int, val sealed: ByteArray)

/**
 * One connection for each server that is asked, through the one that passes the questions on. If two shared one, their
 * numbers wouldn't be rounded for each.
 */
class QuestionLines internal constructor(private val scope: CoroutineScope, private val times: HoldTimes, private val network: () -> Int = { NetworkWatch.returns.value }) {
    private val lines = ConcurrentHashMap<Pair<String, String>, QuestionLine>()
    /** Servers that didn't pass questions on, and when they said so. */
    private val refused = ConcurrentHashMap<String, Long>()

    internal fun of(forwarder: String, server: String): QuestionLine =
        lines.computeIfAbsent(forwarder to server) { QuestionLine(forwarder, scope, times, network) { pinged.update { it + 1 } } }

    internal fun noteRefused(server: String, nowMs: Long) {
        refused[server] = nowMs
    }

    internal fun hasRefused(server: String, nowMs: Long): Boolean = refused[server]?.let { nowMs - it in 0 until ASK_AGAIN_MS } == true

    private val pinged = MutableStateFlow(0)

    /**
     * Until a server in between shows that a connection is still there, which it does every 100 seconds. The radio is on then, so
     * whatever can wait for this costs no battery of its own. It has nothing to do with what the user does, or with any chat.
     */
    internal suspend fun awaitPing() {
        val before = pinged.value
        pinged.first { it != before }
    }

    private val keysOnTheirWay = ConcurrentHashMap<String, Deferred<Result<SealedServerKeys>>>()

    /** All questions to [server] wait for the same keys. If each asked for them, the server in between could count the chats. */
    internal suspend fun keysOf(server: String, ask: () -> SealedServerKeys): SealedServerKeys = keysOnTheirWay.computeIfAbsent(server) {
        scope.async(Dispatchers.IO) {
            try {
                runCatching(ask)
            } finally {
                keysOnTheirWay.remove(server)
            }
        }
    }.await().getOrThrow()

    /** Everybody who still waits hears that there is no connection. */
    internal fun cut() = lines.values.forEach { it.cut() }

    private companion object {
        const val ASK_AGAIN_MS = 10 * 60_000L
    }
}

/** Opens with the first question, and closes a while after the last one. */
internal class QuestionLine(
    private val forwarder: String,
    private val scope: CoroutineScope,
    private val times: HoldTimes,
    private val network: () -> Int = { 0 },
    private val unusedMs: Long = 30_000L,
    private val pinged: () -> Unit = {},
) {
    private var session: Session? = null

    /**
     * Waits until [server] has news, for however long that takes. Whoever stops waiting takes the question back.
     * [decoy] asks about nothing, again and again. So many of them run beside the real ones that the server in between
     * only sees a rounded number.
     */
    suspend fun ask(server: String, sealed: ByteArray, isDecoy: Boolean = false, isAllowed: (Way) -> Boolean = { it.proxy.isEmpty() }, decoy: (suspend () -> Unit)? = null): LineAnswer {
        val answer = CompletableDeferred<LineAnswer>()
        val (on, id) = synchronized(this) {
            // One about nothing isn't worth a connection, and nobody would close it.
            val on = session?.takeUnless { it.isOver || it.isOld } ?: if (isDecoy) throw IOException("There is no connection") else Session(isAllowed).also { session = it; it.begin() }
            on to on.add(server, sealed, answer, isDecoy, decoy)
        }
        try {
            return answer.await()
        } finally {
            synchronized(this) { on.remove(id, isDecoy) }
        }
    }

    fun cut() = synchronized(this) { session?.end(IOException("The connection was closed")) }

    private inner class Session(private val isAllowed: (Way) -> Boolean) {
        var isOver = false
            private set
        val isOld get() = WayOut.now?.let { !isAllowed(it) } == true
        private val connection = WebSocketConnection(isAllowed = isAllowed)
        private val outgoing = Channel<Pair<Int, ByteArray>>(Channel.UNLIMITED)
        private val pongWaiting = java.util.concurrent.atomic.AtomicBoolean(false)
        private val open = HashMap<Int, CompletableDeferred<LineAnswer>>()
        private var lastId = 0
        private var real = 0
        private var level = 0
        private val decoys = ArrayDeque<Job>()
        private val openDecoys = LinkedHashSet<Int>()
        private var goodbye: Job? = null
        private var work: Job? = null

        fun begin() {
            work = scope.launch(Dispatchers.IO) { run() }
        }

        fun add(server: String, sealed: ByteArray, answer: CompletableDeferred<LineAnswer>, isDecoy: Boolean, decoy: (suspend () -> Unit)?): Int {
            if (!isDecoy) {
                real++
                goodbye?.cancel()
                fill(decoy)
            }
            // The server ends a connection with more. One that was cancelled just now may still be there.
            if (open.size >= MOST_OPEN && !isDecoy) openDecoys.firstOrNull()?.let { decoy ->
                open[decoy]?.completeExceptionally(IOException("Its place was needed"))
                takeBack(decoy)
            }
            if (open.size >= MOST_OPEN) {
                if (!isDecoy) real--
                throw IOException("Too many questions at once")
            }
            val id = ++lastId
            open[id] = answer
            if (isDecoy) openDecoys += id
            val name = server.toByteArray()
            outgoing.trySend(
                SpaceWsFrameCodec.OPCODE_BINARY to
                    ByteBuffer.allocate(6 + name.size + sealed.size).putInt(id).put(HoldTimes.MOST_SECONDS.toByte()).put(name.size.toByte()).put(name).put(sealed).array(),
            )
            return id
        }

        /** The number never goes down again while this connection lasts. */
        private fun fill(decoy: (suspend () -> Unit)?) {
            decoys.removeAll { !it.isActive }
            level = maxOf(level, LEVELS.first { it >= minOf(real, MOST_OPEN) })
            while (decoys.isNotEmpty() && real + decoys.size > level) decoys.removeLast().cancel()
            if (decoy != null) while (real + decoys.size < level) decoys += scope.launch { decoy() }
        }

        fun remove(id: Int, isDecoy: Boolean) {
            takeBack(id)
            if (isDecoy) return
            real--
            if (real == 0 && !isOver) {
                goodbye?.cancel()
                goodbye = scope.launch {
                    delay(unusedMs)
                    synchronized(this@QuestionLine) { if (real == 0) end(IOException("Nobody asks anything")) }
                }
            }
        }

        private fun takeBack(id: Int) {
            openDecoys -= id
            if (open.remove(id) != null && !isOver) {
                outgoing.trySend(SpaceWsFrameCodec.OPCODE_BINARY to ByteBuffer.allocate(5).putInt(id).put(0).array())
            }
        }

        fun end(why: IOException) {
            if (isOver) return
            isOver = true
            goodbye?.cancel()
            decoys.forEach { it.cancel() }
            val waiting = open.values.toList()
            open.clear()
            waiting.forEach { it.completeExceptionally(why) }
            outgoing.close()
            work?.cancel()
        }

        private suspend fun run() {
            var why = IOException("The connection ended")
            try {
                coroutineScope {
                    // Reading doesn't notice that it was cancelled.
                    val closer = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            connection.cut()
                        }
                    }
                    try {
                        connection.connect(forwarder, "/v1/forward/questions", ANSWER_MS)
                        val writer = launch(Dispatchers.IO) { write() }
                        try {
                            read()
                        } finally {
                            writer.cancel()
                        }
                    } finally {
                        connection.cut()
                        closer.cancel()
                    }
                }
            } catch (e: WebSocketConnection.Refused) {
                why = if (e.status == 404 || e.status == 405) NoLineException(forwarder) else e
            } catch (e: IOException) {
                why = e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                why = IOException("The connection failed", e)
            } finally {
                synchronized(this@QuestionLine) { end(why) }
            }
        }

        private suspend fun write() = coroutineScope {
            for ((opcode, bytes) in outgoing) {
                if (opcode == SpaceWsFrameCodec.OPCODE_PONG) pongWaiting.set(false)
                // A write waits for as long as the other side takes nothing.
                val watch = launch { delay(STUCK_MS); connection.cut() }
                try {
                    connection.send(opcode, bytes)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    connection.cut()
                    return@coroutineScope
                } finally {
                    watch.cancel()
                }
            }
        }

        private fun read() {
            var pinged = false
            while (true) {
                // Some networks forget a connection that is silent for long, without telling anybody.
                val silence = synchronized(times) { times.silence(network()) }
                connection.setReadTimeout(if (pinged) ANSWER_MS else silence * 1_000)
                val frame = try {
                    connection.read()
                } catch (_: WebSocketConnection.IdleReadTimeout) {
                    if (pinged) {
                        synchronized(times) { times.brokeOff(silence) }
                        throw NoAnswerException()
                    }
                    outgoing.trySend(SpaceWsFrameCodec.OPCODE_PING to ByteArray(0))
                    pinged = true
                    continue
                } ?: return
                if (pinged) synchronized(times) { times.lasted() }
                pinged = false
                when (frame.opcode) {
                    SpaceWsFrameCodec.OPCODE_BINARY -> answered(frame.payload)
                    SpaceWsFrameCodec.OPCODE_PING -> {
                        if (pongWaiting.compareAndSet(false, true)) {
                            if (outgoing.trySend(SpaceWsFrameCodec.OPCODE_PONG to frame.payload).isFailure) pongWaiting.set(false)
                        }
                        pinged()
                    }
                    SpaceWsFrameCodec.OPCODE_CLOSE -> return
                }
            }
        }

        private fun answered(message: ByteArray) {
            if (message.size < 6) throw IOException("Not an answer")
            val head = ByteBuffer.wrap(message)
            val id = head.getInt()
            val code = head.getShort().toInt() and 0xffff
            // Perhaps it was just taken back.
            val waiting = synchronized(this@QuestionLine) { openDecoys -= id; open.remove(id) } ?: return
            waiting.complete(LineAnswer(code, message.copyOfRange(6, message.size)))
        }
    }

    companion object {
        /** What a server allows for one phone. */
        const val MOST_OPEN = 128
        private val LEVELS = listOf(8, 16, 32, 64, MOST_OPEN)
        private const val ANSWER_MS = 20_000
        private const val STUCK_MS = 30_000L
    }
}
