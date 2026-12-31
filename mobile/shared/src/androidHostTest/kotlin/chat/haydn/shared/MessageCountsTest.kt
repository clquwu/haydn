package chat.haydn.shared

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Two phones, and a server between them that loses what it wants. */
@OptIn(ExperimentalEncodingApi::class)
class MessageCountsTest {
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour
    private var now = 1_800_000_000_000L
    private var ids = 0
    private val fast = Patience.SERVERS

    private fun event(kind: EventKind = EventKind.Text("Hi")) =
        HaydnEvent(eventIdHex = (++ids).toString(16).padStart(32, 'a'), createdAtMs = now, kind = kind)

    private inner class Phone(var counts: MessageCounts = MessageCounts()) {
        fun sends(kind: EventKind = EventKind.Text("Hi")): HaydnEvent {
            val (event, next) = counts.counted(event(kind), now)
            counts = next
            return HaydnEvent.decode(event.encode())
        }

        fun gets(event: HaydnEvent, awayUntilMs: Long = 0) { counts = counts.heard(event, now, awayUntilMs) }
        val missing get() = counts.missing.map { it.number }
    }

    @Test
    fun nothing_is_missing_when_everything_comes_in_whatever_order() {
        val ada = Phone(); val bob = Phone()
        val sent = List(4) { ada.sends() }
        listOf(1, 0, 3, 2).forEach { bob.gets(sent[it]) }
        assertEquals(emptyList(), bob.missing)
        assertEquals(4, bob.counts.have)
        assertFalse(bob.counts.hasWork(now, fast))
        ada.gets(bob.sends())
        assertEquals(4, ada.counts.theyHave)
        bob.gets(sent[2])
        assertEquals(4, bob.counts.have, "the same one again changes nothing")
    }

    @Test
    fun a_lost_message_is_asked_for_after_both_servers_were_read_and_comes_again() {
        val ada = Phone(); val bob = Phone()
        bob.gets(ada.sends())
        val lost = ada.sends()
        bob.gets(ada.sends())
        assertEquals(listOf(2L), bob.missing)
        assertEquals(1, bob.counts.have, "the sender hears that something is missing")
        assertFalse(bob.counts.wantsLook(now), "it may only be late")
        now += 11_000
        assertTrue(bob.counts.wantsLook(now))
        bob.counts = bob.counts.looked(now)
        assertFalse(bob.counts.wantsLook(now), "once is enough")
        assertEquals(emptyList(), bob.counts.toAsk(now, fast))
        now += minute
        assertEquals(listOf(2L), bob.counts.toAsk(now, fast))
        bob.counts = bob.counts.withAsked(listOf(2), now)
        ada.gets(bob.sends(EventKind.SendAgain(listOf(2))))
        assertEquals(listOf(2L), ada.counts.wanted)
        bob.gets(lost)
        assertEquals(emptyList(), bob.missing)
        assertEquals(3, bob.counts.have)
    }

    @Test
    fun the_first_message_of_a_chat_is_missed_too() {
        val ada = Phone(); val bob = Phone()
        ada.sends()
        bob.gets(ada.sends())
        assertEquals(listOf(1L), bob.missing)
    }

    @Test
    fun without_the_second_server_it_waits_longer_before_asking() {
        val bob = MessageCounts().withNumber(1, now, now).withNumber(3, now, now)
        now += 2 * minute
        assertEquals(emptyList(), bob.toAsk(now, fast))
        now += 9 * minute
        assertEquals(listOf(2L), bob.toAsk(now, fast))
        assertEquals(emptyList(), bob.toAsk(now, Patience.QUILIBRIUM), "over Quilibrium messages take longer")
    }

    @Test
    fun it_is_given_up_with_one_line_which_goes_away_if_it_comes_after_all() {
        var bob = MessageCounts().withNumber(1, now, now).withNumber(4, now, now)
        now += 11 * minute
        assertEquals(emptyList(), bob.toGiveUp(now + 30 * day, fast), "nobody was asked yet")
        bob = bob.withAsked(listOf(2, 3), now)
        assertEquals(emptyList(), bob.toGiveUp(now + 2 * hour, fast), "the other phone may be off")
        assertEquals(listOf(2L, 3L), bob.toGiveUp(now + 25 * hour, fast))
        val heard = bob.withNumber(5, now, now + 5 * minute)
        assertEquals(emptyList(), heard.toGiveUp(now + 30 * minute, fast))
        assertEquals(listOf(2L, 3L), heard.toGiveUp(now + 2 * hour, fast), "it was there and sent nothing")
        assertEquals(emptyList(), heard.toGiveUp(now + 2 * hour, Patience.QUILIBRIUM))

        val given = heard.givenUp(listOf(2, 3), "line")
        assertEquals(5, given.have)
        assertEquals(listOf(LostLine("line", listOf(2, 3))), given.lines)
        val one = given.withNumber(3, now, now)
        assertEquals(listOf(2L), one.lines.single().numbers)
        assertEquals(emptyList(), one.withNumber(2, now, now).lines)
    }

