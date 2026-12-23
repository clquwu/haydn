package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class NewNameTest {
    private fun event(name: String) = HaydnEvent(eventIdHex = "a".repeat(32), createdAtMs = 1, kind = EventKind.Profile(name))

    @Test
    fun aNameTravelsLikeAMessage() {
        val sent = event("Zoë Martin")
        assertEquals(sent, HaydnEvent.decode(sent.encode()))
        // Hidden marks could make one name look like another.
        for (bad in listOf("", " Bob", "Bob\n", "Bob\u202E", "x".repeat(65))) {
            assertFailsWith<IllegalArgumentException>(bad) { event(bad).encode() }
        }
        assertEquals("Bob", DisplayNamePolicy.requireValid(" Bo\u202Eb\n"))
    }

    @Test
    fun groupsShowTheNewName() {
        fun chat(id: String, names: List<String>) =
            BetaConversation(id = id, coppiceGroupIdHex = id, title = id, peerAccountIdHex = "", isGroup = true, memberNames = names)
        fun group(id: String, members: Map<String, String>) =
            SmallGroupMeta(id, id, "me", members.keys.toList(), members)
        val before = PersistedBetaBundle(
            smallGroups = mapOf(
                "with" to group("with", mapOf("me" to "Me", "bob" to "Bob", "carol" to "Carol")),
                "without" to group("without", mapOf("me" to "Me", "carol" to "Carol")),
            ),
            appState = HaydnAppState(conversations = listOf(chat("with", listOf("Me", "Bob", "Carol")), chat("without", listOf("Me", "Carol")))),
        )
        val after = before.withNameInGroups("bob", "Robert")
        assertEquals(listOf("Me", "Robert", "Carol"), after.appState.conversations[0].memberNames)
        assertEquals("Robert", after.smallGroups.getValue("with").memberDisplayNames["bob"])
        assertEquals(before.appState.conversations[1], after.appState.conversations[1])
        assertEquals(before.smallGroups["without"], after.smallGroups["without"])
    }
}
