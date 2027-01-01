package chat.haydn.shared

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Phones without a server: what is posted is handed over by hand. */
@OptIn(ExperimentalEncodingApi::class)
class GroupSecretsTest {
    private val group = "ab".repeat(32)
    private val alice = "01".repeat(32)
    private val bob = "02".repeat(32)
    private val carol = "03".repeat(32)
    private var now = 1_000_000L

    private fun box(n: Int) = GroupBox("https://relay$n.example", n.toString().repeat(64).take(64), "f".repeat(64))
    private fun roster(vararg accounts: String) = GroupRoster("Trip", accounts.map { GroupRoster.Member(it, "Name") })
    private fun intro(public: ByteArray) = GroupIntro("statement", public.toHexLower())

    /** Posts everything that waits, and says what each box got. */
    private fun GroupSecrets.posted(): Pair<GroupSecrets, Map<String, List<ByteArray>>> {
        var secrets = this
        val got = mutableMapOf<String, MutableList<ByteArray>>()
        while (true) {
            val next = secrets.nextPosts().ifEmpty { return secrets to got }
            for ((box, post) in next) {
                val list = got.getOrPut(box.box.id) { mutableListOf() }
                list += Base64.decode(post.message)
                secrets = secrets.withPosted(box.box.id, post, list.size.toLong())
            }
        }
    }

    private fun GroupSecrets.joined(who: String) =
        GroupSecrets.joining(key.number, key.keyHex, slots.getValue(who), current.map { it.box }, current.associate { it.box.id to it.rosterAt - 1 }, alice, publicKey)

    private fun started(vararg others: String): GroupSecrets =
        GroupSecrets.new(now).changed(group, alice, roster(alice, *others), listOf(box(1), box(2)), now, ::intro)

    @Test
    fun a_new_group_tells_its_list_and_members_can_read_it() {
        val (owner, got) = started(bob).posted()
        assertEquals(setOf(box(1).id, box(2).id), got.keys)
        assertEquals(1, got.getValue(box(1).id).size, "there is nobody to tell about a key before it")
        assertTrue(owner.posts.isEmpty())
        val his = owner.joined(bob)
        val (_, letter) = assertNotNull(his.open(group, got.getValue(box(1).id).single()))
        assertEquals(roster(alice, bob).copy(number = 1), assertIs<GroupLetter.Roster>(letter.letter).roster)
        assertTrue(letter.isSignedWith(assertNotNull(his.signingKeyOf(alice))))
        assertEquals(0, his.current.first().read, "begins with the list")
    }

    @Test
    fun whoever_is_removed_gets_no_new_key_and_no_new_box() {
        val (owner, _) = started(bob, carol).posted()
        val (his, hers) = owner.joined(bob) to owner.joined(carol)
        val (after, got) = owner.changed(group, alice, roster(alice, bob), listOf(box(3), box(4)), now, ::intro).posted()
        val letter = assertIs<GroupLetter.NewKey>(assertNotNull(his.open(group, got.getValue(box(1).id).single())).second.letter)
        val next = assertNotNull(his.withNewKey(group, letter, now))
        assertEquals(listOf(box(3), box(4)), next.current.map { it.box })
        assertEquals(4, next.readable.size, "what others wrote before they knew still arrives")
        assertEquals(after.key.keyHex, next.key.keyHex)
        assertNull(hers.withNewKey(group, letter, now))
        val list = got.getValue(box(3).id).single()
        assertNotNull(next.open(group, list))
        assertNull(hers.open(group, list))
        assertFalse(carol in after.slots)
    }

    @Test
    fun somebody_new_cannot_read_what_was_before() {
        val (owner, _) = started(bob).posted()
        val (said, earlier) = owner.seal(group, alice, GroupLetter.Event(byteArrayOf(1)), now, ::intro).let { (message, next) -> next to message }
        val (after, got) = said.changed(group, alice, roster(alice, bob, carol), null, now, ::intro).posted()
        assertEquals(2, got.getValue(box(1).id).size, "the key, then the list, in the same box")
        val hers = after.joined(carol)
        assertNull(hers.open(group, earlier))
        assertNull(hers.open(group, got.getValue(box(1).id)[0]), "the key is for those who were there")
        assertNotNull(hers.open(group, got.getValue(box(1).id)[1]))
        val his = assertNotNull(owner.joined(bob).withNewKey(group, assertIs(owner.joined(bob).open(group, got.getValue(box(1).id)[0])!!.second.letter), now))
        assertEquals(after.key.number, his.joinedWith, "he shows her whose his key is")
        assertNotNull(his.open(group, earlier), "older keys stay for a while")
    }

