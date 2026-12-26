package chat.haydn.shared

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json

class TwoServersTest {
    private val own = listOf("https://a.example", "https://b.example/", "https://c.example")

    @Test
    fun theSecondServerIsAnotherOneOfMine() {
        assertNull(chooseSecondServer("g", "https://a.example", listOf("https://a.example/"), null))
        val chosen = (1..40).map { chooseSecondServer("chat $it", "https://a.example/", own, null) }.toSet()
        assertEquals(setOf<String?>("https://b.example", "https://c.example"), chosen, "chats are spread")
        assertEquals(chooseSecondServer("x", "https://a.example", own, null), chooseSecondServer("x", "https://a.example", own.reversed(), null))
    }

    @Test
    fun somebodyElsesServerComesFirst() {
        fun listed(address: String, operator: String) = ListedServer(address, operator, "", "0".repeat(64))
        val list = ServerList(1, 1, listOf(listed("https://a.example", "Haydn"), listed("https://b.example", "Haydn"), listed("https://c.example", "Club")))
        repeat(20) { assertEquals("https://c.example", chooseSecondServer("chat $it", "https://a.example", own, list)) }
    }

    @Test
    fun theOwnerTellsBothServers() {
        fun event(vararg servers: String) = HaydnEvent(eventIdHex = "b".repeat(32), createdAtMs = 1, kind = EventKind.ChatServers(servers.toList()))
        val sent = event("https://a.example", "https://b.example")
        assertEquals(sent, HaydnEvent.decode(sent.encode()))
        assertFailsWith<IllegalArgumentException> { event().encode() }
        assertFailsWith<IllegalArgumentException> { event("https://a.example", "https://b.example", "https://c.example").encode() }
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LeavingServersTest {
    private val chat = ConversationCryptoMeta(
        groupIdHex = "g", isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = "p",
        originOperatorUrl = "https://a.example", secondOperatorUrl = "https://b.example", mirrorKeyHex = "00", secondServerReady = true, serversRevision = 4,
    )

    @Test
    fun bothServersMustHearThatTheChatIsOnOneNow() {
        val one = chat.movedTo("https://a.example")
        assertEquals(listOf("https://a.example", "https://b.example"), one.mirrorsToStop)
        assertEquals(listOf("", "", "false", "5"), listOf(one.secondOperatorUrl, one.mirrorKeyHex, "${one.secondServerReady}", "${one.serversRevision}"))
        val bundle = PersistedBetaBundle(conversationMeta = mapOf("g" to one))
        assertEquals(setOf("https://a.example", "https://b.example"), bundle.chatServers(), "still contacted until they know")
    }

    @Test
    fun aServerThatIsUsedAgainIsNotStopped() {
        val again = chat.movedTo("https://a.example").movedTo("https://a.example", "https://b.example", "11")
        assertEquals(emptyList(), again.mirrorsToStop)
        assertEquals(true, again.secondServerReady)
        assertEquals(listOf("https://b.example"), chat.movedTo("https://a.example", "https://c.example", "11").mirrorsToStop)
    }

    @Test
    fun aServerWhoseAnswerGotLostStillHearsThatItIsOff() {
        val one = chat.movedTo("https://a.example").copy(mirrorsToStop = emptyList())
        val trying = one.movingTo("https://a.example", "https://b.example")
        assertEquals(listOf("https://a.example", ""), listOf(trying.originOperatorUrl, trying.secondOperatorUrl), "not before both took it")
        assertEquals(listOf("https://a.example", "https://b.example"), trying.mirrorsToStop)
        val restarted = Json.decodeFromString<PersistedBetaBundle>(Json.encodeToString(PersistedBetaBundle(conversationMeta = mapOf("g" to trying))))
        assertEquals(trying, restarted.conversationMeta["g"])
        assertEquals(emptyList(), trying.movedTo("https://a.example", "https://b.example", "11").mirrorsToStop)
        assertEquals(listOf("https://b.example"), trying.movedTo("https://a.example", "https://c.example", "11").mirrorsToStop)
        // Two that belong together already must not only be told to stop.
        assertEquals(false, chat.movingTo("https://a.example", "https://b.example").secondServerReady)
    }

    /** Answers every request with [code]. */
    private fun serving(code: Int) = localServer().onRequest { socket, _, _ -> socket.reply("$code X") }

    @Test
    fun aRestoredServerThatForgotTheChatIsNoticedWhicheverItIs() {
        fun asked(first: Int, second: Int): String = serving(first).use { a ->
            serving(second).use { b ->
                val (aUrl, bUrl) = listOf(a, b).map { it.url }
                var heard = ""
                runCatching {
                    HttpRelayClient(listOf(aUrl, bUrl), autoTwoHopOhttp = false)
                        .exchangeDeliveryBlocking(byteArrayOf(1), aUrl, bUrl, onLostChat = { heard += "lost" }, onRefused = { heard += "refused" })
                }
                heard
            }
        }
        assertEquals("lost", asked(400, 200))
        assertEquals("lost", asked(500, 400))
        assertEquals("refused", asked(400, 400))
        assertEquals("", asked(500, 500))
        assertEquals("", asked(200, 400), "the second one isn't asked")
    }

    @Test
    fun noServerAnswersForTheMessageListOfAnother() {
        serving(500).use { down -> serving(404).use { forgot -> serving(200).use { up ->
            val relay = HttpRelayClient(listOf(down.url, forgot.url, up.url), autoTwoHopOhttp = false)
            for (kind in listOf<Byte>(5, 6)) {
                val refused = mutableListOf<Boolean>()
                fun ask(first: java.net.ServerSocket, second: java.net.ServerSocket, on: java.net.ServerSocket) = runCatching {
                    relay.exchangeDeliveryBlocking(byteArrayOf(0, 0, 0, 1, kind), first.url, second.url, inboxOn = on.url, onNoInbox = { refused += it })
                }.isSuccess
                assertFalse(ask(down, up, on = down))
                assertFalse(ask(up, forgot, on = forgot))
                assertEquals(listOf(false, true), refused)
                assertTrue(ask(down, up, on = up))
                assertEquals(2, refused.size)
            }
            // Everything else has the same answer on both.
            assertTrue(runCatching { relay.exchangeDeliveryBlocking(byteArrayOf(0, 0, 0, 1, 2), down.url, up.url, inboxOn = down.url) }.isSuccess)
        } } }
        val chat = ConversationCryptoMeta(
            groupIdHex = "g", isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = "",
            originOperatorUrl = "a", secondOperatorUrl = "b",
        )
        assertEquals(listOf("a", "b"), chat.inboxServers { false })
        assertEquals(listOf("b", "a"), chat.inboxServers { it == "a" })
        assertEquals(listOf("a"), chat.copy(secondOperatorUrl = "").inboxServers { true })
    }

    @Test
    fun aSecondServerThatIsDownDoesNotCostTheWakeUpsOfAnother() = runTest {
        for (names in listOf(listOf("with b", "with c"), listOf("with c", "with b"))) {
            suspend fun ask(vararg up: String) = askForWake("a", names + "only a", mapOf("with b" to "b", "with c" to "c")) { server, channels ->
                if (server !in up) throw IOException("down")
                WakeReport(5, channels.associateWith { WakeTimes(call = 4) })
            }.map { it.server to it.channels }
            assertEquals(listOf("b" to listOf("with b")), ask("b"))
            assertEquals(listOf("a" to names + "only a"), ask("a", "b", "c"), "the others aren't needed")
            assertFailsWith<IOException> { ask() }
        }
        val fromSecond = askSecondForWake(listOf("only a", "with b", "with c"), mapOf("with b" to "b", "with c" to "c")) { server, channels ->
            if (server == "c") throw IOException("down")
            WakeReport(5, channels.associateWith { WakeTimes(message = 4) })
        }
        assertEquals(listOf("b" to listOf("with b")), fromSecond.map { it.server to it.channels })
        // More chats than fit into one question, and only one of the questions is answered.
        val many = (1..200).map { "$it" }
        val answers = askForWake("a", many, many.associateWith { "b" }) { server, channels ->
            if (server == "a" && "200" in channels) throw IOException("down")
            WakeReport(5)
        }
        assertEquals(listOf("a" to many.take(128), "b" to many.drop(128)), answers.map { it.server to it.channels })
    }

    @Test
    fun theServersOfAllChatsAreOnlyLookedForAfterAChange() {
        val bundle = PersistedBetaBundle(conversationMeta = mapOf("g" to chat))
        assertSame(bundle.chatServers(), bundle.chatServers())
        val moved = bundle.copy(conversationMeta = mapOf("g" to chat.copy(secondOperatorUrl = "https://c.example")))
        assertEquals(setOf("https://a.example", "https://c.example"), moved.chatServers())
    }

    @Test
    fun serversThatDoNotAnswerDoNotAddUp() = runTest {
        val servers = (1..20).toList()
        assertEquals(false, servers.anyAtOnce { delay(12_000); false })
        assertEquals(12_000, currentTime)
        assertEquals(true, servers.anyAtOnce { if (it == 20) delay(100) else delay(12_000); it == 20 })
        assertEquals(12_100, currentTime, "one that answers is enough")
    }

    @Test
    fun theCameraStopsAfterTheOtherPhoneSawBlackAndStartsAgain() {
        val log = mutableListOf<String>()
        val waiting = mutableListOf<() -> Unit>()
        val camera = CameraSwitch(start = { log += "start" }, stop = { log += "stop" }, later = { _, action -> waiting += action })
        fun wait() = waiting.toList().also { waiting.clear() }.forEach { it() }
        camera.ready()
        camera.set(false)
        assertEquals(listOf("start"), log)
        wait()
        assertEquals(listOf("start", "stop"), log)
        camera.set(true)
        camera.set(false)
        camera.set(true)
        wait()
        assertEquals(listOf("start", "stop", "start"), log, "turned on again in time")
        camera.set(false)
        camera.end()
        wait()
        assertEquals(listOf("start", "stop", "start", "stop"), log)
    }

    @Test
    fun theCameraStaysOffWhenTheUserWasFasterAndCanBeTriedAgain() {
        val log = mutableListOf<String>()
        val camera = CameraSwitch(start = { log += "start" }, stop = { log += "stop" }, later = { _, action -> action() })
        camera.set(false)
        camera.ready()
        assertEquals(emptyList<String>() to false, log to camera.isOn)
        camera.set(true)
        camera.failed()
        assertFalse(camera.isOn)
        camera.set(true)
        assertEquals(listOf("start", "stop", "start"), log, "it froze or another app had it the first time")
        camera.end()
        assertTrue(camera.isOn, "the next call")
    }
}

class ChatServersEventTest {
    private val joiner = ConversationCryptoMeta(
        groupIdHex = "g", isOwner = false, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = "p", originOperatorUrl = "https://a.example",
    )
    private fun tell(meta: ConversationCryptoMeta, revision: Long, vararg servers: String) =
        meta.withServersFrom(EventKind.ChatServers(servers.toList(), revision), testBuild = false) { true }.let { it.originOperatorUrl to it.secondOperatorUrl }

    @Test
    fun aChatCanMoveAndAnOldMessageDoesNotMoveItBack() {
        assertEquals("https://a.example" to "https://b.example", tell(joiner, 1, "https://a.example", "https://b.example"))
        val moved = joiner.withServersFrom(EventKind.ChatServers(listOf("https://b.example", "https://c.example"), 2), false) { true }
        assertEquals("https://b.example" to "https://c.example", moved.originOperatorUrl to moved.secondOperatorUrl)
        for (old in 1L..2L) assertEquals("https://b.example" to "https://c.example", tell(moved, old, "https://a.example"))
        assertEquals("https://b.example" to "", tell(moved, 3, "https://b.example"))
    }

    @Test
    fun onlyTheOwnerDecidesAndOnlyRealAddressesCount() {
        val before = "https://a.example" to ""
        assertEquals(before, tell(joiner.copy(isOwner = true), 1, "https://b.example"))
        assertEquals(before, tell(joiner, 1, "https://b.example", "http://192.168.1.4:80"))
        assertEquals(before, tell(joiner, 1, "https://b.example", "https://b.example/"))
    }
}

class UnknownServerTest {
    private val joiner = ConversationCryptoMeta(
        groupIdHex = "g", isOwner = false, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = "p",
        originOperatorUrl = "https://a.example", secondOperatorUrl = "https://b.example",
    )
    private fun tell(vararg servers: String) =
        joiner.withServersFrom(EventKind.ChatServers(servers.toList(), 1), testBuild = false) { it == "https://a.example" || it == "https://b.example" }

    @Test
    fun theOwnerCannotSendThisPhoneToAServerOfTheirChoice() {
        val gone = tell("https://spy.example")
        assertEquals("https://a.example" to "https://b.example", gone.originOperatorUrl to gone.secondOperatorUrl)
        assertEquals(listOf("https://spy.example"), gone.offeredServers)
        val half = tell("https://spy.example", "https://b.example")
        assertEquals("https://b.example" to "", half.originOperatorUrl to half.secondOperatorUrl)
        assertEquals(listOf("https://spy.example", "https://b.example"), half.offeredServers)
        assertEquals(1L, half.serversRevision)
        val known = tell("https://b.example", "https://a.example")
        assertEquals("https://b.example" to "https://a.example", known.originOperatorUrl to known.secondOperatorUrl)
        assertEquals(emptyList(), known.offeredServers)
    }
}

class NewerAppTest {
    private fun read(json: String) = HaydnEvent.decode(json.encodeToByteArray())
    private val head = """"event_id":"${"c".repeat(32)}","created_at_ms":5"""

    @Test
    fun aFieldThatCameLaterDoesNotHideTheMessage() {
        val event = read("""{"version":1,$head,"mood":"fine","kind":{"type":"text","body":"Hello","font":"serif"}}""")
        assertEquals(EventKind.Text("Hello"), event.kind)
    }

    @Test
    fun aKindThatCameLaterIsNamedOnlyWhenItMatters() {
        val quiet = read("""{"version":1,$head,"kind":{"type":"typing"}}""")
        assertEquals(EventKind.Unknown to false, quiet.kind to quiet.important)
        val poll = read("""{"version":1,$head,"important":true,"kind":{"type":"poll","question":"Pizza?"}}""")
        assertEquals(EventKind.Unknown to true, poll.kind to poll.important)
        val later = read("""{"version":2,$head,"kind":{"type":"text","body":{"new":"shape"}}}""".replace("""{"new":"shape"}""", "\"x\""))
        assertEquals(EventKind.Unknown to true, later.kind to later.important)
        assertFailsWith<IllegalArgumentException> { quiet.encode() }
        // Older apps would refuse a field they don't know, so it is only there when it is needed.
        assertEquals(false, "important" in HaydnEvent(eventIdHex = "d".repeat(32), createdAtMs = 1, kind = EventKind.Text("x")).encode().decodeToString())
    }

    @Test
    fun aUsernameOnAServerThatWasLeftWhileItWasDownIsNotForgotten() {
        val down = "https://down.example"
        val up = "https://up.example"
        val bundle = PersistedBetaBundle(
            publishedHandleBindings = listOf(PublishedHandleBinding("alice", down, 1L), PublishedHandleBinding("alice", up, 1L)),
            pendingHandleRemovals = listOf(PendingHandleRemoval("old.name", down, 1L)),
        )
        val left = bundle.usernamesLeftBehindOn(setOf(down), listOf(up), nowMs = 5L)
        assertEquals(listOf("alice" to 5L, "old.name" to 5L), left.map { it.handle to it.requestedAtMs })
        assertTrue(left.all { it.originOperatorUrl == down })
        val later = bundle.copy(usernamesLeftBehind = left)
        assertEquals(left, later.usernamesLeftBehindOn(emptySet(), listOf(up), nowMs = 9L))
        assertTrue(later.usernamesLeftBehindOn(emptySet(), listOf(up, down), nowMs = 9L).isEmpty(), "it is used again")
    }
}
