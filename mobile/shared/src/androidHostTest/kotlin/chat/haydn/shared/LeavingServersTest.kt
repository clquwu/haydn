package chat.haydn.shared

import java.io.IOException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json

class ServersOffTheListTest {
    private val now = 1_000_000_000_000L
    private fun at(name: String) = "https://$name.example"
    private fun list(version: Long, vararg names: String) =
        ServerList(version, 1, names.map { ListedServer(at(it), if (it in "ab") "Haydn" else "Operator $it", "", "0".repeat(64), known = it in "ab", job = if (it in "cf") "passes_on" else "keeps") })
    private fun bundle(vararg own: String) = PersistedBetaBundle(
        appState = HaydnAppState(storageInitState = StorageInitState.READY, isOnboarded = true, meName = "Ada", meHandle = "ada", relayUrls = own.map(::at)),
        publishedHandleBindings = own.map { PublishedHandleBinding("ada", at(it), 1) },
    )
    private fun PersistedBetaBundle.own() = appState.relayUrls.map { it.removePrefix("https://").removeSuffix(".example") }

    @Test
    fun theAccountLeavesItAndAnotherOneTakesItsPlace() {
        val before = bundle("a", "e").withServerList(list(1, "a", "b", "c", "e"), now)
        assertEquals(listOf("a", "e"), before.own())
        val left = before.withServerList(list(2, "a", "b", "c"), now)
        assertEquals(listOf("a", "b"), left.own(), "not the one that only passes requests on")
        assertEquals(REMOVED_BY_USER, left.serversDownSinceMs[at("e")], "chats leave it as well")
        assertFalse(left.publishedHandleBindings.any { it.originOperatorUrl == at("e") })
        assertEquals(listOf(at("b")), left.pendingHandlePublications.map { it.originOperatorUrl }, "the username goes along")
        assertEquals(emptyList(), before.withGivenUp(listOf("ada"), 1).withServerList(list(2, "a", "b", "c"), now).pendingHandlePublications, "not if only another phone wants it")
        assertEquals(left, left.withServerList(list(2, "a", "b", "c"), now + 5), "only once")
        assertEquals(left, Json.decodeFromString<PersistedBetaBundle>(Json.encodeToString(left)), "also after a restart")
    }

    /** Somebody entered one server, and the app adds another one from the list. It doesn't know the account yet. */
    @Test
    fun aServerThatTheAppChoseGetsTheAccountFirst() {
        val added = bundle("a").withServerList(list(1, "a", "b", "c"), now)
        assertEquals(listOf("a", "b"), added.own())
        assertEquals(setOf(at("b")), added.ownRecordMissingOn)
        assertTrue(added.hasUrgentOwnWork(now + 1_000), "it doesn't wait for hours")
        assertFalse(added.hasUrgentOwnWork(now + 3_600_000), "but doesn't ask all day either")
        assertEquals(added, Json.decodeFromString<PersistedBetaBundle>(Json.encodeToString(added)), "also after a restart")
        assertEquals(setOf(at("b")), added.withServerList(list(2, "a", "b", "c", "e"), now).ownRecordMissingOn - at("e"), "until it has it")
        // It left the list before it got the account, and another one takes its place.
        val instead = added.withServerList(list(3, "a", "c", "e"), now)
        assertEquals(instead.own().filter { it != "a" }.map(::at).toSet(), instead.ownRecordMissingOn)
        assertEquals(emptySet(), bundle("a", "b").withServerList(list(1, "a", "b", "c"), now).ownRecordMissingOn, "it went to both when the account was made")
        val setup = bundle("a").run { copy(appState = appState.copy(isOnboarded = false)) }.withServerList(list(1, "a", "b"), now)
        assertEquals(emptySet(), setup.ownRecordMissingOn, "there is no account yet, and it goes to all of them")
    }

