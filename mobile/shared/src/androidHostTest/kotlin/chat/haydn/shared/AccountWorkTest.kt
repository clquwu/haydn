package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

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

    /** The server has the same test, with the same numbers. */
    @Test
    fun theAppAndTheServerAgree() = runBlocking {
        val account = "07".repeat(32)
        // The first good number of each part. A phone may also find a later one, if several cores search.
        "00000004000000080000000b000000050000000b000000050000000100000003".chunked(8).forEachIndexed { place, number -> assert(isGood(account, place, number)) }
        val answer = AccountWork.compute(account, 5)!!
        assertEquals(32, answer.length)
        answer.chunked(8).forEachIndexed { place, number -> assert(isGood(account, place, number)) }
        assertEquals(8, AccountWork.compute(account, 0)!!.length)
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

    @Test
    fun whatWasComputedCountsOnEveryServerAndAfterARestart() = runBlocking {
        val account = "07".repeat(32)
        val told = mutableListOf<String>()
        val works = AccountWorks(tell = { told += it })
        val number = works.compute(account, 3)
        assertEquals(number, works.compute(account, 3))
        assertEquals(number, works.compute(account, 1), "a server that asks for less takes it too")
        assertEquals(2, told.count { "before" in it })
        // Another account has to work itself.
        assert(works.compute("08".repeat(32), 3) != null && told.size == 4 && "from 0" in told.last())

        assertEquals(emptyMap(), works.forAccounts(setOf("09".repeat(32))), "an account that is gone leaves nothing")
        val saved = works.forAccounts(setOf(account))
        assertEquals(setOf(account), saved.keys)
        val restarted = AccountWorks({ saved }, { told += it })
        assertEquals(number, restarted.compute(account, 3))
        assertEquals(saved, restarted.forAccounts(setOf(account)))
    }

    @Test
    fun aServerThatAsksForMoreOnlyGetsMoreParts() = runBlocking {
        val account = "07".repeat(32)
        val told = mutableListOf<String>()
        val works = AccountWorks(tell = { told += it })
        val first = works.compute(account, 4)!!
        val before = works.forAccounts(setOf(account)).getValue(account).tries
        val more = works.compute(account, 6)!!
        assertEquals(64, more.length)
        assert(more.startsWith(first) && "from $before " in told.last()) { told }
        more.chunked(8).forEachIndexed { place, number -> assert(isGood(account, place, number)) }
        assertEquals(first, works.compute(account, 4))
        // From 8 bits on there are no more parts, but each is harder. Those that are good enough stay.
        val most = works.compute(account, 7)!!.chunked(8)
        val harder = works.compute(account, 8)!!.chunked(8)
        assertEquals(listOf(16, 16), listOf(most.size, harder.size))
        harder.forEachIndexed { place, number ->
            assert(isGood(account, place, number, zeros = 4))
            if (isGood(account, place, most[place], zeros = 4)) assertEquals(most[place], number)
        }
        assertNull(works.compute(account, 11), "no server may ask for this much")
    }

    @Test
    fun aSearchThatWasCutOffGoesOnWhereItStopped() = runBlocking {
        val account = "07".repeat(32)
        val told = mutableListOf<String>()
        val works = AccountWorks(tell = { told += it })
        // Takes a thousand tries on average.
        assertNull(withTimeoutOrNull(1_000) { works.compute(account, 10) })
        val came = works.forAccounts(setOf(account)).getValue(account)
        assert(came.tries > 0)
        withTimeoutOrNull(500) { works.compute(account, 10) }
        assert("from ${came.tries} " in told.last()) { told }
        val later = works.forAccounts(setOf(account)).getValue(account)
        assert(came.parts.withIndex().all { (place, part) -> later.parts[place].zeros >= part.zeros && later.parts[place].next >= part.next })
    }

    @Test
    fun theComingAccountIsTheOneThatIsMadeAndIsForgottenWhenSomebodyGoesBack() = runBlocking {
        val told = mutableListOf<String>()
        val works = AccountWorks(tell = { told += it })
        val accounts = mutableListOf<String>()
        val coming = ComingAccount(works) { words -> words.joinToString().hashCode().toHexString().repeat(8).also { accounts += it } }
        coming.prepare()
        coming.prepare()
        assertEquals(1, accounts.size, "a pause keeps the account")
        assert("before" in told.last())
        assertEquals(24, coming.take()!!.size)
        coming.forget()
        works.compute(accounts.single(), AccountWork.USUAL_BITS)
        assert("before" in told.last()) { "the real account keeps what was computed" }

        coming.prepare()
        coming.forget()
        assertNull(coming.take())
        assertEquals(emptyMap(), works.forAccounts(setOf(accounts.last())))
    }
}

/** Whether a server would take this part. Several numbers are right, and which one is found first depends on the threads. */
internal fun isGood(accountIdHex: String, place: Int, number: String, zeros: Int = 3): Boolean =
    Scrypt(8192, 8).hash("haydn-account-work-v2".encodeToByteArray() + accountIdHex.hexToByteArray() + place.toByte(), number.hexToByteArray(), 8)
        .toHexString().hexToLong().countLeadingZeroBits() >= zeros
