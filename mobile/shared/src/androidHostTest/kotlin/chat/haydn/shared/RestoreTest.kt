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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

class RestoreTest {
    private fun setup(keys: String) = PendingRestoreTransaction(
        txId = "t", phase = RestorePhase.PUBLISHING, stagedNamespace = "n", accountIdHex = "aa".repeat(32), deviceIdHex = "d",
        displayName = "Ada", statementJson = "{}", expectedRevision = 1, expectedDigestHex = "", relayUrls = emptyList(),
        revokeOtherDevices = false, wasLockedOrCorrupted = false, backupKeysHex = keys, accountLockHex = "",
    )

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    /** [path] leads to an object in it, and [field] goes from there. */
    private fun JsonObject.without(path: List<String>, field: String): JsonObject =
        if (path.isEmpty()) JsonObject(this - field).also { check(field in this) }
        else JsonObject(this + (path[0] to getValue(path[0]).jsonObject.without(path.drop(1), field)))

    @Test
    fun anAccountSavedByAnEarlyVersionIsNeverTakenForAnEmptyPhone() {
        for (old in listOf("state.enc", "state.g7.enc")) for (hasKey in listOf(true, false)) {
            assertFailsWith<OldAccountException>(old) { requireNothingUnread(listOf("state.lock", old), hasKey) }
        }
        requireNothingUnread(listOf("state.lock"), hasKey = true)
        requireNothingUnread(listOf("state.lock", "state.g2.0123456789abcdef.enc", "state.g3.tmp.00ff"), hasKey = true)

        val meta = ConversationCryptoMeta("c", true, "", "", "bb", me = testMe, peerSide = "side", peerDeviceIdHex = "phone")
        val group = SmallGroupMeta("g", "Group", "ada", listOf("ada", "me"), shared = testSecrets)
        val now = json.encodeToString(PersistedBetaBundle(conversationMeta = mapOf("c" to meta), smallGroups = mapOf("g" to group)))
        fun open(saved: JsonObject) = savedInThisForm { json.decodeFromString<PersistedBetaBundle>(saved.toString()) }
        val saved = json.parseToJsonElement(now).jsonObject
        assertEquals(setOf("c"), open(saved).conversationMeta.keys)
        assertEquals(setOf("g"), open(JsonObject(saved + ("from a later version" to JsonObject(emptyMap())))).smallGroups.keys)
        for ((path, field) in listOf(
            listOf("conversationMeta", "c") to "me", listOf("conversationMeta", "c") to "peerSide", listOf("smallGroups", "g") to "shared",
        )) {
            val refused = assertFailsWith<OldAccountException>(field) { open(saved.without(path, field)) }
            assertEquals(HaydnErrorCopy.OLD_ACCOUNT, HaydnErrorCopy.account(refused, restoring = true))
        }
        assertFailsWith<OldAccountException> {
            savedInThisForm {
                json.decodeFromString<PendingRestoreTransaction>(
                    json.parseToJsonElement(json.encodeToString(setup("00"))).jsonObject.without(emptyList(), "backupKeysHex").toString(),
                )
            }
        }
        assertNull(
            savedInThisForm {
                json.decodeFromString<PendingRestoreTransaction>(
                    json.parseToJsonElement(json.encodeToString(setup("00").copy(socks5ProxyAddress = "127.0.0.1:9050"))).jsonObject.without(emptyList(), "socks5ProxyAddress").toString(),
                )
            }.socks5ProxyAddress,
        )
        assertEquals(
            "127.0.0.1:9050",
            savedInThisForm {
                json.decodeFromString<PendingRestoreTransaction>(json.encodeToString(setup("00").copy(socks5ProxyAddress = "127.0.0.1:9050")))
            }.socks5ProxyAddress,
        )
        // A key that is closed or a file that is damaged is another matter.
        assertFailsWith<IllegalStateException> { savedInThisForm { error("locked") } }.let { assertTrue(it !is OldAccountException) }
    }

    @Test
    fun aRestoreWithoutBackupKeysWaitsForTheWords() {
        val waiting = assertFailsWith<IllegalStateException> { setup("").backupKeys() }
        assertEquals(HaydnErrorCopy.ACCOUNT_UNAVAILABLE, HaydnErrorCopy.account(waiting, restoring = true), "the user hears what to do")
        val keys = RecoveryBackupCrypto.deriveSubkeys(Bip39.toSeed64(Bip39.generate24Words()))
        val (dir, archive) = setup((keys.dirKey + keys.archiveKey).toHexLower()).backupKeys()
        assertContentEquals(keys.dirKey, dir)
        assertContentEquals(keys.archiveKey, archive)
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
