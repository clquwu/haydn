package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpaceCatchUpTest {
    private fun message(seq: Long, body: String = "m$seq") =
        SpaceMessageInfo(eventId = "e$seq", spaceId = "s", channelId = "general", seq = seq, authorAccountHex = "me", authorName = "Alice", body = body)

    /** Answers like a hub does: at most 50 messages and 50 changes, counted apart. */
    private class Hub(val messages: List<SpaceMessageInfo>, val changes: List<SpaceMessageInfo>) {
        fun answer(after: Long, change: Long): SpaceEventsPage {
            val changed = changes.drop(change.toInt()).take(50)
            return SpaceEventsPage(messages.filter { it.seq > after }.take(50), changed, change + changed.size, changes.size.toLong(), messages.last().seq)
        }
    }

    private fun SpaceCatchUp.run(hub: Hub): Boolean {
        while (!isDone) if (!add(hub.answer(after, change))) return false
        return true
    }

    @Test
    fun aChangeNeverHidesANewMessage() {
        val changed = message(101, "edited")
        val hub = Hub((1L..100L).map(::message) + changed, listOf(changed))
        val phone = SpaceCatchUp(listOf(message(1)), 1, 0)
        assertTrue(phone.run(hub))
        assertEquals((1L..101L).toList(), phone.messages(200).map { it.seq })
        assertEquals("edited", phone.messages(200).last().body)
        assertEquals(101L to 1L, phone.seq to phone.change)
    }

    @Test
    fun manyChangesToOldMessagesAllArrive() {
        val old = (1L..150L).map(::message)
        val changes = (1L..75L).map { message(it, "changed") }
        val phone = SpaceCatchUp(old, 150, 0)
        assertTrue(phone.run(Hub(changes + old.drop(75), changes)))
        assertEquals(75, phone.messages(200).count { it.body == "changed" })
    }

    @Test
    fun aChangeToAMessageThatIsNotHereLeavesNoGap() {
        val old = (100L..150L).map(::message)
        val phone = SpaceCatchUp(old, 150, 0)
        assertTrue(phone.run(Hub((1L..150L).map(::message), listOf(message(3, "changed")))))
        assertEquals(old, phone.messages(200))
    }

    @Test
    fun theNewestPageIsTakenWhenThatIsBetter() {
        val hub = Hub((1L..1_300L).map(::message), emptyList())
        assertFalse(SpaceCatchUp(listOf(message(1)), 1, 0).run(hub), "too much is missing")
        assertFalse(SpaceCatchUp(listOf(message(1_400)), 1_400, 0).run(hub), "the hub lost messages")
        assertFalse(SpaceCatchUp(listOf(message(1_300)), 1_300, 5).run(hub), "the hub lost changes")
        assertFalse(SpaceCatchUp(listOf(message(1_300)), 1_300, null).run(hub), "saved by an older app")
        assertTrue(SpaceCatchUp(listOf(message(1_300)), 1_300, 0).run(hub))
    }

    @Test
    fun messagesTheHubCannotReadDoNotHideNewerOnes() {
        val phone = SpaceCatchUp((1L..10L).map(::message), 10, 0)
        assertFalse(phone.add(SpaceEventsPage(emptyList(), latestSeq = 70)))
        // The last message comes again, and nothing after it.
        assertFalse(SpaceCatchUp((1L..10L).map(::message), 10, 0).add(SpaceEventsPage(listOf(message(10)), latestSeq = 70)))
    }

    @Test
    fun aChannelThatWasMadeAnewDoesNotMixWithTheOldOne() {
        val new = (1L..20L).map { message(it).copy(eventId = "new$it") }
        assertFalse(SpaceCatchUp((1L..10L).map(::message), 10, 0).run(Hub(new, emptyList())))
    }

    @Test
    fun anOlderHubStillWorks() {
        val phone = SpaceCatchUp(listOf(message(1)), 1, null)
        assertTrue(phone.add(SpaceEventsPage((2L..51L).map(::message))))
        assertFalse(phone.isDone)
        assertTrue(phone.add(SpaceEventsPage(listOf(message(1, "edited"), message(52)))))
        assertTrue(phone.isDone)
        assertEquals("edited", phone.messages(200).first().body)
        assertEquals(52L, phone.seq)
    }
}
