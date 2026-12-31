package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class SpaceNewsTest {
    private val hub = "https://hub.example"
    private fun space(id: String, alerts: SpaceAlerts = SpaceAlerts.MENTIONS, on: String = hub) =
        BetaSpace(SpaceManifestInfo(id, id, activeHubs = listOf(on)), activeHubUrl = on, alerts = alerts)
    private fun answer(vararg spaces: Pair<String, SpaceNewsTimes>) = SpaceNewsAnswer(now = 9, waits = true, spaces = mapOf(*spaces))

    @Test
    fun theSameNewsAlertsOnce() {
        val watch = SpaceNewsWatch()
        assertEquals(setOf(SpaceSignal.MENTIONED), watch.take(hub, answer("a" to SpaceNewsTimes(5, 5))))
        assertEquals(emptySet(), watch.take(hub, answer("a" to SpaceNewsTimes(5, 5))))
        assertEquals(emptySet(), watch.take(hub, answer("a" to SpaceNewsTimes(0, 0))))
        assertEquals(setOf(SpaceSignal.POSTED), watch.take(hub, answer("a" to SpaceNewsTimes(5, 6))))
        assertEquals(setOf(SpaceSignal.MENTIONED), watch.take(hub, answer("a" to SpaceNewsTimes(5, 7), "b" to SpaceNewsTimes(1, 1))), "a mention counts more")
        assertEquals(setOf(SpaceSignal.MENTIONED), watch.take("https://other.example", answer("a" to SpaceNewsTimes(5, 7))), "another hub has another clock")
        assertEquals(setOf(SpaceSignal.FULL, SpaceSignal.POSTED), watch.take(hub, answer("a" to SpaceNewsTimes(5, 8, 3))), "only admins get this")
        assertEquals(emptySet(), watch.take(hub, answer("a" to SpaceNewsTimes(5, 8, 3))))
        assertEquals(setOf(SpaceSignal.MENTIONED, SpaceSignal.FULL), watch.take(hub, answer("a" to SpaceNewsTimes(6, 8, 4))), "neither hides the other")
        assertEquals(setOf(SpaceSignal.FULL, SpaceSignal.POSTED), watch.take(hub, answer("a" to SpaceNewsTimes(0, 0, 5), "b" to SpaceNewsTimes(1, 2))))
    }

    @Test
    fun onlySpacesThatMayAlertAreAskedAbout() {
        val app = HaydnAppState(isOnboarded = true, spaces = listOf(
            space("b", SpaceAlerts.ALL), space("a"), space("quiet", SpaceAlerts.NONE), space("c", on = "https://other.example"),
        ))
        assertEquals(mapOf(hub to listOf(WatchedSpace("a"), WatchedSpace("b", all = true)), "https://other.example" to listOf(WatchedSpace("c"))), app.watchedSpaces())
        assertTrue(app.copy(isOnboarded = false).watchedSpaces().isEmpty())
    }

    @Test
    fun manySpacesTakeTurns() {
        fun SpaceNewsTurns.ask(seconds: Int) = next().associate { it.id to "name of ${it.id}" }.let { question(it, seconds) }
        val few = SpaceNewsTurns(List(200) { WatchedSpace("$it") }, since = 5)
        repeat(2) { assertEquals(100 to 200, few.ask(100).let { it.waitSeconds to it.spaces.size }) }
        assertEquals(7L, few.answered(7))
        assertEquals(7L, few.ask(100).since)

        val all = List(450) { WatchedSpace("$it") }
        val many = SpaceNewsTurns(all, since = null)
        val first = List(3) { turn ->
            many.ask(90).also {
                assertTrue(it.spaces.size <= 200, "a hub refuses more")
                assertEquals(30, it.waitSeconds, "as many questions as before")
                assertNull(it.since)
                assertEquals(if (turn == 2) 10L else null, many.answered(10L + turn), "some Spaces weren't asked about yet")
            }
        }
        assertEquals(all.map { AskedAbout("name of ${it.id}", it.id) }, first.flatMap { it.spaces })
        // Each goes on from its own last answer, so nothing in between is missed.
        assertEquals(10L, many.ask(90).since)
        assertEquals(11L, many.answered(20))
        assertEquals(11L, many.ask(90).since)
        // No answer: the others still have their turn, and this one asks from the same time again.
        assertEquals(12L, many.ask(90).since)
        many.ask(90)
        assertEquals(11L, many.ask(90).since)
    }

    /** One question about all Spaces of a hub, but each with the name of its own account. Without one it isn't asked about. */
    @Test
    fun eachSpaceIsAskedAboutWithItsOwnName() {
        val turns = SpaceNewsTurns(listOf(WatchedSpace("a"), WatchedSpace("b", all = true), WatchedSpace("c")), since = 5)
        turns.next()
        val question = turns.question(mapOf("a" to "one", "b" to "two"), 60)
        assertEquals("""{"since":5,"wait_seconds":60,"spaces":[{"name":"one","id":"a"},{"name":"two","id":"b","all":true}]}""", Json.encodeToString(question))
        assertEquals(listOf("a"), Json.decodeFromString<SpaceNewsAnswer>("""{"now":7,"waits":true,"spaces":{},"renew":["a"]}""").renew)
    }

    @Test
    fun aQuietSpaceKeepsItsVaultQuietToo() {
        val vault = "11".repeat(32)
        val before = PersistedBetaBundle(appState = HaydnAppState(
            isOnboarded = true, spaces = listOf(space("a").copy(vaultConversationIdByChannel = mapOf("v" to vault))),
            conversations = listOf(BetaConversation(vault, vault, "Vault", "", isGroup = true)),
        ))
        fun PersistedBetaBundle.muted() = appState.conversations.single().muted
        assertFalse(before.withSpaceAlerts("a", SpaceAlerts.ALL).muted())
        val quiet = before.withSpaceAlerts("a", SpaceAlerts.NONE)
        assertTrue(quiet.muted())
        assertFalse(quiet.withSpaceAlerts("a", SpaceAlerts.MENTIONS).muted())
    }

    @Test
    fun aPostWithoutMentionsLooksLikeBefore() {
        assertFalse("mentions" in postRequest("hi", "1", null).decodeToString())
        assertTrue("""[{"account":"aa","name":"Bob"}]""" in postRequest("hi @Bob", "1", null, listOf(SpaceMention("aa", "Bob"))).decodeToString())
        val many = List(20) { SpaceMention("a".repeat(64), "n".repeat(32)) }
        assertTrue("x".repeat(8_000).fitsIntoPost(many))
        assertFalse("\"".repeat(8_000).fitsIntoPost(many))
    }

    @Test
    fun anOlderHubsDigestHasNoMentions() {
        val json = Json { ignoreUnknownKeys = true }
        val old = json.decodeFromString<SpaceDigestInfo>("""{"space_id":"a","channel_id":"c","latest_seq":3,"unread_count":2}""")
        assertEquals(0, old.unreadMentions)
        assertEquals(1, json.decodeFromString<SpaceDigestInfo>("""{"space_id":"a","channel_id":"c","latest_seq":3,"unread_count":2,"unread_mentions":1}""").unreadMentions)
    }
}
