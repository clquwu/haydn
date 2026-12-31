package chat.haydn.shared

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class GroupMessagesTest {
    private val group = SmallGroupMeta(
        "g", "Trip", "me", listOf("me", "vera", "mallory", "ada"),
        mapOf("me" to "Me", "vera" to "Vera", "mallory" to "Mallory", "ada" to "Ada"), shared = testSecrets,
    )
    private val names = group.memberDisplayNames

    private inner class Phone {
        val messages = mutableListOf<BetaMessage>()
        val known get() = GroupMessages(group, "me", messages)

        /** The ID the message has here. */
        fun receive(id: String, sender: String): String? = known.newId(id, sender)?.also { here ->
            messages += BetaMessage(here, fromMe = false, senderName = names.getValue(sender), senderAccount = sender, text = "from $sender", createdAtMs = 1, timeLabel = "")
        }
        /** Whose message a reply or a reaction to [wire] belongs to. */
        fun meant(wire: Pair<String, String?>) = known.meant(wire.first, wire.second)?.let { id -> messages.single { it.eventIdHex == id }.text }
        fun send(target: String) = sentId(target) to known.senderOf(target)
    }

    @Test
    fun twoMembersCanUseTheSameId() {
        val one = Phone()
        assertEquals("x", one.receive("x", "mallory"))
        val vera = one.receive("x", "vera")!!
        assertEquals(listOf("from mallory", "from vera"), one.messages.map { it.text })
        assertNull(one.receive("x", "vera"), "read twice")
        assertNull(one.receive("x", "mallory"))

        // Another phone got them the other way round, and a third one only got Vera's.
        val two = Phone().apply { receive("x", "vera"); receive("x", "mallory") }
        val three = Phone().apply { receive("x", "vera") }
        for (phone in listOf(one, two, three)) assertEquals("from vera", phone.meant(one.send(vera)))
        assertEquals("from mallory", two.meant(one.send("x")))
        assertNull(three.meant(one.send("x")), "never on somebody else's message")
        // Whoever answers doesn't have it any more, and only names the ID.
        assertNull(one.meant("x" to null))
        assertEquals("from vera", three.meant("x" to null))
    }

    @Test
    fun aReusedIdStaysKnownWhenItsMessageIsNoLongerLoaded() {
        val before = PersistedBetaBundle(smallGroups = mapOf("g" to group))
        assertEquals(before, before.withReusedId("g", "x"))
        assertEquals(before, before.withReusedId("g", null))
        val after = before.withReusedId("g", "x:mallory").smallGroups.getValue("g")
        val known = GroupMessages(after, "me", emptyList())
        assertEquals("x:mallory", known.meant("x", "mallory"))
        assertEquals("x", known.meant("x", "vera"))
        assertNull(known.meant("x", null), "it could be either")
        val many = (1..300).fold(before) { bundle, n -> bundle.withReusedId("g", "$n:ada") }.smallGroups.getValue("g").reusedIds
        assertEquals("101:ada" to "300:ada", many.first() to many.last())
    }

    /** Ana became Bea, and then somebody else took the name Ana. */
    @Test
    fun aMessageStaysWithItsSenderWhenNamesChange() {
        val now = group.copy(memberDisplayNames = mapOf("me" to "Me", "vera" to "Bea", "mallory" to "Vera"))
        val message = BetaMessage("x", fromMe = false, senderName = "Vera", senderAccount = "vera", text = "Hi", createdAtMs = 1, timeLabel = "")
        val saved = Json.decodeFromString<BetaMessage>(Json.encodeToString(message))
        val known = GroupMessages(now, "me", listOf(saved))
        assertEquals("vera", known.senderOf("x"))
        assertEquals("x", known.meant("x", "vera"))
        assertNull(known.meant("x", "mallory"))
        assertNull(known.newId("x", "vera"), "the same message once more")
        assertEquals("x:mallory", known.newId("x", "mallory"))
    }

    @Test
    fun myOwnMessageKeepsItsId() {
        val phone = Phone()
        phone.messages += BetaMessage("x", fromMe = true, senderName = null, text = "mine", createdAtMs = 1, timeLabel = "")
        assertEquals("x:mallory", phone.receive("x", "mallory"))
        assertEquals("x" to "me", phone.send("x"))
        assertEquals("mine", phone.meant("x" to "me"))
    }

    @Test
    fun aReplyCanLeaveOutWhoseMessageItIs() {
        val target = "ab".repeat(16)
        fun event(kind: EventKind) = HaydnEvent(eventIdHex = "cd".repeat(16), createdAtMs = 1, kind = kind)
        val without = event(EventKind.Text("Hi", target))
        assertEquals(without, HaydnEvent.decode(without.encode()))
        val new = event(EventKind.Text("Hi", target, "ef".repeat(32)))
        assertEquals(new, HaydnEvent.decode(new.encode()))
        val reaction = event(EventKind.Reaction(target, "👍", "ef".repeat(32)))
        assertEquals(reaction, HaydnEvent.decode(reaction.encode()))
    }

    /** A group used to be sent through the private chats. Whoever sends that now is not understood, whatever is in it. */
    @Test
    fun whatGroupsOnceSentThroughPrivateChatsIsUnknown() {
        val id = "ab".repeat(32)
        val inner = HaydnEvent(eventIdHex = "ef".repeat(16), createdAtMs = 1, kind = EventKind.Text("Hi")).encode().toHexLower()
        fun event(kind: String) = """{"version":1,"event_id":"${"cd".repeat(16)}","created_at_ms":1,"kind":$kind}""".encodeToByteArray().let(HaydnEvent::padEventJson)
        val group = """"group_id":"$id","title":"Trip","owner_account":"$id","member_accounts":["$id"],"member_names":["Vera"]"""
        val old = listOf("create", "message", "introduce", "leave", "call", "call_join").map { """{"type":"group_sync",$group,"action":"$it","payload_json":"$inner"}""" } +
            """{"type":"muted_groups","groups":["$id"]}""" + """{"type":"group_sync"}"""
        for (kind in old) {
            val read = HaydnEvent.decode(event(kind))
            assertEquals(EventKind.Unknown, read.kind)
            assertFalse(read.important || read.isForConnecting || read.kind.isMissedWhenLost)
            assertNull(WakeUps.kindOf(read, 1, onCall = null), "wakes nobody")
        }
    }
}