    @Test
    fun a_phone_only_shows_its_key_when_somebody_may_not_know_it() {
        var secrets = started(bob).posted().first
        fun shows(): Boolean {
            val (message, next) = secrets.seal(group, alice, GroupLetter.Leave, now, ::intro)
            secrets = next
            return assertNotNull(next.open(group, message)).second.publicKey != null
        }
        assertFalse(shows(), "the list showed it")
        now += 8L * 24 * 3_600_000
        assertTrue(shows(), "a week later")
        assertFalse(shows())
        secrets = secrets.changed(group, alice, roster(alice, bob, carol), null, now, ::intro)
        assertEquals(secrets.key.number, secrets.shownWith, "with the list for the new member")
        assertFalse(shows())
    }

    @Test
    fun a_message_from_two_servers_is_known() {
        val secrets = started(bob)
        val (message, next) = secrets.seal(group, alice, GroupLetter.Leave, now, ::intro)
        val hash = next.hashOf(message)
        assertFalse(next.hasSeen(hash))
        assertTrue(next.withPost(message, now).hasSeen(hash), "also its own")
        var many = next.withSeen(hash)
        repeat(1_499) { many = many.withSeen(next.hashOf(byteArrayOf(it.toByte(), (it / 256).toByte()))) }
        assertTrue(many.hasSeen(hash))
        assertFalse(many.withSeen("AAAAAAAA").hasSeen(hash), "the oldest goes")
    }

    @Test
    fun messages_go_out_in_order_and_a_server_that_is_down_holds_up_nobody() {
        var secrets = started(bob).posted().first
        for (id in listOf("one", "two")) secrets = secrets.seal(group, alice, GroupLetter.Event(id.encodeToByteArray()), now, ::intro).let { (message, next) -> next.withPost(message, now, id) }
        val first = secrets.current[0]
        repeat(2) { secrets = secrets.withPosted(first.box.id, secrets.nextPosts().getValue(secrets.current[0]), 5L + it) }
        assertEquals(listOf("one", "two"), secrets.posts.map { it.eventIdHex }, "the other server still has to get them")
        assertTrue(secrets.posts.all { it.sent && it.left == listOf(secrets.current[1].box.id) })
        assertEquals(secrets, secrets.withoutPost(group, alice, "one"), "somebody has it already")
        now += 4L * 24 * 3_600_000
        assertTrue(secrets.withoutLeftovers(now).posts.isEmpty(), "the second copy isn't worth more")
    }

    @Test
    fun a_message_from_before_new_boxes_goes_to_those_in_use_now() {
        var secrets = started(bob, carol).posted().first
        secrets = secrets.seal(group, alice, GroupLetter.Event(byteArrayOf(1)), now, ::intro).let { (message, next) -> next.withPost(message, now, "one") }
        val (_, got) = secrets.changed(group, alice, roster(alice, bob), listOf(box(3)), now, ::intro).posted()
        assertEquals(mapOf(box(1).id to 1, box(2).id to 1, box(3).id to 2), got.mapValues { it.value.size })
    }

    @Test
    fun old_keys_and_boxes_go_after_two_weeks() {
        val secrets = started(bob, carol).posted().first.changed(group, alice, roster(alice, bob), listOf(box(3)), now, ::intro).posted().first
        assertEquals(3, secrets.withoutLeftovers(now + 14L * 24 * 3_600_000).boxes.size)
        val later = secrets.withoutLeftovers(now + 16L * 24 * 3_600_000)
        assertEquals(listOf(box(3)), later.boxes.map { it.box })
        assertEquals(1, later.keys.size)
    }

