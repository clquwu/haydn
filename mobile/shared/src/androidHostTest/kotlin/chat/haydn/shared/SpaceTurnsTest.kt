package chat.haydn.shared

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** What a Space's account does by itself must not show by the time whose it is. */
class SpaceTurnsTest {
    private val hour = 3_600_000L
    private val never: (String) -> Boolean = { false }
    private fun PersistedBetaBundle.saved() = Json.decodeFromString<PersistedBetaBundle>(Json.encodeToString(this))

    @Test
    fun theChosenSpaceIsJoinedHoursLaterAlsoAfterARestart() {
        val now = 1_800_000_000_000L
        val link = SpaceInviteLink.build("club", "ab".repeat(16), "https://hub.example")
        val times = List(500) { PersistedBetaBundle(spaceToJoin = link).withTurns(listOf(JOIN_CHOSEN), now, SavedLater::waitMs).saved().spaceTurns().getValue(JOIN_CHOSEN) - now }
        assertTrue(times.all { it in hour..<6 * hour })
        assertTrue(times.toSet().size > 490 && times.max() - times.min() > 4 * hour)

        val phone = PersistedBetaBundle(spaceToJoin = link).withTurns(listOf(JOIN_CHOSEN), now) { 3 * hour }.saved()
        assertNull(phone.dueTurn(now + 3 * hour - 1, never))
        assertEquals(JOIN_CHOSEN, phone.dueTurn(now + 3 * hour, never))
        assertNull(phone.dueTurn(now + 3 * hour, { it == JOIN_CHOSEN }), "its server doesn't answer")
        assertEquals(phone, phone.withTurns(listOf(JOIN_CHOSEN), now + hour) { 0 }, "it keeps its time")
        assertEquals(JOIN_CHOSEN, phone.dueTurn(now - 9 * hour, never), "somebody set the clock back")
        assertNull(phone.copy(spaceToJoin = "").withoutTurn(JOIN_CHOSEN).dueTurn(now + 9 * hour, never))
    }

    /** The sync that notices it is one of the real account. */
    @Test
    fun aTurnNeverComesWithTheSyncThatNoticesIt() {
        val pauses = List(500) { turnPauseMs(atMs = 5 * hour, nowMs = 6 * hour, quietMs = 0, Random(it)) }
        assertTrue(pauses.all { it in 60_000L..<300_000L } && pauses.toSet().size > 400)
        assertEquals(50_000L, turnPauseMs(atMs = hour, nowMs = 26 * hour, quietMs = 50_000), "a phone that always leaves too early gets there after a day, but not in the first minute")
    }

    @Test
    fun restoredSpacesDoNotComeBackTogether() {
        val entries = listOf("a", "b", "c").map { RecoverySpaceEntry(it, "https://$it.example") }
        var next = 0L
        val phone = PersistedBetaBundle(pendingSpaceRestores = entries).withTurns(entries.map { openAgain(it.spaceId) }, 10 * hour) { next += hour; next }.saved()
        fun due(atMs: Long, isPaused: (String) -> Boolean = never) = List(50) { phone.dueTurn(atMs, isPaused, Random(it)) }.toSet()
        assertEquals(setOf(null), due(10 * hour))
        assertEquals(setOf<String?>(openAgain("a")), due(11 * hour))
        assertEquals(setOf<String?>(openAgain("a"), openAgain("b")), due(12 * hour))
        assertEquals(setOf<String?>(openAgain("b")), due(12 * hour) { it == openAgain("a") }, "one that doesn't answer holds up nobody")
        assertEquals(setOf(openAgain("b"), openAgain("c")), phone.copy(pendingSpaceRestores = entries.drop(1)).withTurns(emptyList(), 0) { 0 }.spaceTurnsAtMs.keys)
    }

    @Test
    fun aSpaceThatNoServerHasStaysAndIsSeldomAskedFor() {
        val day = 24 * hour
        val phone = PersistedBetaBundle(spaceToJoin = "link", pendingSpaceRestores = listOf(RecoverySpaceEntry("a", "https://a.example"), RecoverySpaceEntry("b", "https://b.example")))
        val times = List(100) { seed ->
            val later = phone.askAgainSeldom(openAgain("a"), 10 * day, Random(seed)).saved()
            assertEquals(listOf(true, false), later.pendingSpaceRestores.map { it.isNowhere })
            // It is still one of the user's Spaces, also in the next contact list.
            assertEquals("a", later.copy(spaceAccounts = mapOf("a" to SpaceAccount("s", listOf("https://a.example")))).spacesToRestore().single { !it.left }.spaceId)
            later.spaceTurns().getValue(openAgain("a"))
        }
        assertTrue(times.all { it in 10 * day + day / 2..<10 * day + 3 * day / 2 } && times.distinct().size > 90)
        assertEquals("link", phone.askAgainSeldom(JOIN_CHOSEN, 0).spaceToJoin)
    }

