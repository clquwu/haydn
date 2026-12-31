package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals

class ClosingChatsTest {
    private val a = "https://a.example"
    private val b = "https://b.example"
    private val old = "1".repeat(64)
    private val new = "2".repeat(64)

    private fun chat(id: String, owner: Boolean = true, second: String = "", closedOn: List<String> = emptyList()) = ConversationCryptoMeta(
        groupIdHex = id, isOwner = owner, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = "p",
        originOperatorUrl = "$a/", secondOperatorUrl = second, closedOn = closedOn,
        me = testMe, peerSide = "side", peerDeviceIdHex = "phone",
    )
    private fun shown(id: String, archived: Boolean) =
        BetaConversation(id = id, coppiceGroupIdHex = id, title = id, peerAccountIdHex = "p", isReadOnlyArchive = archived)
    private fun bundle(vararg chats: Pair<ConversationCryptoMeta, Boolean>) = PersistedBetaBundle(
        conversationMeta = chats.associate { (meta, _) -> meta.groupIdHex to meta },
        appState = HaydnAppState(relayUrls = listOf("$a/", b), conversations = chats.map { (meta, archived) -> shown(meta.groupIdHex, archived) }),
    )

    @Test
    fun onlyArchivedChatsOfThisAccountAreClosed() {
        assertEquals(mapOf(a to listOf(old), b to listOf(old)), bundle(chat(old, second = b) to true, chat(new) to false).archivedChatsToClose())
        assertEquals(mapOf(b to listOf(old)), bundle(chat(old, second = b, closedOn = listOf(a)) to true).archivedChatsToClose())
        assertEquals(emptyMap(), bundle(chat(old, owner = false) to true).archivedChatsToClose())
    }

    @Test
    fun aRestoreThatRemovedTheOtherDevicesAsksTheServersToConfirm() {
        assertEquals(listOf(a, b), bundle().withOtherDevicesRemoved().appState.removalNotConfirmedBy)
    }
}