    @Test
    fun aServerThatDoesNotTakeTheAccountIsAskedLessAndLess() = runTest {
        var now = 0L
        val sent = mutableListOf<Pair<Long, String>>()
        var refuses = setOf("b")
        val records = MissingRecords({ now }, Random(3))
        suspend fun bring(waits: Boolean = false) = records.bring(setOf("a", "b"), waits) { server ->
            sent += now to server
            if (server in refuses) throw IOException("later")
        }
        assertEquals(setOf("a"), bring())
        assertEquals(emptySet(), records.bring(setOf("b"), false) { error("too early") })
        repeat(24 * 60) { now += 60_000; bring() }
        assertTrue(sent.count { it.second == "b" } in 12..40, "${sent.count { it.second == "b" }}")
        // Somebody wants a username, and the server is back.
        refuses = emptySet()
        assertEquals(setOf("a", "b"), bring(waits = true))
    }

    @Test
    fun oneThatOnlyPassesRequestsOnKeepsNothingAnyMore() {
        val left = bundle("a", "c").withServerList(list(1, "a", "b", "c"), now)
        assertEquals(listOf("a", "b"), left.own())
        assertFalse(at("c") in left.serversDownSinceMs, "its chats have time")
        assertEquals(listOf(at("a")), left.publishedHandleBindings.map { it.originOperatorUrl })
        assertEquals(listOf(at("c")), left.usernamesLeftBehind.map { it.originOperatorUrl })
        assertTrue(at("c") in left.relaysOfAccount(), "it hears when the account is deleted")
        assertEquals(left, left.withServerList(list(1, "a", "b", "c"), now + 5))
        // Another operator that keeps chats comes onto the list.
        val more = left.withServerList(list(2, "a", "b", "c", "e"), now)
        assertEquals(listOf("a", "b", "e"), more.own())
        assertEquals(more.own(), more.withServerList(list(3, "a", "b", "c", "e", "f", "g"), now).own(), "one is enough")
    }

    @Test
    fun oneOfOursCanLeaveTheSameWay() {
        val left = bundle("a", "e").withServerList(list(1, "a", "b", "c", "e"), now).withServerList(list(2, "b", "c", "e"), now)
        assertEquals(listOf("e", "b"), left.own())
    }

    @Test
    fun allAtOnce() {
        val left = bundle("a", "e").withServerList(list(1, "a", "c", "e"), now).withServerList(list(2, "b", "c", "g"), now)
        assertEquals(listOf("b", "g"), left.own())
    }

    @Test
    fun whoeverEnteredAServerKeepsIt() {
        val mine = bundle("a", "mine").withServerList(list(1, "a", "c"), now)
        assertEquals(listOf("a", "mine"), mine.own())
        // It comes onto a list later, and is taken off again.
        val listed = mine.withServerList(list(2, "a", "c", "mine"), now)
        assertEquals(setOf(at("mine")), listed.enteredServers)
        assertEquals(listOf("a", "mine"), listed.withServerList(list(3, "a", "c"), now).own())
    }

    @Test
    fun whoeverChoseKeepsTheChoice() {
        val one = bundle("a").copy(serversDownSinceMs = mapOf(at("b") to REMOVED_BY_USER))
        assertEquals(listOf("a"), one.withServerList(list(1, "a", "b", "c", "e"), now).own())
        val club = bundle("a", "c").copy(enteredServers = setOf(at("c")), wereListed = listOf("a", "b", "c").map(::at).toSet())
        assertEquals(listOf("a", "c"), club.withServerList(list(1, "a", "b", "c"), now).own())
    }

    @Test
    fun aMissingListChangesNothing() {
        val before = bundle("a", "b").withServerList(list(1, "a", "b", "c"), now)
        assertEquals(before, before.withServerList(null, now))
        // An empty one, or one without a server that we know, isn't taken at all.
        for (servers in listOf("", """{"address":"https://c.example","operator":"C","identity":"${"0".repeat(64)}"}""")) {
            assertEquals(null, ServerList.parse("""{"version":9,"made_at_ms":1,"servers":[$servers]}"""))
        }
    }