    @Test
    fun an_older_key_changes_nothing() {
        val (owner, _) = started(bob).posted()
        val his = owner.joined(bob)
        val (_, got) = owner.changed(group, alice, roster(alice, bob), null, now, ::intro).posted()
        val letter = assertIs<GroupLetter.NewKey>(his.open(group, got.getValue(box(1).id)[0])!!.second.letter)
        val next = assertNotNull(his.withNewKey(group, letter, now))
        assertEquals(next, next.withNewKey(group, letter, now + 5))
    }

    @Test
    fun nothing_is_sent_with_the_old_key_once_somebody_was_removed() {
        var secrets = started(bob, carol).posted().first.copy(plans = GroupPlans(newKey = true, newBoxes = true))
        secrets = secrets.withEvent(group, alice, byteArrayOf(7), now, "one", "", ::intro)
        assertTrue(secrets.nextPosts().isEmpty())
        val hers = secrets.joined(carol)
        val (after, got) = secrets.changed(group, alice, roster(alice, bob), listOf(box(3)), now, ::intro).posted()
        assertTrue(after.plans.isEmpty)
        val (list, event) = got.getValue(box(3).id)
        assertIs<GroupLetter.Roster>(after.open(group, list)!!.second.letter)
        assertEquals(7, assertIs<GroupLetter.Event>(after.open(group, event)!!.second.letter).bytes.single())
        assertNull(hers.open(group, event))
    }

    @Test
    fun only_new_members_are_invited() {
        val first = started(bob)
        assertEquals(setOf(bob), first.toInvite)
        val next = first.copy(toInvite = emptySet()).changed(group, alice, roster(alice, bob, carol), null, now, ::intro)
        assertEquals(setOf(carol), next.toInvite)
        assertTrue(next.changed(group, alice, roster(alice, bob), listOf(box(3)), now, ::intro).toInvite.isEmpty(), "removed before she was told")
    }

    @Test
    fun an_older_proof_brings_no_key_back() {
        val secrets = started(bob).withKeyOf(bob, byteArrayOf(1), until = 20, KeyPhone("phone", 3))
        assertFalse(secrets.isNewer(bob, 20, 3))
        assertTrue(secrets.isNewer(bob, 21, 3))
        assertTrue(secrets.isNewer(carol, 1, 1))
        assertFalse(secrets.isNewer(bob, 99, 2), "a phone that was removed only has an older record")
        assertTrue(secrets.isNewer(bob, 5, 4), "the new phone, although the old one proved further ahead")
    }

    @Test
    fun a_key_counts_as_long_as_its_phone_belongs_to_the_account() {
        val secrets = started(bob).withKeyOf(bob, byteArrayOf(1), until = 20, KeyPhone("phone", 3))
        assertFalse(secrets.isFromGonePhone(bob, setOf("PHONE", "browser"), 4))
        assertTrue(secrets.isFromGonePhone(bob, setOf("new"), 4))
        assertFalse(secrets.isFromGonePhone(bob, setOf("before"), 2), "an older record doesn't know the phone yet")
        assertFalse(secrets.isFromGonePhone(carol, emptySet(), 4))
        val without = secrets.withoutKeyOfGonePhone(bob, 4)
        assertNull(without.signingKeyOf(bob))
        assertFalse(without.isFromGonePhone(bob, setOf("new"), 5), "said once")
        assertFalse(without.isNewer(bob, 99, 3), "the old phone can't prove it again")
        assertTrue(without.isNewer(bob, 21, 4), "but the new one can")
    }

    @Test
    fun held_messages_stay_within_their_limits() {
        var secrets = started(bob)
        repeat(300) { secrets = secrets.withHeld(ByteArray(100) { _ -> it.toByte() } + byteArrayOf((it / 256).toByte()), now, now) }
        assertEquals(200, secrets.held.size)
        assertEquals(secrets, secrets.withHeld(Base64.decode(secrets.held.last().message), now, now))
        assertEquals(1, secrets.withHeld(ByteArray(300_000), now, now).withHeld(ByteArray(300_001), now, now).held.size)
    }

