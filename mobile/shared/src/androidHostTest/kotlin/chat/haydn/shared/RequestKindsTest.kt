package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals

class RequestKindsTest {
    private fun id(n: Int) = "%064x".format(n)

    /** The phone test for setting up chats depends on these words. */
    @Test fun tellsRealAccountsFromThoseOfChats() {
        val invite = PendingOutgoingInvite("t", id(6), "", "", "", expiresAtMs = 1L, me = testMe.copy(accountIdHex = id(5)), sealedIntroJson = "{}", creatorReal = id(7), replyKeyHex = "")
        val bundle = PersistedBetaBundle(
            appState = HaydnAppState(meAccountIdHex = id(1)),
            conversationMeta = mapOf(id(9) to ConversationCryptoMeta(id(9), true, "", "", id(2), me = testMe.copy(accountIdHex = id(3)), callsAs = testMe.copy(accountIdHex = id(12)), peerSide = id(4), peerDeviceIdHex = "phone")),
            pendingOutgoingInvites = mapOf("t" to invite),
        )
        val groups = mapOf(id(20) to SmallGroupMeta(id(20), "Group", id(8), listOf(id(8), id(1)), shared = testSecrets, sendsAs = testMe.copy(accountIdHex = id(21))))
        assertEquals("calls", bundle.kindOf(id(12)))
        assertEquals(listOf("group", "them"), listOf(id(21), id(8)).map(bundle.copy(smallGroups = groups)::kindOf))
        val spaces = bundle.copy(spaceAccounts = mapOf("s" to SpaceAccount("secret", keys = testMe.copy(accountIdHex = id(30)), callsAs = testMe.copy(accountIdHex = id(31)))))
        assertEquals(listOf("space", "chat"), listOf(id(30), id(31)).map(spaces::kindOf))
        assertEquals(
            listOf("me", "them", "chat", "their-chat", "chat", "their-chat", "them", "id", "id"),
            List(9) { bundle.kindOf(id(it + 1)) },
        )
    }
}