    @Test
    fun it_asks_three_times_at_most_and_sends_the_same_three_times_at_most() {
        var bob = MessageCounts().withNumber(1, now, now).withNumber(3, now, now)
        var asked = 0
        repeat(100) {
            now += hour
            val ask = bob.toAsk(now, fast)
            if (ask.isNotEmpty()) { asked++; bob = bob.withAsked(ask, now) }
        }
        assertEquals(3, asked)
        var ada = MessageCounts()
        repeat(3) { assertTrue(ada.mayGoAgain(2)); ada = ada.withSentAgain(listOf(2)) }
        assertFalse(ada.mayGoAgain(2))
    }

    @Test
    fun the_last_message_is_noticed_without_read_receipts() {
        val ada = Phone(); val bob = Phone()
        bob.gets(ada.sends()); ada.gets(bob.sends())
        ada.sends()
        now += 30 * minute
        assertFalse(ada.counts.isUnsure(now, fast))
        now += 31 * minute
        assertTrue(ada.counts.isUnsure(now, fast))
        assertFalse(ada.counts.isUnsure(now, Patience.QUILIBRIUM), "nothing extra goes there")
        val question = ada.sends(EventKind.HowFar(asks = true))
        ada.counts = ada.counts.copy(saidAgain = ada.counts.sent)
        assertFalse(ada.counts.isUnsure(now + day, fast), "once is enough")
        bob.gets(question)
        assertEquals(listOf(2L), bob.missing)
        now += 11 * minute
        assertEquals(listOf(2L), bob.counts.toAsk(now, fast))
    }

    @Test
    fun anything_that_is_sent_anyway_shows_a_lost_message() {
        for (kind in listOf(EventKind.ReadReceipt("b".repeat(32)), EventKind.Typing, EventKind.HowFar())) {
            val ada = Phone(); val bob = Phone()
            bob.gets(ada.sends())
            ada.sends()
            bob.gets(ada.sends(kind))
            assertEquals(listOf(2L), bob.missing, "$kind")
        }
    }

    @Test
    fun who_only_reads_says_so_after_a_while_and_two_phones_dont_go_on_confirming() {
        val ada = Phone(); val bob = Phone()
        bob.gets(ada.sends())
        assertFalse(bob.counts.owesWord(now, fast))
        now += 11 * minute
        assertTrue(bob.counts.owesWord(now, fast))
        assertFalse(bob.counts.owesWord(now, Patience.QUILIBRIUM), "nothing extra goes there")
        val word = bob.sends(EventKind.HowFar())
        assertFalse(bob.counts.owesWord(now + day, fast))
        ada.gets(word)
        assertEquals(1, ada.counts.theyHave)
        assertFalse(ada.counts.hasWork(now + day, fast))
        assertNull(word.number)
        assertNull(WakeUps.kindOf(word, now, onCall = null), "it wakes nobody")
        bob.gets(ada.sends(EventKind.HowFar(asks = true)))
        assertTrue(bob.counts.owesWord(now + 11 * minute, fast), "who asks gets an answer, also if nothing is missing")
    }

    @Test
    fun a_message_that_was_taken_back_is_no_loss() {
        val ada = Phone(); val bob = Phone()
        bob.gets(ada.sends())
        val gone = ada.sends()
        ada.counts = ada.counts.withTakenBack(listOf(gone.number!!))
        assertTrue(ada.counts.hasWork(now, fast), "the other phone has to hear it")
        bob.gets(ada.sends())
        assertEquals(listOf(2L), bob.missing)
        bob.gets(ada.sends(EventKind.NotComing(ada.counts.takenBack)))
        assertEquals(emptyList(), bob.missing)
        assertEquals(3, bob.counts.have)
        val late = MessageCounts().withNumber(1, now, now).withNumber(3, now, now).givenUp(listOf(2), "line")
        assertEquals(emptyList(), late.heard(ada.sends(EventKind.NotComing(listOf(2))), now).lines)
    }

