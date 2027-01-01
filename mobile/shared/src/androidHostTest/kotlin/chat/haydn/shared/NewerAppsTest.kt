package chat.haydn.shared

import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What this version makes of things that a later one may send, and of what a hub or server may send to hurt it. */
class NewerAppsTest {
    @Test
    fun only_android_12_to_14_need_a_screen_lock() {
        assertEquals((31..34).toList(), (28..40).filter(::keysNeedScreenLock))
    }

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private fun event(kind: EventKind) = HaydnEvent(eventIdHex = "aa".repeat(16), createdAtMs = 1_000L, kind = kind).encode()

    /** Replaces text of the same length, so that the padding stays right. */
    private fun ByteArray.with(old: String, new: String): ByteArray {
        require(old.length == new.length)
        val text = toString(Charsets.ISO_8859_1) // The length in front is no text.
        require(old in text)
        return text.replace(old, new).toByteArray(Charsets.ISO_8859_1)
    }

    @Test
    fun aNewValueInAKnownKindIsAnnouncedInsteadOfVanishing() {
        val known = event(EventKind.Text("hello"))
        assertEquals(EventKind.Text("hello"), HaydnEvent.decode(known).kind)
        // The text is no text any more.
        val read = HaydnEvent.decode(known.with("\"hello\"", "[1,2,3]"))
        assertEquals(EventKind.Unknown, read.kind)
        assertTrue(read.important)
        assertEquals("aa".repeat(16), read.eventIdHex)
    }

    @Test
    fun editsAndDeletionsFromALaterAppAreAnnounced() {
        // A later app says itself whether people would miss it. "edit" is as long as "text", because of the padding.
        val sent = HaydnEvent(eventIdHex = "aa".repeat(16), createdAtMs = 1_000L, kind = EventKind.Text("hello"), important = true)
        assertTrue(HaydnEvent.decode(sent.encode().with("\"text\"", "\"edit\"")).let { it.kind == EventKind.Unknown && it.important })
    }

    @Test
    fun aLinkIsFoundInTheMessageItCameWith() {
        val link = SpaceInviteLink.build("sp-1", "ab".repeat(16))
        assertEquals("sp-1", SpaceInviteLink.parse("Join us on Haydn. $link\nGet the app: https://haydn.chat")?.spaceId)
        assertNull(SpaceInviteLink.parse("$link&!paid=1"), "an app that doesn't know this part can't join")
        val web = link.replace("haydn://space/", "https://haydn.chat/space#")
        assertEquals(SpaceInviteLink.parse(link), SpaceInviteLink.parse("Join us: $web"), "a newer app may send web links")
        assertNull(SpaceInviteLink.parse(web.replace("https", "http")))
        assertNull(SpaceInviteLink.parse(web.replace("#", "/")), "the website's host would get the code")
    }

    @Test
    fun aUsernameIsSignedAgainByANewPhoneAndBeforeItEnds() {
        fun proof(device: String, days: Long) = """{"device":"$device","expires":${days * 86_400}}"""
        assertFalse(usernameProofEnds(proof("AB", 365), listOf("ab"), nowSecs = 0))
        assertFalse(usernameProofEnds(proof("cd", 365), listOf("ab", "cd"), nowSecs = 0), "signed by the other phone")
        assertTrue(usernameProofEnds(proof("cd", 365), listOf("ab"), nowSecs = 0), "signed by the phone from before the restore")
        assertTrue(usernameProofEnds(proof("ab", 59), listOf("ab"), nowSecs = 0))
        assertTrue(usernameProofEnds("", listOf("ab"), nowSecs = 0))
    }

