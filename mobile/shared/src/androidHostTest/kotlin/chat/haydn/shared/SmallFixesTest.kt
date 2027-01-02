package chat.haydn.shared

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json

class LostMessagesTest {
    private val asked = mutableListOf<String>()

    private fun read(vararg failures: Exception): String {
        val left = failures.toMutableList()
        return readMailboxPage { op ->
            asked += op
            if (op == "poll_delivery") left.removeFirstOrNull()?.let { throw it }
            op
        }
    }

    @Test
    fun aFullQueueGivesUpOnWhatIsLostAndReadsAgain() {
        assertEquals("poll_delivery", read(CoppiceCommandError("limit")))
        assertEquals(listOf("poll_delivery", "skip_missing", "poll_delivery"), asked)
    }

    @Test
    fun whatIsMissingIsOnlyGivenUpOnceTheOtherServerWasRead() {
        fun read(problem: Exception?, forgot: Boolean) = readOther("first", { problem?.let { throw it } ?: "both" }, { "given up" }) { forgot }
        assertEquals("both", read(null, forgot = false))
        assertEquals("first", read(CoppiceCommandError("transport_unavailable"), forgot = false), "it may still have them")
        assertEquals("given up", read(CoppiceCommandError("transport_unavailable"), forgot = true))
        assertEquals("given up", read(CoppiceCommandError("unauthorized"), forgot = true))
        assertEquals("first", read(CoppiceCommandError("unauthorized"), forgot = false))
        assertFailsWith<AccountPinConflict> { read(AccountPinConflict(), forgot = true) }
    }

    @Test
    fun workThatTheSdkPutOffIsFinished() {
        fun retries(vararg unfinished: Boolean, problem: Exception? = null): Int {
            var n = 0
            finishWork(unfinished[0], { it }) { op ->
                assertEquals("retry", op)
                problem?.let { throw it }
                unfinished.getOrElse(++n) { false }
            }
            return n
        }
        assertEquals(0, retries(false))
        assertEquals(2, retries(true, true, false))
        assertEquals(4, retries(true, true, true, true, true, true), "not for ever")
        assertEquals(0, retries(true, problem = CoppiceCommandError("transport_unavailable")))
        assertEquals(0, retries(true, problem = CoppiceCommandError("unauthorized")))
        assertFailsWith<AccountPinConflict> { retries(true, problem = AccountPinConflict()) }
    }

    @Test
    fun onlyAccountPinConflictIsAPinProblem() {
        for (code in listOf("unauthorized", "conflict", "malformed", "authentication", "transport_unavailable", "limit")) {
            assertFalse(CoppiceCommandError(code).isPinProblem(), code)
            assertFalse(org.coppice.client.CoppiceFailure(1, code).isPinProblem(), code)
        }
        assertTrue(AccountPinConflict().isPinProblem())
    }

    @Test
    fun nothingIsGivenUpOtherwise() {
        read()
        assertFailsWith<CoppiceCommandError> { read(CoppiceCommandError("transport_unavailable")) }
        assertEquals(listOf("poll_delivery", "poll_delivery"), asked)
    }

    @Test
    fun itTriesOnlyOnce() {
        assertFailsWith<CoppiceCommandError> { read(CoppiceCommandError("limit"), CoppiceCommandError("limit")) }
        assertEquals(3, asked.size)
    }

