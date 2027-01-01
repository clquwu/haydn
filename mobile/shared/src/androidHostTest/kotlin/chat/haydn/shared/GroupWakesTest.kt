package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class GroupWakesTest {
    private val a = GroupBox("https://a.example", "aa", "t")
    private val b = GroupBox("https://b.example", "bb", "t")
    private val onA = WakeAt("new", a.server)
    private val onB = WakeAt("new", b.server)
    private val both = listOf(onA, onB)
    private val post = BoxPost("m", createdAtMs = 1, wakes = WakeKind.MESSAGE.name)

    private fun RoundWakes.goesTo(box: GroupBox, post: BoxPost, all: List<WakeAt> = both) {
        val along = along(post, box.server, all)
        isOut(post)
        taken(post, box.server, along)
    }

    @Test
    fun whoeverGetsTheMessageNeedsNoSecondRequest() {
        val round = RoundWakes(listOf(a, b))
        round.goesTo(a, post)
        assertEquals(emptyList(), round.toTell(both), "b may still get it")
        round.goesTo(b, post.copy(sent = true))
        for (box in listOf(a, b)) round.isDone(box)
        assertEquals(emptyList(), round.toTell(both))
    }

    @Test
    fun aServerThatFailsIsToldOnceWhicheverIsFaster() {
        for (failsFirst in listOf(true, false)) {
            val round = RoundWakes(listOf(a, b))
            if (failsFirst) round.isDone(b)
            round.goesTo(a, post)
            if (!failsFirst) round.isDone(b)
            assertEquals(listOf(onB to WakeKind.MESSAGE), round.toTell(both))
            round.isDone(a)
            assertEquals(emptyList(), round.toTell(both))
        }
    }

    @Test
    fun nobodyIsToldOfWhatNoServerHas() {
        val round = RoundWakes(listOf(a, b))
        for (box in listOf(a, b)) round.isDone(box)
        assertEquals(emptyList(), round.toTell(both))
    }

    @Test
    fun theSecondCopyInALaterRoundIsSilent() {
        val round = RoundWakes(listOf(b))
        assertNull(round.along(post.copy(sent = true), b.server, both))
        round.isDone(b)
        assertEquals(emptyList(), round.toTell(both))
    }

    @Test
    fun phonesThatOnlyKnowTheBoxesBeforeHearOfItToo() {
        val before = listOf(WakeAt("old", a.server), WakeAt("old", "https://c.example"))
        val round = RoundWakes(listOf(a))
        assertEquals("message new,old", round.along(post, a.server, listOf(onA) + before)?.header)
        round.goesTo(a, post, listOf(onA) + before)
        assertEquals(listOf(before[1] to WakeKind.MESSAGE), round.toTell(listOf(onA) + before), "at once, nothing is posted there")
    }

    @Test
    fun whatDoesNotFitIsToldSeparatelyAndQuietOnesNever() {
        val many = List(17) { WakeAt("$it", a.server) }
        val round = RoundWakes(listOf(a))
        round.goesTo(a, post, many)
        round.isDone(a)
        assertEquals(listOf(many.last() to WakeKind.MESSAGE), round.toTell(many))
        assertNull(RoundWakes(listOf(a)).along(post.copy(wakes = ""), a.server, both))
    }
}
