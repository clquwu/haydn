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
}
