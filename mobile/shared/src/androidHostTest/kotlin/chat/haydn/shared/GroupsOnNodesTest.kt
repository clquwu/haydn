package chat.haydn.shared

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Groups while none of their servers answers. Letters are handed over by hand. */
@OptIn(ExperimentalEncodingApi::class)
class GroupsOnNodesTest {
    private val group = "ab".repeat(32)
    private val alice = "01".repeat(32)
    private val bob = "02".repeat(32)
    private val carol = "03".repeat(32)
    private val day = 86_400_000L
    private val now = 100 * day

    private fun box(n: Int) = GroupBox("https://relay$n.example", n.toString().repeat(64), "f".repeat(64))
    private fun roster(vararg accounts: String) = GroupRoster("Trip", accounts.map { GroupRoster.Member(it, "Name") })
    private fun intro(public: ByteArray) = GroupIntro("statement", public.toHexLower())
    private val allSilent: (String) -> Boolean = { true }

    private class Boxes(val got: MutableMap<String, MutableList<ByteArray>> = mutableMapOf())

    private fun GroupSecrets.posted(to: Boxes = Boxes()): GroupSecrets {
        var secrets = this
        while (true) for ((box, post) in secrets.nextPosts().ifEmpty { return secrets }) {
            val list = to.got.getOrPut(box.box.id) { mutableListOf() }
            list += Base64.decode(post.message)
            secrets = secrets.withPosted(box.box.id, post, list.size.toLong())
        }
    }

    private fun started() = GroupSecrets.new(now).changed(group, alice, roster(alice, bob, carol), listOf(box(1), box(2)), now, ::intro).posted()
    private fun GroupSecrets.joined(who: String) =
        GroupSecrets.joining(key.number, key.keyHex, slots.getValue(who), current.map { it.box }, emptyMap(), alice, publicKey)
    private fun GroupSecrets.says(what: Int, me: String = alice) = withEvent(group, me, byteArrayOf(what.toByte()), now, "m$what", WakeKind.MESSAGE.name, ::intro)

    /** By inbox, what waits for nodes. Then it is there. */
    private fun GroupSecrets.onNodes(inboxes: MutableMap<String, MutableList<ByteArray>>): GroupSecrets {
        val waiting = postsForNodes(allSilent)
        for ((key, post) in waiting) inboxes.getOrPut(GroupBoxFormat.nodeSecret(key.keyHex.hexToBytes())) { mutableListOf() } += Base64.decode(post.message)
        return withNodes(waiting.mapTo(HashSet()) { it.second.message }, BoxPost.ON_NODES)
    }
    /** Reads what this phone knows how to find, also after a new key. */
    private fun GroupSecrets.reading(inboxes: Map<String, List<ByteArray>>): Pair<GroupSecrets?, List<Int>> {
        var secrets = this
        val events = mutableListOf<Int>()
        val read = HashSet<String>()
        while (true) {
            val inbox = secrets.keysOnNodes(now).map { GroupBoxFormat.nodeSecret(it.keyHex.hexToBytes()) }.firstOrNull { it !in read } ?: return secrets to events
            read += inbox
            for (message in inboxes[inbox].orEmpty()) when (val letter = assertNotNull(secrets.open(group, message)).second.letter) {
                is GroupLetter.Event -> events += letter.bytes.single().toInt()
                is GroupLetter.NewKey -> secrets = secrets.withNewKey(group, letter, now) ?: return null to events
                else -> Unit
            }
        }
    }

    @Test
    fun a_letter_keeps_its_time_and_rubbish_is_none() {
        val letter = byteArrayOf(1, 2, 3)
        for (alerts in listOf(true, false)) {
            val back = assertNotNull(NodeLetter.decode(NodeLetter(letter, now, alerts).encode()))
            assertContentEquals(letter, back.letter)
            assertEquals(now to alerts, back.atMs to back.alerts)
        }
        assertNull(NodeLetter.decode(ByteArray(0)))
        assertNull(NodeLetter.decode(ByteArray(10) { 1 }))
        assertNull(NodeLetter.decode(byteArrayOf(2) + ByteArray(20)), "from a later version")
    }

