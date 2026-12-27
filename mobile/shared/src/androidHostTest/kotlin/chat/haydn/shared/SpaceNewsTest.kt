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
        assertEquals(SpaceSignal.MENTIONED, watch.take(hub, answer("a" to SpaceNewsTimes(5, 5))))
        assertNull(watch.take(hub, answer("a" to SpaceNewsTimes(5, 5))))
        assertNull(watch.take(hub, answer("a" to SpaceNewsTimes(0, 0))))
        assertEquals(SpaceSignal.POSTED, watch.take(hub, answer("a" to SpaceNewsTimes(5, 6))))
        assertEquals(SpaceSignal.MENTIONED, watch.take(hub, answer("a" to SpaceNewsTimes(5, 7), "b" to SpaceNewsTimes(1, 1))), "a mention counts more")
        assertEquals(SpaceSignal.MENTIONED, watch.take("https://other.example", answer("a" to SpaceNewsTimes(5, 7))), "another hub has another clock")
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
