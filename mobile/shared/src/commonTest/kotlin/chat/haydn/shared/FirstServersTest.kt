package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals

class FirstServersTest {
    private fun server(name: String, operator: String, spaces: String = "") =
        ListedServer("https://$name.example", operator, identity = "0".repeat(64), spaces = spaces)

    private val list = ServerList(
        1, 1,
        listOf(
            server("a", "Haydn", "https://spaces.example"), server("b", "Haydn"), server("c", "Club"),
            server("d", "Club", "https://club-spaces.example"), server("e", "School"),
        ),
    )
    private val fresh = HaydnAppState(storageInitState = StorageInitState.FRESH)

    @Test
    fun aNewAccountStartsWithServersOfDifferentPeople() {
        val started = fresh.withServersFrom(list)
        assertEquals(listOf("https://a.example", "https://c.example", "https://e.example"), started.relayUrls)
        assertEquals(listOf("https://spaces.example", "https://club-spaces.example"), started.spaceHubUrls)
        assertEquals(listOf("https://a.example", "https://b.example"), ServerList(1, 1, list.servers.take(2)).starters())
        assertEquals(fresh, fresh.withServersFrom(null))
    }

    @Test
    fun nobodyIsToldThatHaydnRunsAllServersWhenItDoesNot() {
        val two = HaydnAppState(relayUrls = listOf("https://a.example", "https://c.example"))
        fun claims(list: ServerList?) = two.privacyTransparencyRows(list).any { "Haydn runs all of its own servers" in it.visibility }
        assertEquals(listOf(true, true, false), listOf(claims(null), claims(ServerList(1, 1, list.servers.take(2))), claims(list)))
    }

    @Test
    fun chosenServersStay() {
        val mine = fresh.copy(relayUrls = listOf("https://mine.example"), spaceHubUrls = listOf("https://hub.example"))
        assertEquals(mine, mine.withServersFrom(list))
        val existing = HaydnAppState(storageInitState = StorageInitState.READY)
        assertEquals(existing.relayUrls, existing.withServersFrom(list).relayUrls)
    }

    @Test
    fun olderServersCallTheirAccountsAnchor() {
        for (name in listOf("accounts", "quil_anchor")) {
            assertEquals(true, kotlinx.serialization.json.Json.decodeFromString<RelayServicesHealth>("""{"edge":true,"$name":true}""").quilAnchor, name)
        }
    }
}