    @Test
    fun somebodyWhoDoesNotWaitHasNothingToWaitForAfterARestartEither() {
        val entries = listOf("a", "b", "c").map { RecoverySpaceEntry(it, "https://$it.example") }
        val phone = PersistedBetaBundle(pendingSpaceRestores = entries).withTurns(entries.map { openAgain(it.spaceId) } + newPicture("a"), 0) { 5 * hour }
        val one = phone.withoutWaiting(listOf("b")).saved()
        assertEquals(setOf<String?>(openAgain("b")), List(50) { one.dueTurn(hour, never, Random(it)) }.toSet())
        val all = phone.withoutWaiting(entries.map { it.spaceId }).saved()
        assertEquals(entries.map { openAgain(it.spaceId) }.toSet<String?>(), List(100) { all.dueTurn(hour, never, Random(it)) }.toSet())
        assertEquals(5 * hour, all.spaceTurns()[newPicture("a")], "nobody asked for that")
    }

    @Test
    fun aNewPictureComesToEachSpaceAtItsOwnTime() {
        var next = 0L
        val first = PersistedBetaBundle().withTurns(listOf(newPicture("a"), newPicture("b")), 0) { next += hour; next }
        val again = first.withTurns(listOf(newPicture("a"), newPicture("b")), hour / 2) { 9 * hour }.saved()
        assertEquals(mapOf(newPicture("a") to hour, newPicture("b") to 2 * hour), again.spaceTurns(), "another picture doesn't put it off")
        assertEquals(newPicture("a"), again.dueTurn(hour, never))
        assertNull(again.withoutTurn(newPicture("a")).dueTurn(hour, never))
    }

    @Test
    fun onlyChatsHaveTheShortPause() {
        val pauses = List(500) { chatPauseMs(Random(it)) }
        assertTrue(pauses.all { it in 5_000L..<30_000L } && pauses.toSet().size > 400)
        val phone = PersistedBetaBundle(
            pendingSpaceRestores = listOf(RecoverySpaceEntry("a", "https://a.example")),
            restoredChats = mapOf("c" to RestoredChat(sinceMs = 1, opened = "secret")),
        )
        assertEquals(setOf<String?>(goOn("c")), List(50) { phone.dueChatTurn(hour, never, Random(it)) }.toSet())
        assertEquals(setOf<String?>(openAgain("a")), List(50) { phone.dueSpaceTurn(hour, never, Random(it)) }.toSet())
    }

    @Test
    fun takeAllDueSpacesOutChatsStopsWhenLockedAndTriesEachOnce() = runTest {
        val random = Random(7)
        val remaining = (1..30).map { "c$it" }.toMutableList()
        val done = mutableListOf<Pair<Long, String>>()
        takeAllDue(
            isDue = { tried -> remaining.any { it !in tried } },
            pause = { delay(chatPauseMs(random)) },
            one = { tried ->
                val next = remaining.firstOrNull { it !in tried } ?: return@takeAllDue null
                remaining -= next
                done += currentTime to next
                next
            },
        )
        assertEquals(30, done.size)
        assertTrue(currentTime <= 15 * 60_000L, "took ${currentTime}ms")
        assertTrue(done.first().first in 5_000L..<30_000L)
        done.zipWithNext { a, b -> assertTrue(b.first - a.first in 5_000L..<30_000L) }

        // Stops when locked after the fifth; next run does the rest.
        val left = (1..10).map { "c$it" }.toMutableList()
        var locked = false
        val firstRun = mutableListOf<String>()
        takeAllDue(
            isDue = { tried -> !locked && left.any { it !in tried } },
            pause = { delay(chatPauseMs(random)) },
            one = { tried ->
                val next = left.firstOrNull { it !in tried } ?: return@takeAllDue null
                left -= next
                firstRun += next
                if (firstRun.size == 5) locked = true
                next
            },
        )
        assertEquals(5, firstRun.size)
        locked = false
        val secondRun = mutableListOf<String>()
        takeAllDue(
            isDue = { tried -> left.any { it !in tried } },
            pause = { delay(chatPauseMs(random)) },
            one = { tried ->
                val next = left.firstOrNull { it !in tried } ?: return@takeAllDue null
                left -= next
                secondRun += next
                next
            },
        )
        assertEquals(5, secondRun.size)
        assertTrue(left.isEmpty())

        // A chat that stays due is tried once so the loop ends.
        var attempts = 0
        takeAllDue(
            isDue = { tried -> "stuck" !in tried },
            pause = { delay(5_000L) },
            one = { attempts++; "stuck" },
        )
        assertEquals(1, attempts)
    }
}
