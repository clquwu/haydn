package chat.haydn.shared

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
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
        val rewritten = mutableListOf<String>()
        val (left, expired) = expireHistoryPages(history, 10_251, { _, file -> files[file] }, { _, messages -> write(messages) }) { old, _ -> rewritten += old }
        assertEquals(listOf(history.getValue("g").pages[1].file), rewritten, "it stays loaded under its new name")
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
            assertEquals(listOf(second), dir.list()!!.filter { files.isLeftOver(it, setOf(name)) })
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

    @Test
    fun onlyTheOpenChatKeepsItsOlderMessagesInMemory() {
        val history = mapOf("a" to LocalHistory(listOf(HistoryPage("a1", 1), HistoryPage("a2", 2))), "b" to LocalHistory(listOf(HistoryPage("b1", 1))))
        val messages = mutableMapOf("a" to listOf(message(1)), "b" to listOf(message(2)))
        val cursors = mutableMapOf("a" to 5L, "b" to 6L)
        val loaded = mutableSetOf("a2", "b1")
        forgetOtherChats("a", history["a"], messages, cursors, loaded)
        assertEquals(setOf("a") to setOf("a"), messages.keys.toSet() to cursors.keys.toSet())
        assertEquals(setOf("a2"), loaded, "b's page is loaded again when somebody scrolls up there")
        forgetOtherChats("c", null, messages, cursors, loaded)
        assertTrue(messages.isEmpty() && cursors.isEmpty() && loaded.isEmpty())
    }

    @Test
    fun aRemovedReactionStaysRemovedForAnOlderMessage() {
        // Its page on the disk still says that ada reacted.
        val paged = message(1).copy(reactions = mapOf("ada" to "👍"))
        for (loaded in listOf(true, false)) {
            val before = mapOf(paged.eventIdHex to paged.reactions)
            val index = before.withReaction(paged.eventIdHex, "ada", null, known = if (loaded) setOf(paged.eventIdHex) else emptySet())
            val bundle = Json.decodeFromString<PersistedBetaBundle>(Json.encodeToString(PersistedBetaBundle(reactionIndex = mapOf("dm" to index))))
            assertEquals(emptyMap(), bundle.reactionIndex["dm"]?.get(paged.eventIdHex), "and not missing, which would show the old one")
        }
    }

    @Test
    fun aRemovedReactionStaysRemovedHoweverManyComeAfterIt() {
        val files = mutableMapOf<String, List<BetaMessage>>()
        fun save(bundle: PersistedBetaBundle) = bundle.withOlderMessagesInPages { _, messages -> "${files.size}".also { files[it] = messages } }
        fun PersistedBetaBundle.react(id: String, person: String, emoji: String?) =
            copy(reactionIndex = mapOf("g" to reactionIndex["g"].orEmpty().withReaction(id, person, emoji, known = emptySet())))
        fun chat(messages: List<BetaMessage>) = HaydnAppState(conversations = listOf(BetaConversation("g", "g", "Group", "", messages = messages)))
        var bundle = PersistedBetaBundle(appState = chat((1..800).map(::message))).react("m1", "ada", "👍").react("m2", "ada", "👍").react("m2", "bob", "👍")
        bundle = save(bundle)
        assertEquals(listOf(mapOf("ada" to "👍"), mapOf("ada" to "👍", "bob" to "👍")), files.getValue("0").take(2).map { it.reactions }, "the page has them too")
        bundle = bundle.react("m1", "ada", null).react("m2", "ada", null)
        for (n in 801..5_000) {
            bundle = bundle.react("m$n", if (n % 3 == 0) "ada" else "bob", "👍")
            val now = bundle.appState.conversations.single().messages + message(n)
            bundle = if (now.size < 750) bundle.copy(appState = chat(now)) else save(bundle.copy(appState = chat(now)))
        }
        val index = bundle.reactionIndex.getValue("g")
        assertEquals(MAX_REACTED_MESSAGES, index.size)
        assertEquals(listOf(emptyMap(), mapOf("bob" to "👍")), listOf(index["m1"], index["m2"]))
    }

    @Test
    fun aPageThatCannotBeReadIsTriedAgainAndDoesNotHideTheOthers() {
        val pages = (1..3).map { HistoryPage("p$it", it.toLong()) }
        var works = false
        val loaded = mutableSetOf("p3")
        fun load() = pages.loadPages(loaded, { if (it == "p2" && !works) null else listOf(message(it.drop(1).toInt())) }) { true }.also { loaded += it.files }
        assertEquals(listOf("m1"), load().messages.map { it.eventIdHex })
        assertEquals(false to setOf("p1", "p3"), load().reached to loaded, "it isn't taken for loaded")
        works = true
        assertEquals(listOf("m2"), load().messages.map { it.eventIdHex })
    }

    @Test
    fun aSearchFindsEverythingWhenAPageDisappearsInBetween() = runBlocking {
        var pages = listOf(HistoryPage("a", 10), HistoryPage("b", 20), HistoryPage("c", 20), HistoryPage("d", 30))
        val found = mutableListOf<String>()
        suspend fun search(start: Long, maxSteps: Int) = readInSteps(start, maxSteps, { false }, { at, read ->
            val next = pages.nextAfter(at)
            if (next.isEmpty()) null else if (!read) SearchStep(null, at) else SearchStep(next.map { message(0).copy(eventIdHex = it.file) }, next.first().newestAtMs)
        }) { part -> found += part.map { it.eventIdHex } }
        val at = search(0, 1)
        pages = pages.drop(1)
        assertNull(search(at!!, 10))
        assertEquals(listOf("a", "b", "c", "d"), found)
    }

    @Test
    fun aChatThatGrewHereNeedsNothingFromTheSdk() {
        fun save(bundle: PersistedBetaBundle) = bundle.withOlderMessagesInPages { _, _ -> "page" }
        fun chat(upTo: Int) = HaydnAppState(conversations = listOf(BetaConversation("dm", "dm", "Ada", "ada", messages = (1..upTo).map { message(it).copy(coppiceCursor = it + 2L) })))
        fun PersistedBetaBundle.from() = localHistory["dm"]?.sdkUpTo
        var bundle = PersistedBetaBundle(conversationMeta = mapOf("dm" to ConversationCryptoMeta("dm", isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = "ada", messageCursor = 802)))
        for (upTo in listOf(100, 300, 499, 600, 800)) bundle = save(bundle.copy(appState = chat(upTo)))
        assertEquals(2L, bundle.from())
        assertEquals(802L, save(PersistedBetaBundle(conversationMeta = bundle.conversationMeta, appState = chat(800))).from(), "an older version may have left some there")
    }

    @Test
    fun aSearchReadsOneStepAtATimeAndGoesOnWhereItStopped() = runBlocking {
        val pages = List(5) { listOf(message(it).copy(eventIdHex = "p$it")) }
        val turn = Mutex()
        val log = mutableListOf<String>()
        var unreadable = -1L
        suspend fun search(start: Long, maxSteps: Int, enough: Int = Int.MAX_VALUE): Pair<Long?, List<String>> {
            val found = mutableListOf<String>()
            val next = readInSteps(start, maxSteps, { found.size >= enough }, { at, read ->
                turn.withLock {
                    log += "step $at"
                    if (at == 1L) launch { turn.withLock { log += "message sent" } }
                    if (at >= pages.size) null else if (!read || at == unreadable) SearchStep(null, at) else SearchStep(pages[at.toInt()], at + 1)
                }.also { yield() }
            }) { part -> found += part.map { it.eventIdHex } }
            return next to found
        }
        assertEquals(null to listOf("p0", "p1", "p2", "p3", "p4"), search(0, 10))
        assertEquals(listOf("step 0", "step 1", "message sent", "step 2"), log.take(4), "nobody waits for the whole search")
        assertEquals(3L to listOf("p0", "p1", "p2"), search(0, 3))
        assertEquals(null to listOf("p3", "p4"), search(3, 2), "exactly all of them, so there is nothing to go on with")
        assertEquals(2L to listOf("p0", "p1"), search(0, 10, enough = 2))
        unreadable = 1
        assertEquals(1L to listOf("p0"), search(0, 10), "never a silent gap")
    }
}