    @Test
    fun aServersAnswerAboutTheUsernameCountsForThatServerOnly() = runBlocking {
        fun found(name: String, server: String, account: String = "me") = ExactHandleLookup(name, account, originOperatorUrl = server)
        fun has(name: String, server: String) = PublishedHandleBinding(name, server, 5)
        val renewed = mutableListOf<Pair<String, String>>()
        var problems = 0
        /** [old] are the usernames with an old proof, and [signed] those that a phone of this account signed. */
        suspend fun check(before: List<PublishedHandleBinding>, old: Set<String>, signed: Set<String>, vararg answers: Pair<String, ExactHandleLookup?>): List<PublishedHandleBinding> {
            renewed.clear()
            problems = 0
            return checkUsernames(
                answers.map { it.first }, before, nowMs = 9,
                ask = { server -> chosenUsername("me", before.map { it.handle }.toSet(), answers.toMap()[server]) { check(it.handle in signed) } },
                needsNewProof = { it.handle in old }, isChosenElsewhere = { false }, renew = { server, name -> renewed += server to name }, onProblem = { problems++ },
            ).published
        }
        val both = listOf(has("ada", "a"), has("ada.b", "b"))
        assertEquals(both, check(both, setOf("ada"), emptySet(), "a" to found("ada", "a"), "b" to found("ada.b", "b")))
        assertEquals(listOf("a" to "ada"), renewed, "the other server keeps its own name")
        assertEquals("ada.b", both.usernameToShow("ada.b"))

        // A made-up one is neither signed nor shown, whatever it says of its proof.
        for (old in listOf(setOf("evil"), emptySet())) {
            val left = check(both, old, emptySet(), "a" to found("evil", "a"), "b" to found("ada.b", "b"))
            assertEquals(both.toSet(), left.toSet())
            assertEquals(emptyList<Pair<String, String>>() to 1, renewed to problems)
        }
        assertEquals(emptyList(), check(emptyList(), setOf("ada"), setOf("ada"), "a" to found("ada", "a", account = "eve")))

        // After a restore, nothing is known here.
        assertEquals(listOf(PublishedHandleBinding("ada", "a", 9)), check(emptyList(), setOf("ada"), setOf("ada"), "a" to found("ada", "a"), "b" to null))
        assertEquals(listOf("a" to "ada"), renewed)
    }

    @Test
    fun theOwnHistoryHasNoGaps() {
        val one = OwnHistory().with("me", "1", 1)!!
        val three = one.with("me", "2", 2)!!.with("me", "3", 3)!!
        assertEquals(listOf("1", "2", "3"), three.statements)
        assertSame(three, three.with("me", "3", 3))
        assertNull(one.with("me", "3", 3), "the second one is missing")
        assertNull(three.with("me", "other", 2))
        assertEquals(listOf("x"), three.with("somebody else", "x", 1)?.statements)
    }

    @Test
    fun aBrokenMessageStillFails() {
        assertFails { HaydnEvent.decode(event(EventKind.Text("hello")).with("\"hello\"", "\"hello}}")) }
    }

    @Test
    fun oneNewChannelDoesNotHideAllSpaces() {
        val spaces = json.decodeFromString<List<SpaceChannelInfo>>(
            """[{"channel_id":"a","name":"general","kind":"text","privacy_tier":"public_signed"},
                {"channel_id":"b","name":"films","kind":"video","privacy_tier":"public_signed"},
                {"channel_id":"c","name":"new","kind":"text","privacy_tier":"moderators_only"}]""",
        )
        assertEquals(listOf(false, true, true), spaces.map { it.needsUpdate })
        assertEquals(listOf(true, false, false), spaces.map { it.hostedText })
        for (kind in SpaceChannelKind.entries) assertEquals(kind, json.decodeFromString(json.encodeToString(kind)))
        for (tier in SpaceChannelPrivacyTier.entries) assertEquals(tier, json.decodeFromString(json.encodeToString(tier)))
        assertEquals("\"members_only\"", json.encodeToString(SpaceChannelPrivacyTier.MEMBERS_ONLY))
        assertEquals("\"audio_stage\"", json.encodeToString(SpaceChannelKind.AUDIO_STAGE))
    }

    @Test
    fun anUpdatedAppReadsTheSameSettingsAgain() {
        val new = SpaceChannelInfo("b", "films", kind = SpaceChannelKind.UNKNOWN)
        fun settings(vararg channels: SpaceChannelInfo) = SpaceManifestInfo("s", "S", channels = channels.toList())
        val known = settings(new, new.copy(channelId = "c"))
        assertTrue(settings(new.copy(kind = SpaceChannelKind.TEXT), new.copy(channelId = "c")).isNewsFor(known))
        assertFalse(known.isNewsFor(known))
    }

