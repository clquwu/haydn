package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class GroupDeliveryTest {
    private fun bundle(status: BetaDeliveryStatus) = PersistedBetaBundle(
        appState = HaydnAppState(
            conversations = listOf(
                BetaConversation("g", "g", "Group", "", isGroup = true, messages = listOf(
                    BetaMessage("m", fromMe = true, senderName = null, text = "Hi", createdAtMs = 1, timeLabel = "", delivery = status),
                )),
            ),
        ),
    )
    private fun PersistedBetaBundle.message() = appState.conversations.single().messages.single()
    private fun PersistedBetaBundle.status() = message().delivery

    @Test
    fun aNewChatDoesNotHideThatSomebodyLostThePhoneWithTheGroup() {
        fun meta(id: String, fenced: Boolean) = ConversationCryptoMeta(
            groupIdHex = id, isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = "ada", enrollmentComplete = true, egressFenced = fenced,
            me = testMe, peerSide = "side", peerDeviceIdHex = "phone",
        )
        fun event(group: String) = WaitingGroupEvent(group, "event-$group", "", GROUP_KEYS)
        fun bundle(fenced: Boolean) = PersistedBetaBundle(
            appState = HaydnAppState(
                meAccountIdHex = "me",
                conversations = listOf(BetaConversation("dm", "dm", "Ada", "ada")) +
                    listOf("hers", "mine", "other").map { BetaConversation(it, it, it, "", isGroup = true) },
            ),
            conversationMeta = mapOf("dm" to meta("dm", fenced)),
            smallGroups = mapOf(
                "hers" to SmallGroupMeta("hers", "Hers", "ada", listOf("ada", "me"), shared = testSecrets),
                "mine" to SmallGroupMeta("mine", "Mine", "me", listOf("me", "ada", "bob"), shared = testSecrets),
                "other" to SmallGroupMeta("other", "Other", "me", listOf("me", "bob"), shared = testSecrets),
            ),
            waitingGroupEvents = mapOf("ada" to listOf(event("mine")), "bob" to listOf(event("mine"))),
        )
        val replaced = bundle(fenced = false).withoutLostPhone("ada")
        assertTrue(replaced.smallGroups.values.none { it.ownerLostReadOnly } && replaced.appState.conversations.none { it.isReadOnlyArchive }, "there is a chat with the new phone")

        val after = bundle(fenced = true).withoutLostPhone("ada")
        assertEquals(listOf("hers"), after.smallGroups.filterValues { it.ownerLostReadOnly }.keys.toList())
        assertEquals(listOf("hers"), after.appState.conversations.filter { it.isReadOnlyArchive }.map { it.id })
        assertEquals(setOf("bob"), after.waitingGroupEvents.keys)
    }

    @Test
    fun onlyWhatCouldNotBeSavedIsReadAgain() = runBlocking {
        var failedSaves = 3
        var read = 0
        skipUnless({ failedSaves }) { read++; error("nonsense") }
        assertEquals(1, read, "nonsense is skipped and doesn't stop the chat")
        assertFailsWith<IllegalStateException> { skipUnless({ failedSaves }) { failedSaves++; error("the disk is full") } }
        assertFailsWith<CancellationException> { skipUnless({ failedSaves }) { throw CancellationException("locked") } }
        Unit
    }

    private fun timer(seconds: Int, atMs: Long, id: String) = HaydnEvent(eventIdHex = id.repeat(16), createdAtMs = atMs, kind = EventKind.DisappearingTimer(seconds))

    @Test
    fun twoTimerChangesAtTheSameMomentEndTheSameEverywhere() {
        val chat = BetaConversation("c", "c", "Ada", "ada")
        val mine = chat.withTimer(timer(60, 5, "aa")).withTimer(timer(3_600, 5, "bb"))
        val theirs = chat.withTimer(timer(3_600, 5, "bb")).withTimer(timer(60, 5, "aa"))
        assertEquals(3_600, mine.disappearingSeconds)
        assertEquals(mine, theirs)
        assertEquals(60, mine.withTimer(timer(60, 6, "01")).disappearingSeconds)
        val shown = mutableListOf<BetaConversation>()
        assertEquals(mine, mine.withTimer(timer(60, 4, "ff"), shown::add))
        assertEquals(emptyList(), shown, "a notice would say that messages disappear after another time")
        assertEquals(listOf(mine.withTimer(timer(0, 6, "01"), shown::add)), shown)
    }

    @Test
    fun everyPhoneEndsWithTheSameTimerWhateverItsClockSays() {
        val start = 1_800_000_000_000L
        val year = 365 * 86_400_000L
        class Phone(val aheadMs: Long) {
            var chat = BetaConversation("c", "c", "Trip", "", isGroup = true)
            fun change(seconds: Int, atMs: Long, id: String) =
                timer(seconds, chat.nextTimerAtMs(atMs + aheadMs), id).let { HaydnEvent.decode(it.encode()) }.also { chat = chat.withTimer(it) }
        }
        for (ahead in listOf(20 * 60_000L, -20 * 60_000L, 50 * year, -50 * year)) {
            val phones = listOf(Phone(ahead), Phone(0), Phone(-ahead / 100))
            // One after the other, each a second after the last one arrived.
            for (n in 0 until 9) {
                val event = phones[n % 3].change(60 * (n + 1), start + n * 1_000L, "0${9 - n}")
                phones.forEach { if (it !== phones[n % 3]) it.chat = it.chat.withTimer(event) }
                assertEquals(listOf(60 * (n + 1)), phones.map { it.chat.disappearingSeconds }.distinct(), "change $n, $ahead ms ahead")
            }
            // All of them without a connection. Then each phone gets the changes of the others in another order.
            val offline = phones.mapIndexed { n, phone -> listOf(phone.change(3_600, start + 20_000 + n, "a$n"), phone.change(7_200 + 60 * n, start + 30_000 - n, "b$n")) }
            phones.forEachIndexed { n, phone -> phone.chat = (offline.drop(n + 1) + offline.take(n)).flatten().fold(phone.chat) { chat, event -> chat.withTimer(event) } }
            assertEquals(1, phones.map { it.chat }.distinct().size, "$ahead ms ahead")
        }
    }

    @Test
    fun noTimerChangeIsTheLastOne() {
        var chat = BetaConversation("c", "c", "Ada", "ada")
        repeat(100) {
            chat = chat.withTimer(timer(3_600, Long.MAX_VALUE, "ff"))
            val next = timer(60, chat.nextTimerAtMs(1_800_000_000_000L), "01")
            chat = chat.withTimer(next)
            assertEquals(60, chat.disappearingSeconds)
        }
    }

    @Test
    fun theKeyOfAGroupOutlivesAFullQueue() {
        val key = WaitingGroupEvent("g", "key", "", GROUP_KEYS)
        val kept = limitWaiting(listOf(key) + (1..600).map { WaitingGroupEvent("g", "q$it", "", GROUP_ASK) })
        assertEquals(500, kept.size)
        assertEquals(key, kept.first())
        assertEquals("q600", kept.last().eventIdHex)
    }

    @Test
    fun theOutboxForgetsDisappearedTextOnceItIsNotNeeded() {
        fun draft(status: String, expires: Long?) = PersistedOutboxDraft(1, "e", "text", status, expiresAtMs = expires)
        val drafts = mapOf("c" to listOf(draft("uploaded", 5), draft("quarantined", 5), draft("queued", 5), draft("uploaded", 50), draft("uploaded", null)))
        assertEquals(listOf("", "", "text", "text", "text"), drafts.withoutExpiredText(10).getValue("c").map { it.eventBytesB64 })
    }

    /** Otherwise nothing could be sent to anybody once a contact with many waiting messages has a new phone. */
    @Test
    fun aStoppedChatTakesNoRoomInTheOutbox() {
        fun drafts(status: String) = (1L..3L).map { PersistedOutboxDraft(it, "e$it", "text", if (it == 1L) "uploaded" else status) }
        fun meta(id: String, stopped: Boolean) = ConversationCryptoMeta(id, true, "", "", id, egressFenced = stopped, me = testMe, peerSide = "side", peerDeviceIdHex = "phone")
        val chat = BetaConversation("bob", "bob", "Bob", "bob", messages = listOf(
            BetaMessage("e2", fromMe = true, senderName = null, text = "Hi", createdAtMs = 1, timeLabel = "", delivery = BetaDeliveryStatus.QUARANTINED_REVOKED),
        ))
        val state = PersistedBetaBundle(
            conversationMeta = mapOf("bob" to meta("bob", stopped = true), "carol" to meta("carol", stopped = false)),
            outboxDrafts = mapOf("bob" to drafts("quarantined"), "carol" to drafts("queued")),
            appState = HaydnAppState(conversations = listOf(chat)),
        )
        val next = state.withoutStoppedText()
        assertEquals(drafts("quarantined").map { it.copy(eventBytesB64 = "") }, next.outboxDrafts["bob"])
        assertEquals(drafts("queued"), next.outboxDrafts["carol"])
        assertEquals(state.appState, next.appState, "the user still sees what wasn't sent")
        assertEquals(next, next.withoutStoppedText())
    }

    @Test
    fun whatDisappearedBeforeItWasSentLeavesTheOutbox() {
        fun draft(n: Long, status: String, expires: Long?) = PersistedOutboxDraft(n, "e$n", "text", status, expiresAtMs = expires)
        val timer = draft(1, "queued", null)
        val sent = draft(2, "uploaded", 5)
        val later = draft(3, "prepared", 50)
        val full = PersistedBetaBundle(
            outboxDrafts = mapOf(dm to listOf(timer, sent, later) + (4L..256L).map { draft(it, if (it % 2 == 0L) "queued" else "prepared", 10) }),
        )
        fun gone(nowMs: Long) = full.outboxDrafts.getValue(dm).filter { it.disappearedWaiting(nowMs) }
        assertEquals(emptyList(), gone(nowMs = 9))
        val gone = gone(nowMs = 10)
        assertEquals((4L..256L).toList(), gone.map { it.sequence })
        // The SDK has sent the last one already.
        assertEquals(listOf(timer, sent, later, gone.last()), full.withoutSends(dm, gone.dropLast(1)).outboxDrafts[dm])
    }

    @Test
    fun aMessageNeverOvertakesAnEarlierOneButDoesNotWaitForEver() = runBlocking {
        val queue = listOf(2L, 1L, 3L).map { PersistedOutboxDraft(it, "e$it", "", "queued") }
        val holdUps = HoldUps(mostTries = 3)
        suspend fun round(vararg fails: String) = buildList {
            queue.sendInOrder { draft ->
                add(draft.eventIdHex)
                holdUps.holds(draft.eventIdHex, SendTry(BetaDeliveryStatus.QUEUED_OFFLINE, "id".takeIf { draft.eventIdHex !in fails }).isNotEncrypted)
            }
        }
        assertEquals(listOf("e1"), round("e1"))
        assertEquals(listOf("e1", "e2", "e3"), round(), "encrypted ones hold nothing up, the SDK sends them in order")
        assertEquals(0, holdUps.size, "nothing is remembered about what got through")
        repeat(3) { assertEquals(listOf("e1"), round("e1")) }
        assertEquals(listOf("e1", "e2", "e3"), round("e1"), "it never works")
        assertEquals(listOf("e1", "e2"), round("e1", "e2"), "the next one gets its own tries")
        holdUps.keepOnly { setOf("e2") }
        assertEquals(1, holdUps.size, "e1 disappeared")
    }

    @Test
    fun aLongQueueLeavesRoomForOthersAndKeepsItsOrder() = runBlocking {
        val queue = (1L..25L).map { PersistedOutboxDraft(it, "e$it", "", "queued") }.shuffled()
        val turns = mutableListOf<List<Long>>()
        var after: Long? = null
        // Those that wait although they were tried are not in the way of the next turn.
        do {
            val turn = mutableListOf<Long>()
            after = queue.sendInOrder(after) { turn += it.sequence; false }
            turns += turn
        } while (after != null)
        assertEquals(listOf(10, 10, 5), turns.map { it.size })
        assertEquals((1L..25L).toList(), turns.flatten())
        assertEquals(null, queue.sendInOrder { it.sequence == 10L }, "the others have to wait for it")
        assertEquals(null, queue.take(10).sendInOrder { false })
    }

    @Test
    fun onlyCallsOvertakeWhatWaits() {
        fun overtakes(kind: EventKind) = HaydnEvent(eventIdHex = "ab", createdAtMs = 1, kind = kind).isForConnecting
        assertTrue(overtakes(EventKind.CallEnd("ab".repeat(16), "hangup")))
        assertEquals(emptyList(), listOf(EventKind.Text("Hi"), EventKind.GroupAsk("ab".repeat(32))).filter(::overtakes))
    }

    @Test
    fun whatWaitsBehindAnotherMessageSaysSo() {
        fun shown(status: String) = bundle(BetaDeliveryStatus.SENDING)
            .copy(outboxDrafts = mapOf("g" to listOf(PersistedOutboxDraft(1, "m", "", status)))).withWaitingShown("g").status()
        assertEquals(BetaDeliveryStatus.QUEUED_OFFLINE, shown("queued"))
        assertEquals(BetaDeliveryStatus.SENDING, shown("uploaded"))
    }

    @Test
    fun aLongQueueIsNotSavedAfterEveryMessage() {
        val saves = LateSaves()
        var now = 0L
        var saved = 0
        repeat(256) {
            now += 50
            if (!saves.mayWait(now)) {
                saves.saved()
                saved++
            }
        }
        assertEquals(6, saved)
        assertTrue(saves.isDue, "the rest is saved at the end")
        saves.saved()
        assertTrue(!saves.isDue && saves.mayWait(now + 60_000))
    }

    @Test
    fun onlySavingDecidesWhetherAMessageCountsAsSent() = runBlocking {
        var delivered = 0
        saveThenDeliver("m", {}) { delivered++; error("The server doesn't answer") }
        assertEquals(1, delivered)
        val uncertain = assertFailsWith<UncertainAdmissionException> {
            saveThenDeliver("m", { throw UncertainWitnessCommitException("Maybe saved") }) { delivered++ }
        }
        assertEquals("m", uncertain.eventIdHex, "so the app looks for it instead of offering to send it again")
        assertFailsWith<IllegalArgumentException> { saveThenDeliver("m", { throw IllegalArgumentException("Full") }) { delivered++ } }
        assertEquals(1, delivered)
    }

    private val dm = "dm"
    @Test
    fun archivingAChatStopsItsOutbox() {
        val chat = BetaConversation(dm, dm, "Ada", "ada", messages = listOf(
            BetaMessage("m", fromMe = true, senderName = null, text = "Hi", createdAtMs = 1, timeLabel = "", delivery = BetaDeliveryStatus.QUEUED_OFFLINE),
        ))
        val archived = PersistedBetaBundle(
            conversationMeta = mapOf(dm to ConversationCryptoMeta(dm, true, "", "", "ada", me = testMe, peerSide = "side", peerDeviceIdHex = "phone")),
            outboxDrafts = mapOf(dm to listOf(PersistedOutboxDraft(1, "l", "", "uploaded"), PersistedOutboxDraft(2, "m", "", "prepared"))),
            appState = HaydnAppState(conversations = listOf(chat)),
        ).withArchivedChat(dm)
        assertEquals(listOf("uploaded", "quarantined"), archived.outboxDrafts.getValue(dm).map { it.status })
        assertTrue(archived.conversationMeta.getValue(dm).egressFenced)
        assertEquals(BetaDeliveryStatus.QUARANTINED_REVOKED, archived.message().delivery)
        assertTrue(archived.appState.conversations.single().isReadOnlyArchive)
    }

    @Test
    fun aFailedArchiveChangesNothingAndAnUncertainOneAsksTheDisk() {
        var reloaded = 0
        assertFailsWith<IllegalStateException> { saveOrReload({ error("the disk is full") }, { reloaded++ }) { true } }
        assertEquals(0, reloaded)
        val uncertain = { throw UncertainWitnessCommitException("Maybe saved") }
        saveOrReload(uncertain, { reloaded++ }) { reloaded == 1 }
        assertFailsWith<UncertainWitnessCommitException> { saveOrReload(uncertain, { reloaded++ }) { false } }
        assertFailsWith<IllegalArgumentException>("nothing is sent until the disk could be read") {
            saveOrReload(uncertain, { throw IllegalArgumentException("locked") }) { true }
        }
        assertEquals(2, reloaded)
    }

    @Test
    fun everybodyWaitsForOneCopyAtMost() = runBlocking {
        val turn = Mutex()
        val done = mutableListOf<String>()
        sendInTurns(listOf("ada", "bob", "cleo")) { account ->
            turn.withLock {
                if (done.isEmpty()) launch { turn.withLock { done += "user" } }
                done += account
                done.count { it == account } < 2
            }
        }
        assertEquals(listOf("ada", "user", "bob", "cleo", "ada", "bob", "cleo"), done)
    }

    @Test
    fun aMemberWhoCannotBeReachedHoldsUpNobodyElse() = runBlocking {
        val sent = mutableListOf<String>()
        sendInTurns(listOf("ada", "bob", "cleo")) { member ->
            if (member == "ada") error("The outbox is full")
            sent += member
            sent.count { it == member } < 2
        }
        assertEquals(listOf("bob", "cleo", "bob", "cleo"), sent)
        assertFailsWith<CancellationException> { sendInTurns(listOf("ada", "bob")) { throw CancellationException("closed") } }
        Unit
    }

    @Test
    fun aGroupThatIsOneTooManyAppearsOnceThereIsRoom() {
        fun group(id: String) = SmallGroupMeta(id, "Group $id", "ada", listOf("ada", "me"), mapOf("ada" to "Ada", "me" to "Me"), shared = testSecrets)
        val ada = BetaConversation(dm, dm, "Ada", "ada")
        val empty = PersistedBetaBundle(appState = HaydnAppState(conversations = listOf(ada)))
        val full = (1..20).fold(empty) { state, n -> state.withNewGroup(group("g$n")) }
        assertEquals(20 to 0, full.smallGroups.size to full.heldGroups.size)
        val held = full.withNewGroup(group("g21"))
        assertEquals(full.copy(heldGroups = listOf(group("g21"))), held)
        val json = Json { ignoreUnknownKeys = true }
        assertEquals(held.heldGroups, json.decodeFromString<PersistedBetaBundle>(json.encodeToString(held)).heldGroups)
        assertEquals(held, held.withHeldGroupsThatFit())

        // The chat with its owner says so, once, and never for a group that is there.
        val waiting = held.newlyHeld("g21", "ada", before = full)!!
        assertEquals(null, held.newlyHeld("g21", "ada", before = held))
        assertEquals(null, full.newlyHeld("g20", "ada", before = empty))
        assertEquals(null, held.newlyHeld("g21", "bob", before = full), "it isn't theirs")
        val notice = heldGroupNotice("e", "Ada", waiting, atMs = 5, timeLabel = "")
        assertEquals("Ada added you to the group “Group g21”. It appears here once you write in one of their other groups or leave one.", notice.text)
        assertTrue(notice.isNotice && !notice.fromMe && notice.createdAtMs == 5L)

        val archived = held.withArchivedChat("g3").withHeldGroupsThatFit()
        assertEquals(emptyList(), archived.heldGroups)
        assertEquals("Group g21" to listOf("Ada", "Me"), archived.appState.conversations.first().let { it.title to it.memberNames })
        val mine = BetaMessage("mine", fromMe = true, senderName = null, text = "Hi", createdAtMs = 1, timeLabel = "")
        assertTrue("g21" in held.withOwnGroupMessage("g3", mine).withHeldGroupsThatFit().smallGroups)
        val gone = held.withArchivedChat(dm).withArchivedChat("g3").withHeldGroupsThatFit()
        assertEquals(20 to 0, gone.smallGroups.size to gone.heldGroups.size, "its owner is no contact any more")
        assertEquals(20, (21..50).fold(full) { state, n -> state.withNewGroup(group("g$n")) }.heldGroups.size)
    }

    @Test
    fun aGroupTheUserWroteInStaysAnswered() {
        val ids = (1..20).map { "g$it" }
        fun message(id: String, fromMe: Boolean, at: Long) =
            BetaMessage(id, fromMe = fromMe, senderName = null, text = "Hi", createdAtMs = at, timeLabel = "")
        val pages = mutableMapOf<String, List<BetaMessage>>()
        val invited = PersistedBetaBundle(
            smallGroups = ids.associateWith { SmallGroupMeta(it, it, "ada", listOf("ada", "me"), shared = testSecrets) },
            appState = HaydnAppState(conversations = ids.map { BetaConversation(it, it, it, "", isGroup = true) }),
        )
        fun PersistedBetaBundle.afterManyMore() = copy(
            appState = appState.copy(conversations = appState.conversations.map { chat ->
                chat.copy(messages = chat.messages + (1..750).map { message("m$it", fromMe = false, at = 1L + it) })
            }),
        ).withOlderMessagesInPages { chat, messages -> "$chat ${pages.size}".also { pages[it] = messages } }

        val answered = ids.fold(invited) { state, id -> state.withOwnGroupMessage(id, message("mine", fromMe = true, at = 1)) }.afterManyMore()
        assertTrue(answered.appState.conversations.all { chat -> chat.messages.none { it.fromMe } })
        assertEquals(false, answered.hasEnoughGroupsFrom("ada"))

        assertTrue(invited.afterManyMore().hasEnoughGroupsFrom("ada"))
    }

    @Test
    fun onlyWhatCanStillGoOutKeepsTheAppAsking() {
        fun canSend(status: String, fenced: Boolean) = PersistedBetaBundle(
            outboxDrafts = mapOf(dm to listOf(PersistedOutboxDraft(1, "l", "", "uploaded"), PersistedOutboxDraft(2, "m", "", status))),
        ).canStillSend(dm) { fenced }
        assertEquals(listOf(true, true, false, false), listOf("queued", "prepared", "quarantined", "uploaded").map { canSend(it, fenced = false) })
        assertEquals(listOf(false, false), listOf("queued", "quarantined").map { canSend(it, fenced = true) })
    }

    @Test
    fun tryingAgainWithoutAConnectionChangesNothing() {
        val waiting = (1..100L).map { PersistedOutboxDraft(it, "m$it", "", "queued") }
        val chat = BetaConversation(dm, dm, "Ada", "ada", messages = waiting.map {
            BetaMessage(it.eventIdHex, fromMe = true, senderName = null, text = "Hi", createdAtMs = 1, timeLabel = "", delivery = BetaDeliveryStatus.QUEUED_OFFLINE)
        })
        val state = PersistedBetaBundle(
            conversationMeta = mapOf(dm to ConversationCryptoMeta(dm, true, "", "", "ada", me = testMe, peerSide = "side", peerDeviceIdHex = "phone")),
            outboxDrafts = mapOf(dm to waiting),
            appState = HaydnAppState(conversations = listOf(chat)),
        )
        fun tried(n: Int, delivery: BetaDeliveryStatus, id: String? = null, reason: String? = null) =
            state.withDraftOutcome(dm, n + 1L, delivery, id, reason).withMessageOutcome(dm, chat.messages[n], delivery, id, nowMs = 1)
        for (n in waiting.indices) assertEquals(state, tried(n, BetaDeliveryStatus.QUEUED_OFFLINE), "so nothing is written")
        assertEquals("prepared", tried(4, BetaDeliveryStatus.QUEUED_OFFLINE, "id").outboxDrafts.getValue(dm)[4].status)
        val sent = tried(4, BetaDeliveryStatus.SENT_TO_RELAY, "id")
        assertEquals("uploaded" to BetaDeliveryStatus.SENT_TO_RELAY, sent.outboxDrafts.getValue(dm)[4].status to sent.appState.conversations.single().messages[4].delivery)
        val stopped = tried(4, BetaDeliveryStatus.QUARANTINED_REVOKED, reason = "revoked")
        assertTrue(stopped.conversationMeta.getValue(dm).egressFenced && stopped.outboxDrafts.getValue(dm).all { it.status == "quarantined" })
        assertTrue(stopped.appState.conversations.single().messages.all { it.delivery == BetaDeliveryStatus.QUARANTINED_REVOKED })
    }

    @Test
    fun whatArrivedInTheBackgroundIsReadOnceTheChatIsOnTheScreen() {
        val chat = BetaConversation(dm, dm, "Ada", "ada", unreadCount = 2, unreadIds = listOf("m", "n"))
        val state = PersistedBetaBundle(
            unnotifiedIncomingKeys = listOf("msg|dm|m", "msg|other|m"),
            appState = HaydnAppState(conversations = listOf(chat, chat.copy(id = "other"))),
        )
        val read = state.withChatRead(dm)
        assertEquals(listOf(0, 2), read.appState.conversations.map { it.unreadCount })
        assertEquals(listOf("msg|other|m"), read.unnotifiedIncomingKeys)
        assertEquals(read, read.withChatRead(dm), "nothing to write the second time")
    }

    @Test
    fun aUsernameThatIsGoneIsNotAskedForAllTheTime() {
        val day = 86_400_000L
        val request = PendingOutgoingHandleRequest("bob", "b", "Bob", requestId = "ab".repeat(32), createdAtMs = day, introProofJson = "{}", askedBy = testMe, me = testMe, replyKeyHex = "")
        assertTrue(request.isToSend(day))
        val later = request.triedInVain(day)
        assertEquals(false, later.isToSend(day + 60_000))
        assertTrue(later.isToSend(day + day / 4), "the username may be back")
        assertEquals(false, request.isToSend(32 * day), "no server keeps it for longer than 30 days")
        assertEquals(false, request.copy(submitted = true).isToSend(day))
    }
}