    @Test
    fun putBackLater() {
        val left = bundle("a", "e").withServerList(list(1, "a", "b", "c", "e"), now).withServerList(list(2, "a", "b", "c"), now)
        assertEquals(listOf("a", "b"), left.own())
        val back = left.withServerList(list(3, "a", "b", "c", "e"), now)
        assertEquals(listOf("a", "b"), back.own(), "not by itself")
        val again = back.withOwnServers(listOf(at("a"), at("e")), gone = emptySet(), now)
        assertFalse(at("e") in again.serversDownSinceMs, "used like any other")
        assertEquals(listOf("a", "e"), again.withServerList(list(3, "a", "b", "c", "e"), now).own())
    }
}

class LeftServersTest {
    private val now = 1_000_000_000_000L
    private val hour = 3_600_000L
    private val chat = ConversationCryptoMeta(
        groupIdHex = "g", isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = "p",
        originOperatorUrl = "https://a.example", secondOperatorUrl = "https://b.example", mirrorKeyHex = "00", secondServerReady = true,
        me = testMe, peerSide = "side", peerDeviceIdHex = "phone",
    )

    @Test
    fun whatIsLeftThereIsReadBeforeItIsForgotten() {
        val moved = chat.movedTo("https://b.example", "https://c.example", "11", now)
        assertEquals(mapOf("https://a.example" to LeftServer(now)), moved.leftServers)
        assertEquals(listOf("https://a.example"), moved.mirrorsToStop)
        assertEquals("", moved.bridge)
        assertTrue("https://a.example" in PersistedBetaBundle(conversationMeta = mapOf("g" to moved.copy(mirrorsToStop = emptyList()))).chatServers())
        assertEquals(setOf("https://c.example"), moved.movedTo("https://b.example", "https://a.example", "22", now).leftServers.keys, "used again")
    }

    @Test
    fun theOldServerFirstPassesOnWhatItHas() {
        val left = LeftServer(now)
        assertEquals(LeftServer.Step.HAND_OVER, left.nextStep(now))
        val handed = left.copy(handedOverAtMs = now)
        assertEquals(LeftServer.Step.WAIT, handed.copy(read = true).nextStep(now + 60_000))
        assertEquals(LeftServer.Step.WAIT, handed.nextStep(now + 5 * hour), "this phone hasn't read it yet")
        assertEquals(LeftServer.Step.CLOSE, handed.copy(read = true).nextStep(now + hour))
    }

    @Test
    fun nobodyWaitsForeverForAServerThatRefuses() {
        val left = LeftServer(now)
        assertFalse(left.isOver(now + 70 * hour, forGood = true))
        assertTrue(left.isOver(now + 73 * hour, forGood = true))
        assertFalse(left.isOver(now + 73 * hour, forGood = false), "one that was only down may come back")
        assertTrue(left.isOver(now + 31 * 24 * hour, forGood = false))
    }

    @Test
    fun aBridgeStaysOpenForPhonesThatAreOff() {
        assertEquals("", chat.movedTo("https://b.example", "https://c.example", "11", now).bridge, "b knows both of them")
        val far = chat.copy(secondOperatorUrl = "").movedTo("https://c.example", "https://a.example", "11", now)
        assertEquals("https://a.example", far.bridge)
        val gone = far.movedTo("https://c.example", "https://d.example", "22", now + hour)
        val left = gone.leftServers.getValue("https://a.example")
        assertTrue(left.staysOpen)
        assertEquals(LeftServer.Step.WAIT, left.copy(read = true, handedOverAtMs = now).nextStep(now + 10 * hour))
        assertEquals(LeftServer.Step.CLOSE, left.copy(read = true, handedOverAtMs = now).nextStep(now + 80 * hour))
    }

    @Test
    fun theOtherPersonLooksThereToo() {
        val joiner = chat.copy(isOwner = false)
        val moved = joiner.withServersFrom(EventKind.ChatServers(listOf("https://b.example", "https://c.example"), 1), testBuild = false) { true }
        assertEquals(setOf("https://a.example"), moved.leftServers.keys)
    }