    @Test
    fun everybody_has_the_same_inbox_and_the_next_key_another_one() {
        val owner = started()
        fun GroupSecrets.inbox() = GroupBoxFormat.nodeSecret(key.keyHex.hexToBytes())
        assertEquals(owner.inbox(), owner.joined(bob).inbox())
        assertNotEquals(owner.key.keyHex, owner.inbox())
        assertNotEquals(nodeBox(owner.inbox(), true), nodeBox(owner.inbox(), false))
        assertNotEquals(owner.inbox(), owner.changed(group, alice, roster(alice, bob), null, now, ::intro).inbox())
    }

    @Test
    fun nodes_are_only_used_while_none_of_the_servers_answers() {
        val secrets = started()
        assertTrue(secrets.isCutOff(now, allSilent))
        assertFalse(secrets.isCutOff(now) { it == box(1).server })
        assertFalse(secrets.mapBox(box(1).id) { it.copy(gone = true) }.mapBox(box(2).id) { it.copy(gone = true) }.isCutOff(now, allSilent))
        val moved = secrets.changed(group, alice, roster(alice, bob), listOf(box(3)), now, ::intro)
        val oldOnes: (String) -> Boolean = { it != box(3).server }
        assertTrue(moved.isCutOff(now, oldOnes), "the others may not know the new box yet")
        assertFalse(moved.isCutOff(now + 2 * day, oldOnes))
        val key = moved.postsForNodes(oldOnes).single()
        assertEquals(secrets.key.number, key.first.number, "only the new key goes there, where everybody finds it")
    }

    @Test
    fun what_is_on_a_server_already_or_belongs_to_a_call_does_not_go_to_nodes() {
        var secrets = started().says(1).says(2)
        secrets = secrets.withPosted(box(1).id, secrets.posts.first(), 5)
        secrets = secrets.withCall(group, alice, GroupLetter.Event(byteArrayOf(9)), now, 0, WakeKind.CALL.name, showsKey = false, ::intro)
            .withCall(group, alice, GroupLetter.Event(byteArrayOf(9)), now, 120, "", showsKey = false, ::intro)
        assertEquals(listOf("m2"), secrets.postsForNodes(allSilent).map { it.second.eventIdHex })
        assertTrue(secrets.postsForNodes { it == box(1).server }.isEmpty())
        val there = secrets.withNodes(setOf(secrets.posts[1].message), BoxPost.ON_NODES)
        assertTrue(there.postsForNodes(allSilent).isEmpty())
        assertEquals(secrets.posts.size, there.posts.size, "the boxes still get it")
        val handed = secrets.withNodes(setOf(secrets.posts[1].message), BoxPost.HANDED_TO_NODES)
        assertEquals(1, handed.postsForNodes(allSilent).size, "nobody knows whether it arrived")
    }