    @Test
    fun a_later_version_can_say_more() {
        val later = """{"version":1,"event_id":"${"c".repeat(32)}","created_at_ms":1,"kind":{"type":"from_later"},"number":2,"have":3,"more":[1]}"""
        val event = HaydnEvent.decode(HaydnEvent.padEventJson(later.encodeToByteArray()))
        assertEquals(EventKind.Unknown, event.kind)
        assertEquals(listOf(1L), Phone().also { it.gets(event) }.missing, "its number counts all the same")
    }

    @Test
    fun what_servers_deleted_while_the_phone_was_away_is_no_loss() {
        var state = PersistedBetaBundle().withOnline(now)
        assertEquals(now, state.onlineAtMs)
        assertEquals(state, state.withOnline(now + hour), "it isn't written all the time")
        assertEquals(0, state.awayUntil(now + 5 * day))
        val ada = Phone(); val bob = Phone()
        bob.gets(ada.sends())
        repeat(3) { ada.sends() }
        val old = ada.sends()
        now += 20 * day
        val back = now
        assertEquals(back, state.awayUntil(back))
        bob.gets(old, state.awayUntil(now))
        assertEquals(emptyList(), bob.missing)
        state = state.withOnline(back)
        now += hour
        ada.sends()
        bob.gets(ada.sends(), state.awayUntil(now))
        assertEquals(listOf(6L), bob.missing, "what was sent after it came back counts again")
    }

    @Test
    fun somebody_who_counts_wrong_does_no_harm() {
        assertEquals(emptyList(), MessageCounts().withNumber(1, now, now).withNumber(1L shl 40, now, now).missing)
        val many = MessageCounts().withNumber(1, now, now).withNumber(900, now, now)
        assertEquals(200, many.missing.size)
        assertTrue(many.toAsk(now + day, fast).size <= MOST_ASKED)
        val ada = Phone(MessageCounts(sent = 3))
        ada.gets(event(EventKind.Typing).copy(have = 99))
        assertEquals(3, ada.counts.theyHave)
        for (wrong in listOf(event().copy(number = 0), event().copy(have = -1), event(EventKind.SendAgain(emptyList())), event(EventKind.SendAgain(List(51) { 1L })))) {
            assertTrue(runCatching { wrong.encode() }.isFailure)
        }
    }

    @Test
    fun what_only_connects_two_phones_has_no_number() {
        val none = listOf(EventKind.Typing, EventKind.CallEnd("a".repeat(32), "hangup"), EventKind.ReadReceipt("b".repeat(32)), EventKind.GroupAsk("a".repeat(64)))
        assertTrue(none.none { it.isMissedWhenLost })
        assertTrue(listOf(EventKind.Text("a"), EventKind.Delete("b".repeat(32))).all { it.isMissedWhenLost })
    }

    // --- In the saved state ---

    private val chat = "ab".repeat(32)
    private fun state() = PersistedBetaBundle(
        appState = HaydnAppState(
            conversations = listOf(
                BetaConversation(
                    chat, chat, "Ada", "ada",
                    messages = listOf(BetaMessage("m", fromMe = false, senderName = null, text = "Hi", createdAtMs = now, timeLabel = "")),
                ),
            ),
        ),
    )
    private fun PersistedBetaBundle.shown() = appState.conversations.first().messages

    @Test
    fun the_line_is_quiet_and_goes_away_again() {
        val missing = MessageCounts().withNumber(1, now, now).withNumber(4, now, now)
        val lost = state().withCounts(chat, missing, now).withCounts(chat, missing.givenUp(listOf(2, 3), "line"), now)
        assertEquals("2 messages from Ada didn’t arrive.", lost.shown().last().text)
        assertTrue(lost.shown().last().isNotice)
        assertEquals(0, lost.appState.conversations.single().unreadCount)
        assertEquals(emptyList(), lost.unnotifiedIncomingKeys)
        val one = lost.withCounts(chat, lost.countsOf(chat).withNumber(2, now, now), now)
        assertEquals("A message from Ada didn’t arrive.", one.shown().last().text)
        val none = one.withCounts(chat, one.countsOf(chat).withNumber(3, now, now), now)
        assertEquals(listOf("m"), none.shown().map { it.eventIdHex })
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        assertEquals(lost, json.decodeFromString(json.encodeToString(lost)))
    }

