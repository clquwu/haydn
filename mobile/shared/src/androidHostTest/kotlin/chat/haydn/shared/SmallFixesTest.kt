package chat.haydn.shared

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.util.TimeZone
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json

class UsernameRequestTest {
    private fun request(sealed: String) = PendingHandleRequest(id = 1, handle = "bob", senderAccount = "a", senderDisplayName = "", introText = "", sealedRequestJson = sealed, createdAtMs = 1)

    @Test
    fun theProofCoversWhatWasSent() {
        assertEquals("haydn.handle.intro.v4", request("{}").proofScope)
        assertEquals("haydn.handle.intro.v3", request("").proofScope)
    }
}

class InviteServersTest {
    private val own = listOf("https://a.example/", "https://b.example", "https://c.example", "https://a.example")

    @Test
    fun invitesAreSpreadOverServersThatAnswer() {
        val first = (1..60).map { serversForInvite("invite $it", own) { false }.first() }
        assertEquals(setOf("https://a.example", "https://b.example", "https://c.example"), first.toSet())
        repeat(20) { round ->
            val order = serversForInvite("invite $round", own) { it == "https://b.example" }
            assertEquals(3, order.size)
            assertEquals("https://b.example", order.last(), "still tried when no other works")
        }
    }
}

class RecordingTimeTest {
    @Test
    fun aRecordingIsNeverTooLongToSend() {
        assertEquals(2_500, recordedMs(1_000, startedAtMs = 10_000, nowMs = 11_500))
        assertEquals(MAX_VOICE_NOTE_MS, recordedMs(MAX_VOICE_NOTE_MS - 100, startedAtMs = 0, nowMs = 350))
        assertEquals(0, recordedMs(0, startedAtMs = 10, nowMs = 5))
    }
}

class TurnCheckTest {
    @Test
    fun onlyUdpAddressesAreAsked() {
        assertEquals("turn.example" to 3478, turnUdpAddress("turn:turn.example:3478?transport=udp"))
        assertEquals("turn.example" to 3478, turnUdpAddress("turn:turn.example"))
        assertEquals("2001:db8::1" to 3479, turnUdpAddress("turn:[2001:db8::1]:3479"))
        assertEquals("2001:db8::1" to 3478, turnUdpAddress("turn:[2001:db8::1]"))
        for (other in listOf("turn:turn.example:3478?transport=tcp", "turns:turn.example:5349?transport=tcp", "stun:turn.example", "turn:turn.example:0")) {
            assertNull(turnUdpAddress(other), other)
        }
    }

    @Test
    fun asManyServersAreAskedAtOnceAsAreNeeded() = runBlocking {
        val asked = Collections.synchronizedList(mutableListOf<String>())
        val both = CompletableDeferred<Unit>()
        val answers = withTimeout(5_000) {
            firstAnswers(listOf("a", "b", "c", "d"), needed = 2) { server ->
                asked += server
                // The first two only answer once both were asked.
                if (server == "b") both.complete(Unit)
                both.await()
                server.takeIf { it != "a" }
            }
        }
        assertEquals(listOf("b", "c"), answers)
        assertEquals(listOf("a", "b", "c"), asked, "not more than needed")
    }

    @Test
    fun callsAreSpreadOverAllServers() {
        val servers = listOf("https://a.example", "https://b.example", "https://c.example")
        val pool = OperatorFailoverPool(servers)
        val firsts = (1..300).map { callServers("account $it", pool, 0).first() }.groupingBy { it }.eachCount()
        assertTrue(servers.all { firsts.getValue(it) > 50 }, "$firsts")
        val mine = callServers("me", pool, 0)
        assertEquals(mine, callServers("me", OperatorFailoverPool(servers.reversed()), 0), "always the same ones")
        pool.recordFailure(mine[0], OperatorCapability.TURN, 0)
        assertEquals(listOf(mine[1], mine[2], mine[0]), callServers("me", pool, 1))
    }

    @Test
    fun tcpIsOnlyKeptWhenUdpGetsNoAnswer() = runBlocking {
        val here = InetAddress.getLoopbackAddress()
        val server = DatagramSocket(0, here)
        val silent = DatagramSocket(0, here)
        thread(isDaemon = true) {
            val question = DatagramPacket(ByteArray(100), 100)
            server.receive(question)
            // An error reply with the same cookie and ID.
            val reply = "01130000".hexToByteArray() + question.data.copyOfRange(4, 20)
            server.send(DatagramPacket(reply, reply.size, question.socketAddress))
        }
        fun urls(port: Int) = listOf("turn:127.0.0.1:$port?transport=udp", "turn:127.0.0.1:$port?transport=tcp")
        val given = listOf(server, silent).map { TurnCredentials(urls(it.localPort), "u", "p", 600) }
        val used = withoutNeedlessTcp(given)
        assertEquals(given[0].urls.take(1), used[0].urls)
        assertEquals(given[1], used[1])
        server.close()
        silent.close()
    }
}