    @Test
    fun somebody_removed_without_any_server_reads_nothing_after_that() {
        val nodes = mutableMapOf<String, MutableList<ByteArray>>()
        val boxes = Boxes()
        var owner = started()
        val (his, hers) = owner.joined(bob) to owner.joined(carol)
        owner = owner.says(1).onNodes(nodes)
        owner = owner.copy(plans = GroupPlans(roster = true, newKey = true, newBoxes = true)).says(2)
        assertTrue(owner.postsForNodes(allSilent).isEmpty(), "waits for the key")
        owner = owner.changed(group, alice, roster(alice, bob), null, now, ::intro, boxesLater = true)
        assertEquals(GroupPlans(boxesLater = true), owner.plans)
        assertFalse(owner.plans.holdsUp)
        owner = owner.onNodes(nodes).says(3).onNodes(nodes)
        val (hisNow, heRead) = his.reading(nodes)
        assertEquals(listOf(1, 2, 3), heRead)
        assertEquals(owner.key, assertNotNull(hisNow).key.copy(madeAtMs = owner.key.madeAtMs))
        val (hersNow, sheRead) = hers.reading(nodes)
        assertNull(hersNow)
        assertEquals(listOf(1), sheRead)
        assertTrue(nodes.values.flatten().drop(2).all { hers.open(group, it) == null })

        // A server answers. Whoever was away finds everything in the boxes, one after the other.
        owner = owner.changed(group, alice, roster(alice, bob), listOf(box(3)), now, ::intro).posted(boxes)
        assertTrue(owner.plans.isEmpty)
        var away = his
        val events = mutableListOf<Int>()
        for (n in listOf(1, 3)) for (message in boxes.got.getValue(box(n).id)) when (val letter = assertNotNull(away.open(group, message), "box $n").second.letter) {
            is GroupLetter.Event -> events += letter.bytes.single().toInt()
            is GroupLetter.NewKey -> away = assertNotNull(away.withNewKey(group, letter, now))
            else -> Unit
        }
        assertEquals(listOf(1, 2, 3), events.sorted())
        assertEquals(listOf(box(3)), away.current.map { it.box })
        assertEquals(owner.key.number, away.key.number)
        assertTrue(boxes.got.getValue(box(3).id).all { hers.open(group, it) == null || assertNotNull(hers.open(group, it)).second.letter is GroupLetter.Event })
    }

    /** On nodes, or on servers of the owner that nobody else in the group uses for chats. */
    @Test
    fun only_the_key_goes_through_private_chats() {
        val dave = "04".repeat(32)
        val names = mapOf(alice to "Alice", bob to "Bob", carol to "Carol", dave to "Dave")
        for (onNodes in listOf(true, false)) {
            val nodes = mutableMapOf<String, MutableList<ByteArray>>()
            val boxes = Boxes()
            fun GroupSecrets.sent() = if (onNodes) onNodes(nodes) else posted(boxes)
            fun GroupSecrets.writes(me: String, text: String): GroupSecrets {
                val event = HaydnEvent(eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(), createdAtMs = now, kind = EventKind.Text(text))
                return withEvent(group, me, event.encode(), now, event.eventIdHex, WakeKind.MESSAGE.name, ::intro).sent()
            }
            /** Every text that this phone finds with what it knows, and what it knows after that. */
            fun GroupSecrets.texts(): Pair<GroupSecrets, List<String>> {
                var phone = this
                val texts = LinkedHashMap<String, String>()
                val read = HashSet<String>()
                while (true) {
                    val places = if (onNodes) phone.keysOnNodes(now).associate { key -> GroupBoxFormat.nodeSecret(key.keyHex.hexToBytes()).let { it to nodes[it].orEmpty().toList() } }
                    else phone.boxes.associate { it.box.id to boxes.got[it.box.id].orEmpty().drop(it.read.toInt()) }
                    val (place, letters) = places.entries.firstOrNull { it.key !in read } ?: return phone to texts.values.toList()
                    read += place
                    for (message in letters) when (val letter = phone.open(group, message)?.second?.letter) {
                        is GroupLetter.Event -> HaydnEvent.decode(letter.bytes).let { texts[it.eventIdHex] = (it.kind as EventKind.Text).body }
                        is GroupLetter.NewKey -> phone = phone.withNewKey(group, letter, now) ?: phone
                        else -> Unit
                    }
                }
            }
            /** What the owner's phone puts into the private chat with [who], and the group on that phone. */
            fun GroupSecrets.invited(who: String, vararg members: String): GroupSecrets {
                val meta = SmallGroupMeta(group, "Trip", alice, members.toList(), names, shared = this)
                val waiting = PersistedBetaBundle(smallGroups = mapOf(group to meta)).withKeysFor(group, listOf(who)).waitingGroupEvents.getValue(who).single()
                val keys = HaydnEvent.decode(assertNotNull(waiting.wrapped(meta, who)).encode()).kind as EventKind.GroupKeys
                return GroupSecrets.joining(keys.number, keys.key, keys.slot, keys.boxes.map { GroupBox(it.server, it.id, it.token) }, keys.boxes.associate { it.id to it.from }, alice, keys.ownerKey, now)
            }

            var owner = GroupSecrets.new(now).changed(group, alice, roster(alice, bob, carol), listOf(box(1), box(2)), now, ::intro).posted(boxes)
            var his = owner.invited(bob, alice, bob, carol)
            val hers = owner.invited(carol, alice, bob, carol)
            owner = owner.writes(alice, "Hi")
            his = his.writes(bob, "Hi Alice")
            for (phone in listOf(owner, his, hers)) assertEquals(setOf("Hi", "Hi Alice"), phone.texts().second.toSet(), "on nodes: $onNodes")

            // Carol is removed.
            owner = owner.changed(group, alice, roster(alice, bob), if (onNodes) null else listOf(box(3)), now, ::intro, boxesLater = onNodes).sent().writes(alice, "Only us")
            his = his.texts().first
            assertEquals(owner.key.keyHex, his.key.keyHex)
            his = his.writes(bob, "Yes")
            for (phone in listOf(owner, his)) assertEquals(setOf("Hi", "Hi Alice", "Only us", "Yes"), phone.texts().second.toSet())
            assertEquals(setOf("Hi", "Hi Alice"), hers.texts().second.toSet())

            // Dave comes.
            owner = owner.changed(group, alice, roster(alice, bob, dave), null, now, ::intro).sent()
            var new = owner.invited(dave, alice, bob, dave)
            owner = owner.writes(alice, "Welcome")
            new = new.writes(dave, "Hello")
            assertEquals(setOf("Welcome", "Hello"), new.texts().second.toSet(), "nothing from before")
            for (phone in listOf(owner, his)) assertEquals(setOf("Hi", "Hi Alice", "Only us", "Yes", "Welcome", "Hello"), phone.texts().second.toSet())
            assertEquals(setOf("Hi", "Hi Alice"), hers.texts().second.toSet())
        }
    }