    @Test
    fun largeMessagesCanEndAPageEarly() {
        assertFalse(isFullPage(emptyList()))
        assertFalse(isFullPage(List(31) { 1000 }))
        assertTrue(isFullPage(List(32) { 1 }))
        assertFalse(isFullPage(List(2) { 500_000 }))
        assertTrue(isFullPage(List(2) { 600_000 }))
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
    fun withAHiddenAddressTheCloseServerComesFirst() {
        val (here, far) = "https://near.example" to "https://far.example"
        val days = (1L..3L).toList()
        val delays = ServerDelays(mapOf(ServerDelays.wayOf(here, far) to days.associateWith { 60 }, ServerDelays.wayOf(far, here) to days.associateWith { 240 }))
        val pool = OperatorFailoverPool(listOf(far, here))
        repeat(20) { assertEquals(listOf(here, far), callServers("account $it", pool, 0, delays = delays)) }
        pool.recordFailure(here, OperatorCapability.TURN, 0)
        assertEquals(far, callServers("me", pool, 1, delays = delays).first())
    }

    /** One of ours and one that only passes requests on otherwise, so that the call can take the closer one. */
    @Test
    fun aCallAsksTwoOperators() {
        val list = ServerList(1, 1, listOf(
            ListedServer("https://a.example", "Haydn", identity = "0".repeat(64), known = true), ListedServer("https://b.example", "Haydn", identity = "0".repeat(64), known = true), ListedServer("https://ny.example", "Club", identity = "0".repeat(64)),
        ))
        val ours = list.servers.filter { it.known }.map { it.address }
        val ny = "https://ny.example"
        val pool = OperatorFailoverPool(ours)
        for (me in 1..30) {
            val asked = callServers("account $me", pool, 0, ServerChoice(list), alsoAt = listOf(ny))
            assertTrue(ny in asked.take(2) && asked.take(2).any { it in ours }, "$asked")
            assertEquals((ours + ny).toSet(), asked.toSet())
            assertEquals(ours.toSet(), callServers("account $me", pool, 0, ServerChoice(list)).toSet(), "it doesn't know this account")
        }
        // One of ours is down: the other one, not New York alone.
        pool.recordFailure(ours[0], OperatorCapability.TURN, 0)
        for (me in 1..30) assertEquals(setOf(ours[1], ny), callServers("account $me", pool, 1, ServerChoice(list), alsoAt = listOf(ny)).take(2).toSet())
    }

    @Test
    fun theServerThatAnswersFirstCarriesTheCall() = runBlocking {
        val here = InetAddress.getLoopbackAddress()
        fun server(afterMs: Long) = DatagramSocket(0, here).also { socket ->
            thread(isDaemon = true) {
                runCatching {
                    val question = DatagramPacket(ByteArray(100), 100)
                    socket.receive(question)
                    Thread.sleep(afterMs)
                    val reply = "01130000".hexToByteArray() + question.data.copyOfRange(4, 20)
                    socket.send(DatagramPacket(reply, reply.size, question.socketAddress))
                }
            }
        }
        val sockets = listOf(DatagramSocket(0, here), server(250), server(0))
        val (silent, far, near) = sockets.map { TurnCredentials(listOf("turn:127.0.0.1:${it.localPort}?transport=udp", "turn:127.0.0.1:${it.localPort}?transport=tcp"), "u", "p", 600) }
        assertEquals(listOf(near, far, silent).map { it.urls[0] }, withoutNeedlessTcp(listOf(silent, far, near), network = 3).map { it.urls[0] })
        sockets.forEach { it.close() }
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
        val used = withoutNeedlessTcp(given, network = 1)
        assertEquals(given[0].urls.take(1), used[0].urls)
        assertEquals(given[1], used[1])
        // It answered only once, so another question would find nothing.
        assertEquals(used, withoutNeedlessTcp(given.toList(), network = 1), "the next call doesn't ask again")
        assertEquals(given, withoutNeedlessTcp(given, network = 2), "another network")
        server.close()
        silent.close()
    }

    @Test
    fun turnCredentialsAreBoundedAndClamped() {
        val many = (1..1000).map { "turn:t$it.example:3478?transport=udp" }
        val checked = TurnCredentials(many, "u", "p", Long.MAX_VALUE).checked()
        assertEquals(8, checked.urls.size)
        assertEquals(86_400L, checked.ttlSeconds)
        val negative = TurnCredentials(listOf("turn:a.example:3478", "stun:b.example", "turns:c.example:5349"), "u", "p", -1L).checked()
        assertEquals(listOf("turn:a.example:3478", "turns:c.example:5349"), negative.urls)
        assertEquals(0L, negative.ttlSeconds)
    }

    @Test
    fun slowTurnChecksStopWithinTimeLimit() = runBlocking {
        val urls = (1..10).map { "turn:t$it.example:3478?transport=udp" } + "turn:t1.example:3478?transport=tcp"
        val started = System.nanoTime()
        val result = withoutNeedlessTcp(listOf(TurnCredentials(urls, "u", "p", 600)), network = 99) {
            Thread.sleep(400)
            false
        }
        val tookMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals(urls, result.single().urls)
        assertTrue(tookMs < 3_000L, "took ${tookMs}ms")
    }
}

class NewAccountTest {
    @Test
    fun aNewOrRestoredAccountUsesTheListedSpaceServers() {
        val list = ServerList(1, 1, listOf(ListedServer("https://a.example", "Haydn", identity = "0".repeat(64), spaces = "https://spaces.example")))
        for (restored in listOf(false, true)) {
            val state = newAccountState("Ada B", null, "aa".repeat(32), "d", listOf("https://mine.example"), restored, list, "127.0.0.1:9050")
            assertEquals(listOf("https://spaces.example"), state.spaceHubUrls)
            assertEquals(listOf("https://mine.example"), state.relayUrls)
            assertEquals("127.0.0.1:9050", state.socks5ProxyAddress)
            assertEquals("ada.b" to restored, state.meHandle to state.wordsSaved)
        }
    }
}

class MailboxDepthTest {
    private fun nested(levels: Int): List<Any> {
        var node: List<Any> = emptyList()
        repeat(levels - 1) { node = listOf(node) }
        return node
    }

