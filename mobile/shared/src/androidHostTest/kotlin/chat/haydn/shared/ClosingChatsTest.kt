package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ClosingChatsTest {
    private val a = "https://a.example"
    private val b = "https://b.example"
    private val away = "https://away.example"
    private val old = "1".repeat(64)
    private val new = "2".repeat(64)

    private fun chat(id: String, owner: Boolean = true, second: String = "", closedOn: List<String> = emptyList()) = ConversationCryptoMeta(
        groupIdHex = id, isOwner = owner, ownerContactHex = "", ownerPublicKeyHex = "", peerAccountIdHex = "p",
        originOperatorUrl = "$a/", secondOperatorUrl = second, closedOn = closedOn,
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
    fun aRestoreClosesTheOldChatsButNeverANewOne() {
        val contacts = listOf(
            RecoveryContactEntry(old, "p", "Bob", originOperatorUrl = a, isOwner = true),
            RecoveryContactEntry("3".repeat(64), "p", "Carol", originOperatorUrl = away, isOwner = true),
            RecoveryContactEntry("4".repeat(64), "p", "Dan", originOperatorUrl = away),
            RecoveryContactEntry("not a chat", "p", "Eve", originOperatorUrl = a, isOwner = true),
        )
        val all = "/v1/delivery/groups/close"
        fun one(id: String) = "/v1/delivery/groups/$id/close"
        assertEquals(emptyMap(), bundle().withOldChats(contacts), "the other devices still use them")

        val restored = bundle().withOtherDevicesRemoved().let { it.copy(oldChatsToClose = it.withOldChats(contacts)) }
        assertEquals(listOf(a, b), restored.appState.removalNotConfirmedBy)
        assertEquals(listOf(all), restored.closeTargets(a, emptyList()))
        assertEquals(listOf(all), restored.closeTargets(b, emptyList()))
        assertEquals(listOf(one("3".repeat(64))), restored.closeTargets(away, emptyList()))

        // The server was down until now, and there is a new chat on it.
        val later = restored.copy(conversationMeta = mapOf(new to chat(new)))
        assertEquals(listOf(one(old), one("3".repeat(64))), later.closeTargets(a, emptyList()))
        assertEquals(listOf(all), later.closeTargets(b, emptyList()))
        val live = bundle(chat(old) to false).withOtherDevicesRemoved().withOldChats(contacts)
        assertFalse(old in live.getValue(a), "the backup was read again and names a chat of this phone")
    }

    /** The old chat was on A and B. B only answers once there is a new chat on it, and the list names only A. */
    @Test
    fun anOldChatIsAlsoClosedOnItsSecondServer() {
        val contacts = listOf(RecoveryContactEntry(old, "p", "Bob", originOperatorUrl = a, isOwner = true))
        val restored = bundle().withOtherDevicesRemoved().let { it.copy(oldChatsToClose = it.withOldChats(contacts)) }
        val later = restored.withOldChatsClosedOn(a).copy(conversationMeta = mapOf(new to chat(new, second = b)))
        assertEquals(listOf("/v1/delivery/groups/$old/close"), later.closeTargets(b, emptyList()))
        assertEquals(emptyMap(), later.withOldChatsClosedOn(b).oldChatsToClose)
    }

    /** The first restore leaves the other phone in use, the second one removes it. */
    @Test
    fun aSecondRestoreStillKnowsWhichChatsToClose() {
        val contacts = listOf(
            RecoveryContactEntry(old, "p", "Carol", originOperatorUrl = "$away/", isOwner = true),
            RecoveryContactEntry(new, "p", "Dan", originOperatorUrl = away),
        )
        fun list(of: List<RecoveryContactEntry>) = RecoveryDirectoryPayload(revision = 1, updatedAtMs = 1, contacts = of)
        val first = bundle().withNothingRestoredYet().withDirectory(list(contacts), late = false, nowMs = 1)
        assertEquals(emptyMap(), first.oldChatsToClose)
        val stored = first.directorySnapshot().first.contacts
        assertEquals(mapOf(old to true, new to false), stored.associate { it.conversationId to it.isOwner })

        val second = bundle().withNothingRestoredYet().withOtherDevicesRemoved().withDirectory(list(stored), late = false, nowMs = 1)
        assertEquals(listOf(old), second.oldChatsToClose[away])
        assertTrue(second.directorySnapshot().first.contacts.any { it.isOwner }, "this phone can be lost before that is done")
        assertTrue(second.withOldChatsClosedOn(away).directorySnapshot().first.contacts.none { it.isOwner })
    }

    @Test
    fun theChatsOfAnotherPhoneInUseAreNotClosed() {
        val waiting = bundle().withOtherDevicesRemoved()
        val list = RecoveryDirectoryPayload(revision = 1, updatedAtMs = 1, contacts = listOf(RecoveryContactEntry(new, "p", "Bob", originOperatorUrl = a, isOwner = true)))
        assertEquals(waiting.oldChatsToClose, waiting.withDirectory(list, late = true, nowMs = 1).oldChatsToClose)
    }

    @Test
    fun aContactListThatIsFoundLateClosesItsChatsToo() {
        val contacts = listOf(RecoveryContactEntry(old, "p", "Carol", originOperatorUrl = away, isOwner = true))
        // The user's own servers have closed everything by then.
        val waiting = bundle().withNothingRestoredYet().withOtherDevicesRemoved().copy(oldChatsToClose = emptyMap())
        assertEquals(mapOf(away to listOf(old)), waiting.withOldChats(contacts))
        assertEquals(emptyMap(), waiting.copy(othersRemovedByRestore = false).withOldChats(contacts), "the other devices still use them")
        assertEquals(emptyMap(), waiting.copy(directoryUnchecked = emptyMap()).withOldChats(contacts), "the restore is over")
    }

    @Test
    fun anAccountIsAlsoDeletedWhereAnOldChatIsStillToBeClosed() {
        assertEquals(listOf(away, a, b), bundle().copy(oldChatsToClose = mapOf(away to listOf(old), a to listOf(""))).relaysOfAccount())
    }

    @Test
    fun aBundleFromAnOlderAppHasNothingToClose() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val before = json.decodeFromString<PersistedBetaBundle>("""{"appState":{"meName":"Alice","relayAttestationStatus":"VERIFIED_TEE_ENCLAVE"}}""")
        assertEquals(RelayAttestationStatus.UNATTESTED_SOFTWARE, before.appState.relayAttestationStatus)
        assertEquals(PersistedBetaBundle().oldChatsToClose, before.oldChatsToClose)
        assertEquals(emptySet(), before.blockedAccounts)
    }
}
