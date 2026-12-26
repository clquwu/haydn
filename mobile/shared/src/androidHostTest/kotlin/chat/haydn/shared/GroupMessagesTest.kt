package chat.haydn.shared

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GroupMessagesTest {
    private val group = SmallGroupMeta(
        "g", "Trip", "me", listOf("me", "vera", "mallory", "ada"),
        mapOf("me" to "Me", "vera" to "Vera", "mallory" to "Mallory", "ada" to "Ada"),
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
        // An older app only names the ID.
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
        // An older version only kept the name, and Mallory has that now.
        val older = GroupMessages(now, "me", listOf(message.copy(senderAccount = null)))
        assertEquals("x:mallory", older.newId("x", "mallory"), "both messages stay")
        assertNull(older.senderOf("x"))
        assertNull(older.meant("x", "mallory"))
        assertEquals("x", older.meant("x", null))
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
    fun aGroupMessageReadTwiceIsOnlySavedOnce() {
        fun message(n: Int) = BetaMessage("m$n", fromMe = false, senderName = "Vera", senderAccount = "vera", text = "Text $n", createdAtMs = n.toLong(), timeLabel = "")
        val pages = mutableMapOf<String, List<BetaMessage>>()
        // It is old, so it moves to the older messages right away. The app closes before the chat it came through is saved.
        fun PersistedBetaBundle.receive(): PersistedBetaBundle {
            val cursor = 7L
            if (conversationMeta.getValue("vera").hasSavedForGroup(cursor)) return this
            val id = GroupMessages(group, "me", appState.conversations.single().messages).newId("m1", "vera") ?: return this
            val saved = withIncomingMessage("g", message(1).copy(eventIdHex = id), open = false).withGroupReadTo("vera", cursor)
                .withOlderMessagesInPages { _, messages -> "page ${pages.size}".also { pages[it] = messages } }
            return Json.decodeFromString(Json.encodeToString(saved))
        }
        val before = PersistedBetaBundle(
            conversationMeta = mapOf("vera" to ConversationCryptoMeta("vera", isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = "vera", messageCursor = 5)),
            appState = HaydnAppState(conversations = listOf(BetaConversation("g", "g", "Trip", "", isGroup = true, messages = (2..750).map(::message)))),
        )
        val once = before.receive()
        assertEquals(500, once.appState.conversations.single().messages.size, "it is in a page now")
        val twice = once.receive()
        assertEquals((1..750).map { "m$it" }, (pages.values.flatten() + twice.appState.conversations.single().messages).map { it.eventIdHex })
        assertEquals(1, twice.appState.conversations.single().unreadCount)
        val meta = once.conversationMeta.getValue("vera")
        assertEquals(listOf(true, false, false), listOf(6L, 8L, null).map { meta.hasSavedForGroup(it) })
    }

    @Test
    fun repliesOfOlderAppsStayReadable() {
        val target = "ab".repeat(16)
        fun event(kind: EventKind) = HaydnEvent(eventIdHex = "cd".repeat(16), createdAtMs = 1, kind = kind)
        val old = """{"version":1,"event_id":"${"cd".repeat(16)}","created_at_ms":1,"kind":{"type":"text","body":"Hi","reply_to":"$target"}}"""
        assertEquals(event(EventKind.Text("Hi", target)), HaydnEvent.decode(old.encodeToByteArray()))
        val new = event(EventKind.Text("Hi", target, "ef".repeat(32)))
        assertEquals(new, HaydnEvent.decode(new.encode()))
        val reaction = event(EventKind.Reaction(target, "👍", "ef".repeat(32)))
        assertEquals(reaction, HaydnEvent.decode(reaction.encode()))
    }

    @Test
    fun aGroupHasEverybodyOnceAndItsOwner() {
        assertTrue(canBeGroupOf(listOf("me", "ann"), owner = "ann", me = "me"))
        assertTrue(canBeGroupOf(List(6) { "m$it" } + listOf("ann", "me"), owner = "ann", me = "me"))
        for (bad in listOf(listOf("me", "me"), listOf("me", "bob"), listOf("ann", "bob"), listOf("me", "ann", "ann"), listOf("ann"), List(7) { "m$it" } + listOf("ann", "me"))) {
            assertFalse(canBeGroupOf(bad, owner = "ann", me = "me"), "$bad")
        }
    }
}
