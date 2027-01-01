package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class InvitesTest {
    private val now = 1_000_000_000_000L
    private val day = 24 * 3_600_000L
    private fun account(name: String) = testMe.copy(namespace = "haydn.chat.account.$name", on = listOf("https://a.example/"))
    private fun offer(token: String, madeAtMs: Long, server: String = "https://a.example") = PublishedInviteOfferMeta(
        token, offerSha256 = "", slot = 0, offerIdHex = "", originOperatorUrl = server, expiresAtMs = madeAtMs + INVITE_LIFE_MS, me = account(token),
    )
    private val bundle = PersistedBetaBundle(
        publishedInviteOffers = listOf(offer("old", now - 3 * day), offer("new", now), offer("unsent", now, server = "")).associateBy { it.token },
        appState = HaydnAppState(activeInviteCode = "new", activeInviteLink = "link"),
    )

    @Test
    fun anInviteLastsForSevenDays() {
        assertEquals(listOf(OpenInvite("new", now, now + 7 * day), OpenInvite("old", now - 3 * day, now + 4 * day)), bundle.openInvites())
    }

    @Test
    fun anInviteThatIsTakenBackGoesFromThePhoneAndFromItsServer() {
        val next = bundle.withInviteTakenBack("new", now)
        assertEquals(listOf("old"), next.openInvites().map { it.token })
        assertNull(next.appState.activeInviteLink)
        val gone = next.accountsToDelete.single()
        assertEquals(account("new"), gone.account)
        assertEquals(mapOf("https://a.example" to now), gone.dueAtMs, "at once, and only once")
        assertTrue(account("new") in next.chatAccounts(), "its keys stay until the server heard of it")

        val older = bundle.withInviteTakenBack("old", now)
        assertEquals("link", older.appState.activeInviteLink, "the newer one stays")
        assertFalse("old" in older.publishedInviteOffers)
        assertSame(next, next.withInviteTakenBack("new", now))
        assertSame(bundle, bundle.withInviteTakenBack("unsent", now))
    }

    /** Its account is the one of the new chat by then. */
    @Test
    fun anInviteThatSomebodyAnsweredCannotBeTakenBack() {
        val accepting = bundle.copy(pendingOwnerDecisions = mapOf("invite:new" to PendingOwnerDecision(
            key = "invite:new", groupIdHex = "g", ownerNamespace = "", isHandleFlow = false, decisionPayloadJson = "",
        )))
        assertEquals(listOf("old"), accepting.openInvites().map { it.token })
        assertSame(accepting, accepting.withInviteTakenBack("new", now))
    }

    /** The phone made it by itself, so that a chat goes on after a restore. */
    @Test
    fun anInviteForAnOldChatIsNotShownAndCannotBeTakenBack() {
        val again = bundle.copy(publishedInviteOffers = bundle.publishedInviteOffers + ("again" to offer("again", now).copy(again = "chat")))
        assertEquals(bundle.openInvites(), again.openInvites())
        assertSame(again, again.withInviteTakenBack("again", now))
    }

    private val minute = 60_000L
    private fun request(token: String) = PendingInviteRequest(token, joinerAccount = "bob", status = "reserved", updatedAtMs = now)
    private fun PersistedBetaBundle.asks(all: Boolean, asked: Map<String, Long>, at: Long = now + minute) =
        invitesToAskAbout(all, asked, at).map { it.token }.toSet()
    private val both = mapOf("old" to now, "new" to now)

    @Test
    fun anOpenInviteIsOnlyAskedAboutForAReason() {
        assertEquals(setOf("old", "new"), bundle.asks(false, emptyMap()), "never asked, and no server has the third")
        assertEquals(emptySet(), bundle.asks(false, both))
        assertEquals(setOf("new"), bundle.asks(false, both - "new"))
        assertEquals(setOf("old", "new"), bundle.asks(true, both))
        assertEquals(emptySet(), bundle.asks(false, both, now + 15 * minute - 1))
        assertEquals(setOf("old", "new"), bundle.asks(false, both, now + 15 * minute))
        assertEquals(setOf("old", "new"), bundle.asks(false, both, now - 1), "the clock was set back")
    }

    @Test
    fun aRequestAndARestartedServerAreNews() {
        val watch = ChangeWatch()
        fun mark(number: Long, since: String = "a") = ChangeMark("https://a.example", since, number)
        repeat(2) { watch.looked("new", mark(1), finished = true) }
        assertEquals(emptySet(), bundle.asks(watch.hasNews("new", mark(1)), both))
        assertEquals(setOf("old", "new"), bundle.asks(watch.hasNews("new", mark(2)), both), "somebody used it")
        assertEquals(setOf("old", "new"), bundle.asks(watch.hasNews("new", mark(1, since = "b")), both), "the server restarted")
    }

    @Test
    fun aRequestThatIsKnownButNotShownIsAskedAboutAgain() {
        val known = bundle.copy(verifiedIntroductions = mapOf("new" to VerifiedIntroductionRecord(
            "new", "bob", "Bob", introText = "", receiptHex = "", offerSha256 = "", peer = ChatPeer(side = "bob", device = "phone"),
        )))
        assertEquals(setOf("new"), known.asks(false, both), "for example after unblocking")
        assertEquals(emptySet(), known.copy(appState = known.appState.copy(pendingRequests = listOf(request("new")))).asks(false, both))
    }

    @Test
    fun onlyAnAnswerThatLeavesNothingToDoCounts() {
        val asked = mutableMapOf("failed" to 1L, "unopened" to 1L)
        asked.heardOf(
            mapOf("old" to emptyList(), "new" to listOf(request("new")), "failed" to null, "unopened" to listOf(request("unopened"))),
            shown = setOf("new"), nowMs = now,
        )
        assertEquals(both, asked.toMap())
    }

    @Test
    fun aSentRequestIsCheckedLessOftenTheOlderItIs() {
        val sent = PendingOutgoingInvite("t", "", "", "", "", sealedIntroJson = "{}", submitted = true, expiresAtMs = now + day,
            me = testMe, creatorReal = "", replyKeyHex = "", requestedAtMs = now)
        assertTrue(sent.isTimeToAsk(null, now + 3 * day), "after a start")
        assertTrue(sent.isTimeToAsk(now + minute, now + minute), "always in the first hour")
        for ((age, pause) in listOf(120 * minute to 5 * minute, 2 * day to 30 * minute, 8 * day to 60 * minute)) {
            val at = now + age
            assertFalse(sent.isTimeToAsk(at, at + pause - 1), "$age")
            assertTrue(sent.isTimeToAsk(at, at + pause) && sent.isTimeToAsk(at, at - 1), "$age")
        }
    }

    @Test
    fun expiredInviteMentionsTheClockWhenItIsWrong() {
        assertEquals(HaydnErrorCopy.CLOCK_WRONG, expiredInvite(clockWrong = true))
        assertEquals("This invite has expired or is no longer available.", expiredInvite(clockWrong = false))
    }
}
