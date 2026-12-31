package chat.haydn.shared

import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Uploads over real connections to small servers on this computer that behave badly in different ways. */
class UploadToServersTest {
    private enum class Does { TAKES, LOSES_ITS_ANSWER, BREAKS_OFF, IS_FULL, REFUSES_THE_ADDRESS, IS_BUSY }

    private class Server {
        val socket: ServerSocket = localServer()
        val url = socket.url
        val files: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val asked = CopyOnWriteArrayList<String>()
        @Volatile var does = Does.TAKES
        @Volatile var bytesASecond = 100_000_000
        @Volatile var received = 0L
        private val each = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }

        init {
            each.execute { while (true) { val one = try { socket.accept() } catch (_: java.io.IOException) { break }; each.execute { runCatching { one.use(::answer) } } } }
        }

        private fun answer(one: Socket) {
            val input = one.getInputStream()
            val head = input.readHead()
            val (method, path) = head.split(" ")
            asked += method
            val name = path.substringAfterLast('/')
            fun reply(status: String, body: String = "") = one.getOutputStream().run {
                write("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                flush()
            }
            if (method == "HEAD") return reply(if (name in files) "200 OK" else "404 Not Found")
            val length = Regex("(?i)content-length: (\\d+)").find(head)!!.groupValues[1].toInt()
            val large = length > 100_000
            var left = length
            val started = System.nanoTime()
            while (left > 0) {
                val got = input.readNBytes(minOf(left, 16_384)).size
                if (got == 0) return
                left -= got
                received += got
                if (does == Does.BREAKS_OFF && left < length / 2) return
                // As in the relay: large ones are refused after 16 KB, and it doesn't read the rest.
                if (does == Does.REFUSES_THE_ADDRESS && large) return reply("503 Service Unavailable")
                val early = (length - left) * 1_000L / bytesASecond - (System.nanoTime() - started) / 1_000_000
                if (early > 0) Thread.sleep(early)
            }
            when (does) {
                Does.IS_FULL -> reply("507 Insufficient Storage", """{"why":"server_full"}""")
                Does.IS_BUSY -> reply("503 Service Unavailable")
                else -> {
                    files += name
                    if (does != Does.LOSES_ITS_ANSWER) reply("201 Created")
                }
            }
        }
    }

    private val ours = Server()
    private val other = Server()
    private val rooms = ConcurrentHashMap<String, Room>()
    private val outages = ServerOutages()
    private val list = ServerList(1, 1, listOf(ListedServer(ours.url, "Haydn", "", "0a".repeat(32), known = true), ListedServer(other.url, "Club", "", "0b".repeat(32))))
    private val relay = HttpRelayClient(listOf(other.url, ours.url), keyring = ServerKeyring({ list }), roomOf = { rooms[it] ?: Room.FREE }, outages = outages)
    private var number = 0

    @AfterTest
    fun stop() = listOf(ours, other).forEach { it.socket.close() }

    private fun send(bytes: Int = 1_600_000, name: String = "%064x".format(++number), recipients: Map<String, Set<String>> = mapOf("p" to setOf(other.url, ours.url))): List<Server> = runBlocking {
        relay.putEncryptedBlob(name, ByteArray(bytes), { "proof" }, mirrorAllHealthy = bytes <= 512 * 1024, recipients = recipients, payments = null).servers
    }.map { if (it == ours.url) ours else other }

    private fun ms(work: () -> Unit) = System.nanoTime().let { work(); (System.nanoTime() - it) / 1_000_000 }

    @Test
    fun largeFilesGoToOneAndSmallOnesToBoth() {
        assertEquals(listOf(ours), send())
        assertEquals(emptySet(), other.files)
        assertEquals(setOf(ours, other), send(bytes = 512 * 1024).toSet())
    }

    @Test
    fun thePartsOfAFileStayTogether() {
        fun part(bytes: Int, before: List<Server>) = runBlocking {
            relay.putEncryptedBlob(
                "%064x".format(++number), ByteArray(bytes), { "proof" }, mirrorAllHealthy = false, recipients = mapOf("p" to setOf(other.url, ours.url)),
                partOf = WholeFile(4 * 1024 * 1024, before.map { it.url }),
            ).servers
        }
        // The first part is small, but the file isn't.
        assertEquals(listOf(ours.url), part(256 * 1024, emptyList()))
        assertEquals(listOf(other.url), part(1024 * 1024, listOf(other)), "where the part before went")
        other.does = Does.BREAKS_OFF
        assertEquals(listOf(ours.url), part(1024 * 1024, listOf(other)), "but not if that one fails")
    }

