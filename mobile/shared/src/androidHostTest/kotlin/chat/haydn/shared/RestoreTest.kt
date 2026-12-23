package chat.haydn.shared

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest

class RestoreTest {
    private fun setup(isNew: Boolean, keys: String = "") = PendingRestoreTransaction(
        txId = "t", phase = RestorePhase.PUBLISHING, isFreshCreate = isNew, stagedNamespace = "n", accountIdHex = "aa".repeat(32), deviceIdHex = "d",
        displayName = "Ada", statementJson = "{}", expectedRevision = 1, expectedDigestHex = "", relayUrls = emptyList(),
        revokeOtherDevices = false, wasLockedOrCorrupted = false, backupKeysHex = keys,
    )

    /** An older app was closed in the middle of it, before it saved the keys of the backup. */
    @Test
    fun aRestoreWithoutBackupKeysWaitsForTheWords() {
        val waiting = assertFailsWith<IllegalStateException> { setup(isNew = false).backupKeys({ null }, { null }) }
        assertEquals(HaydnErrorCopy.ACCOUNT_UNAVAILABLE, HaydnErrorCopy.account(waiting, restoring = true), "the user hears what to do")

        val words = Bip39.generate24Words()
        val keys = RecoveryBackupCrypto.deriveSubkeys(Bip39.toSeed64(words))
        val entered = setup(isNew = false, keys = (keys.dirKey + keys.archiveKey).toHexLower()).backupKeys({ null }, { null })!!
        val saved = setup(isNew = false).backupKeys({ keys.dirKey to keys.archiveKey }, { null })!!
        val stillThere = setup(isNew = true).backupKeys({ null }, { words })!!
        for ((dir, archive) in listOf(entered, saved, stillThere)) {
            assertContentEquals(keys.dirKey, dir)
            assertContentEquals(keys.archiveKey, archive)
        }
        assertNull(setup(isNew = true).backupKeys({ null }, { null }), "a new account has nothing to get back")
    }

    @Test
    fun aServerThatIsSilentIsNotOneWithoutTheAccount() = runTest {
        val servers = List(100) { "https://$it.example" }
        val asked = AtomicInteger()
        var most = 0
        suspend fun ask(vararg special: Pair<String, Int?>) = findAccount(servers) {
            most = maxOf(most, asked.incrementAndGet())
            delay(250)
            asked.decrementAndGet()
            mapOf(*special).getOrDefault(it, 404)
        }
        assertEquals(emptyList<String>() to false, ask())
        assertTrue(currentTime < 5_000 && most <= 8, "$currentTime ms, $most at once")
        assertEquals(emptyList<String>() to true, ask(servers[70] to null))
        assertEquals(emptyList<String>() to true, ask(servers[70] to 503))
        assertEquals(listOf(servers[3], servers[90]) to false, ask(servers[90] to 200, servers[3] to 200))
    }
}