    @Test
    fun whoever_missed_the_last_key_gets_it_from_nodes() {
        val nodes = mutableMapOf<String, MutableList<ByteArray>>()
        val before = started()
        val his = before.joined(bob)
        assertEquals(before, before.withKeyAgain(group, alice, now).copy(posts = before.posts, seen = before.seen), "nobody can have an older one")
        val owner = before.changed(group, alice, roster(alice, bob), null, now, ::intro).posted()
        val again = owner.withKeyAgain(group, alice, now)
        assertTrue(again.nextPosts().isEmpty(), "the boxes have it")
        val after = again.says(4).onNodes(nodes)
        assertEquals(listOf("m4"), after.posts.map { it.eventIdHex })
        val (hisNow, read) = his.reading(nodes)
        assertEquals(owner.key.number, assertNotNull(hisNow).key.number)
        assertEquals(listOf(4), read)
        assertNull(before.joined(carol).reading(nodes).first)
        assertEquals(owner, owner.withKeyAgain(group, alice, now + 8 * day), "nodes would have forgotten what was written with it")
    }

    @Test
    fun letters_from_nodes_say_nothing_about_those_before_them() {
        var counts = MessageCounts(came = 3)
        counts = counts.withNumberAhead(4).withNumberAhead(6).withNumberAhead(8)
        assertEquals(4, counts.came)
        assertEquals(listOf(6L, 8L), counts.ahead)
        assertTrue(counts.missing.isEmpty())
        // The writer's phone brings all of them to a box later, and this one skips those that it has.
        val five = counts.withNumber(5, now, now)
        assertTrue(five.missing.isEmpty())
        val nine = five.withNumber(9, now, now)
        assertEquals(listOf(7L), nine.missing.map { it.number }, "only this one is really missing")
        assertTrue(nine.ahead.isEmpty())
        assertTrue(nine.withNumberAhead(7).missing.isEmpty())
        assertEquals(MessageCounts(came = null), MessageCounts(came = null).withNumberAhead(5), "a box says where to begin")
        val all = counts.withNumberAhead(5)
        assertEquals(6L to listOf(8L), all.came to all.ahead)
    }

