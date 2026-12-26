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

class UsernameRequestTest {
    private fun request(sealed: String) = PendingHandleRequest(id = 1, handle = "bob", senderAccount = "a", senderDisplayName = "", introText = "", sealedRequestJson = sealed, createdAtMs = 1)

    @Test
    fun theProofCoversWhatWasSent() {
        assertEquals("haydn.handle.intro.v4", request("{}").proofScope)
        assertEquals("haydn.handle.intro.v3", request("").proofScope)
    }
}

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
        assertFailsWith<CoppiceCommandError> { read(CoppiceCommandError("unauthorized"), forgot = true) }
    }

    @Test
    fun workThatTheSdkPutOffIsFinished() {
        fun retries(vararg unfinished: Boolean, problem: String? = null): Int {
            var n = 0
            finishWork(unfinished[0], { it }) { op ->
                assertEquals("retry", op)
                problem?.let { throw CoppiceCommandError(it) }
                unfinished.getOrElse(++n) { false }
            }
            return n
        }
        assertEquals(0, retries(false))
        assertEquals(2, retries(true, true, false))
        assertEquals(4, retries(true, true, true, true, true, true), "not for ever")
        assertEquals(0, retries(true, problem = "transport_unavailable"))
        assertFailsWith<CoppiceCommandError> { retries(true, problem = "conflict") }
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
        val used = withoutNeedlessTcp(given, network = 1)
        assertEquals(given[0].urls.take(1), used[0].urls)
        assertEquals(given[1], used[1])
        // It answered only once, so another question would find nothing.
        assertEquals(used, withoutNeedlessTcp(given.toList(), network = 1), "the next call doesn't ask again")
        assertEquals(given, withoutNeedlessTcp(given, network = 2), "another network")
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
        assertEquals(bundle, short.decodeFromString(full.encodeToString(bundle)), "saved by an older app")
        assertTrue(written.length * 10 < full.encodeToString(bundle).length * 7)
        val older = written.replace("\"text\":", """"reactions":{},"isSmallPhoto":false,"mediaMirrors":[],"isPreEnrollmentPlaintextIntro":false,"notSentTo":[],"copiesWaiting":false,"notSentToNames":[],"hiddenLocally":false,"isNotice":false,"text":""")
        assertEquals(bundle, short.decodeFromString(older), "saved by the last version")
        println("500 messages: ${older.length} characters before, ${written.length} now")
        assertTrue(written.length * 2 < older.length)
        val filled = message.copy(reactions = mapOf("b" to "x"), mediaMirrors = listOf("s"), notSentTo = listOf("b"), copiesWaiting = true, hiddenLocally = true, isNotice = true, isSmallPhoto = true)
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

class SpacesToDeleteTest {
    private fun space(id: String, owner: String) = BetaSpace(SpaceManifestInfo(spaceId = id, name = "Space $id", founderAccountHex = owner))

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
    private fun found(server: String, account: String = "b0") = ExactHandleLookup("bob", account, "", originOperatorUrl = server)
    private fun PersistedBetaBundle.after(asked: Pair<String, PendingOutgoingHandleRequest>, change: PendingOutgoingHandleRequest.() -> PendingOutgoingHandleRequest) =
        copy(pendingOutgoingHandles = pendingOutgoingHandles + (asked.first to asked.second.copy(sealedRequestJson = "sealed").change()))

    @Test
    fun anotherTryIsTheSameRequestToTheSameServer() {
        val first = PersistedBetaBundle().requestTo("bob", found("https://a.example"), "at four", now)
        assertEquals("bob", first.first)
        for (submitted in listOf(true, false)) {
            val waiting = PersistedBetaBundle().after(first) { copy(submitted = submitted) }
            // Bob is on both servers, and the first one doesn't answer now.
            val (key, again) = waiting.requestTo("bob", found("https://b.example"), "at five", now + day)
            assertEquals(waiting.pendingOutgoingHandles, mapOf(key to again), "the same hello too, because the server may have it")
        }
    }

    @Test
    fun aRequestThatTheServerForgotIsSentAnew() {
        val first = PersistedBetaBundle().requestTo("bob", found("https://a.example"), "at four", now)
        val (key, again) = PersistedBetaBundle().after(first) { copy(submitted = true) }.requestTo("bob", found("https://b.example"), "at five", now + 31 * day)
        assertEquals("bob" to first.second.copy(createdAtMs = now + 31 * day, introText = "at five", originOperatorUrl = "https://b.example"), key to again)
    }

    @Test
    fun onlyNewRequestsOfOneKindAreAlerted() {
        val waiting = listOf("inv|seen", "inv|gone", "hreq|a", "msg|x|m")
        assertEquals(listOf("inv|seen", "hreq|a", "msg|x|m", "inv|new"), waiting.withRequests("inv|", listOf("seen", "new", "known"), setOf("seen", "gone", "known")))
    }

    @Test
    fun aUsernameThatChangedHandsKeepsBothRequests() {
        val waiting = PersistedBetaBundle().let { it.after(it.requestTo("bob", found("https://a.example"), "hi", now)) { copy(submitted = true) } }
        val other = waiting.requestTo("bob", found("https://a.example", account = "c0"), "hello", now)
        val both = waiting.after(other) { copy(submitted = true) }
        assertEquals(listOf("b0", "c0"), both.pendingOutgoingHandles.values.map { it.targetAccount })
        assertEquals(listOf("bob"), both.pendingOutgoingHandles.values.map { it.handle }.distinct())
        for (account in listOf("b0", "c0")) {
            assertEquals(both.pendingOutgoingHandles.values.single { it.targetAccount == account }, both.requestTo("bob", found("https://a.example", account), "hi again", now).second)
        }
    }

    /** The server never says that a request was turned down. */
    @Test
    fun aRequestDoesNotKeepAServerInTheList() {
        val asked = PersistedBetaBundle(appState = HaydnAppState(relayUrls = listOf("https://a.example", "https://b.example")), handleDiscoveryReconciled = true)
            .let { it.after(it.requestTo("bob", found("https://a.example"), "hi", now)) { copy(submitted = true) } }
        assertEquals(emptyList(), asked.usernameWorkOn { it == "https://a.example" })
        val without = asked.copy(appState = asked.appState.copy(relayUrls = listOf("https://b.example")))
        assertEquals(setOf("https://a.example"), without.chatServers(), "its answer is still fetched")
        assertEquals(listOf(CHECKING_USERNAME), asked.copy(handleDiscoveryReconciled = false).usernameWorkOn { it == "https://a.example" })
    }
}

class InvitesThatEndTest {
    @Test
    fun nobodyWaitsForeverForAServerThatIsGone() {
        val invite = PendingOutgoingInvite("t", "b0", "Bob", "", "", expiresAtMs = 1_000L)
        val day = 86_400_000L
        assertFalse(invite.isExpired(999) || invite.isOver(20 * day))
        assertTrue(invite.isExpired(1_000) && invite.isOver(31 * day))
        // Older versions didn't note when it ends.
        assertFalse(invite.copy(expiresAtMs = 0).run { isExpired(day) || isOver(100 * day) })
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
                { it.fetchAttestation(server.url) },
            )
            for (ask in asks) for (relay in listOf(
                HttpRelayClient(listOf(server.url), socks5ProxyAddress = "127.0.0.1:$down", autoTwoHopOhttp = false),
                HttpRelayClient(listOf(server.url), ohttpGatewayUrl = "http://127.0.0.1:$down"),
            )) assertFailsWith<IOException> { runBlocking { ask(relay) } }
            assertEquals(0, requests.get())
        }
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
        pool.recordFailure("https://a.example", OperatorCapability.WAKE, 10_000_000)
        assertEquals(emptyList(), pool.withoutRecentFailure(OperatorCapability.WAKE, 10_010_000))
        assertEquals(listOf("https://a.example"), pool.withoutRecentFailure(OperatorCapability.WAKE, 1_000_000))
    }
}