    private fun draft(sequence: Long, number: Long) = PersistedOutboxDraft(sequence, "$sequence".repeat(32), "", "queued", number = number)

    @Test
    fun a_draft_that_never_goes_out_is_told() {
        val waiting = state().copy(outboxDrafts = mapOf(chat to listOf(draft(1, 1), draft(2, 0), draft(3, 2))))
        assertEquals(listOf(1L), waiting.withDraftOutcome(chat, 1, BetaDeliveryStatus.FAILED, null, null).countsOf(chat).takenBack)
        assertEquals(emptyList(), waiting.withDraftOutcome(chat, 1, BetaDeliveryStatus.SENT_TO_RELAY, "a", null).countsOf(chat).takenBack)
        val stopped = waiting.withoutSends(chat, waiting.outboxDrafts.getValue(chat).drop(1))
        assertEquals(listOf(2L), stopped.countsOf(chat).takenBack)
        assertEquals(1, stopped.outboxDrafts.getValue(chat).size)
    }

    @Test
    fun an_event_as_long_as_it_can_be_goes_without_a_number() {
        val short = state().counted(chat, event(), now)
        assertEquals(1, short.number)
        assertEquals(1, HaydnEvent.decode(short.bytes).number)
        // Quotes take twice the room.
        fun long(more: Int) = event(EventKind.Text("\"".repeat(8_000) + "a".repeat(more)))
        val most = (10_000..20_000).last { runCatching { long(it).encode() }.isSuccess }
        val counted = state().counted(chat, long(most), now)
        assertEquals(0, counted.number)
        assertEquals(MessageCounts(), counted.counts)
    }

    @Test
    fun what_was_deleted_or_disappeared_isnt_sent_again() {
        val text = event().copy(number = 1)
        val state = state()
        assertTrue(state.mayGoAgain(chat, text, now))
        assertFalse(state.copy(rowsToDelete = mapOf(chat to listOf(RowsToDelete(text.eventIdHex, mine = true, sentAtMs = now)))).mayGoAgain(chat, text, now))
        assertFalse(state.withWaitingChange(chat, MessageChange(text.eventIdHex, mine = true, atMs = now)).mayGoAgain(chat, text, now))
        assertTrue(state.withWaitingChange(chat, MessageChange(text.eventIdHex, mine = true, atMs = now, text = "Hello")).mayGoAgain(chat, text, now))
        assertFalse(state.mayGoAgain(chat, text.copy(expiresAtMs = now), now))
    }

    // --- In groups ---

    private val group = "cd".repeat(32)
    private val me = "01".repeat(32)
    private val bob = "02".repeat(32)
    private fun box(n: Int) = GroupBox("https://relay$n.example", n.toString().repeat(64), "f".repeat(64))
    private fun intro(public: ByteArray) = GroupIntro("statement", public.toHexLower())

    /** On Bob's phone. */
    private fun bobs() = GroupSecrets.new(now).changed(group, bob, GroupRoster("Trip", listOf(GroupRoster.Member(me, "Me"), GroupRoster.Member(bob, "Bob"))), listOf(box(1), box(2)), now, ::intro)
        .copy(posts = emptyList(), numbered = 0)
    /** On this one, which has the same key. */
    private fun GroupSecrets.mine() = copy(posts = emptyList(), counts = emptyMap())
    private fun GroupSecrets.says(keep: Int = 0) = withLetter(group, bob, GroupLetter.Event(byteArrayOf(1)), now, ::intro, keep)
    private fun GroupSecrets.letter() = Base64.decode(posts.last().message)
    private fun GroupSecrets.gets(from: GroupSecrets) = withCount(bob, assertNotNull(open(group, from.letter())).second, now, now)
    private fun GroupSecrets.missing() = counts.getValue(bob).missing.map { it.number }
    private fun inGroup(secrets: GroupSecrets) = PersistedBetaBundle(
        smallGroups = mapOf(group to SmallGroupMeta(group, "Trip", bob, listOf(me, bob), mapOf(me to "Me", bob to "Bob"), shared = secrets)),
        appState = HaydnAppState(meAccountIdHex = me, conversations = listOf(BetaConversation(group, group, "Trip", "", isGroup = true))),
    )

