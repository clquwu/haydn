package chat.haydn.shared

import java.io.IOException
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** Two phones and a server on this computer that passes the pieces on, over real connections. Some of the word that a piece was taken gets lost. */
class PassedOnTest {
    /** The same answers as services/haydn-relay/src/passing.rs. */
    private inner class Server {
        private val lock = Object()
        private val pieces = HashMap<String, ByteArray?>()
        private val socket = localServer()
        val url = socket.url

        init {
            thread(isDaemon = true) {
                while (true) {
                    val one = try { socket.accept() } catch (_: IOException) { break }
                    thread(isDaemon = true) { runCatching { one.use(::answer) } }
                }
            }
        }

        fun close() = socket.close()

        fun forget() = synchronized(lock) { pieces.clear() }

        private fun stateOf(name: String) = if (name !in pieces) "none" else if (pieces[name] == null) "taken" else "there"

        private fun answer(one: Socket) {
            val head = one.getInputStream().readHead()
            val (method, path) = head.split(" ")
            val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt() ?: 0
            val body = one.getInputStream().readNBytes(length)
            val name = path.removePrefix("/v1/passing/").take(64)
            when {
                method == "PUT" -> {
                    synchronized(lock) { pieces[name] = body; lock.notifyAll() }
                    one.reply("201 Created")
                }
                path.endsWith("/taken") -> {
                    // The connection just ends, and the server never heard of it.
                    if (isLost(name)) { lost.incrementAndGet(); return }
                    synchronized(lock) { pieces[name] = null; lock.notifyAll() }
                    one.reply("204 No Content")
                }
                "/wait?" in path -> {
                    val awaited = path.substringAfter("for=").substringBefore('&')
                    val until = System.nanoTime() + path.substringAfter("seconds=").toLong() * 1_000_000_000
                    val state = synchronized(lock) {
                        while (stateOf(name) != awaited && !(awaited == "there" && stateOf(name) == "taken")) {
                            val left = (until - System.nanoTime()) / 1_000_000
                            if (left <= 0) break
                            lock.wait(left)
                        }
                        stateOf(name)
                    }
                    one.reply("200 OK", """{"is":"$state","waits":true}""".toByteArray())
                }
                breaksOff(name) -> return
                isGone(name) -> one.reply("404 Not Found")
                else -> synchronized(lock) { pieces[name] }?.let { one.reply("200 OK", it) } ?: one.reply("404 Not Found")
            }
        }
    }

    private val lost = AtomicInteger()
    @Volatile private var isLost: (String) -> Boolean = { false }
    @Volatile private var breaksOff: (String) -> Boolean = { false }
    @Volatile private var isGone: (String) -> Boolean = { false }
    private val server = Server()
    private val key = ByteArray(32) { 7 }
    private val pieces = List(8) { ByteArray(1_000) { n -> (it * 31 + n).toByte() } }
    private val arrived = ConcurrentHashMap<Int, ByteArray>()
    private val said = CopyOnWriteArrayList<String>()
    private val theirs = MutableStateFlow(emptySet<Int>())

    @AfterTest
    fun stop() = server.close()

    private fun phone() = HttpRelayClient(listOf(server.url)).let { relay -> relay to PieceWay(server.url, key, { relay }, { said += it }, { System.nanoTime() / 1_000_000 }) }

    private suspend fun send(): Boolean {
        val (relay, way) = phone()
        return way.send(pieces.indices.toList(), theirs, { pieces[it] }, { name, piece -> assertEquals(201, relay.putPiece(server.url, name, piece, "1.a")) }, {})
    }

    private suspend fun CoroutineScope.take(): Boolean = phone().second.take(pieces.indices.toList(), { false }, { work -> launch { work() } }) { index, piece ->
        arrived[index] = piece
        true
    }

    /** Null if they don't get through in [ms]. */
    private fun bothWithin(ms: Long, during: suspend () -> Unit = {}): Pair<Boolean, Boolean>? = runBlocking(Dispatchers.IO) {
        withTimeoutOrNull(ms) {
            coroutineScope {
                val (sent, got) = async { send() } to async { coroutineScope { take().also { if (!it) coroutineContext.job.cancelChildren() } } }
                during()
                val both = sent.await() to got.await()
                coroutineContext.job.cancelChildren()
                both
            }
        }
    }

    private fun nameOf(index: Int) = LargeFileFormat.passingName(key, index)

    private fun assertAllArrived() = pieces.forEachIndexed { index, piece -> assertContentEquals(piece, assertNotNull(arrived[index], "piece $index")) }

    @Test
    fun allPiecesArrive() {
        assertEquals(true to true, bothWithin(10_000))
        assertAllArrived()
        assertEquals(0, lost.get())
    }

    @Test
    fun aLostWordThatAPieceWasTakenIsSaidAgain() {
        // Of each of the first pieces, the first two tries.
        val left = ConcurrentHashMap((0..3).associate { nameOf(it) to AtomicInteger(2) })
        isLost = { name -> left[name]?.let { it.getAndDecrement() > 0 } == true }
        assertEquals(true to true, bothWithin(40_000))
        assertAllArrived()
        assertEquals(8, lost.get())
        assertTrue(said.any { it.startsWith("couldn't say that a piece was taken") }, said.toString())
    }

    /** A phone that gives up on a piece waits for the next ones, while the other phone waits until somebody takes this one. */
    @Test
    fun aPieceIsNotSkippedWhileThePhoneHasNoConnection() {
        // The client itself tries twice each time.
        val left = AtomicInteger(12)
        breaksOff = { name -> name == nameOf(2) && left.getAndDecrement() > 0 }
        assertEquals(true to true, bothWithin(60_000))
        assertAllArrived()
    }

    @Test
    fun theOthersStillComeWhenTheServerLostOne() {
        isGone = { it == nameOf(2) }
        assertEquals(true to true, bothWithin(10_000))
        assertEquals(pieces.indices.toSet() - 2, arrived.keys.toSet())
    }

    @Test
    fun withoutThatWordTheSenderWaitsUntilTheOtherPhoneAsksAgain() {
        isLost = { true }
        assertNull(bothWithin(6_000), "without any word it can't go on")
        assertEquals((0..2).toSet(), arrived.keys.toSet(), "three wait at the server at most")
    }

    /** Again and again, because the word can come at any moment of the question to the server. */
    @Test
    fun whatTheOtherPhoneSaysItHasCountsToo() = repeat(8) {
        arrived.clear()
        theirs.value = emptySet()
        server.forget()
        isLost = { true }
        val both = runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(10_000) {
                coroutineScope {
                    val sent = async { send() }
                    // A phone that asks again says which pieces it has. Here it does so after each one.
                    val got = launch { launch { take() }; while (true) { delay((it % 10) * 5L + 1); theirs.value = arrived.keys.toSet() } }
                    sent.await().also { got.cancel() }
                }
            }
        }
        assertEquals(true, both)
        assertAllArrived()
        assertTrue(lost.get() > 0)
    }
}
