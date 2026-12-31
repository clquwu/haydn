package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SendAgainTest {
    private val now = 1_800_000_000_000
    private val day = SendAgain.DAY_MS
    private val file = "ab".repeat(32)
    private val servers = listOf("https://two.example")

    private fun ask(known: Map<String, LostFile>, id: String = file, chat: String = "chat", isGroup: Boolean = false, random: Double = 0.5, at: Long = now) =
        SendAgain.toAsk(known, id, chat, isGroup, random, at)

    @Test
    fun aLostFileIsAskedForOnceAWeek() {
        val lost = assertNotNull(ask(emptyMap()))
        assertEquals(now, lost.askAtMs)
        assertTrue(SendAgain.isDue(lost))
        val asked = lost.copy(askedAtMs = now)
        assertFalse(SendAgain.isDue(asked))
        for (known in listOf(lost, asked)) {
            assertNull(ask(mapOf(file to known), at = now + 6 * day))
            assertNotNull(ask(mapOf(file to known), at = now + 7 * day))
        }
        // The new copy came yesterday and is gone again.
        assertNull(ask(mapOf(file to SendAgain.found(asked, "chat", servers, now + 6 * day)), at = now + 8 * day))
    }

    @Test
    fun aChatFullOfLostPhotosAsksForTenADay() {
        var known = emptyMap<String, LostFile>()
        repeat(30) { n -> ask(known, id = "$n")?.let { known = known + ("$n" to it.copy(askedAtMs = now)) } }
        assertEquals(SendAgain.MOST_A_DAY, known.size)
        assertNotNull(ask(known, id = "other", chat = "other chat"))
        assertNotNull(ask(known, id = "next", at = now + day))
    }

    @Test
    fun oneQuestionAndOneCopyServeTheWholeGroup() {
        // Two members miss it at the same time.
        val early = assertNotNull(ask(emptyMap(), isGroup = true, random = 0.2))
        val late = assertNotNull(ask(emptyMap(), isGroup = true, random = 0.7))
        assertTrue(checkNotNull(early.askAtMs) < checkNotNull(late.askAtMs) && late.askAtMs!! <= now + SendAgain.LONGEST_WAIT_MS)
        // The second one hears the first one's question while it waits.
        val heard = SendAgain.heardQuestion(late, "chat", early.askAtMs!!)
        assertFalse(SendAgain.isDue(heard))
        assertEquals(FileSearch.COMING, SendAgain.search(heard, now + 2 * day))
        // Both questions crossed: the sender brings it once.
        var given = emptyMap<String, GivenAgain>()
        repeat(2) { if (SendAgain.mayGive(given, file, "chat", 1_000, now + it)) given = given + (file to GivenAgain("chat", now + it, 1_000)) }
        assertEquals(now, given.getValue(file).atMs)
        // Another member who opens the chat later finds the new copy, and doesn't ask.
        val found = SendAgain.found(null, "chat", servers, now)
        assertEquals(servers, found.servers)
        assertNull(ask(mapOf(file to found), isGroup = true, at = now + day))
        assertEquals(found, SendAgain.heardQuestion(found, "chat", now + day), "a question from before the copy came")
    }

    @Test
    fun aSenderWhoIsOffForDaysIsWaitedFor() {
        val asked = assertNotNull(ask(emptyMap())).copy(askedAtMs = now)
        assertEquals(FileSearch.COMING, SendAgain.search(asked, now + 9 * day))
        assertEquals(asked, SendAgain.trimLost(mapOf(file to asked), now + 9 * day)[file])
        assertEquals(FileSearch.GONE, SendAgain.search(asked, now + 14 * day))
        assertTrue(SendAgain.trimLost(mapOf(file to asked), now + 14 * day).isEmpty())
        assertEquals(FileSearch.GONE, SendAgain.search(null, now))
    }

    @Test
    fun aServerCountsAsGoneAfterMoreThanADay() {
        val silent = LostFile("chat", silentSinceMs = now)
        assertFalse(SendAgain.isOutForLong(null, now))
        assertFalse(SendAgain.isOutForLong(silent, now + day))
        assertTrue(SendAgain.isOutForLong(silent, now + day + 1))
        assertFalse(SendAgain.isDue(silent))
        assertEquals(FileSearch.GONE, SendAgain.search(silent, now + 1))
        assertNotNull(ask(mapOf(file to silent), at = now + day + 1))
    }

    @Test
    fun somebodyWithAnotherAppCannotUseUpTheOnesWhoSent() {
        var given = emptyMap<String, GivenAgain>()
        fun wants(id: String, bytes: Long, at: Long = now, chat: String = "chat"): Boolean =
            SendAgain.mayGive(given, id, chat, bytes, at).also { if (it) given = given + (id to GivenAgain(chat, at, bytes)) }
        assertEquals(SendAgain.MOST_A_DAY, (1..50).count { wants("$it", 1_000) })
        assertFalse(wants("1", 1_000, now + 6 * day), "the same one again in the same week")
        assertTrue(wants("1", 1_000, now + 7 * day))
        given = emptyMap()
        assertEquals(2, (1..50).count { wants("$it", 45L * 1024 * 1024) })
        assertTrue(wants("x", 45L * 1024 * 1024, chat = "another chat"))
    }

    @Test
    fun onMobileDataOnlySmallFilesAreSentAgain() {
        val small = GivenAgain("chat", now, SendAgain.SMALL_ENOUGH)
        val large = small.copy(bytes = SendAgain.SMALL_ENOUGH + 1)
        assertTrue(SendAgain.isWaiting(small, isMetered = true, now))
        assertFalse(SendAgain.isWaiting(large, isMetered = true, now))
        assertTrue(SendAgain.isWaiting(large, isMetered = false, now + 6 * day))
        assertFalse(SendAgain.isWaiting(large, isMetered = false, now + 7 * day))
        assertFalse(SendAgain.isWaiting(small.copy(isDone = true), isMetered = false, now))
        assertFalse(SendAgain.isWaiting(small.copy(tries = SendAgain.MOST_TRIES), isMetered = false, now))
    }

    @Test
    fun whatNobodyLookedAtIsLoadedBeforeItGoes() {
        assertEquals(listOf(5L, 6L), (0L..9L).filter { SendAgain.goesSoon(it * day) })
    }

    @Test
    fun onlyTheLatestAreKept() {
        val many = (1..500).associate { "$it" to LostFile("chat", askedAtMs = now - it) }
        val kept = SendAgain.trimLost(many, now)
        assertEquals(200, kept.size)
        assertTrue("1" in kept && "201" !in kept)
    }

    @Test
    fun theTwoMessagesAreChecked() {
        fun event(kind: EventKind) = HaydnEvent(eventIdHex = "8b".repeat(16), createdAtMs = now, kind = kind)
        for (kind in listOf(EventKind.FileLost(file), EventKind.FileAgain(file, servers))) assertEquals(kind, HaydnEvent.decode(event(kind).encode()).kind)
        for (kind in listOf(EventKind.FileLost("ab"), EventKind.FileAgain(file, emptyList()), EventKind.FileAgain(file, List(50) { "https://$it.example" })))
            assertFailsWith<IllegalArgumentException> { event(kind).encode() }
    }
}
