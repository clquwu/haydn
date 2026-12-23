package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MessageTextTest {
    private fun message(id: String, text: String? = null, replyTo: String? = null, preview: String? = null) = BetaMessage(
        eventIdHex = id, fromMe = false, senderName = null, text = text, createdAtMs = 1, timeLabel = "", replyToEventIdHex = replyTo, replyPreviewText = preview,
    )

    @Test
    fun anOldMessageKeepsItsTimeAndNoneIsFromTheFuture() {
        val now = 1_800_000_000_000L
        val lastYear = now - 370L * 86_400_000L
        assertEquals(lastYear, messageTime(lastYear, now))
        assertEquals(now + 600_000L, messageTime(now * 2, now))
        assertEquals(1_767_225_600_000L, messageTime(0, now))
    }

    @Test
    fun quotesOfPhotosFilesAndLateMessagesAreFilledIn() {
        val list = listOf(
            message("text", text = "Hello"),
            message("photo").copy(fileMimeType = "image/jpeg", fileName = "a.jpg"),
            message("voice").copy(voiceDurationMs = 1),
            message("hidden", text = "Secret").copy(hiddenLocally = true),
            message("r1", replyTo = "text"), message("r2", replyTo = "photo"), message("r3", replyTo = "voice"),
            message("r4", replyTo = "hidden"), message("r5", replyTo = "unknown"), message("r6", replyTo = "text", preview = "Kept"),
        )
        assertEquals(listOf("Hello", "Photo", "Voice note", null, null, "Kept"), list.withQuotes().drop(4).map { it.replyPreviewText })
    }

    @Test
    fun disappearedMessagesAreNoLongerUnread() {
        val chat = BetaConversation(
            "c", "c", "Ada", "ada", unreadCount = 2, unreadIds = listOf("gone", "left"),
            messages = listOf(message("gone").copy(expiresAtMs = 5), message("left")),
        )
        val after = chat.withoutExpired(5)!!
        assertEquals(1, after.unreadCount)
        assertEquals(listOf("left"), after.unreadIds)
        // An older version only kept the number.
        assertEquals(1, chat.copy(unreadIds = emptyList()).withoutExpired(5)!!.unreadCount)
        assertEquals(0, chat.copy(unreadIds = emptyList(), messages = chat.messages.take(1)).withoutExpired(5)!!.unreadCount)
    }

    @Test
    fun reactionsAreLimitedWithoutLosingTheOnesPeopleSee() {
        var reactions: Map<String, Map<String, String>> = mapOf("mine" to mapOf("ada" to "👍"), "older" to mapOf("ada" to "👍"))
        val known = setOf("mine")
        repeat(MAX_REACTED_MESSAGES + 500) { reactions = reactions.withReaction("fake$it", "mallory", "👍", known) }
        assertEquals(MAX_REACTED_MESSAGES, reactions.size)
        assertTrue("mine" in reactions && "older" in reactions, "mallory's own go first")
        assertEquals(mapOf("ada" to "👍", "mallory" to "❤️"), reactions.withReaction("mine", "mallory", "❤️", known)["mine"])
        assertEquals(emptyMap(), reactions.withReaction("mine", "ada", null, known)["mine"])
        assertEquals(mapOf("bob" to "👍"), emptyMap<String, Map<String, String>>().withReaction("x", "ada", null, known, before = mapOf("ada" to "👍", "bob" to "👍"))["x"])
    }

    @Test
    fun requestsAreAskedAboutLessAndLess() {
        val hour = 3_600_000L
        assertEquals(listOf(0L, 5 * 60_000L, 30 * 60_000L, hour), listOf(0L, 2 * hour, 48 * hour, 24 * 30 * hour).map(SyncPollingPolicy::answerPauseMs))
    }

    @Test
    fun aFileGoesWhereAsManyAsPossibleCanFetchIt() {
        fun place(recipients: List<Set<String>>, own: List<String>, down: Set<String> = emptySet(), copies: Int = 1): StoredFile? {
            val placement = MediaPlacement(recipients.withIndex().associate { (i, servers) -> "p$i" to servers }, own, copies)
            while (true) {
                val server = placement.next() ?: break
                if (server !in down) placement.accepted += server
            }
            return placement.result()
        }
        // Seven people, six servers, and two of the servers are enough.
        val shared = listOf(setOf("a", "x"), setOf("b", "x"), setOf("c", "x"), setOf("d", "y"), setOf("e", "y"), setOf("e", "x"), setOf("a", "y"))
        val (chosen, missing) = place(shared, listOf("own"))!!
        assertTrue(missing.isEmpty() && chosen.size == 4 && "x" in chosen && "y" in chosen)
        val tooMany = place((1..5).map { setOf("s$it") } + listOf(setOf("s5")), listOf("own"))!!
        assertEquals(4, tooMany.servers.size)
        assertEquals(1, tooMany.outOfReach.size, "five servers with nobody in common")
        assertTrue("s5" in tooMany.servers, "the server that two people use comes first")
        assertEquals(emptySet(), place(listOf(setOf("a", "b")), listOf("own"), down = setOf("a"))?.outOfReach)
        assertEquals(StoredFile(listOf("own"), setOf("p0")), place(listOf(setOf("a"), setOf("own")), listOf("own"), down = setOf("a")))
        assertNull(place(listOf(setOf("a"), setOf("b")), listOf("own"), down = setOf("a", "b")), "nobody could fetch it")
        // The other person uses the same servers as the sender.
        assertEquals(StoredFile(listOf("own2")), place(listOf(setOf("own1")), listOf("own1", "own2"), down = setOf("own1")))
        assertEquals(StoredFile(listOf("own1", "own2")), place(emptyList(), listOf("own1", "own2", "own3"), copies = 2))
        assertNull(place(emptyList(), emptyList()))
    }

    @Test
    fun itSaysWhoDidNotGetAMessage() {
        fun label(vararg names: String) = message("m").copy(notSentToNames = names.toList()).sentToSomeLabel()
        assertEquals(listOf("Sent to some people", "Not sent to Ada", "Not sent to Ada, Bob and Cem"), listOf(label(), label("Ada"), label("Ada", "Bob", "Cem")))
    }

    @Test
    fun aHiddenMessageIsNotQuotedAnywhere() {
        val list = listOf(message("hidden", text = "Secret").copy(hiddenLocally = true), message("shown", text = "Hello"))
        assertNull(list.quoted("hidden"))
        assertEquals("Hello", list.quoted("shown")?.text)
        val replies = listOf(message("r1", replyTo = "hidden", preview = "Secret"), message("r2", replyTo = "older", preview = "Older secret"))
        assertEquals(listOf(null, null), (list + replies).withQuotes(hidden = setOf("older")).drop(2).map { it.replyPreviewText })
    }

    @Test
    fun unreadMessagesInOlderPagesStillCount() {
        val ids = (1..700).map { "m$it" }
        val chat = BetaConversation(
            "c", "c", "Ada", "ada", unreadCount = 700, unreadIds = ids,
            messages = ids.takeLast(500).map { message(it) }.let { listOf(it.first().copy(expiresAtMs = 5)) + it.drop(1) },
        )
        val after = chat.withoutExpired(5)!!
        assertEquals(699, after.unreadCount)
        assertEquals(698, after.withoutUnread(setOf("m1", "read before")).unreadCount)
    }
}
