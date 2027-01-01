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
    fun serversThatTakeTurnsBeingDownAreAllDoneInTheEnd() {
        val none: AccountDeletion? = null
        val first = none.orNew(listOf(a, b)).after(a, listOf(DeletionAnswer.DELETED)).after(b, listOf(DeletionAnswer.NOT_CONFIRMED))
        val second = first.orNew(listOf(a, b))
        assertEquals(listOf(b), second.waitingFor)
        assertEquals(AccountDeletion(emptyList(), begun = true), second.after(b, listOf(DeletionAnswer.DELETED)))
    }

    @Test
    fun aLostAnswerLeavesADoubtUntilTheServerIsAskedAgain() {
        val start = AccountDeletion(listOf(a, b))
        val lost = start.asking(a).after(a, listOf(DeletionAnswer.NOT_CONFIRMED))
        assertEquals(listOf(a), lost.unsure)
        assertEquals(lost, lost.asking(a).after(a, listOf(DeletionAnswer.NOT_CONFIRMED)), "still no answer")
        assertEquals(start, lost.after(a, listOf(DeletionAnswer.STILL_THERE)), "it refused")
        assertEquals(AccountDeletion(listOf(b), begun = true), lost.after(a, listOf(DeletionAnswer.DELETED)))
    }

    @Test
    fun aServerThatIsARelayAndAHubHasToDoBoth() {
        val start = AccountDeletion(listOf(a))
        assertEquals(AccountDeletion(listOf(a), begun = true), start.after(a, listOf(DeletionAnswer.DELETED, DeletionAnswer.NOT_CONFIRMED)))
        assertEquals(AccountDeletion(emptyList(), begun = true), start.after(a, listOf(DeletionAnswer.DELETED, DeletionAnswer.NEVER_THERE)))
    }

    @Test
    fun aContactIsGoneWithTheirNoteOrWhenTwoServersSaySo() {
        val signed = AccountAnswer(410, isSigned = true)
        assertTrue(saysAccountDeleted(listOf(signed)))
        for (other in listOf(null, 404, 200, 410)) {
            assertTrue(saysAccountDeleted(listOf(signed, AccountAnswer(other))), "with $other")
        }
        assertTrue(saysAccountDeleted(listOf(AccountAnswer(410), AccountAnswer(410))))
        assertFalse(saysAccountDeleted(listOf(AccountAnswer(410))), "one server alone could make it up")
        assertFalse(saysAccountDeleted(listOf(AccountAnswer(410), AccountAnswer(null))), "the other server may still have it")
        assertFalse(saysAccountDeleted(listOf(AccountAnswer(404), AccountAnswer(410))))
        assertFalse(saysAccountDeleted(listOf(AccountAnswer(410), AccountAnswer(200))))
        assertFalse(saysAccountDeleted(listOf(AccountAnswer(410), AccountAnswer(409))))
        assertFalse(saysAccountDeleted(listOf(AccountAnswer(200, isSigned = true))))
        assertFalse(saysAccountDeleted(listOf(AccountAnswer(404), AccountAnswer(null))))
        assertFalse(saysAccountDeleted(emptyList()))
        assertTrue(saysAccountIsThere(listOf(200)))
        assertTrue(saysAccountIsThere(listOf(200, 200)))
        assertFalse(saysAccountIsThere(listOf(200, 410)))
        assertFalse(saysAccountIsThere(listOf(200, null)))
        assertFalse(saysAccountIsThere(emptyList()))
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

        val withHubs = settings("me", 4).copy(activeHubs = listOf(a, b))
        val backupLie = settings("stranger", 99).copy(activeHubs = listOf(a, b))
        val mainSame = settings("me", 5).copy(activeHubs = listOf(a, b))
        assertNull(newerOwner(withHubs, ownerCheckSettings(withHubs, knownSpace = null, mapOf(b to backupLie, a to mainSame))))
        assertNull(newerOwner(withHubs, ownerCheckSettings(withHubs, knownSpace = BetaSpace(withHubs), mapOf(b to backupLie))))
        val mainNew = settings("bob", 6).copy(activeHubs = listOf(a, b))
        assertEquals("bob", newerOwner(withHubs, ownerCheckSettings(withHubs, knownSpace = null, mapOf(b to backupLie, a to mainNew))))
    }

    @Test
    fun theStateSurvivesARestart() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        val app = HaydnAppState(accountDeletion = AccountDeletion(listOf(a), begun = true, erasing = true), deletedSpaces = listOf(DeletedSpace("s", "Club")))
        assertEquals(app, json.decodeFromString(HaydnAppState.serializer(), json.encodeToString(HaydnAppState.serializer(), app)))
        // A phone from before has neither.
        assertNull(json.decodeFromString(HaydnAppState.serializer(), "{}").accountDeletion)
    }

    @Test
    fun aSpaceThatWasHandedOverMeanwhileOnlyGoesAfterTheUserSawIt() {
        val none: AccountDeletion? = null
        val asked = none.orNew(listOf("a"), setOf("own")).copy(handedOver = mapOf("new" to "New"))
        val again = asked.orNew(listOf("a"))
        assertEquals(setOf("own", "new"), again.agreed)
        assertEquals(emptyMap(), again.handedOver)
        assertEquals(emptySet(), null.orNew(listOf("a")).agreed, "nobody agreed to anything")
    }
}