    @Test
    fun aHubCannotFillThePhone() {
        fun messages(count: Int, chars: Int) = (1..count).map {
            SpaceMessageInfo(it.toLong(), "s", "c", "e$it", "aa", "Ada", body = "x".repeat(chars))
        }
        fun state(vararg channels: List<SpaceMessageInfo>) = HaydnAppState(
            spaces = listOf(BetaSpace(SpaceManifestInfo(spaceId = "s", name = "S", founderAccountHex = "aa"),
                messagesByChannel = channels.withIndex().associate { (i, list) -> "c$i" to list })),
        )
        fun HaydnAppState.size() = spaces.sumOf { s -> s.messagesByChannel.values.sumOf { list -> list.sumOf { it.body.length } } }
        val usual = state(messages(5_000, 100))
        assertSame(usual.spaces.single(), usual.withSpaceMessagesInRoom(HaydnAppState()).spaces.single())
        val huge = state(messages(200, 200_000)).withSpaceMessagesInRoom(HaydnAppState())
        assertTrue(huge.size() in 1_000_000..4_000_000)
        assertEquals("e200", huge.spaces.single().messagesByChannel.getValue("c0").last().eventId)
        val controls = state(messages(200, 20_000).map { it.copy(body = "\u0000".repeat(20_000)) }).withSpaceMessagesInRoom(HaydnAppState())
        assertTrue(json.encodeToString(controls).length < 4_500_000, "JSON writes six characters for each of these")
        val many = state(*Array(40) { messages(50, 100_000) }).withSpaceMessagesInRoom(HaydnAppState())
        assertTrue(many.size() <= 12_000_000)
        assertFalse(many.spaces.single().messagesByChannel.values.any { it.isEmpty() })
        val open = state(*Array(40) { messages(50, 100_000) }).copy(activeSpaceId = "s", activeSpaceChannelId = "c7").withSpaceMessagesInRoom(HaydnAppState())
        assertTrue(open.size() <= 12_000_000)
        assertTrue(open.spaces.single().messagesByChannel.getValue("c7").size > 30, "the open channel can still scroll")
    }

    @Test
    fun noRoomForOlderMessagesIsNotTheStartOfAChannel() {
        fun page(from: Int) = (from until from + 50).map {
            SpaceMessageInfo(it.toLong(), "s", "c", "e$it", "aa", "Ada", body = "x".repeat(10_000))
        }
        var app = HaydnAppState(activeSpaceId = "s", activeSpaceChannelId = "c",
            spaces = listOf(BetaSpace(SpaceManifestInfo("s", "S"), messagesByChannel = mapOf("c" to page(1_000)))))
        fun first() = app.spaces.single().messagesByChannel.getValue("c").first().seq.toInt()
        app = assertNotNull(app.withOlderMessages("s", "c", page(950)))
        assertEquals(950, first())
        repeat(10) { app = app.withOlderMessages("s", "c", page(first() - 50)) ?: app }
        assertTrue(first() > 450)
        assertNull(app.withOlderMessages("s", "c", page(first() - 50)))
    }

    @Test
    fun twoPeopleWithOneNameAreNeverMixedUp() {
        fun at(server: String, account: String) = ExactHandleLookup(handle = "alice", accountId = account, originOperatorUrl = server)
        val ada = at("https://a.example", "aa".repeat(32))
        assertSame(ada, oneAccount("alice", listOf(ada, at("https://b.example", "AA".repeat(32)))))
        val error = assertFails { oneAccount("alice", listOf(ada, at("https://b.example", "bb".repeat(32)))) }
        assertTrue("@alice@a.example or @alice@b.example" in error.message!!, error.message)
        val unsure = assertFailsWith<NotDoneException> { oneAccount("alice", listOf(ada), silent = listOf("https://b.example")) }
        assertTrue("@alice@a.example" in unsure.userMessage, unsure.userMessage)
    }

    @Test
    fun aNameIsNotTakenFromOneServerWhileAnotherIsDown() {
        val ada = """{"handle":"alice","account_id":"${"aa".repeat(32)}","display_name":""}"""
        fun serving(status: String, body: String = "") = localServer().onRequest { socket, _, _ -> socket.reply(status, body.toByteArray()) }
        fun look(vararg on: java.net.ServerSocket) = runBlocking { HttpRelayClient(on.map { it.url }, autoTwoHopOhttp = false).lookupExactHandle("alice") }
        serving("200 OK", ada).use { knows -> serving("404 Not Found").use { none -> serving("503 Down").use { down ->
            assertEquals("aa".repeat(32), look(knows, none)?.accountId)
            assertNull(look(none))
            assertFailsWith<NotDoneException> { look(knows, down) }
            assertFails { look(none, down) }
        } } }
    }