    @Test
    fun stopsAtThirtyTwoLevelsWithoutRecursing() {
        val inside: (Any) -> List<Any> = { node -> (node as? List<*>).orEmpty().filterIsInstance<List<Any>>() }
        assertFalse(isDeeperThan(32, nested(32), inside))
        assertTrue(isDeeperThan(32, nested(33), inside))
        assertTrue(isDeeperThan(32, nested(100_000), inside))
    }
}

class RingingCallTest {
    private val notice = BetaMessage("offer", fromMe = false, senderName = null, text = "Missed audio call", createdAtMs = 1, timeLabel = "", isNotice = true)
    private val rings = PersistedBetaBundle(
        ringing = RingingCall("call", "c", notice),
        appState = HaydnAppState(conversations = listOf(BetaConversation("c", "c", "Ada", "ada"))),
    )
    private fun PersistedBetaBundle.after(over: CallOver?, current: String = "") = withRingingSettled(current, over) { false }
    private fun PersistedBetaBundle.missed() = appState.conversations.single().messages

    @Test
    fun aCallThatRangIsMissedOnceUnlessItWasDeclined() {
        assertSame(rings, rings.after(null, current = "call"), "it still rings")
        val json = Json { ignoreUnknownKeys = true }
        val restarted = json.decodeFromString<PersistedBetaBundle>(json.encodeToString(rings)).after(null)
        assertEquals(listOf(notice) to null, restarted.missed() to restarted.ringing, "the app was ended while it rang")
        assertEquals(1, restarted.appState.conversations.single().unreadCount)
        assertSame(restarted, restarted.after(null))
        assertEquals(listOf(notice), rings.after(CallOver("call", missed = true)).missed())
        assertEquals(1, restarted.copy(ringing = rings.ringing).after(null).missed().size, "its offer was read twice")
        val declined = rings.after(CallOver("call", missed = false))
        assertEquals(emptyList<BetaMessage>() to null, declined.missed() to declined.ringing)
        assertEquals(listOf(notice), rings.after(CallOver("another call", missed = false)).missed())
        val onLockScreen = rings.withRingingSettled("", CallOver("call", missed = true), turnedAway = { it.callIdHex == "call" }) { false }
        assertEquals(emptyList<BetaMessage>() to null, onLockScreen.missed() to onLockScreen.ringing, "the caller gave up before the phone was unlocked")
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
        assertEquals(bundle, short.decodeFromString(full.encodeToString(bundle)))
        assertTrue(written.length * 10 < full.encodeToString(bundle).length * 7)
        val filled = message.copy(reactions = mapOf("b" to "x"), file = ChatFile("a", "b", "c", 9, listOf("s"), 4, 3), hiddenLocally = true, isNotice = true)
        assertEquals(filled, short.decodeFromString<BetaMessage>(short.encodeToString(filled)))
        assertFalse("null" in written)
    }
}

class GifPagesTest {
    @Test
    fun theNextPageIsAskedForByItsPosition() {
        java.net.ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { server ->
            val asked = Collections.synchronizedList(mutableListOf<String>())
            thread(isDaemon = true) {
                runCatching {
                    while (true) server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        asked += reader.readLine().split(' ')[1]
                        while (reader.readLine().isNotEmpty()) Unit
                        val body = """{"items":[],"next_pos":"a&b"}"""
                        socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                    }
                }
            }
            val relay = HttpRelayClient(listOf("http://127.0.0.1:${server.localPort}"), autoTwoHopOhttp = false)
            runBlocking {
                val next = relay.searchGifs("cat").nextPos
                relay.searchGifs("cat", pos = next)
                relay.searchGifs("", pos = next)
                relay.searchGifs("猫".repeat(43))
            }
            assertEquals(
                listOf(
                    "/v1/gifs/search?q=cat&limit=20", "/v1/gifs/search?q=cat&limit=20&pos=a%26b", "/v1/gifs/trending?limit=20&pos=a%26b",
                    "/v1/gifs/search?q=${"%E7%8C%AB".repeat(42)}&limit=20",
                ),
                asked,
            )
        }
    }
}

class HungUpTest {
    private fun answer(now: Long, callEnd: Long) = WakeAnswer("s", listOf("me"), WakeReport(now, mapOf("me" to WakeTimes(callEnd = callEnd))))

    @Test
    fun onlyAHangUpDuringThisCallCounts() {
        assertTrue(hungUp(listOf(answer(now = 100_000, callEnd = 95_000)), "me", callAgeMs = 10_000), "also before the first question")
        assertFalse(hungUp(listOf(answer(now = 100_000, callEnd = 89_000)), "me", callAgeMs = 10_000), "an earlier call")
        assertFalse(hungUp(listOf(answer(now = 100_000, callEnd = 90_500)), "me", callAgeMs = 10_000), "an earlier call that was announced late")
        assertTrue(hungUp(listOf(answer(now = 100_000, callEnd = 0), answer(now = 5_000, callEnd = 4_000)), "me", callAgeMs = 10_000), "each has its own clock")
        assertFalse(hungUp(listOf(answer(now = 100_000, callEnd = 95_000)), "someone else", callAgeMs = 10_000))
        assertFalse(hungUp(emptyList(), "me", callAgeMs = 10_000))
        // The other person called just before this phone heard of it, and hung up at once.
        fun short(callEnd: Long) = listOf(WakeAnswer("s", listOf("me"), WakeReport(100_000, mapOf("me" to WakeTimes(call = 88_000, callEnd = callEnd)))))
        assertTrue(hungUp(short(callEnd = 91_000), "me", callAgeMs = 10_000, ringing = true))
        assertFalse(hungUp(short(callEnd = 87_000), "me", callAgeMs = 10_000, ringing = true), "the call before")
        assertFalse(hungUp(short(callEnd = 89_000), "me", callAgeMs = 10_000), "calling back at once is a new call")
    }

