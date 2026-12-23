package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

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
    fun theCameraStopsAfterTheOtherPhoneSawBlackAndStartsAgain() {
        val log = mutableListOf<String>()
        val waiting = mutableListOf<() -> Unit>()
        val camera = CameraSwitch(start = { log += "start" }, stop = { log += "stop" }, later = { _, action -> waiting += action })
        fun wait() = waiting.toList().also { waiting.clear() }.forEach { it() }
        camera.set(true)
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
}
