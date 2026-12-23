package chat.haydn.shared

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class LocalHistoryTest {
    private fun message(n: Int) = BetaMessage("m$n", fromMe = n % 2 == 0, senderName = null, text = "Text $n", createdAtMs = n.toLong(),
        timeLabel = "", delivery = if (n % 2 == 0) BetaDeliveryStatus.SENT_TO_RELAY else null)

    @Test
    fun nothingIsLostWhenOlderMessagesMoveToPages() {
        val all = (1..1_100).map(::message)
        assertTrue(splitForHistory(all.take(749)).pages.isEmpty())
        val split = splitForHistory(all)
        assertEquals(listOf(250, 250), split.pages.map { it.size })
        assertEquals(all, split.pages.flatten() + split.kept)
    }

    @Test
    fun whatStillChangesOrDisappearsStaysInTheState() {
        val messages = (1..800).map(::message).toMutableList()
        messages[1] = messages[1].copy(delivery = BetaDeliveryStatus.QUEUED_OFFLINE)
        messages[2] = messages[2].copy(expiresAtMs = 5_000)
        messages[3] = messages[3].copy(replyToEventIdHex = "m3", replyPreviewText = "Text 3")
        val split = splitForHistory(messages)
        assertEquals(1, split.pages.size)
        assertTrue(split.kept.map { it.eventIdHex }.containsAll(listOf("m2", "m3")))
        assertNull(split.pages.single().first { it.eventIdHex == "m4" }.replyPreviewText, "no quote outlives a disappearing message")
    }

    @Test
    fun aGroupMessageOthersStillWaitForStaysInTheState() {
        val messages = (1..800).map(::message).toMutableList()
        val partly = messages[1].copy(delivery = BetaDeliveryStatus.SENT_TO_SOME, notSentTo = listOf("bob"))
        messages[1] = partly.copy(copiesWaiting = true)
        assertTrue("m2" in splitForHistory(messages).kept.map { it.eventIdHex })
        messages[1] = partly
        assertTrue("m2" !in splitForHistory(messages).kept.map { it.eventIdHex }, "nothing is on its way any more")
    }

    @Test
    fun disappearingMessagesStayUntilTheirTimeAndNoLonger() {
        val all = (1..3_000).map { message(it).copy(expiresAtMs = 10_000L + it) }
        val split = splitForHistory(all)
        assertEquals(all, split.pages.flatten() + split.kept)

        val files = mutableMapOf<String, List<BetaMessage>>()
        fun write(messages: List<BetaMessage>) = "page ${files.size}".also { files[it] = messages }
        val history = mapOf("g" to LocalHistory(split.pages.map { pageOf(write(it), it) }, hiddenEventIds = listOf("m1", "m900")))
        fun expire(now: Long) = expireHistoryPages(history, now, { _, file -> files[file] }, { _, messages -> write(messages) })

        assertEquals(history to emptyMap(), expire(10_000))
        val (left, expired) = expire(10_251)
        assertEquals((1..251).map { "m$it" }.toSet(), expired["g"])
        val chat = left.getValue("g")
        assertEquals(split.pages.flatten().drop(251), chat.pages.flatMap { files.getValue(it.file) })
        assertEquals(10_252L, chat.pages.first().expiresAtMs)
        assertEquals(listOf("m900"), chat.hiddenEventIds)
        assertEquals(history.getValue("g").pages.drop(2), chat.pages.drop(1), "the others are left alone")
    }

    @Test
    fun pagesAreEncryptedAndBoundToTheirChatAndName() {
        val dir = Files.createTempDirectory("history").toFile()
        try {
            val key = ByteArray(32) { 1 }
            val files = HistoryPageFiles(dir, "state")
            val messages = (1..3).map(::message)
            val name = files.write(key, "chat", messages)
            assertEquals(messages, files.read(key, "chat", name))
            assertTrue("Text 1" !in File(dir, name).readBytes().decodeToString())
            assertNull(files.read(key, "other chat", name))
            assertNull(files.read(ByteArray(32), "chat", name))
            val second = files.write(key, "chat", messages)
            File(dir, name).copyTo(File(dir, second), overwrite = true)
            assertNull(files.read(key, "chat", second))
            File(dir, "state.g1.enc").writeText("")
            files.deleteAllExcept(setOf(name))
            assertEquals(setOf(name, "state.g1.enc"), dir.list()!!.toSet())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aLongChatWithOnePersonKeepsEverything() {
        // The other phone's clock runs behind, so the times aren't in order.
        val all = (1..1_100).map { n -> message(n).let { if (n % 2 == 0) it else it.copy(createdAtMs = n - 40L) } }.toMutableList()
        all[9] = message(10).copy(eventIdHex = "missed", fromMe = false, delivery = null, isNotice = true)
        val files = mutableMapOf<String, List<BetaMessage>>()
        fun save(bundle: PersistedBetaBundle) = bundle.withOlderMessagesInPages { chat, messages -> "$chat ${files.size}".also { files[it] = messages } }
        fun PersistedBetaBundle.everything() =
            localHistory["dm"]?.pages.orEmpty().flatMap { files.getValue(it.file) } + appState.conversations.single().messages
        val chat = BetaConversation("dm", "dm", "Ada", "ada")
        var bundle = PersistedBetaBundle(appState = HaydnAppState(conversations = listOf(chat)))
        for (part in all.chunked(100)) {
            val now = bundle.appState.conversations.single()
            bundle = save(bundle.copy(appState = bundle.appState.copy(conversations = listOf(now.copy(messages = now.messages + part)))))
        }
        assertEquals(all.map { it.eventIdHex }.toSet(), bundle.everything().map { it.eventIdHex }.toSet())
        assertEquals(all.size, bundle.everything().size)
        assertTrue(bundle.appState.conversations.single().messages.size < 750)
        assertTrue(files.values.flatten().any { it.eventIdHex == "missed" }, "the SDK doesn't know about missed calls")
    }

    @Test
    fun historySavedByAnOlderVersionStillLoads() {
        assertEquals(LocalHistory(hiddenEventIds = listOf("m1")), Json.decodeFromString("""{"pages":[],"hiddenEventIds":["m1"]}"""))
    }
}
