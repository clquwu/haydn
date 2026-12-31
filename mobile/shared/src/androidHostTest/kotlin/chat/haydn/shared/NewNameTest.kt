package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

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
            SmallGroupMeta(id, id, "me", members.keys.toList(), members, shared = testSecrets)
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

        fun notice(old: String, now: String) = BetaMessage(eventIdHex = "n", fromMe = false, senderName = null, text = "$old is now $now", createdAtMs = 1, timeLabel = "")
        val told = before.withNameInGroups("bob", "carol", ::notice)
        assertEquals(listOf("Me", "carol (2)", "Carol"), told.appState.conversations[0].memberNames, "nobody can take another member's name")
        assertEquals(listOf<String?>("Bob is now carol (2)"), told.appState.conversations[0].messages.map { it.text })
        assertEquals(emptyList(), told.appState.conversations[1].messages)
        assertEquals(emptyList(), before.withNameInGroups("bob", "Bob", ::notice).appState.conversations[0].messages)
        val same = before.copy(appState = before.appState.copy(meAccountIdHex = "me")).withNameInGroups("me", "BOB")
        assertEquals(listOf("BOB (2)", "Bob", "Carol"), same.appState.conversations[0].memberNames, "not even the user's own")
        assertEquals("BOB (2)", same.smallGroups.getValue("with").memberDisplayNames["me"])
        assertEquals("BOB", same.smallGroups.getValue("without").memberDisplayNames["me"])
    }

    @Test
    fun namesFromOthersAreCleanedAndShortenedButKept() {
        for (fine in listOf("Zoë Martin", "محمد", "می\u200Cخواهم", "王小明", "क्\u200Dष", "Ann 👩\u200D👩\u200D👧", "🏴󠁧󠁢󠁥󠁮󠁧󠁿 Tom")) assertEquals(fine, DisplayNamePolicy.clean(fine))
        assertEquals("Bob", DisplayNamePolicy.clean("Bob" + "\u0001".repeat(6_000)))
        assertEquals("Bob Smith", DisplayNamePolicy.clean("\u202EBob\u2028 Smith\u200B\n"))
        assertEquals("王".repeat(21), DisplayNamePolicy.clean("王".repeat(60)))
        assertEquals("👩\u200D👩\u200D👩\u200D👩\u200D👩\u200D👩\u200D👩\u200D👩\u200D👩", DisplayNamePolicy.clean("👩\u200D".repeat(20)))
        for (nothing in listOf("", " \n", "\u200B\u2060", "\u200D")) assertEquals(null, DisplayNamePolicy.clean(nothing))
    }

    /** The key is never dropped from the queue, so one that can't be sent would hold up what is behind it. */
    @Test
    fun aGroupWithLongNamesCanStillBeSent() {
        val ids = List(8) { "$it$it".repeat(32) }
        val long = "Bob" + "\u0001".repeat(6_000)
        val vault = SpaceVaultBindingPolicy.vaultId("s".repeat(64), "c".repeat(64))
        val group = SmallGroupMeta("ab".repeat(32), "王".repeat(22), ids[0], ids, ids.associateWith { long + "x".repeat(100) }, vault = vault,
            shared = testSecrets.copy(boxes = listOf(KnownBox(GroupBox("https://relay.example", "b".repeat(64), "f".repeat(64)))), slots = mapOf(ids[1] to "c".repeat(64))))
        val key = WaitingGroupEvent(group.groupIdHex, "i", "", GROUP_KEYS)
        val sent = HaydnEvent.decode(key.wrapped(group, ids[1])!!.encode()).kind as EventKind.GroupKeys
        assertEquals("王".repeat(21), sent.title)
        assertEquals(vault, sent.vault)
        // As large as a proof can be: the record with every device it may have, and a signature.
        val proof = "x".repeat(ChatIdentity.MAX_RECORD_BYTES + 8_000)
        val proven = key.wrapped(group, ids[1]) { proof }!!
        assertEquals(proof, (HaydnEvent.decode(proven.encode()).kind as EventKind.GroupKeys).vaultAdmin, "it fits")
        assertEquals(8, group.roster().members.size)
        assertTrue(group.roster().members.all { it.name.startsWith("Bobx") && it.name.encodeToByteArray().size <= 64 })
        assertEquals(null, WaitingGroupEvent(group.groupIdHex, "m", "0".repeat(40_000), GROUP_ASK).wrapped(group, ids[1]), "what can never be sent is let go")
        assertEquals(null, WaitingGroupEvent(group.groupIdHex, "m", "", "message").wrapped(group, ids[1]), "nothing else goes through a private chat")
    }

    /** Somebody could send a message with the ID that their new name comes with later. */
    @Test
    fun aNewNameIsNeverHiddenBehindAMessage() {
        val message = BetaMessage("n", fromMe = false, senderName = "Bob", text = "Hi", createdAtMs = 1, timeLabel = "")
        val chats = listOf("g", "h").map { BetaConversation(it, it, it, "", isGroup = true, memberNames = listOf("Me", "Bob"), messages = listOf(message)) }
        val before = PersistedBetaBundle(
            smallGroups = chats.associate { it.id to SmallGroupMeta(it.id, it.id, "me", listOf("me", "bob"), mapOf("me" to "Me", "bob" to "Bob"), shared = testSecrets) },
            appState = HaydnAppState(conversations = chats),
        )
        val messages = before.withNameInGroups("bob", "Robert") { old, now -> newNameNotice(old, now, 2, "") }.appState.conversations.flatMap { it.messages }
        assertEquals(2, messages.count { it.text == "Bob is now called Robert" })
        assertEquals(3, messages.map { it.eventIdHex }.toSet().size)
    }

    @Test
    fun namesInAGroupCanBeToldApart() {
        assertEquals(listOf("Bob", "bob. (2)", "B o b (3)", "Rob"), DisplayNamePolicy.distinct(listOf("Bob", "bob.", "B o b", "Rob")))
        assertEquals("Bob", DisplayNamePolicy.distinctFrom("Bob", listOf("Carol")))
        assertEquals("★ (2)", DisplayNamePolicy.distinctFrom("★", listOf("★")))
    }
}
