package chat.haydn.shared

import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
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

    /** Three people sent the longest messages there are, and one chat is an ordinary one. */
    @Test
    fun longMessagesDoNotMakeTheStateTooLarge() {
        val files = mutableMapOf<String, List<BetaMessage>>()
        fun save(bundle: PersistedBetaBundle) = bundle.withOlderMessagesInPages { chat, messages -> "$chat ${files.size}".also { files[it] = messages } }
        fun chat(id: String, count: Int, text: String) = BetaConversation(id, id, id, id, messages = (1..count).map { message(it).copy(text = text, coppiceCursor = it + 2L) })
        val long = "x".repeat(28 * 1024)
        val chats = List(3) { chat("long $it", 400, long) } + chat("short", 400, "Hi")
        var bundle = save(PersistedBetaBundle(appState = HaydnAppState(conversations = chats)))
        fun PersistedBetaBundle.kept(id: String) = appState.conversations.first { it.id == id }.messages
        assertTrue(Json.encodeToString(bundle).length < 20_000_000)
        assertEquals(400, bundle.kept("short").size)
        for (chat in chats) {
            val inPages = bundle.localHistory[chat.id]?.pages.orEmpty().flatMap { files.getValue(it.file) }
            assertEquals(chat.messages, inPages + bundle.kept(chat.id))
        }
        assertEquals(2L, bundle.localHistory["long 0"]?.sdkUpTo, "nothing older is anywhere else")

        // The next messages don't get a page each.
        val before = files.size
        for (n in 401..430) bundle = save(bundle.copy(appState = bundle.appState.copy(conversations = bundle.appState.conversations.map { if (it.id == "long 0") it.copy(messages = it.messages + message(n).copy(text = long)) else it })))
        assertTrue(files.size - before <= 1, "${files.size - before} pages")
    }

    /** No chat is long, but together they are many times what a phone can hold in memory. */
    @Test
    fun manyShortChatsWithLongMessagesDoNotMakeTheStateTooLarge() {
        val files = mutableMapOf<String, List<BetaMessage>>()
        fun save(bundle: PersistedBetaBundle) = bundle.withOlderMessagesInPages { chat, messages -> "$chat ${files.size}".also { files[it] = messages } }
        // As many bytes as there can be in one message.
        val long = "\u738b".repeat(28 * 1024 / 3)
        val chats = List(50) { chat -> BetaConversation("$chat", "$chat", "$chat", "$chat", messages = (1..90).map { message(it).copy(text = long) }) }
        var bundle = save(PersistedBetaBundle(appState = HaydnAppState(conversations = chats)))
        assertTrue(Json.encodeToString(bundle).encodeToByteArray().size < 20_000_000)
        for (chat in chats) {
            val kept = bundle.appState.conversations.first { it.id == chat.id }.messages
            assertTrue(kept.isNotEmpty())
            assertEquals(chat.messages, bundle.localHistory[chat.id]?.pages.orEmpty().flatMap { files.getValue(it.file) } + kept)
        }
        val before = files.size
        bundle = save(bundle.copy(appState = bundle.appState.copy(conversations = bundle.appState.conversations.map { it.copy(messages = it.messages + message(91).copy(text = long)) })))
        assertEquals(before, files.size, "a new message doesn't write a page every time")
    }

    @Test
    fun theLengthOfATextIsWhatJsonMakesOfIt() {
        for (c in '\u0000'..'\u007f') assertEquals(Json.encodeToString("$c").length - 2L, "$c".savedLength, "character ${c.code}")
        for (text in listOf("\u738b", "\ud83d\ude00", "\u00e9")) assertTrue(text.savedLength >= text.encodeToByteArray().size)
    }

    /** What looks short here can be long once it is saved: control characters, and everything around a file. */
    @Test
    fun nobodyCanMakeTheStateLargerThanItLooks() {
        val text = message(1).copy(text = "\u0000".repeat(5_000))
        val file = message(1).copy(text = null, senderName = "\"".repeat(64), fileName = "\"".repeat(255), fileMimeType = "\u0001".repeat(128),
            mediaMirrors = List(4) { "https://${"m".repeat(100)}$it.example" })
        for ((long, chats, each) in listOf(Triple(text, 5, 400), Triple(file, 30, 700))) {
            val bundle = PersistedBetaBundle(appState = HaydnAppState(conversations = List(chats) { chat ->
                BetaConversation("$chat", "$chat", "$chat", "$chat", messages = (1..each).map { long.copy(eventIdHex = "m$it", createdAtMs = it.toLong()) })
            })).withOlderMessagesInPages { _, _ -> "page" }
            assertTrue(Json.encodeToString(bundle).length < 20_000_000)
        }
    }

    @Test
    fun onlyWhatIsSettledMakesRoom() {
        val all = (1..9).map { message(it).copy(text = "x".repeat(1_000)) }
        assertEquals(listOf("m9"), splitForHistory(all, room = 10).kept.map { it.eventIdHex }, "the newest always stays")
        fun kept(second: BetaMessage) = splitForHistory(listOf(all[0], second) + all.drop(2), room = 10).kept.map { it.eventIdHex }
        val stopped = all[1].copy(delivery = BetaDeliveryStatus.QUARANTINED_REVOKED)
        assertEquals(listOf("m2", "m9"), kept(all[1].copy(delivery = BetaDeliveryStatus.QUEUED_OFFLINE)))
        assertEquals(listOf("m2", "m9"), kept(stopped.copy(notSentTo = listOf("bob"), copiesWaiting = true)))
        assertEquals(listOf("m9"), kept(stopped.copy(notSentTo = listOf("bob"))), "nothing changes any more in a stopped chat")
    }

    @Test
    fun aStateWithoutItsWitnessIsNotTakenForANewPhone() {
        assertTrue(hasLostItsWitness(listOf("state.lock", "state.g7.0123456789abcdef.enc"), hasKey = true))
        assertTrue(hasLostItsWitness(listOf("state.g7.enc"), hasKey = true))
        // The first save was cut off, or everything is being erased.
        assertFalse(hasLostItsWitness(listOf("state.lock", "state.g2.0123456789abcdef.enc", "history.a.enc"), hasKey = true))
        assertFalse(hasLostItsWitness(listOf("state.g7.0123456789abcdef.enc"), hasKey = false))
        assertFalse(hasLostItsWitness(listOf("state.lock", "state.g3.tmp.00ff"), hasKey = true))
    }

    @Test
    fun historySavedByAnOlderVersionStillLoads() {
        assertEquals(LocalHistory(hiddenEventIds = listOf("m1")), Json.decodeFromString("""{"pages":[],"hiddenEventIds":["m1"]}"""))
    }

    @Test
    fun onlyTheOpenChatsKeepTheirOlderMessagesInMemory() {
        val chats = listOf("open", "vault 1", "vault 2")
        val history = chats.associateWith { LocalHistory(listOf(HistoryPage("$it 1", 1), HistoryPage("$it 2", 2))) }
        val messages = chats.associateWithTo(mutableMapOf()) { listOf(message(1)) }
        val cursors = chats.associateWithTo(mutableMapOf()) { 5L }
        val loaded = mutableSetOf("open 2", "vault 1 2", "vault 2 2")
        forgetOtherChats(setOf("open", "vault 2"), history, messages, cursors, loaded)
        assertEquals(setOf("open", "vault 2") to setOf("open", "vault 2"), messages.keys.toSet() to cursors.keys.toSet())
        assertEquals(setOf("open 2", "vault 2 2"), loaded, "the other vault's page is loaded again when somebody scrolls up there")
        forgetOtherChats(setOf("new"), history, messages, cursors, loaded)
        assertTrue(messages.isEmpty() && cursors.isEmpty() && loaded.isEmpty())
    }

    @Test
    fun aRemovedReactionStaysRemovedForAnOlderMessage() {
        // Its page on the disk still says that ada reacted.
        val paged = message(1).copy(reactions = mapOf("ada" to "👍"))
        for (older in listOf(mapOf("dm" to listOf(paged)), emptyMap())) {
            val bundle = PersistedBetaBundle().withReaction("dm", paged.eventIdHex, "ada", null, older)
            val restarted = Json.decodeFromString<PersistedBetaBundle>(Json.encodeToString(bundle))
            assertEquals(emptyMap(), paged.reactions.changedBy(restarted.reactionIndex["dm"]?.get(paged.eventIdHex)))
        }
    }

    @Test
    fun reactionsToOlderMessagesStayAsTheyAreHoweverManyComeAfterThem() {
        val files = mutableMapOf<String, List<BetaMessage>>()
        fun write(messages: List<BetaMessage>) = "${files.size}".also { files[it] = messages }
        fun save(bundle: PersistedBetaBundle) = bundle.withReactionsInPages({ _, file -> files[file] }, { _, messages -> write(messages) })
            .withOlderMessagesInPages { _, messages -> write(messages) }
        fun PersistedBetaBundle.shown() =
            (localHistory["g"]?.pages.orEmpty().flatMap { files.getValue(it.file) } + appState.conversations.single().messages)
                .associate { it.eventIdHex to it.reactions.changedBy(reactionIndex["g"]?.get(it.eventIdHex)) }
        fun PersistedBetaBundle.react(id: String, person: String, emoji: String?) = withReaction("g", id, person, emoji, older = emptyMap())
        val chat = BetaConversation("g", "g", "Group", "", messages = (1..4_000).map(::message))
        var bundle = save(PersistedBetaBundle(appState = HaydnAppState(conversations = listOf(chat))).react("m1", "ada", "👍").react("m2", "ada", "👍").react("m2", "bob", "👍"))
        assertEquals(emptyMap(), bundle.reactionIndex["g"], "the page has them now")
        bundle = bundle.react("m1", "bob", "❤️").react("m2", "ada", null)
        for (n in 3..3_300) bundle = save(bundle.react("m$n", "cem", "🎉"))
        assertEquals(mapOf("ada" to "👍", "bob" to "❤️"), bundle.shown()["m1"])
        bundle = bundle.react("m1", "ada", null).react("m2", "ada", "😂")
        for (n in 1..3_000) bundle = save(bundle.react("made up $n", "mallory", "👍"))
        val shown = Json.decodeFromString<PersistedBetaBundle>(Json.encodeToString(bundle)).shown()
        assertEquals(listOf(mapOf("bob" to "❤️"), mapOf("bob" to "👍", "ada" to "😂")), listOf(shown["m1"], shown["m2"]))
        assertTrue((3..3_300).all { shown["m$it"] == mapOf("cem" to "🎉") })
        assertTrue(bundle.reactionIndex.getValue("g").size <= MAX_REACTIONS_APART)
    }

    @Test
    fun aReactionWaitsForAPageThatCannotBeReadNow() {
        val pages = mutableMapOf("a" to listOf(message(1)))
        var broken = true
        var reads = 0
        val waiting = mutableMapOf<String, Int>()
        fun save(bundle: PersistedBetaBundle) =
            bundle.withReactionsInPages({ _, file -> reads++; if (broken) null else pages[file] }, { _, messages -> "b".also { pages[it] = messages } }, waiting)
        var bundle = PersistedBetaBundle(localHistory = mapOf("g" to LocalHistory(listOf(HistoryPage("a", 1)))))
        for (id in listOf("m1") + List(MAX_REACTIONS_APART) { "made up $it" }) bundle = bundle.withReaction("g", id, "ada", "👍", older = emptyMap())
        repeat(50) { bundle = save(bundle) }
        assertEquals(1, reads, "not with every save")
        (0..MAX_REACTIONS_APART).fold(bundle) { now, n -> save(now.withReaction("g", "more $n", "ada", "👍", older = emptyMap())) }
        assertEquals(2, reads, "but when many more have come")
        broken = false
        waiting.clear() // The app was started again.
        bundle = save(bundle)
        assertEquals(mapOf("ada" to "👍"), pages.getValue("b").single().reactions)
        assertEquals(MAX_REACTIONS_APART / 2, bundle.reactionIndex.getValue("g").size)
    }

    @Test
    fun aReplyQuotesALoadedOlderMessage() {
        val chat = BetaConversation("dm", "dm", "Ada", "ada", messages = listOf(message(9)))
        val bundle = PersistedBetaBundle(appState = HaydnAppState(conversations = listOf(chat)), localHistory = mapOf("dm" to LocalHistory(hiddenEventIds = listOf("m2"))))
        val older = mapOf("dm" to listOf(message(1), message(2), message(3).copy(expiresAtMs = 50)))
        assertEquals(listOf("Text 9", "Text 1", null, "Text 3"), listOf("m9", "m1", "m2", "m3").map { bundle.quotedMessage("dm", it, older, nowMs = 49)?.text })
        assertNull(bundle.quotedMessage("dm", "m3", older, nowMs = 50))
    }

    @Test
    fun openingTheSameChatAgainChangesNothing() {
        val chats = listOf("a", "b").map { BetaConversation(it, it, it, it, isLocalCoppiceBacked = it == "a") }
        val open = PersistedBetaBundle(appState = HaydnAppState(conversations = chats)).withOpenChat("a")
        assertTrue(open.appState.activeConversationId == "a" && open.appState.realCoppiceEncryptionActive)
        assertEquals(open, open.withOpenChat("a"), "nothing to write")
        assertTrue(!open.withOpenChat("b").appState.realCoppiceEncryptionActive)
        // The disk still has the chat before it.
        assertEquals(open, open.withOpenChat("b").stillOpen("a"))
        for (none in listOf(null, "gone")) assertEquals(open, open.stillOpen(none))
    }

    @Test
    fun aChatIsOnlyPutTogetherAgainWhenItChangesOrSomethingInItDisappears() {
        val shown = ShownChats()
        val quiet = BetaConversation("quiet", "quiet", "Ada", "ada", messages = listOf(message(1).copy(expiresAtMs = 100), message(2), message(3).copy(replyPreviewText = "Text 1", replyExpiresAtMs = 200)))
        var busy = BetaConversation("busy", "busy", "Bob", "bob")
        val built = mutableListOf<String>()
        fun at(nowMs: Long, name: String = "Ada") = shown.of(listOf(quiet, busy), nowMs, { listOf(it, name) }) { it.also { chat -> built += chat.id } }
        at(1)
        built.clear()
        repeat(5) { n -> busy = busy.copy(messages = busy.messages + message(n)); assertEquals(3, at(99).first().messages.size) }
        assertEquals(List(5) { "busy" }, built)
        assertEquals(listOf("m2", "m3"), at(100).first().messages.map { it.eventIdHex }, "right when it disappears")
        assertEquals("Text 1", at(199).first().messages.last().replyPreviewText)
        assertNull(at(200).first().messages.last().replyPreviewText)
        built.clear()
        at(201, name = "Ada B.")
        assertEquals(listOf("quiet", "busy"), built)
    }

    @Test
    fun onlyWhatTheStateNeedsStaysInItsFolder() {
        val dir = Files.createTempDirectory("state").toFile()
        try {
            fun add(vararg names: String) = names.forEach { File(dir, it).writeText("x") }
            fun left() = dir.list()!!.toSet()
            val folder = StateFolder(dir, HistoryPageFiles(dir, "state"))
            add("state.lock", "other.tmp", "state.g1.aa.enc", "state.g2.bb.enc", "state.g2.tmp.0123456789abcdef", "state.g3.tmp.00ff", "history.a.enc", "history.b.enc")
            folder.keepOnly("state.g2.bb.enc", setOf("history.a.enc"))
            assertEquals(setOf("state.lock", "other.tmp", "state.g2.bb.enc", "history.a.enc"), left())

            add("state.g3.cc.enc", "history.new.enc")
            folder.keepOnly("state.g3.cc.enc", setOf("history.a.enc"))
            assertEquals(setOf("state.lock", "other.tmp", "state.g3.cc.enc", "history.a.enc", "history.new.enc"), left(), "it only looks for others when there may be some")

            folder.mayHoldOthers()
            folder.keepOnly("state.g3.cc.enc", setOf("history.a.enc"))
            assertEquals(setOf("state.lock", "other.tmp", "state.g3.cc.enc", "history.a.enc"), left())

            add("state.g4.dd.enc", "history.c.enc")
            folder.keepOnly("state.g4.dd.enc", setOf("history.c.enc"))
            assertEquals(setOf("state.lock", "other.tmp", "state.g4.dd.enc", "history.c.enc"), left(), "a page that was replaced goes too")

            // Something in a folder keeps it from being deleted, as a full or damaged disk would.
            val stuck = File(dir, "state.g4.old.enc").apply { mkdir() }
            File(stuck, "x").writeText("x")
            folder.mayHoldOthers()
            folder.keepOnly("state.g4.dd.enc", setOf("history.c.enc"))
            assertTrue(stuck.exists())
            File(stuck, "x").delete()
            folder.keepOnly("state.g4.dd.enc", setOf("history.c.enc"))
            assertTrue(!stuck.exists(), "what couldn't be deleted is tried again")
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun aPageThatCannotBeReadIsTriedAgainAndDoesNotHideTheOthers() {
        val pages = (1..3).map { HistoryPage("p$it", it.toLong()) }
        var works = false
        val loaded = mutableSetOf("p3")
        fun load() = pages.loadNext(loaded) { if (it == "p2" && !works) null else listOf(message(it.drop(1).toInt())) }?.also { loaded += it.file }
        assertEquals(listOf("m1"), load()?.messages?.map { it.eventIdHex })
        assertNull(load())
        assertEquals(setOf("p1", "p3"), loaded, "it isn't taken for loaded")
        works = true
        assertEquals(listOf("m2"), load()?.messages?.map { it.eventIdHex })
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
    fun aSearchKnowsWhetherAPageIsStillDamaged() {
        val unread = mutableSetOf<String>()
        var page: List<BetaMessage>? = null
        fun read() = readOrSkip("p", unread) { page }
        assertNull(read(), "it is tried once more")
        assertEquals(emptyList(), read())
        assertEquals(setOf("p"), unread)
        page = listOf(message(1))
        assertEquals(page, read())
        assertTrue(unread.isEmpty())
    }

    @Test
    fun aSearchGetsPastRowsThatTheSdkCannotRead() = runBlocking {
        val unread = mutableSetOf<String>()
        val broken = 32L until 96L
        val found = mutableListOf<String>()
        var incomplete = false
        suspend fun search(start: Long) = readInSteps(start, 64, { false }, { at, _ ->
            if (at >= 200) null
            else sdkStep("dm", at, upTo = 200, unread) {
                if (at in broken) error("damaged")
                val rows = (at + 1..minOf(at + SDK_ROWS, 150L)).map { message(it.toInt()) }
                rows to (rows.lastOrNull()?.createdAtMs ?: at)
            }.also { incomplete = incomplete || it.incomplete }
        }) { part -> found += part.map { it.eventIdHex } }
        assertEquals(32L, search(0), "it is tried once more")
        assertFalse(incomplete)
        assertNull(search(32))
        assertTrue(incomplete)
        assertEquals(((1..32) + (97..150)).map { "m$it" }, found)
    }

    @Test
    fun messagesDisappearFromTheScreenWithoutASync() = runBlocking {
        val now = PlatformCrypto.nowEpochMillis()
        val messages = listOf(message(1).copy(expiresAtMs = now + 200), message(2).copy(replyToEventIdHex = "m1", replyPreviewText = "Text 1", replyExpiresAtMs = now + 200),
            message(3).copy(replyToEventIdHex = "old", replyPreviewText = "Old", replyExpiresAtMs = now + 300), message(4).copy(expiresAtMs = now + 60_000))
        val state = MutableStateFlow(HaydnAppState(conversations = listOf(BetaConversation("dm", "dm", "Ada", "ada", messages = messages))))
        val hiding = launch { state.hideExpired() }
        val shown = withTimeout(10_000) { state.first { app -> app.conversations.single().messages.none { it.replyPreviewText != null } } }
        hiding.cancel()
        assertEquals(listOf("m2", "m3", "m4"), shown.conversations.single().messages.map { it.eventIdHex })
        assertTrue(PlatformCrypto.nowEpochMillis() >= now + 300)
    }

    @Test
    fun messagesWithTheSameTimeKeepTheirOrderHoweverTheyAreLoaded() {
        val (first, second, third) = (1..9).map { message(it).copy(createdAtMs = 5) }.chunked(3)
        val scrolled = third.withOlder(listOf(second)).withOlder(listOf(first))
        assertEquals(first + second + third, scrolled)
        assertEquals(scrolled, third.withOlder(listOf(second, first)), "a search result loads several at once")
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
