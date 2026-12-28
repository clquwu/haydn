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
    private val event = WaitingGroupEvent("g", "m", "00")
    private fun bundle(status: BetaDeliveryStatus, vararg notSentTo: String) = PersistedBetaBundle(
        smallGroups = mapOf("g" to SmallGroupMeta("g", "Group", "me", listOf("me", "ada", "bob"))),
        appState = HaydnAppState(
            conversations = listOf(
                BetaConversation("g", "g", "Group", "", isGroup = true, messages = listOf(
                    BetaMessage("m", fromMe = true, senderName = null, text = "Hi", createdAtMs = 1, timeLabel = "", delivery = status, notSentTo = notSentTo.toList()),
                )),
            ),
        ),
    )
    private fun PersistedBetaBundle.message() = appState.conversations.single().messages.single()
    private fun PersistedBetaBundle.status() = message().delivery

    @Test
    fun aMessageIsOnlySentOnceEverybodyHasIt() {
        val sending = bundle(BetaDeliveryStatus.SENDING, "ada", "bob").withWaiting(listOf("ada", "bob"), event)
        val first = sending.withoutWaiting("ada", event).withGroupCopySent("g", "m", "ada")
        assertEquals(BetaDeliveryStatus.SENDING, first.status(), "bob's copy is still on its way")
        val settled = first.withSettledGroupMessages()
        assertEquals(BetaDeliveryStatus.SENT_TO_SOME, settled.status())
        assertEquals(listOf("bob"), settled.message().notSentTo)
        assertEquals(BetaDeliveryStatus.SENT_TO_RELAY, settled.withGroupCopySent("g", "m", "bob").status())
    }

    @Test
    fun aCopyCountsHoweverItWasSent() {
        val id = "ab".repeat(16)
        val group = "cd".repeat(32)
        val message = HaydnEvent(eventIdHex = id, createdAtMs = 1, kind = EventKind.Text("Hi"))
        fun copy(action: String) = HaydnEvent(
            eventIdHex = "ef".repeat(16), createdAtMs = 1,
            kind = EventKind.GroupSync(groupId = group, action = action, payloadJson = message.encode().toHexLower()),
        ).encode()
        val waiting = bundle(BetaDeliveryStatus.QUEUED_OFFLINE, "ada", "bob").let { b ->
            val chat = b.appState.conversations.single()
            b.copy(
                smallGroups = mapOf(group to b.smallGroups.getValue("g").copy(groupIdHex = group)),
                appState = b.appState.copy(conversations = listOf(chat.copy(id = group, messages = chat.messages.map { it.copy(eventIdHex = id) }))),
            )
        }
        val one = waiting.withCopySent(copy("message"), "ada")
        assertEquals(listOf("bob"), one.message().notSentTo)
        assertEquals(BetaDeliveryStatus.SENT_TO_RELAY, one.withCopySent(copy("message"), "bob").status())
        assertEquals(waiting, waiting.withCopySent(copy("call"), "ada"))
        assertEquals(waiting, waiting.withCopySent(message.encode(), "ada"))
    }

    @Test
    fun aPartlySentMessageKnowsWhetherCopiesAreOnTheirWay() {
        val some = bundle(BetaDeliveryStatus.SENDING, "ada", "bob").withWaiting(listOf("bob"), event).withGroupCopySent("g", "m", "ada").withSettledGroupMessages()
        assertEquals(BetaDeliveryStatus.SENT_TO_SOME to true, some.status() to some.message().copiesWaiting)
        assertEquals(false, some.withoutWaiting("bob", event).withSettledGroupMessages().message().copiesWaiting)
        assertEquals(false, some.withGroupCopySent("g", "m", "bob").message().copiesWaiting)
    }

    @Test
    fun aSettledMessageDoesNotReadTheOutboxAgain() {
        class Unread : Map<String, List<PersistedOutboxDraft>> by emptyMap() {
            override fun get(key: String): List<PersistedOutboxDraft>? = error("The outbox was read")
        }
        val bob = ConversationCryptoMeta(groupIdHex = "dm", isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = "bob")
        fun settle(waiting: Boolean) = bundle(BetaDeliveryStatus.SENDING, "ada", "bob").withGroupCopySent("g", "m", "ada").let { b ->
            val chat = b.appState.conversations.single()
            val message = chat.messages.single().copy(delivery = BetaDeliveryStatus.SENT_TO_SOME, copiesWaiting = waiting)
            b.copy(conversationMeta = mapOf("dm" to bob), outboxDrafts = Unread(), appState = b.appState.copy(conversations = listOf(chat.copy(messages = listOf(message)))))
        }.withSettledGroupMessages()
        assertEquals(BetaDeliveryStatus.SENT_TO_SOME, settle(waiting = false).status())
        assertFailsWith<IllegalStateException> { settle(waiting = true) }
    }

    @Test
    fun aGroupOnlyLosesItsOwnerWhenNoOtherChatWithThemIsLeft() {
        fun chat(id: String, archived: Boolean = false) = BetaConversation(id, id, "Ada", "ada", isReadOnlyArchive = archived)
        fun lost(vararg chats: BetaConversation) =
            PersistedBetaBundle(appState = HaydnAppState(conversations = chats.toList())).isOwnerLost("ada") { it == "old" }
        assertEquals(true, lost(chat("old")))
        assertEquals(true, lost(chat("old", archived = true), chat("older", archived = true)))
        assertEquals(false, lost(chat("old", archived = true), chat("new")))
        assertEquals(false, lost(chat("new")))
        assertEquals(false, lost())
    }

    @Test
    fun aNewChatDoesNotHideThatSomebodyLostThePhoneWithTheGroup() {
        fun meta(id: String, fenced: Boolean) = ConversationCryptoMeta(
            groupIdHex = id, isOwner = true, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = "ada", enrollmentComplete = true, egressFenced = fenced,
        )
        fun event(group: String) = WaitingGroupEvent(group, "event-$group", "00", null)
        fun bundle(fenced: Boolean) = PersistedBetaBundle(
            appState = HaydnAppState(
                conversations = listOf(BetaConversation("dm", "dm", "Ada", "ada")) +
                    listOf("hers", "mine", "other").map { BetaConversation(it, it, it, "", isGroup = true) },
            ),
            conversationMeta = mapOf("dm" to meta("dm", fenced)),
            smallGroups = mapOf(
                "hers" to SmallGroupMeta("hers", "Hers", "ada", listOf("ada", "me")),
                "mine" to SmallGroupMeta("mine", "Mine", "me", listOf("me", "ada", "bob")),
                "other" to SmallGroupMeta("other", "Other", "me", listOf("me", "bob")),
            ),
            waitingGroupEvents = mapOf("ada" to listOf(event("mine")), "bob" to listOf(event("mine"))),
        )
        val before = bundle(fenced = false)
        assertEquals(before, before.withoutLostPhone("ada"))

        val after = bundle(fenced = true).withoutLostPhone("ada")
        assertEquals(listOf("hers"), after.smallGroups.filterValues { it.ownerLostReadOnly }.keys.toList())
        assertEquals(listOf("hers"), after.appState.conversations.filter { it.isReadOnlyArchive }.map { it.id })
        assertEquals(mapOf("hers" to setOf("ada"), "mine" to setOf("ada"), "other" to emptySet()), after.smallGroups.mapValues { it.value.lostMembers })
        assertEquals(setOf("bob"), after.waitingGroupEvents.keys)

        // Nor does the server of their new chat get the group's files.
        fun recipients(bundle: PersistedBetaBundle) = bundle.copy(
            appState = bundle.appState.copy(meAccountIdHex = "me", conversations = bundle.appState.conversations.map { it.copy(peerAccountIdHex = "ada") }),
            conversationMeta = mapOf("dm" to meta("dm", fenced = false).copy(originOperatorUrl = "https://new.example")),
        ).mediaRecipients("mine")
        assertEquals(mapOf("ada" to setOf("https://new.example")), recipients(before))
        assertEquals(emptyMap(), recipients(after))
    }

    @Test
    fun aGroupThatWasInterruptedAtTheStartIsFinished() {
        fun early(group: String) = EarlyGroupEvent(group, "ada", "Ada", "00", createdAtMs = 1)
        val cut = bundle(BetaDeliveryStatus.SENDING).copy(earlyGroupEvents = listOf(early("g"), early("g"), early("not here yet")))
        assertEquals(setOf("g"), cut.newGroupsToFinish())
        assertEquals(setOf("g"), cut.copy(earlyGroupEvents = emptyList(), missedEarlyGroups = listOf("g", "h")).newGroupsToFinish())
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
    fun aFileSomebodyCannotFetchStaysMarkedWithTheirName() {
        // Nothing waits for bob, because no server of his has the file.
        val sent = bundle(BetaDeliveryStatus.SENDING, "ada", "bob").withWaiting(listOf("ada"), event)
            .withoutWaiting("ada", event).withGroupCopySent("g", "m", "ada").withSettledGroupMessages()
        assertEquals(BetaDeliveryStatus.SENT_TO_SOME, sent.status())
        val group = sent.smallGroups.getValue("g").copy(memberDisplayNames = mapOf("ada" to "Ada", "bob" to "Bob"))
        assertEquals("Not sent to Bob", listOf(sent.message()).withMissingNames(group).single().sentToSomeLabel())
    }

    @Test
    fun aMessageNobodyGotWaitsOrFails() {
        val queued = bundle(BetaDeliveryStatus.SENDING, "ada", "bob").withWaiting(listOf("ada"), event)
        assertEquals(BetaDeliveryStatus.QUEUED_OFFLINE, queued.withSettledGroupMessages().status())
        assertEquals(BetaDeliveryStatus.FAILED, queued.withoutWaiting("ada", event).withSettledGroupMessages().status())
    }

    @Test
    fun onlyItsOwnCopiesInTheOutboxKeepAGroupMessageWaiting() {
        fun settled(vararg events: ByteArray) = statesWhileSending()[1].copy(
            waitingGroupEvents = emptyMap(), outboxDrafts = mapOf(dm to events.mapIndexed { n, event -> draft(n + 1L, event) }),
        ).withSettledGroupMessages().groupMessage().delivery
        assertEquals(BetaDeliveryStatus.QUEUED_OFFLINE, settled(copyFor(groupId)))
        val privateMessage = HaydnEvent(eventIdHex = messageId, createdAtMs = 1, kind = EventKind.Text("Hi")).encode()
        assertEquals(BetaDeliveryStatus.FAILED, settled(privateMessage, copyFor(groupId, id = "ba".repeat(16)), copyFor("dc".repeat(32)), copyFor(groupId, "call")))
    }

    @Test
    fun messagesFromAnOlderVersionStillBecomeSent() {
        val old = bundle(BetaDeliveryStatus.QUEUED_OFFLINE)
        assertEquals(BetaDeliveryStatus.QUEUED_OFFLINE, old.withSettledGroupMessages().status())
        assertEquals(BetaDeliveryStatus.SENT_TO_RELAY, old.withGroupCopySent("g", "m", "ada").status())
    }

    @Test
    fun theInviteToTheGroupOutlivesAFullQueue() {
        val invite = WaitingGroupEvent("g", "invite", "", action = GROUP_CREATE)
        val many = (1..600).map { WaitingGroupEvent("g", "m$it", "00") }
        val kept = limitWaiting(listOf(invite) + many)
        assertEquals(500, kept.size)
        assertEquals(invite, kept.first())
        assertEquals("m600", kept.last().eventIdHex)
        val large = limitWaiting(listOf(invite) + (1..10).map { WaitingGroupEvent("g", "l$it", "0".repeat(90_000)) })
        assertEquals(listOf("invite", "l6", "l7", "l8", "l9", "l10"), large.map { it.eventIdHex })
    }

    @Test
    fun oneSenderCannotPushOutTheEarlyMessagesOfOthers() {
        fun early(n: Int, sender: String, payload: String = "00") = EarlyGroupEvent("g", sender, sender, payload, n.toLong(), receivedAtMs = n.toLong())
        var kept = listOf(early(0, "ada"))
        repeat(400) { kept = limitEarly(kept, early(it + 1, "bob")) }
        assertEquals(101, kept.size)
        assertEquals("ada", kept.first().senderAccountIdHex)
        assertEquals(400L, kept.last().createdAtMs)
        repeat(10) { kept = limitEarly(kept, early(500 + it, "bob", "0".repeat(90_000))) }
        assertTrue(kept.sumOf { it.payloadHex.length } <= 300_002)
    }

    @Test
    fun anEarlyMessageReadTwicePushesOutNoOther() {
        fun early(n: Int) = EarlyGroupEvent("g", "ada", "Ada", "$n", n.toLong(), receivedAtMs = n.toLong())
        val all = (1..100).fold(PersistedBetaBundle()) { state, n -> state.withEarlyEvent(early(n)) }
        // The app was closed before it knew that it had read them.
        val again = (60..100).fold(all) { state, n -> state.withEarlyEvent(early(n).copy(receivedAtMs = 500)) }
        assertEquals((1..100).map { "$it" }, again.earlyGroupEvents.map { it.payloadHex })
        assertEquals(emptyList(), again.missedEarlyGroups)
        assertEquals(listOf("g"), all.withEarlyEvent(early(101)).missedEarlyGroups)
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
        fun meta(id: String, stopped: Boolean) = ConversationCryptoMeta(id, true, "", "", id, egressFenced = stopped)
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
        assertEquals(emptyList(), full.copiesToStop(dm, nowMs = 9))
        val gone = full.copiesToStop(dm, nowMs = 10)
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
        fun overtakes(action: String) = HaydnEvent(eventIdHex = "ab", createdAtMs = 1, kind = EventKind.GroupSync("g", action)).isForConnecting
        assertEquals(listOf("call", "call_join"), listOf("create", "message", "call", "call_join", "introduce", "leave").filter(::overtakes))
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
    private val groupId = "cd".repeat(32)
    private val messageId = "ab".repeat(16)

    private fun copyFor(group: String, action: String = "message", id: String = messageId) = HaydnEvent(
        eventIdHex = "ef".repeat(16), createdAtMs = 1,
        kind = EventKind.GroupSync(
            groupId = group, action = action,
            payloadJson = HaydnEvent(eventIdHex = id, createdAtMs = 1, kind = EventKind.Text("Hi")).encode().toHexLower(),
        ),
    ).encode()

    private fun draft(sequence: Long, event: ByteArray, status: String = "queued") =
        PersistedOutboxDraft(sequence, "ef".repeat(16), java.util.Base64.getEncoder().encodeToString(event), status)

    /** Every state that is on the disk while a message goes to ada and bob, so what an app finds that was killed there. */
    private fun statesWhileSending(): List<PersistedBetaBundle> {
        val waiting = WaitingGroupEvent(groupId, messageId, "00")
        val saved = bundle(BetaDeliveryStatus.SENDING, "ada", "bob").let { b ->
            val chat = b.appState.conversations.single()
            b.copy(
                smallGroups = mapOf(groupId to b.smallGroups.getValue("g").copy(groupIdHex = groupId)),
                conversationMeta = mapOf(dm to ConversationCryptoMeta(dm, true, "", "", "ada")),
                appState = b.appState.copy(conversations = listOf(
                    chat.copy(id = groupId, messages = chat.messages.map { it.copy(eventIdHex = messageId) }),
                    BetaConversation(dm, dm, "Ada", "ada"),
                )),
            )
        }.withWaiting(listOf("ada", "bob"), waiting)
        val inOutbox = saved.withoutWaiting("ada", waiting).copy(outboxDrafts = mapOf(dm to listOf(draft(1, copyFor(groupId)))))
        val encrypted = inOutbox.withDraftOutcome(dm, 1, BetaDeliveryStatus.QUEUED_OFFLINE, "id", null)
        val adaHasIt = encrypted.withDraftOutcome(dm, 1, BetaDeliveryStatus.SENT_TO_RELAY, "id", null).withCopySent(copyFor(groupId), "ada")
        return listOf(saved, inOutbox, encrypted, adaHasIt)
    }

    private fun PersistedBetaBundle.groupMessage() = appState.conversations.first { it.id == groupId }.messages.single()

    @Test
    fun killedAtAnyPointAGroupMessageIsNeitherLostNorSentTwice() {
        for ((step, state) in statesWhileSending().withIndex()) {
            val waiting = state.waitingGroupEvents["ada"].orEmpty().size
            val inOutbox = state.outboxDrafts[dm].orEmpty().count { it.status == "queued" || it.status == "prepared" }
            val sent = if ("ada" in state.groupMessage().notSentTo) 0 else 1
            assertEquals(1, waiting + inOutbox + sent, "ada at step $step")
            val shown = state.withSettledGroupMessages().groupMessage()
            assertEquals(if (step == 3) BetaDeliveryStatus.SENT_TO_SOME else BetaDeliveryStatus.QUEUED_OFFLINE, shown.delivery)
            assertEquals(if (step == 3) listOf("bob") else listOf("ada", "bob"), shown.notSentTo)
            assertTrue(shown.copiesWaiting)
        }
    }

    @Test
    fun nothingGoesOutOnceTheGroupIsArchived() {
        for ((step, state) in statesWhileSending().withIndex()) {
            val other = WaitingGroupEvent("other group", "n", "00")
            val archived = state.withWaiting(listOf("bob"), other).withArchivedChat(groupId)
            assertEquals(mapOf("bob" to listOf(other)), archived.waitingGroupEvents, "only the other group still sends")
            val pending = archived.outboxDrafts[dm].orEmpty().filter { it.status == "queued" || it.status == "prepared" }
            assertEquals(pending, archived.copiesToStop(dm), "step $step")
            assertEquals(setOf(groupId), archived.archivedGroups())
            val message = archived.groupMessage()
            assertEquals(if (step == 3) BetaDeliveryStatus.SENT_TO_SOME else BetaDeliveryStatus.QUARANTINED_REVOKED, message.delivery)
            assertEquals(if (step == 3) listOf("bob") else listOf("ada", "bob"), message.notSentTo)
            assertEquals(pending.isNotEmpty(), message.copiesWaiting, "a server may have it already")
            assertEquals(archived, archived.withSettledGroupMessages(), "nothing starts to wait again")
            val settled = archived.copy(outboxDrafts = emptyMap()).withSettledGroupMessages().groupMessage()
            assertEquals(message.copy(copiesWaiting = false), settled, "now it can move to the older messages")
        }
        // Stopped before a server had it, so it is never tried again.
        val stopped = statesWhileSending()[1].withArchivedChat(groupId).withDraftOutcome(dm, 1, BetaDeliveryStatus.FAILED, null, null)
        assertEquals("abandoned", stopped.outboxDrafts.getValue(dm).single().status)
        assertEquals(emptyList(), stopped.copiesToStop(dm))
        // Ada's server had it already.
        val late = statesWhileSending()[2].withArchivedChat(groupId).withCopySent(copyFor(groupId), "ada").groupMessage()
        assertEquals(Triple(BetaDeliveryStatus.SENT_TO_SOME, listOf("bob"), false), Triple(late.delivery, late.notSentTo, late.copiesWaiting))
    }

    @Test
    fun archivingOneGroupOnlyStopsWhatBelongsToIt() {
        val event = HaydnEvent(eventIdHex = messageId, createdAtMs = 1, kind = EventKind.Text("Hi")).encode()
        val state = statesWhileSending()[1].let {
            it.copy(outboxDrafts = mapOf(dm to listOf(draft(1, event), draft(2, copyFor("aa".repeat(32))), draft(3, copyFor(groupId)), draft(4, copyFor(groupId, "call")))))
        }
        assertEquals(emptyList(), state.copiesToStop(dm))
        assertEquals(listOf(3L), state.withArchivedChat(groupId).copiesToStop(dm).map { it.sequence })
        val ownerLost = state.withArchivedChat(groupId).let { it.copy(smallGroups = it.smallGroups.mapValues { (_, g) -> g.copy(ownerLostReadOnly = true) }) }
        assertEquals(emptyList(), ownerLost.copiesToStop(dm), "a message sent before the owner was lost still arrives")
    }

    @Test
    fun anArchivedGroupIntroducesNobody() {
        val introduction = draft(1, HaydnEvent(
            eventIdHex = messageId, createdAtMs = 1, kind = EventKind.GroupSync(groupId, "introduce", memberAccounts = listOf("aa".repeat(32), "bb".repeat(32)), payloadJson = "link"),
        ).encode())
        val other = GroupInviteToPass("other group", "ada", "bob", "link")
        val state = statesWhileSending()[1].let {
            it.copy(outboxDrafts = mapOf(dm to listOf(introduction)), groupInvitesToPass = listOf(other.copy(groupIdHex = groupId), other))
        }
        assertEquals(emptyList(), state.copiesToStop(dm))
        val archived = state.withArchivedChat(groupId)
        assertEquals(listOf(introduction), archived.copiesToStop(dm))
        assertEquals(listOf(other), archived.groupInvitesToPass)
    }

    @Test
    fun membersAreIntroducedThroughAGroupWhoseOwnerCanDoIt() {
        val groups = listOf("one" to "olga", "two" to "otto").associate { (id, owner) -> id to SmallGroupMeta(id, id, owner, listOf(owner, "me", "ada", "zoe"), emptyMap(), 1) }
        val state = PersistedBetaBundle(
            smallGroups = groups,
            appState = HaydnAppState(meAccountIdHex = "me", conversations = groups.keys.map { BetaConversation(it, it, it, "", isGroup = true) }),
            groupIntroductions = mapOf(
                "ada" to GroupIntroduction("ada", "one", link = "from ada", sent = true),
                "zoe" to GroupIntroduction("zoe", "one", token = "t", link = "for zoe", sent = true),
            ),
        )
        fun PersistedBetaBundle.missing(vararg reachable: String) = missingMembers({ it in reachable }, { it == "olga" || it == "otto" })
        assertEquals(state.groupIntroductions, state.missing("olga", "otto"))
        val viaOtto = mapOf(
            "ada" to GroupIntroduction("ada", "two", link = "from ada", sent = true),
            "zoe" to GroupIntroduction("zoe", "two", token = "t", link = "for zoe", sent = false),
        )
        assertEquals(viaOtto, state.missing("otto"), "the same invites, sent through the other owner")
        assertEquals(viaOtto, state.withArchivedChat("one").missing("olga", "otto"))
        assertEquals(emptyMap(), state.withArchivedChat("one").missing("olga"))
    }

    @Test
    fun archivingAChatStopsItsOutbox() {
        val chat = BetaConversation(dm, dm, "Ada", "ada", messages = listOf(
            BetaMessage("m", fromMe = true, senderName = null, text = "Hi", createdAtMs = 1, timeLabel = "", delivery = BetaDeliveryStatus.QUEUED_OFFLINE),
        ))
        val archived = PersistedBetaBundle(
            conversationMeta = mapOf(dm to ConversationCryptoMeta(dm, true, "", "", "ada")),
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
    fun whatWasSentBeforeTheOwnerWasLostStillGoesOut() = runBlocking {
        val group = BetaConversation("g", "g", "Group", "", isGroup = true)
        suspend fun steps(vararg chats: BetaConversation) = mutableListOf<String>().also { done ->
            chats.toList().tendGroups({ done += "connect" }) { done += "deliver" }
        }
        assertEquals(listOf("connect", "deliver"), steps(group))
        assertEquals(listOf("deliver"), steps(group.copy(isReadOnlyArchive = true)))
        assertEquals(emptyList(), steps(BetaConversation(dm, dm, "Ada", "ada")))
    }

    @Test
    fun aGroupThatIsOneTooManyAppearsOnceThereIsRoom() {
        fun group(id: String) = SmallGroupMeta(id, "Group $id", "ada", listOf("ada", "me"), mapOf("ada" to "Ada", "me" to "Me"), answered = false)
        val ada = BetaConversation(dm, dm, "Ada", "ada")
        val empty = PersistedBetaBundle(appState = HaydnAppState(conversations = listOf(ada)))
        val full = (1..20).fold(empty) { state, n -> state.withNewGroup(group("g$n")) }
        assertEquals(20 to 0, full.smallGroups.size to full.heldGroups.size)
        val held = full.withNewGroup(group("g21"))
        assertEquals(full.copy(heldGroups = listOf(group("g21"))), held)
        val json = Json { ignoreUnknownKeys = true }
        assertEquals(held.heldGroups, json.decodeFromString<PersistedBetaBundle>(json.encodeToString(held)).heldGroups)
        assertEquals(held, held.withHeldGroupsThatFit())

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
            smallGroups = ids.associateWith { SmallGroupMeta(it, it, "ada", listOf("ada", "me"), answered = false) },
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

        // An earlier version only had the messages.
        fun PersistedBetaBundle.old() = copy(smallGroups = smallGroups.mapValues { it.value.copy(answered = null) })
        assertEquals(false, answered.old().withAnswersFromHistory("ada") { _, file -> pages[file] }.hasEnoughGroupsFrom("ada"))
        val locked = answered.old().withAnswersFromHistory("ada") { _, _ -> null }
        assertEquals(answered.old(), locked, "it looks again when the pages can be read")
        var reads = 0
        var unanswered = invited.afterManyMore().old()
        repeat(2) { unanswered = unanswered.withAnswersFromHistory("ada") { _, file -> reads++; pages[file] } }
        assertTrue(unanswered.hasEnoughGroupsFrom("ada"))
        assertEquals(20, reads, "each page is read once")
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
            conversationMeta = mapOf(dm to ConversationCryptoMeta(dm, true, "", "", "ada")),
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
        val request = PendingOutgoingHandleRequest("bob", "b", "Bob", requestId = "ab".repeat(32), createdAtMs = day, introProofJson = "{}")
        assertTrue(request.isToSend(day))
        val later = request.triedInVain(day)
        assertEquals(false, later.isToSend(day + 60_000))
        assertTrue(later.isToSend(day + day / 4), "the username may be back")
        assertEquals(false, request.isToSend(32 * day), "no server keeps it for longer than 30 days")
        assertEquals(false, request.copy(submitted = true).isToSend(day))
    }
}
