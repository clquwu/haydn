package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AccountDeletionTest {
    private val a = "https://a.example"
    private val b = "https://b.example"

    @Test
    fun onlyAConfirmedServerIsCrossedOff() {
        val start = AccountDeletion(listOf(a, b))
        val silent = start.after(a, listOf(DeletionAnswer.NOT_CONFIRMED))
        assertEquals(start, silent)
        // It has nothing of the account, but nothing was deleted either: the user can still keep the account.
        assertEquals(AccountDeletion(listOf(b)), start.after(a, listOf(DeletionAnswer.NEVER_THERE)))
        val half = start.after(a, listOf(DeletionAnswer.DELETED))
        assertEquals(AccountDeletion(listOf(b), begun = true), half)
        assertTrue(half.after(b, listOf(DeletionAnswer.NOT_CONFIRMED)).begun)
    }

    @Test
    fun aServerThatIsARelayAndAHubHasToDoBoth() {
        val start = AccountDeletion(listOf(a))
        assertEquals(AccountDeletion(listOf(a), begun = true), start.after(a, listOf(DeletionAnswer.DELETED, DeletionAnswer.NOT_CONFIRMED)))
        assertEquals(AccountDeletion(emptyList(), begun = true), start.after(a, listOf(DeletionAnswer.DELETED, DeletionAnswer.NEVER_THERE)))
    }

    @Test
    fun aContactIsGoneOnceNoServerShowsThem() {
        assertTrue(saysAccountDeleted(listOf(410)))
        assertFalse(saysAccountDeleted(listOf(410, null)), "the other server may still have it")
        assertTrue(saysAccountDeleted(listOf(404, 410)))
        assertFalse(saysAccountDeleted(listOf(410, 200)))
        assertFalse(saysAccountDeleted(listOf(410, 409)))
        assertFalse(saysAccountDeleted(listOf(404, null)))
        assertFalse(saysAccountDeleted(emptyList()))
    }

    @Test
    fun theirChatStaysAndCannotBeWrittenIn() {
        fun message(id: String, delivery: BetaDeliveryStatus) =
            BetaMessage(eventIdHex = id, fromMe = true, senderName = null, text = "Hi", createdAtMs = 1, timeLabel = "", delivery = delivery)
        val chat = BetaConversation(
            id = "g", coppiceGroupIdHex = "g", title = "Bob", peerAccountIdHex = "bob",
            messages = listOf(message("1", BetaDeliveryStatus.DELIVERED_TO_DEVICE), message("2", BetaDeliveryStatus.QUEUED_OFFLINE)),
        )
        val closed = chat.withDeletedContact()
        assertTrue(closed.isReadOnlyArchive)
        assertEquals("This person deleted their account.", closed.archiveDividerNote)
        assertEquals(listOf(BetaDeliveryStatus.DELIVERED_TO_DEVICE, BetaDeliveryStatus.QUARANTINED_REVOKED), closed.messages.map { it.delivery })
    }

    @Test
    fun aSpaceThatWasHandedOverIsNotDeletedWithTheAccount() {
        fun settings(owner: String, revision: Long, id: String = "s") =
            SpaceManifestInfo(id, "Club", founderAccountHex = owner, manifestRevision = revision)
        val claimed = settings("me", 4)
        assertEquals("bob", newerOwner(claimed, listOf(settings("me", 3), settings("bob", 5))))
        // The Space came from Bob, and that hub hasn't heard of it yet.
        assertNull(newerOwner(claimed, listOf(settings("bob", 3))))
        assertNull(newerOwner(claimed, listOf(settings("bob", 9, id = "other"), settings("me", 5))))
        assertNull(newerOwner(claimed, emptyList()))
    }

    @Test
    fun theStateSurvivesARestart() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val app = HaydnAppState(accountDeletion = AccountDeletion(listOf(a), begun = true, erasing = true), deletedSpaces = listOf(DeletedSpace("s", "Club")))
        assertEquals(app, json.decodeFromString(HaydnAppState.serializer(), json.encodeToString(HaydnAppState.serializer(), app)))
        // A phone from before has neither.
        assertNull(json.decodeFromString(HaydnAppState.serializer(), "{}").accountDeletion)
    }
}