    @Test
    fun aLostFileGoesToAnotherServerIfThereIsOne() {
        val name = "%064x".format(++number)
        fun again(recipients: Set<String>) = runBlocking {
            relay.putEncryptedBlob(
                name, ByteArray(1_600_000), { "proof" }, mirrorAllHealthy = false, recipients = mapOf("p" to recipients),
                partOf = WholeFile(1_600_000, emptyList(), lostBy = listOf(ours.url + "/")),
            ).servers
        }
        assertEquals(listOf(ours), send(name = name))
        ours.files.clear()
        assertEquals(listOf(other.url), again(setOf(other.url, ours.url)))
        assertEquals(emptySet(), ours.files)
        // The others can only reach the one that lost it. This phone still thinks that the file is there.
        assertEquals(listOf(ours.url), again(setOf(ours.url)))
        assertEquals(setOf(name), ours.files)
    }

    @Test
    fun nothingIsSentAgainWhenOnlyTheAnswerIsLost() {
        ours.does = Does.LOSES_ITS_ANSWER
        assertEquals(listOf(ours), send())
        assertEquals(listOf("PUT", "HEAD"), ours.asked.toList())
        assertEquals(1_600_000, ours.received)
        assertEquals(0, other.received)
    }

    @Test
    fun theNextOneTakesOverWhenAServerStopsInTheMiddle() {
        ours.does = Does.BREAKS_OFF
        assertEquals(listOf(other), send())
        assertTrue(ours.received < 1_000_000)
        val before = ours.asked.size
        assertEquals(listOf(other), send(), "not asked again right away")
        assertEquals(before, ours.asked.size)
    }

    @Test
    fun anAddressThatUploadedTooMuchUsesTheOtherServerAndMessagesGoOn() {
        ours.does = Does.REFUSES_THE_ADDRESS
        val took = ms { assertEquals(listOf(other), send()) }
        assertTrue(took < 1_000, "$took ms")
        assertTrue(ours.received <= 32_768, "${ours.received}")
        assertTrue(!outages.isDown(ours.url) && !outages.isSilent(ours.url))
        assertEquals(setOf(ours, other), send(bytes = 90_000).toSet(), "small ones still go there")
        val before = ours.received
        repeat(3) { assertEquals(listOf(other), send()) }
        assertEquals(before, ours.received)
    }

    @Test
    fun aServerThatLiesAboutItsRoomGetsNothingForAWhile() {
        other.does = Does.IS_FULL
        rooms[ours.url] = Room.FULL
        rooms[other.url] = Room.FREE
        assertEquals(listOf(ours), send(), "whoever says that it is full may still have room for one")
        val before = other.received
        repeat(3) { assertEquals(listOf(ours), send()) }
        assertEquals(before, other.received)
    }

    @Test
    fun theUserLearnsWhenNobodyHasRoom() {
        ours.does = Does.IS_FULL
        other.does = Does.IS_FULL
        assertEquals(HaydnErrorCopy.NO_ROOM_ON_SERVERS, assertFailsWith<NotDoneException> { send() }.message)
        ours.does = Does.IS_BUSY
        ours.socket.close()
        assertFailsWith<Exception> { send() }
        other.does = Does.TAKES
        assertEquals(listOf(other), send(), "nobody else took the files, so neither was put off")
    }

    @Test
    fun aSlowServerIsLeftAfterThreeFiles() {
        ours.bytesASecond = 500_000
        val sent = List(6) { send().single() }
        assertEquals(listOf(ours, other, ours, other, other, other), sent)
    }

    @Test
    fun aFileThatIsThereAlreadyIsNotSentAgain() {
        send(name = "ab".repeat(32))
        assertEquals(listOf(ours), send(name = "ab".repeat(32)))
        assertEquals(1, ours.asked.size)
    }

    @Test
    fun peopleWithoutACommonServerEachGetACopy() {
        assertEquals(setOf(ours, other), send(recipients = mapOf("a" to setOf(ours.url), "b" to setOf(other.url))).toSet())
        assertEquals(listOf(other), send(recipients = mapOf("a" to setOf(ours.url, other.url), "b" to setOf(other.url))))
    }
}
