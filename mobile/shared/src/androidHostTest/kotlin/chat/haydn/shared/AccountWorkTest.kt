package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

class AccountWorkTest {
    /** The values in RFC 7914, section 12. */
    @Test
    fun itIsScrypt() {
        assertEquals(
            "77d6576238657b203b19ca42c18a0497f16b4844e3074ae8dfdffa3fede21442fcd0069ded0948f8326a753a0fc81f17e8d3e0fb2e0d3628cf35e20c38d18906",
            Scrypt(16, 1).hash(ByteArray(0), ByteArray(0), 64).toHexString(),
        )
        val scrypt = Scrypt(16384, 8)
        repeat(2) {
            assertEquals(
                "7023bdcb3afd7348461c06cd81fd38ebfda8fbba904f8e3ea9b543f6545da1f2d5432955613f0fcf62d49705242a9af9e61e85dc0d651e40dfcf017b45575887",
                scrypt.hash("pleaseletmein".encodeToByteArray(), "SodiumChloride".encodeToByteArray(), 64).toHexString(),
            )
        }
    }

    /** The server has the same test, with the same number. */
    @Test
    fun theAppAndTheServerAgree() = runBlocking {
        val account = "07".repeat(32)
        assertEquals("0000000000000004", firstNumber(account, 3))
        assertNotNull(AccountWork.compute(account, 5))
        assertNull(AccountWork.compute(account, 11), "no server may ask for this much")
    }

    @Test
    fun aServerCanAskForMoreAndLaterMakeANetworkWait() = runBlocking {
        val account = "07".repeat(32)
        val answers = ArrayDeque(listOf("428 X" to "{\"work\":1}", "428 X" to "{\"work\":3}", "201 X" to "", "429 X" to "{\"new_accounts_in_seconds\":10800}", "429 X" to ""))
        val asked = mutableListOf<String>()
        localServer().onRequest { socket, head, _ ->
            asked += head.lineSequence().first()
            val (status, body) = answers.removeFirst()
            socket.reply(status, body.toByteArray())
        }.use { server ->
            val relay = HttpRelayClient(listOf(server.url), autoTwoHopOhttp = false)
            relay.publishAccountStatement(account, "{}")
            assertEquals(listOf(false, true, true), asked.map { "?work=" in it })
            assertEquals(HaydnErrorCopy.MANY_NEW_ACCOUNTS, assertFailsWith<NewAccountsLaterException> { relay.publishAccountStatement(account, "{}") }.message)
            // Too many requests of any other kind.
            assert(assertFails { relay.publishAccountStatement(account, "{}") } !is NewAccountsLaterException)
        }
    }

    private fun firstNumber(accountIdHex: String, bits: Int): String {
        val scrypt = Scrypt(8192, 8)
        val password = "haydn-account-work-v1".encodeToByteArray() + accountIdHex.hexToByteArray()
        return generateSequence(0L) { it + 1 }.map { it.toHexString() }.first {
            scrypt.hash(password, it.hexToByteArray(), 8).toHexString().hexToLong().countLeadingZeroBits() >= bits
        }
    }
}