    @Test
    fun a_part_of_a_call_that_servers_soon_delete_does_not_count_as_having_shown_the_key() {
        val secrets = started(bob).posted().first.copy(shownWith = 0)
        fun GroupSecrets.shows() = posts.map { (assertNotNull(open(group, Base64.decode(it.message))).second.publicKey != null) to it.keepSeconds }
        val first = secrets.withCall(group, alice, GroupLetter.Leave, now, 120, "", showsKey = false, ::intro)
        assertEquals(listOf(true to 0, false to 120), first.shows(), "a message that stays shows it first")
        assertEquals(3, first.withCall(group, alice, GroupLetter.Leave, now, 120, "", showsKey = false, ::intro).posts.size, "only once")
        val again = secrets.copy(shownWith = 1, shownAtMs = now - 5).withCall(group, alice, GroupLetter.Leave, now, 120, "", showsKey = true, ::intro)
        assertEquals(listOf(true to 120), again.shows())
        assertEquals(now - 5, again.shownAtMs)
    }

    @Test
    fun a_deleted_message_that_would_have_shown_the_key_leaves_that_to_the_next_one() {
        val secrets = started(bob).posted().first.copy(shownWith = 0).withEvent(group, alice, byteArrayOf(1), now, "one", "", ::intro)
        assertEquals(1, secrets.shownWith)
        assertEquals(0, secrets.withoutPost(group, alice, "one").shownWith)
        assertEquals(1, secrets.withoutPost(group, alice, "other").shownWith)
    }

    @Test
    fun a_new_secret_for_each_member_works_beside_the_old_one_until_they_have_it() {
        val owner = started(bob, carol).posted().first
        val (his, hers) = owner.joined(bob) to owner.joined(carol)
        val fresh = owner.withFreshSlots(now)
        assertEquals(setOf(bob, carol), fresh.toInvite)
        assertEquals(fresh.slots, fresh.withFreshSlots(now).slots, "nobody has two on the way")
        val name = GroupBoxFormat.slotName(fresh.slots.getValue(bob).hexToBytes())
        assertNull(fresh.withSlotThere(bob, GroupBoxFormat.slotName(his.slot.hexToBytes())), "that is the old one")
        val told = assertNotNull(fresh.withSlotThere(bob, name))
        val (_, got) = told.changed(group, alice, roster(alice, bob, carol), null, now, ::intro).posted()
        val letter = assertIs<GroupLetter.NewKey>(his.open(group, got.getValue(box(1).id)[0])!!.second.letter)
        assertNull(his.withNewKey(group, letter, now), "a copy of his phone from before")
        assertNotNull(his.copy(slot = fresh.slots.getValue(bob)).withNewKey(group, letter, now))
        assertNotNull(hers.withNewKey(group, letter, now), "her phone was off")
        assertNotNull(hers.copy(slot = fresh.slots.getValue(carol)).withNewKey(group, letter, now))
    }

    @Test
    fun whoever_is_removed_has_no_old_secret_left() {
        val fresh = started(bob, carol).posted().first.withFreshSlots(now)
        val hers = fresh.joined(carol)
        val (_, got) = fresh.changed(group, alice, roster(alice, bob), listOf(box(3)), now, ::intro).posted()
        val letter = assertIs<GroupLetter.NewKey>(hers.open(group, got.getValue(box(1).id)[0])!!.second.letter)
        assertNull(hers.withNewKey(group, letter, now))
        assertNull(hers.copy(slot = fresh.oldSlots.getValue(carol)).withNewKey(group, letter, now))
        val back = fresh.withoutSlot(carol).changed(group, alice, roster(alice, bob, carol), listOf(box(3)), now, ::intro)
        assertFalse(carol in back.oldSlots)
    }

    @Test
    fun a_member_gets_the_keys_since_they_came_and_begins_boxes_there() {
        val first = started(bob).posted().first
        val second = first.changed(group, alice, roster(alice, bob, carol), null, now, ::intro).posted().first
        val third = second.changed(group, alice, roster(alice, bob, carol), listOf(box(3)), now, ::intro).posted().first
        val now3 = third.withRoster(group, alice, roster(alice, bob, carol), now, ::intro).posted().first
        assertEquals(listOf(2L, 1L), now3.olderKeysFor(bob).map { it.number })
        assertEquals(listOf(2L), now3.olderKeysFor(carol).map { it.number })
        assertEquals(0, now3.startFor(bob, now3.current.single()), "he missed the first list there")
        assertEquals(first.current[0].rosterAt - 1, first.startFor(carol, first.current[0]))
    }