    @Test
    fun a_lost_letter_in_a_group_is_noticed() {
        val first = bobs().says(); val second = first.says(); val third = second.says()
        val mine = first.mine().gets(first).gets(third)
        assertEquals(listOf(2L), mine.missing())
        val soon = inGroup(mine.withLooked(now + 30 * minute))
        assertEquals(soon, soon.withLostInGroup(group, now + 30 * minute), "a server may be down for a while")
        now += 61 * minute
        assertTrue(mine.wantsLook(now))
        val looked = mine.withLooked(now)
        assertFalse(looked.wantsLook(now))
        val said = inGroup(looked).withLostInGroup(group, now) { "line" }
        assertEquals("A message from Bob didn’t arrive.", said.shown().single().text)
        assertEquals(said, said.withLostInGroup(group, now + day))
        val after = said.withCountsInGroup(group, bob, said.smallGroups.getValue(group).shared.gets(second).counts.getValue(bob), now)
        assertEquals(emptyList(), after.shown())
        val held = inGroup(looked.withHeld(byteArrayOf(1), now, now))
        assertEquals(held, held.withLostInGroup(group, now), "what can't be opened yet may be the missing one")
    }

    @Test
    fun a_group_without_one_of_its_servers_waits_three_days() {
        val first = bobs().says()
        val mine = first.mine().gets(first).gets(first.says().says())
        assertEquals(inGroup(mine), inGroup(mine).withLostInGroup(group, now + 2 * day))
        assertEquals(1, inGroup(mine).withLostInGroup(group, now + 3 * day).shown().size)
    }

    @Test
    fun calls_show_what_is_missing_but_nobody_misses_them() {
        val first = bobs().says()
        val call = first.says(keep = 120)
        assertEquals(first.numbered, call.numbered)
        assertEquals(0, call.posts.last().number)
        val mine = first.mine().gets(first).gets(call)
        assertEquals(emptyList(), mine.missing())
        assertEquals(listOf(2L), mine.gets(call.says().says(keep = 120)).missing())
    }

    @Test
    fun a_deleted_letter_that_was_not_sent_leaves_an_empty_one_with_its_number() {
        val first = bobs().says()
        val next = first.withEvent(group, bob, byteArrayOf(1), now, "m", "", ::intro)
        val deleted = next.withoutPost(group, bob, "m")
        assertEquals(next.posts.size, deleted.posts.size)
        assertTrue(deleted.posts.none { it.eventIdHex == "m" })
        val empty = assertNotNull(first.open(group, deleted.letter())).second
        assertEquals(GroupLetter.MyKey, empty.letter)
        assertEquals(2, empty.count)
        assertTrue(deleted.hasSeen(deleted.hashOf(deleted.letter())), "this phone doesn't read its own")
        assertEquals(emptyList(), first.mine().gets(first).gets(deleted).gets(deleted.says()).missing())
        assertEquals(deleted, deleted.withoutPost(group, bob, "m"))
    }

    @Test
    fun who_comes_later_begins_with_what_comes_first() {
        var bobs = bobs()
        repeat(5) { bobs = bobs.says() }
        val mine = bobs.mine().gets(bobs)
        assertEquals(emptyList(), mine.missing())
        assertEquals(5, mine.counts.getValue(bob).came)
        assertEquals(emptyMap(), mine.withKeysOnlyOf(setOf(me), now).counts, "whoever left is forgotten")
        val gap = mine.copy(boxes = mine.boxes.map { it.copy(skipped = true) }).gets(bobs.says().says())
        assertEquals(emptyMap(), inGroup(gap).withMissedNoted(group, now).smallGroups.getValue(group).shared.counts, "another line says that already")
    }

    @Test
    fun the_count_is_signed() {
        val key = PlatformCrypto.newSigningKey()
        val groupKey = ByteArray(32) { 7 }
        val bytes = GroupBoxFormat.seal(group, groupKey, 1, bob, key.privateKey, GroupLetter.Event(byteArrayOf(5)), count = 9, isNumbered = true)
        val letter = assertNotNull(GroupBoxFormat.open(group, groupKey, 1, bytes))
        assertTrue(letter.isNumbered && letter.count == 9L && letter.isSignedWith(key.publicKey))
        assertContentEquals(byteArrayOf(5), (letter.letter as GroupLetter.Event).bytes)
        assertNull(GroupBoxFormat.open(group, groupKey, 1, GroupBoxFormat.seal(group, groupKey, 1, bob, key.privateKey, GroupLetter.Leave, count = 0, isNumbered = true)))
    }
}
