package chat.haydn.shared

import java.io.IOException
import java.security.InvalidKeyException
import javax.crypto.AEADBadTagException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Starting over erases the account, so it may only be offered when nothing can open the account any more. */
class KeysWaitTest {
    /** Stands for Android's own exception, which doesn't exist outside a phone. */
    private class NotAuthenticated : InvalidKeyException("User not authenticated")

    private fun Throwable.waits() = saysKeysWait { it is NotAuthenticated }
    private fun Throwable.whole() = leavesAccountWhole { it is NotAuthenticated }

    @Test
    fun closed_keys_are_not_lost_keys() {
        for (error in listOf(NotAuthenticated(), IllegalStateException("Failed", RuntimeException(NotAuthenticated())), IllegalStateException("Device is locked"))) {
            assertTrue(error.waits())
            assertTrue(error.whole())
        }
    }

    @Test
    fun a_full_disk_passes() {
        val full = IllegalStateException("Couldn't save", IOException("No space left on device"))
        assertFalse(full.waits(), "unlocking the phone again doesn't help")
        assertTrue(full.whole())
    }

    @Test
    fun lost_keys_and_damaged_files_stay_so() {
        for (error in listOf(IllegalStateException("Independent key is missing"), InvalidKeyException("Key permanently invalidated"), AEADBadTagException())) {
            assertFalse(error.waits())
            assertFalse(error.whole())
        }
    }

    @Test
    fun an_error_that_is_its_own_cause_ends() {
        class Loop : RuntimeException() { override val cause: Throwable get() = this }
        assertFalse(Loop().waits())
    }

    @Test
    fun the_user_hears_what_to_do() {
        val waits = NotDoneException(HaydnErrorCopy.UNLOCK_ONCE)
        assertEquals(HaydnErrorCopy.UNLOCK_ONCE, HaydnErrorCopy.account(waits, restoring = true))
        assertEquals(HaydnErrorCopy.UNLOCK_ONCE, HaydnErrorCopy.send(waits, "Not sent"))
    }

    @Test
    fun nothing_says_by_itself_that_an_account_is_lost() {
        assertFalse(HaydnAppState(storageInitState = StorageInitState.WAITS_FOR_UNLOCK).accountLost)
        assertFalse(HaydnAppState(storageInitState = StorageInitState.LOCKED_OR_CORRUPTED).accountLost)
    }

    @Test
    fun a_full_phone_never_loses_the_account() {
        val unknown = IllegalStateException("unknown")
        assertTrue(unknown.losesAccount(isFull = false) { it is NotAuthenticated })
        assertFalse(unknown.losesAccount(isFull = true) { it is NotAuthenticated })
        assertFalse(IOException("boom").losesAccount(isFull = false) { it is NotAuthenticated })
        assertFalse(IOException("boom").losesAccount(isFull = true) { it is NotAuthenticated })
    }
}