    @Test
    fun aCallKnowsWhenItBegan() {
        val sm = CallStateMachine()
        assertNull(sm.state.began)
        val turn = listOf(TurnCredentials(listOf("turn:t.example"), "u", "p", 600))
        assertNotNull(sm.startOutgoingMultiTurn("a", "c", "Bob", false, true, turn).getOrThrow().began)
        sm.resetToIdle()
        assertNotNull(sm.onIncomingOffer("b", "c", "Bob", false, true, true, "v=0")?.began)
    }
}

class FirstKeysTest {
    private val real = SealedServerKeys(ByteArray(32) { 1 }, ByteArray(32) { 2 })
    private val madeUp = SealedServerKeys(ByteArray(32) { 3 }, ByteArray(32) { 4 })
    private fun keys(vararg named: SealedServerKeys, trustsOne: Boolean = false, itself: (() -> SealedServerKeys?)? = null) =
        firstKeys("https://new.example", named.toList(), trustsOne, itself = itself)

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

    @Test
    fun twoServersOfOneOperatorCountAsOne() {
        val same = listOf(madeUp, madeUp)
        assertNull(firstKeys("https://new.example", same, trustsOne = false, independent = false, itself = null))
        assertFailsWith<ServerKeyChangedException> { firstKeys("https://new.example", same, trustsOne = false, independent = false) { real } }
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

class SpacesToDeleteTest {
    private fun space(id: String, owner: String) = BetaSpace(SpaceManifestInfo(spaceId = id, name = "Space $id", founderAccountHex = owner), me = "me")

    @Test
    fun aSpaceThatSomebodyJustHandedOverIsNotDeletedUnasked() {
        val state = HaydnAppState(meAccountIdHex = "me", spaces = listOf(space("a", "me"), space("b", "me"), space("c", "eve")))
        assertNull(state.spacesNotAgreedTo(setOf("a", "b"), setOf("a", "b")))
        assertTrue(state.spacesNotAgreedTo(setOf("a"), emptySet())!!.contains("Space b"))
        // This phone hasn't heard of it, but a hub says so.
        assertTrue(state.spacesNotAgreedTo(setOf("a", "b"), setOf("c"))!!.contains("Space c"))
        // One that isn't on this phone can't be decided about here, and must not keep the account from being deleted.
        assertNull(state.spacesNotAgreedTo(setOf("a", "b"), setOf("d")))
        // Trying again needs no new answer about what was on the list before.
        assertNull(state.spacesNotAgreedTo(null, setOf("a", "b")))
        assertTrue(state.spacesNotAgreedTo(null, setOf("c")) != null)
        assertNull(state.copy(accountDeletion = AccountDeletion(begun = true)).spacesNotAgreedTo(null, setOf("c")))
    }
}

class AskingByUsernameTest {
    private val now = 1_800_000_000_000L
    private val day = 86_400_000L
    private fun found(server: String, account: String = "b0") = ExactHandleLookup("bob", account, originOperatorUrl = server)
    private var taken = 0
    private fun PersistedBetaBundle.ask(name: String, found: ExactHandleLookup, hello: String, nowMs: Long) =
        requestTo(name, found, hello, nowMs) { taken++; AskingAccounts(testMe, testMe, "key") }
    private fun PersistedBetaBundle.after(asked: Pair<String, PendingOutgoingHandleRequest>, change: PendingOutgoingHandleRequest.() -> PendingOutgoingHandleRequest) =
        copy(pendingOutgoingHandles = pendingOutgoingHandles + (asked.first to asked.second.copy(sealedRequestJson = "sealed").change()))

    @Test
    fun anotherTryIsTheSameRequestToTheSameServer() {
        val first = PersistedBetaBundle().ask("bob", found("https://a.example"), "at four", now)
        assertEquals("bob", first.first)
        for (submitted in listOf(true, false)) {
            val waiting = PersistedBetaBundle().after(first) { copy(submitted = submitted) }
            // Bob is on both servers, and the first one doesn't answer now.
            val (key, again) = waiting.ask("bob", found("https://b.example"), "at five", now + day)
            assertEquals(waiting.pendingOutgoingHandles, mapOf(key to again), "the same hello too, because the server may have it")
        }
        assertEquals(1, taken, "and the same accounts")
    }

    @Test
    fun aRequestThatTheServerForgotIsSentAnew() {
        val first = PersistedBetaBundle().ask("bob", found("https://a.example"), "at four", now)
        val (key, again) = PersistedBetaBundle().after(first) { copy(submitted = true) }.ask("bob", found("https://b.example"), "at five", now + 31 * day)
        assertEquals("bob" to first.second.copy(createdAtMs = now + 31 * day, introText = "at five", originOperatorUrl = "https://b.example"), key to again)
    }

    @Test
    fun onlyNewRequestsOfOneKindAreAlerted() {
        val waiting = listOf("inv|seen", "inv|gone", "hreq|a", "msg|x|m")
        assertEquals(listOf("inv|seen", "hreq|a", "msg|x|m", "inv|new"), waiting.withRequests("inv|", listOf("seen", "new", "known"), setOf("seen", "gone", "known")))
    }

    @Test
    fun aUsernameThatChangedHandsKeepsBothRequests() {
        val waiting = PersistedBetaBundle().let { it.after(it.ask("bob", found("https://a.example"), "hi", now)) { copy(submitted = true) } }
        val other = waiting.ask("bob", found("https://a.example", account = "c0"), "hello", now)
        val both = waiting.after(other) { copy(submitted = true) }
        assertEquals(listOf("b0", "c0"), both.pendingOutgoingHandles.values.map { it.targetAccount })
        assertEquals(listOf("bob"), both.pendingOutgoingHandles.values.map { it.handle }.distinct())
        for (account in listOf("b0", "c0")) {
            assertEquals(both.pendingOutgoingHandles.values.single { it.targetAccount == account }, both.ask("bob", found("https://a.example", account), "hi again", now).second)
        }
    }

    /** The server never says that a request was turned down. */
    @Test
    fun aRequestDoesNotKeepAServerInTheList() {
        val asked = PersistedBetaBundle(appState = HaydnAppState(relayUrls = listOf("https://a.example", "https://b.example")), handleDiscoveryReconciled = true)
            .let { it.after(it.ask("bob", found("https://a.example"), "hi", now)) { copy(submitted = true) } }
        assertEquals(emptyList(), asked.usernameWorkOn { it == "https://a.example" })
        val without = asked.copy(appState = asked.appState.copy(relayUrls = listOf("https://b.example")))
        assertEquals(setOf("https://a.example"), without.chatServers(), "its answer is still fetched")
        assertEquals(listOf(CHECKING_USERNAME), asked.copy(handleDiscoveryReconciled = false).usernameWorkOn { it == "https://a.example" })
    }
}

class InvitesThatEndTest {
    @Test
    fun nobodyWaitsForeverForAServerThatIsGone() {
        val invite = PendingOutgoingInvite("t", "b0", "Bob", "", "", expiresAtMs = 1_000L, sealedIntroJson = "{}", me = testMe, creatorReal = "real", replyKeyHex = "")
        val day = 86_400_000L
        assertFalse(invite.isExpired(999) || invite.isOver(20 * day))
        assertTrue(invite.isExpired(1_000) && invite.isOver(31 * day))
    }

    @Test
    fun aDeclinedInviteIsNotSharedAgain() {
        val state = HaydnAppState(activeInviteCode = "a", activeInviteLink = "link")
        assertEquals(null to null, state.withoutInvite("a").run { activeInviteCode to activeInviteLink })
        assertEquals(state, state.withoutInvite("b"))
    }
}

class OnlyServerIsTheGatewayTest {
    @Test
    fun nothingIsSentDirectlyInstead() {
        val requests = AtomicInteger()
        localServer().onRequest { socket, _, _ -> requests.incrementAndGet(); socket.reply("200 OK") }.use { server ->
            fun ask(gateway: String) = runBlocking {
                val relay = HttpRelayClient(listOf(server.url), ohttpGatewayUrl = gateway)
                relay.accountStatus(server.url, "aa".repeat(32)) to runCatching { relay.deleteAccount(server.url, "aa".repeat(32)) { "proof" } }.getOrNull()
            }
            assertEquals(null to null, ask(server.url))
            assertEquals(0, requests.get())
            assertEquals(200 to 200, ask(""))
        }
    }

    @Test
    fun accountCountsAsGoneOnlyOn204Or404Or410() {
        fun scenario(replies: List<String?>): Pair<Boolean, List<String>> {
            val seen = mutableListOf<String>()
            val queue = ArrayDeque(replies)
            val gone = localServer().onRequest { socket, head, _ ->
                seen += head.lineSequence().first().substringBeforeLast(' ')
                val reply = queue.removeFirstOrNull()
                if (reply == null) socket.close() else socket.reply(reply)
            }.use { server ->
                runBlocking {
                    HttpRelayClient(listOf(server.url), autoTwoHopOhttp = false)
                        .deletesAccount(server.url, testMe, proof = { "proof" })
                }
            }
            return gone to seen
        }
        val id = testMe.accountIdHex
        val (gone404, seen404) = scenario(listOf("401 Unauthorized", "404 Not Found"))
        assertTrue(gone404)
        assertEquals(listOf("POST /v1/accounts/$id/delete", "GET /v1/accounts/$id/statements/latest"), seen404)

        val (gonePub, seenPub) = scenario(listOf("401 Unauthorized", "200 OK", "200 OK", "204 No Content"))
        assertTrue(gonePub)
        assertEquals(
            listOf("POST /v1/accounts/$id/delete", "GET /v1/accounts/$id/statements/latest", "POST /v1/accounts/$id/statements?chat=1", "POST /v1/accounts/$id/delete"),
            seenPub,
        )

        val (twice401, _) = scenario(listOf("401 Unauthorized", "200 OK", "200 OK", "401 Unauthorized"))
        assertFalse(twice401)

        val (noAnswer, _) = scenario(listOf("401 Unauthorized", null))
        assertFalse(noAnswer)
    }

    @Test
    fun aServerThatCannotTellWhatChangedIsAnError() {
        localServer().onRequest { socket, _, _ -> socket.reply("404 Not Found") }.use { server ->
            assertFailsWith<IOException> { runBlocking { HttpRelayClient(listOf(server.url), autoTwoHopOhttp = false).changeName(server.url) { "proof" } } }
        }
    }

    @Test
    fun norWhenTheProxyOrTheGatewayIsDown() {
        val requests = AtomicInteger()
        val down = localServer().use { it.localPort }
        localServer().onRequest { socket, _, _ -> requests.incrementAndGet(); socket.reply("200 OK") }.use { server ->
            val asks = listOf<suspend (HttpRelayClient) -> Any?>(
                { it.deleteAccount(server.url, "aa".repeat(32)) { "proof" } },
                { it.fetchReleasePiece(server.url, "latest.json", 0L) },
                { it.postWake("cc".repeat(16), WakeKind.entries.first(), server.url) },
                { it.checkWake(listOf("cc".repeat(16)), server.url) },
                { it.awaitChanges(listOf("a"), server.url, "b", listOf(1L), seconds = 1) },
                { it.lookupExactHandle("alice") },
            )
            for (ask in asks) for (relay in listOf(
                HttpRelayClient(listOf(server.url), socks5ProxyAddress = "127.0.0.1:$down", autoTwoHopOhttp = false),
                HttpRelayClient(listOf(server.url), ohttpGatewayUrl = "http://127.0.0.1:$down"),
            )) assertFailsWith<IOException> { runBlocking { ask(relay) } }
            assertEquals(0, requests.get())
        }
    }

    private fun postToBoxWakeHeader(along: WakeAlong?): String? {
        val seen = AtomicReference<String?>()
        localServer().onRequest { socket, head, _ ->
            seen.set(head.lineSequence().firstOrNull { it.startsWith("x-haydn-wake:", ignoreCase = true) }?.substringAfter(':')?.trim())
            socket.reply("200 OK", """{"number":1}""".toByteArray())
        }.use { server ->
            val relay = HttpRelayClient(listOf(server.url), autoTwoHopOhttp = false)
            val number = runBlocking {
                relay.postToBox(GroupBox(server.url, "aa".repeat(32), "bb".repeat(32)), byteArrayOf(1, 2, 3), 0, along)
            }
            assertEquals(1L, number)
        }
        return seen.get()
    }

    @Test
    fun postToBoxSendsWakeHeaderWithAlong() {
        assertEquals("call aa,bb", postToBoxWakeHeader(WakeAlong(WakeKind.CALL, listOf("aa", "bb"))))
    }

    @Test
    fun postToBoxOmitsWakeHeaderWithoutAlong() {
        assertNull(postToBoxWakeHeader(null))
    }

    @Test
    fun onlyAnAccountDeletionSendsTheNote() {
        val seen = Collections.synchronizedList(mutableListOf<String?>())
        localServer().onRequest { socket, head, _ ->
            seen += head.lineSequence().firstOrNull { it.startsWith("$DELETION_NOTE_HEADER:", ignoreCase = true) }?.substringAfter(':')?.trim()
            socket.reply("204 No Content")
        }.use { server ->
            val relay = HttpRelayClient(listOf(server.url), autoTwoHopOhttp = false)
            runBlocking {
                relay.deleteAccount(server.url, testMe.accountIdHex, note = "bm90ZQ==") { "proof" }
                relay.deleteAccount(server.url, testMe.accountIdHex) { "proof" }
                assertTrue(relay.deletesAccount(server.url, testMe, proof = { "proof" }))
            }
        }
        assertEquals(listOf("bm90ZQ==", null, null), seen)
    }
}

class SentDraftsTest {
    @Test
    fun onlyWhatIsSentBeforeTheFirstThatWaitsIsForgotten() {
        fun drafts(vararg statuses: String, bytes: Int = 1) =
            statuses.mapIndexed { i, status -> PersistedOutboxDraft(i + 5L, "$i", "x".repeat(bytes), status) }
        val some = drafts("uploaded", "abandoned", "queued", "uploaded")
        assertEquals(6L, some.retirableThrough(retired = 4L, forceIfAny = true))
        assertNull(some.retirableThrough(retired = 4L, forceIfAny = false), "too few")
        assertNull(some.retirableThrough(retired = 6L, forceIfAny = true), "done already")
        for (waits in listOf("queued", "prepared", "quarantined")) assertNull(drafts(waits, "uploaded").retirableThrough(4L, true), waits)
        assertNull(emptyList<PersistedOutboxDraft>().retirableThrough(0L, true))
        val many = Array(ANDROID_OUTBOX_RETIRE_THRESHOLD) { "uploaded" }
        assertEquals(4L + many.size, drafts(*many, "queued").retirableThrough(4L, false))
        assertEquals(6L, drafts("uploaded", "uploaded", "queued", bytes = 256 * 1024).retirableThrough(4L, false))
    }

    @Test
    fun aLockedPhoneHearsOfAMessageOnceItsServerAnswersAgain() = kotlinx.coroutines.test.runTest {
        val told = mutableListOf<Pair<Long, WakeKind>>()
        var kind: WakeKind? = WakeKind.CALL
        tellUntilHeard({ kind }) {
            told += testScheduler.currentTime to it
            kind = WakeKind.MESSAGE
            if (told.size < 3) throw java.io.IOException()
        }
        assertEquals(listOf(0L to WakeKind.CALL, 3_000L to WakeKind.MESSAGE, 18_000L to WakeKind.MESSAGE), told)
        tellUntilHeard({ null }) { error("It says nothing about this") }
    }

    @Test
    fun aClockThatWasSetBackKeepsNoServerOut() {
        val pool = OperatorFailoverPool(listOf("https://a.example"))
        pool.recordFailure("https://a.example", OperatorCapability.TURN, 10_000_000)
        assertEquals(emptyList(), pool.withoutRecentFailure(OperatorCapability.TURN, 10_010_000))
        assertEquals(listOf("https://a.example"), pool.withoutRecentFailure(OperatorCapability.TURN, 1_000_000))
    }

    @Test
    fun newestActiveDmMetaPicksNewestReadyChatForContactAndPhone() {
        fun dm(id: String, archived: Boolean = false) = BetaConversation(
            id = id, title = "Alice", coppiceGroupIdHex = id, peerAccountIdHex = "alice", isReadOnlyArchive = archived,
        )
        fun meta(id: String, startedAtMs: Long, phone: String = "phone1", enrolled: Boolean = true) = ConversationCryptoMeta(
            id, isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = "alice",
            enrollmentComplete = enrolled, me = testMe, peerSide = "side", peerDeviceIdHex = phone, startedAtMs = startedAtMs,
        )
        val bundle = PersistedBetaBundle(
            appState = HaydnAppState(conversations = listOf(dm("unenrolled"), dm("new"), dm("old"), dm("archived", archived = true))),
            conversationMeta = mapOf(
                "old" to meta("old", startedAtMs = 100L),
                "new" to meta("new", startedAtMs = 200L),
                "archived" to meta("archived", startedAtMs = 300L),
                "otherPhone" to meta("otherPhone", startedAtMs = 400L, phone = "phone2"),
                "unenrolled" to meta("unenrolled", startedAtMs = 500L, enrolled = false),
            ),
        )
        assertEquals("new", bundle.newestActiveDmMeta("alice", "phone1")?.groupIdHex)
        assertEquals("old", bundle.newestActiveDmMeta("alice", "phone1") { it == "new" }?.groupIdHex)
        assertNull(bundle.newestActiveDmMeta("alice", "phone3"))
    }

    @Test
    fun aContactThatReturnsReopensOnlyWhatWasClosedForThem() {
        fun meta(id: String) = ConversationCryptoMeta(id, isOwner = true, ownerContactHex = "me", ownerPublicKeyHex = "pk", peerAccountIdHex = "bob", me = testMe, peerSide = "side", peerDeviceIdHex = "phone", egressFenced = true)
        fun secrets(phone: String) = GroupSecrets(
            keys = emptyList(),
            boxes = listOf(KnownBox(GroupBox("https://a.example", "box", "tok"), gone = true)),
            privateKey = "",
            publicKey = "",
            keyPhones = mapOf("bob" to KeyPhone(phone, 1)),
        )
        fun group(id: String, phone: String) = SmallGroupMeta(id, "G", "bob", listOf("me", "bob"), ownerLostReadOnly = true, shared = secrets(phone))
        val openChat = BetaConversation("open", "open", "Bob", peerAccountIdHex = "bob", isReadOnlyArchive = true, archiveDividerNote = HaydnErrorCopy.CONTACT_DELETED)
        val keyChanged = BetaConversation("changed", "changed", "Bob", peerAccountIdHex = "bob", trustStatus = BetaTrustStatus.KEY_CHANGED, isReadOnlyArchive = true, archiveDividerNote = HaydnErrorCopy.CONTACT_DELETED)
        val archived = BetaConversation("old", "old", "Bob", peerAccountIdHex = "bob", isReadOnlyArchive = true, archiveDividerNote = "Old device")
        val groupWithDevice = BetaConversation("g1", "g1", "G1", "", isGroup = true, isReadOnlyArchive = true, archiveDividerNote = HaydnErrorCopy.GROUP_OWNER_LOST)
        val groupWithoutDevice = BetaConversation("g2", "g2", "G2", "", isGroup = true, isReadOnlyArchive = true, archiveDividerNote = HaydnErrorCopy.GROUP_OWNER_LOST)
        val before = PersistedBetaBundle(
            appState = HaydnAppState(conversations = listOf(openChat, keyChanged, archived, groupWithDevice, groupWithoutDevice)),
            conversationMeta = mapOf("open" to meta("open"), "changed" to meta("changed"), "old" to meta("old")),
            smallGroups = mapOf("g1" to group("g1", "dev1"), "g2" to group("g2", "dev-gone")),
        )
        val after = before.withContactBack("bob", devicesOf = { setOf("dev1") })
        val byId = after.appState.conversations.associateBy { it.id }
        assertFalse(byId.getValue("open").isReadOnlyArchive)
        assertNull(byId.getValue("open").archiveDividerNote)
        assertFalse(after.conversationMeta.getValue("open").egressFenced)

        assertFalse(byId.getValue("changed").isReadOnlyArchive)
        assertTrue(after.conversationMeta.getValue("changed").egressFenced)

        assertTrue(byId.getValue("old").isReadOnlyArchive)
        assertEquals("Old device", byId.getValue("old").archiveDividerNote)
        assertTrue(after.conversationMeta.getValue("old").egressFenced)

        assertFalse(byId.getValue("g1").isReadOnlyArchive)
        assertNull(byId.getValue("g1").archiveDividerNote)
        assertFalse(after.smallGroups.getValue("g1").ownerLostReadOnly)
        assertFalse(after.smallGroups.getValue("g1").shared.boxes.single().gone)

        assertTrue(byId.getValue("g2").isReadOnlyArchive)
        assertTrue(after.smallGroups.getValue("g2").ownerLostReadOnly)
        assertTrue(after.smallGroups.getValue("g2").shared.boxes.single().gone)
    }

    @Test
    fun reopeningAChatAfterFalseDeletionTakesBackQuarantinedDrafts() {
        val chat = BetaConversation("dm", "dm", "Bob", peerAccountIdHex = "bob", isReadOnlyArchive = true, archiveDividerNote = HaydnErrorCopy.CONTACT_DELETED)
        val meta = ConversationCryptoMeta("dm", isOwner = true, ownerContactHex = "me", ownerPublicKeyHex = "pk", peerAccountIdHex = "bob", me = testMe, peerSide = "side", peerDeviceIdHex = "phone", egressFenced = true)
        val deletedDraft = PersistedOutboxDraft(
            eventIdHex = "e1", sequence = 1L, eventBytesB64 = "",
            status = "quarantined", quarantineReason = HaydnErrorCopy.CONTACT_DELETED, number = 3L,
        )
        val otherDraft = PersistedOutboxDraft(
            eventIdHex = "e2", sequence = 2L, eventBytesB64 = "",
            status = "quarantined", quarantineReason = "other reason", number = 4L,
        )
        val before = PersistedBetaBundle(
            appState = HaydnAppState(conversations = listOf(chat)),
            conversationMeta = mapOf("dm" to meta),
            outboxDrafts = mapOf("dm" to listOf(deletedDraft, otherDraft)),
        )
        // If SDK take-back fails, chat stays fenced and drafts remain.
        val blocked = before.withContactBack("bob", devicesOf = { emptySet() }, takeBackDrafts = { _, _ -> emptyList() })
        assertTrue(blocked.conversationMeta.getValue("dm").egressFenced)
        assertTrue(blocked.appState.conversations.single().isReadOnlyArchive)
        assertEquals(2, blocked.outboxDrafts.getValue("dm").size)

        // When SDK take-back succeeds, only the CONTACT_DELETED quarantined draft is removed via withoutSends.
        val taken = mutableListOf<Long>()
        val reopened = before.withContactBack("bob", devicesOf = { emptySet() }) { _, drafts ->
            taken += drafts.map { it.sequence }
            drafts
        }
        assertEquals(listOf(1L), taken)
        assertFalse(reopened.conversationMeta.getValue("dm").egressFenced)
        assertFalse(reopened.appState.conversations.single().isReadOnlyArchive)
        assertEquals(listOf(2L), reopened.outboxDrafts.getValue("dm").map { it.sequence })
        assertEquals(listOf(3L), reopened.countsOf("dm").takenBack)
    }

    @Test
    fun reloadIfReloadsOnlyWhenNeededAndReportsFailure() = runBlocking {
        var calls = 0
        assertTrue(reloadIf({ false }) { calls++ }.isSuccess)
        assertEquals(0, calls)
        assertTrue(reloadIf({ true }) { calls++ }.isSuccess)
        assertEquals(1, calls)
        val failed = reloadIf({ true }) { throw IOException("disk full") }
        assertTrue(failed.exceptionOrNull() is IOException)
    }
}