    @Test
    fun theOwnerCannotChooseAForbiddenPair() {
        val joiner = chat.copy(isOwner = false, secondOperatorUrl = "")
        val event = EventKind.ChatServers(listOf("https://c.example", "https://d.example"), 1)
        val moved = joiner.withServersFrom(event, testBuild = false, mayUse = { _, _ -> false }) { true }
        assertEquals(listOf("https://c.example", ""), listOf(moved.originOperatorUrl, moved.secondOperatorUrl), "the chat goes on with one")
        assertEquals(event.servers, moved.offeredServers, "and the person is asked")
    }
}

class GroupBoxServersTest {
    private fun at(name: String) = "https://$name.example"
    private val list = ServerList(1, 1, listOf("a" to "Haydn", "b" to "Haydn", "c" to "Club", "d" to "Club", "e" to "School").map { (name, operator) ->
        ListedServer(at(name), operator, "", "0".repeat(64), known = operator == "Haydn", job = if (operator == "School") "keeps" else "")
    })
    private val keepers = listOf(at("a"), at("b"), at("e"))
    private fun found(vararg used: String, able: List<String> = keepers, onTwo: Boolean = true, out: String = "", gone: String = "", down: String = "", rule: ServerChoice = ServerChoice(list)) =
        rule.boxServers(
            used.map(::at), able, able + used.map(::at), onTwo,
            ServerStates({ s -> (out + down).any { at("$it") == s } }, { s -> (out + gone).any { at("$it") == s } }, { s -> gone.any { at("$it") == s } }),
        )

    @Test
    fun theSameRuleAsForChats() {
        assertEquals(BoxServers.FINE, found("a", "e"))
        assertEquals(BoxServers.BETTER_ONES, found("a", "b"))
        assertEquals(BoxServers.BETTER_ONES, found("a", "c"), "it only passes requests on")
        assertEquals(BoxServers.BETTER_ONES, found("a"))
        assertEquals(BoxServers.FINE, found("a", onTwo = false))
        assertEquals(BoxServers.FINE, found("a", "b", able = listOf(at("a"), at("b"))), "the others are full")
        assertEquals(BoxServers.FINE, found("a", "e", down = "a"), "a short outage")
        assertEquals(BoxServers.REPLACE, found("a", "e", out = "a"))
        assertEquals(BoxServers.REPLACE, found("a", "e", gone = "e"))
        assertEquals(BoxServers.REPLACE, found("a", "e", gone = "ae"), "they still tell the others")
        assertEquals(BoxServers.ALL_GONE, found("a", "e", gone = "ae", down = "ae"))
        assertEquals(BoxServers.FINE, found("a", "e", out = "ae"), "both come back, probably")
        assertEquals(BoxServers.FINE, found("a", able = emptyList(), gone = "a"), "nowhere to go")
        // As it begins, with one other operator.
        val now = ServerChoice(ServerList(1, 1, list.servers.take(3)))
        assertEquals(BoxServers.FINE, found("a", "b", able = listOf(at("a"), at("b")), rule = now))
        assertEquals(BoxServers.FINE, found("a", "b", able = listOf(at("a"), at("b")), down = "c", rule = now))
    }

    /** Otherwise a server that comes and goes would take the chats along each time. */
    @Test
    fun aChatThatJustMovedWaitsADay() {
        val now = 1_000_000_000_000L
        val hour = 3_600_000L
        val chat = ConversationCryptoMeta(
            groupIdHex = "g", isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = "p", originOperatorUrl = at("a"),
            secondOperatorUrl = at("b"), mirrorKeyHex = "00", secondServerReady = true, me = testMe, peerSide = "side", peerDeviceIdHex = "phone",
        )
        fun hoursUntil(movedAt: Long) = (chat.copy(bridgedAtMs = movedAt).moveAt(now) - System.currentTimeMillis()) / hour
        repeat(20) {
            assertTrue(hoursUntil(now - 5 * hour) in 19..28)
            assertTrue(hoursUntil(now - 80 * hour) in 0..2)
        }
    }
}