    @Test
    fun nothing_counts_as_lost_for_a_day_after_the_servers_were_down() {
        val missing = MessageCounts(came = 1).withNumber(3, now - 5 * day, now - 5 * day)
        fun bundle(onNodesAtMs: Long) = PersistedBetaBundle(
            smallGroups = mapOf(group to SmallGroupMeta(group, "Trip", alice, listOf(alice, bob), mapOf(alice to "Alice", bob to "Bob"), shared = started().copy(counts = mapOf(bob to missing), onNodesAtMs = onNodesAtMs))),
            appState = HaydnAppState(meAccountIdHex = alice, conversations = listOf(BetaConversation(group, group, "Trip", "", isGroup = true))),
        )
        fun PersistedBetaBundle.lines() = withLostInGroup(group, now) { "line" }.appState.conversations.single().messages.size
        assertEquals(1, bundle(0).lines())
        assertEquals(0, bundle(now - day / 2).lines())
        assertEquals(1, bundle(now - 2 * day).lines())
    }

    @Test
    fun a_message_on_nodes_is_sent_and_can_no_longer_be_taken_back_quietly() {
        val secrets = started().says(1)
        val mine = BetaMessage("m1", fromMe = true, senderName = null, text = "Hi", createdAtMs = now, timeLabel = "", delivery = BetaDeliveryStatus.QUEUED_OFFLINE)
        fun bundle(nodes: Int) = PersistedBetaBundle(
            smallGroups = mapOf(group to SmallGroupMeta(group, "Trip", alice, listOf(alice, bob), mapOf(alice to "Alice", bob to "Bob"), shared = secrets.withNodes(setOf(secrets.posts.single().message), nodes))),
            appState = HaydnAppState(meAccountIdHex = alice, conversations = listOf(BetaConversation(group, group, "Trip", "", isGroup = true, messages = listOf(mine)))),
        ).withPostsSettled(group)
        fun PersistedBetaBundle.delivery() = appState.conversations.single().messages.single().delivery
        assertEquals(BetaDeliveryStatus.QUEUED_OFFLINE, bundle(BoxPost.HANDED_TO_NODES).delivery())
        assertEquals(BetaDeliveryStatus.SENT_TO_RELAY, bundle(BoxPost.ON_NODES).delivery())
        fun PersistedBetaBundle.deleted() = withGroupChange(group, MessageChange("m1", mine = true, atMs = now + 1)).smallGroups.getValue(group).shared.posts
        assertTrue(bundle(0).deleted().none { it.eventIdHex == "m1" })
        for (nodes in listOf(BoxPost.HANDED_TO_NODES, BoxPost.ON_NODES)) assertEquals(listOf("m1"), bundle(nodes).deleted().map { it.eventIdHex }, "somebody may have it")
    }

    @Test
    fun the_longest_message_fits_into_a_box_and_onto_nodes() {
        val text = "x".repeat(HaydnEvent.MAX_TEXT_BODY_BYTES)
        val event = HaydnEvent(eventIdHex = "ab".repeat(16), createdAtMs = now, kind = EventKind.Text(text, replyToHex = "cd".repeat(16))).encode()
        val sent = started().withEvent(group, alice, event, now, "m", WakeKind.MESSAGE.name, ::intro)
        val letter = Base64.decode(sent.postsForNodes(allSilent).last().second.message)
        assertTrue(letter.size <= GroupBoxFormat.MAX_BYTES)
        assertTrue(NodeBudget().take(NodeLetter(letter, now, alerts = true).encode().size, now))
        assertContentEquals(event, (assertNotNull(sent.open(group, letter)).second.letter as GroupLetter.Event).bytes)
    }

    @Test
    fun groups_leave_room_for_news_about_devices() {
        val budget = NodeBudget()
        repeat(NodeBudget.MOST_AN_HOUR - 3) { assertTrue(budget.take(3_000, now)) }
        assertFalse(budget.take(200_000, now), "in pieces it takes four")
        repeat(3) { assertTrue(budget.take(3_000, now + it)) }
        assertFalse(budget.take(10, now + 1_000))
        assertTrue(budget.take(10, now + 3_600_000))
    }
}