class NewAccountTest {
    @Test
    fun aNewOrRestoredAccountUsesTheListedSpaceServers() {
        val list = ServerList(1, 1, listOf(ListedServer("https://a.example", "Haydn", identity = "0".repeat(64), spaces = "https://spaces.example")))
        for (restored in listOf(false, true)) {
            val state = newAccountState("Ada B", null, "aa".repeat(32), "d", listOf("https://mine.example"), restored, list)
            assertEquals(listOf("https://spaces.example"), state.spaceHubUrls)
            assertEquals(listOf("https://mine.example"), state.relayUrls)
            assertEquals("ada.b" to restored, state.meHandle to state.wordsSaved)
        }
    }
}

class SavedSizeTest {
    @Test
    fun emptyFieldsAreNotWrittenAndComeBackTheSame() {
        val full = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        val short = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
        val message = BetaMessage(eventIdHex = "a".repeat(32), fromMe = true, senderName = null, text = "See you at eight", createdAtMs = 1, timeLabel = "09:00")
        val bundle = PersistedBetaBundle(appState = HaydnAppState(conversations = listOf(
            BetaConversation(id = "c", coppiceGroupIdHex = "c", title = "Bob", peerAccountIdHex = "b", messages = List(500) { message }),
        )))
        val written = short.encodeToString(bundle)
        assertEquals(bundle, short.decodeFromString(written))
        assertEquals(bundle, short.decodeFromString(full.encodeToString(bundle)), "saved by an older app")
        println("500 messages: ${full.encodeToString(bundle).length} characters before, ${written.length} now")
        assertTrue(written.length * 10 < full.encodeToString(bundle).length * 7)
        assertFalse("null" in written)
    }
}

class HangUpWatchTest {
    private fun answer(server: String, callEnd: Long) = WakeAnswer(server, listOf("me"), WakeReport(0, mapOf("me" to WakeTimes(callEnd = callEnd))))

    @Test
    fun onlyAHangUpDuringThisCallCounts() {
        val watch = HangUpWatch()
        assertFalse(watch.hungUp("one", "me", listOf(answer("a", 100))), "an earlier call")
        assertFalse(watch.hungUp("one", "me", listOf(answer("a", 100), answer("b", 900))), "b has its own clock")
        assertFalse(watch.hungUp("one", "me", emptyList()))
        assertTrue(watch.hungUp("one", "me", listOf(answer("a", 101))))
        assertFalse(watch.hungUp("two", "me", listOf(answer("a", 101))))
        assertTrue(watch.hungUp("two", "me", listOf(answer("a", 102))))
    }
}

class FirstKeysTest {
    private val real = SealedServerKeys(ByteArray(32) { 1 }, ByteArray(32) { 2 })
    private val madeUp = SealedServerKeys(ByteArray(32) { 3 }, ByteArray(32) { 4 })
    private fun keys(vararg named: SealedServerKeys, trustsOne: Boolean = false, itself: (() -> SealedServerKeys?)? = null) =
        firstKeys("https://new.example", named.toList(), trustsOne, itself)

    @Test
    fun oneServerAloneIsNotBelieved() {
        assertNull(keys(madeUp))
        assertNull(keys(madeUp, itself = { null }))
        assertFailsWith<ServerKeyChangedException> { keys(madeUp, itself = { real }) }
        assertFailsWith<ServerKeyChangedException> { keys(madeUp, real) }
        assertSame(real, keys(real, itself = { real }))
        assertSame(real, keys(itself = { real }))
        assertSame(real, keys(real, real, itself = { error("not needed") }))
        assertSame(real, keys(real, trustsOne = true))
    }
}

class ServerOutagesTest {
    @Test
    fun answersThatArriveTogetherAllCount() {
        val outages = ServerOutages()
        val servers = (1..200).map { "s$it" }
        servers.forEach { outages.failed(it, sentAtMs = 1_000, nowMs = 1_000) }
        servers.chunked(25).map { some -> thread { some.forEach { outages.answered(it, nowMs = 1_100) } } }.forEach { it.join() }
        assertEquals(emptyList(), servers.filter { outages.skip(it, nowMs = 1_200) })
    }
}

class LostNetworkTest {
    private class Request : HttpURLConnection(URL("http://localhost")) {
        var ended = false
        override fun connect() = Unit
        override fun usingProxy() = false
        override fun disconnect() { ended = true }
    }

    @Test
    fun aRequestOverTheNextNetworkIsLeftAlone() {
        val old = NetworkWatch.watch(Request())
        var close = Runnable {}
        NetworkWatch.endAll { close = it }
        val new = NetworkWatch.watch(Request())
        close.run()
        assertEquals(true to false, old.ended to new.ended)
    }
}

class LocalFormatTest {
    @Test
    fun timesFollowThePhonesTimeZoneAndLanguage() {
        val zone = TimeZone.getDefault()
        val locale = Locale.getDefault()
        try {
            val time = LocalFormat("d MMMM HH:mm")
            Locale.setDefault(Locale.UK)
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            assertEquals("1 January 00:00", time.format(0))
            TimeZone.setDefault(TimeZone.getTimeZone("GMT+02:00"))
            assertEquals("1 January 02:00", time.format(0))
            Locale.setDefault(Locale.GERMANY)
            assertEquals("1 Januar 02:00", time.format(0))
        } finally {
            TimeZone.setDefault(zone)
            Locale.setDefault(locale)
        }
    }
}