    @Test
    fun an_old_proof_does_not_count_again_after_somebody_left_and_came_back() {
        val until = now / 1000 + 500
        val secrets = started(bob, carol).withKeyOf(carol, byteArrayOf(1), until, KeyPhone("phone", 1))
        val without = secrets.withKeysOnlyOf(setOf(alice, bob), now)
        assertNull(without.signingKeyOf(carol))
        assertFalse(without.isNewer(carol, until, 1))
        assertTrue(without.isNewer(carol, until + 1, 1))
        assertTrue(carol !in without.withKeysOnlyOf(setOf(alice, bob), (until + 1) * 1000).keysUntil, "over by itself")
        assertFalse(secrets.changed(group, alice, roster(alice, bob), listOf(box(3)), now, ::intro).isNewer(carol, until, 1))
    }

    @Test
    fun messages_are_missing_only_if_no_box_has_them() {
        val secrets = started(bob).posted().first
        val one = secrets.withPageRead(box(1).id, isLost = true)
        assertFalse(one.hasMissed, "the other server may still have them")
        assertTrue(one.withPageRead(box(1).id, isLost = false).boxes.first().skipped, "the next page changes nothing")
        assertFalse(one.withPageRead(box(2).id, isLost = false).boxes.any { it.skipped })
        assertTrue(one.withPageRead(box(2).id, isLost = true).hasMissed)
    }

    @Test
    fun replaced_boxes_are_closed_once_they_have_the_new_key() {
        val first = started(bob, carol).posted().first.copy(tried = listOf(box(3), box(4)))
        assertEquals(listOf(box(3), box(4)), first.toClose(), "from a try that stopped halfway")
        val next = first.changed(group, alice, roster(alice, bob), listOf(box(3)), now, ::intro)
        assertEquals(listOf(box(4)), next.toClose(), "the key isn't in the old ones yet")
        val sent = next.posted().first
        assertEquals(listOf(box(4), box(1), box(2)), sent.toClose())
        assertEquals(listOf(box(2)), sent.withClosed(box(1).id).withClosed(box(4).id).toClose())
    }

    @Test
    fun a_closed_box_that_is_full_holds_up_nothing() {
        var secrets = started(bob, carol).posted().first
        secrets = secrets.withEvent(group, alice, byteArrayOf(1), now, "one", "", ::intro)
        val post = assertNotNull(secrets.nextFor(box(1).id))
        assertEquals(secrets, secrets.withFullBox(box(1).id, post), "it is in use, so the message waits")
        val moved = secrets.withPosted(box(2).id, post, 9).changed(group, alice, roster(alice, bob), listOf(box(3)), now, ::intro)
        assertEquals("one", moved.nextFor(box(1).id)?.eventIdHex)
        assertTrue(moved.withFullBox(box(1).id, assertNotNull(moved.nextFor(box(1).id))).nextFor(box(1).id)?.eventIdHex != "one")
    }

    @Test
    fun phones_that_still_listen_at_the_box_before_hear_of_new_messages_for_two_days() {
        val secrets = started(bob, carol).posted().first.changed(group, alice, roster(alice, bob), listOf(box(3)), now, ::intro)
        assertEquals(listOf(listOf(box(3)), listOf(box(1), box(2))), secrets.boxesToWake(now + 1))
        assertEquals(listOf(listOf(box(3))), secrets.boxesToWake(now + 3L * 24 * 3_600_000))
    }

    @Test
    fun holdingTheSameMessageAgainUpdatesNeedsKeyOf() {
        val message = byteArrayOf(1, 2, 3)
        val first = started(bob).withHeld(message, atMs = 10, nowMs = 20, needsKeyOf = "")
        val second = first.withHeld(message, atMs = 10, nowMs = 30, needsKeyOf = bob)
        assertEquals(1, second.held.size)
        assertEquals(bob, second.held.single().needsKeyOf)
    }
}