    @Test
    fun oneServerIsEnoughForANameIfTheOtherHasTheSameOperator() {
        val (ada, bob) = listOf("aa", "bb").map { it.repeat(32) }
        fun name(account: String) = """{"handle":"alice","account_id":"$account","display_name":""}"""
        fun serving(status: String, body: String = "") = localServer().onRequest { socket, _, _ -> socket.reply(status, body.toByteArray()) }
        serving("200 OK", name(ada)).use { knows -> serving("200 OK", name(bob)).use { knowsBob -> serving("404 Not Found").use { none ->
            serving("503 Down").use { down -> serving("503 Down").use { stranger ->
                val ours = setOf(knows, knowsBob, none, down).map { it.url }
                fun look(vararg on: java.net.ServerSocket, asked: Set<String> = emptySet()) = runBlocking {
                    HttpRelayClient(on.map { it.url }, autoTwoHopOhttp = false).lookupExactHandle("alice", asked) { one, other -> one in ours && other in ours }
                }
                assertEquals(ada, look(knows, down)?.accountId)
                assertEquals(ada, look(down, knows)?.accountId)
                assertEquals(ada, look(knows, down, asked = setOf(ada))?.accountId)
                assertFailsWith<NotDoneException>("somebody else's server is silent") { look(knows, stranger) }
                assertFailsWith<NotDoneException> { look(knows, down, stranger) }
                assertFailsWith<NotDoneException>("the two disagree") { look(knows, knowsBob, down) }
                assertFails("nobody knows whether the name exists") { look(none, down) }
                // The first server is back and names somebody else than the one who was asked.
                assertFailsWith<NotDoneException> { look(knowsBob, down, asked = setOf(ada)) }
                assertFailsWith<NotDoneException> { look(knows, knowsBob, asked = setOf(ada)) }
                assertEquals(bob, look(knowsBob, none, asked = setOf(ada))?.accountId, "both answered, so the name has a new owner")
            } }
        } } }
    }

    /** The hub keeps the name and the posts, so deleting the account has to reach it. */
    @Test
    fun theHubOfASpaceThatWasLeftIsRemembered() {
        val space = BetaSpace(SpaceManifestInfo(spaceId = "s", name = "S", founderAccountHex = "aa"), activeHubUrl = "https://hub.example")
        val inside = PersistedBetaBundle(appState = HaydnAppState(spaces = listOf(space)), spaceAccounts = mapOf("s" to SpaceAccount("secret"))).rememberingSpaceHubs()
        assertEquals(listOf("https://hub.example"), inside.copy(appState = HaydnAppState()).rememberingSpaceHubs().spaceAccounts.getValue("s").hubs)
        assertSame(inside, inside.rememberingSpaceHubs())
    }

    @Test
    fun eachSignedListIsTakenInAsSoonAsItArrives() = runBlocking {
        val taken = mutableListOf<String>()
        val gotOne = kotlinx.coroutines.CompletableDeferred<Unit>()
        val job = launch {
            fromEach(
                listOf("slow", "fast"),
                ask = { server -> if (server == "slow") kotlinx.coroutines.awaitCancellation() else "list".toByteArray() },
                arrived = { text -> taken += text; gotOne.complete(Unit) },
            )
        }
        gotOne.await()
        job.cancel()
        job.join()
        assertEquals(listOf("list"), taken)
    }

    @Test
    fun aSlowListTimesOutBeforeAnApkPiece() {
        localServer().onRequest { socket, _, _ ->
            socket.use {
                runCatching {
                    val out = it.getOutputStream()
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\nConnection: close\r\n\r\n".toByteArray())
                    out.flush()
                    repeat(4) { i ->
                        out.write(byteArrayOf(('a'.code + i).toByte()))
                        out.flush()
                        Thread.sleep(600)
                    }
                }
            }
        }.use { server ->
            val client = HttpRelayClient(listOf(server.url), autoTwoHopOhttp = false, longestListMs = 800L)
            assertFails { runBlocking { client.fetchReleasePiece(server.url, "latest.json", 0L) } }
            val apk = runBlocking { client.fetchReleasePiece(server.url, "haydn-7.apk", 0L) }
            assertEquals("abcd", apk?.decodeToString())
        }
    }
}
