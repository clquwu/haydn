package chat.haydn.shared

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class VouchersTest {
    private val day = 24L * 3_600_000
    private fun voucher(week: Long, name: String, untilMs: Long = 100 * day) = Voucher(week, 1000, untilMs, name)
    private fun offer(week: Long, key: String, before: String) = VoucherOffer(week, key, before, 1000, (week + 2) * 7 * day)

    @Test
    fun `the oldest pay first and one file takes them from one week`() {
        val purse = VoucherPurse(listOf(voucher(8, "c"), voucher(7, "a"), voucher(8, "d"), voucher(8, "e")))
        val (small, left) = assertNotNull(purse.pay(1000))
        assertEquals("7.a", small.header)
        assertEquals(listOf("c", "d", "e"), left.vouchers.map { it.text })
        val (large, rest) = assertNotNull(purse.pay(1001))
        assertEquals("8.c,d", large.header)
        assertEquals(listOf("a", "e"), rest.vouchers.map { it.text })
        assertNull(purse.pay(3001))
        assertNull(VoucherPurse().pay(1))
    }

    @Test
    fun `vouchers that end within the hour are not used`() {
        val purse = VoucherPurse(listOf(voucher(1, "old", 10 * day), voucher(2, "new", 17 * day)))
        assertEquals(listOf("old", "new"), purse.fresh(10 * day - 3_600_001).vouchers.map { it.text })
        assertEquals(listOf("new"), purse.fresh(10 * day - 3_600_000).vouchers.map { it.text })
    }

    private val week = 7 * day
    private fun VoucherPurse.looks(offer: VoucherOffer, atMs: Long) = assertNotNull(with(offer, atMs))

    @Test
    fun `a server that shows this phone another key is noticed, also after the week ended`() {
        val first = VoucherPurse().looks(offer(7, "k7", "k6"), 7 * week)
        assertNull(first.with(offer(7, "other", "k6"), 7 * week + day))
        assertNull(first.with(offer(7, "k7", "other"), 7 * week + day))
        assertNull(first.with(offer(8, "k8", "other"), 8 * week))
        val next = first.looks(offer(8, "k8", "k7"), 8 * week)
        assertEquals(mapOf(7L to "k7", 8L to "k8"), next.keys)
        assertNotNull(next.with(offer(12, "k12", "k11"), 12 * week))
    }

    /** A payment names the week, and its size shows how much one voucher pays for. */
    @Test
    fun `anything else that is different could mark a phone too`() {
        val first = VoucherPurse().looks(offer(8, "k8", "k7"), 8 * week)
        assertNull(first.with(offer(8, "k8", "k7").copy(unit = 999), 8 * week + day))
        assertNull(first.with(offer(8, "k8", "k7").copy(untilMs = 1), 8 * week + day))
        assertNull(first.with(offer(7, "k7", "k6"), 8 * week + day), "an earlier week")
        val madeUp = VoucherPurse().looks(offer(9, "mine", "also mine"), 8 * week)
        assertNull(madeUp.with(offer(8, "k8", "k7"), 8 * week + day), "a week of its own")
    }

    @Test
    fun `only two looks at different moments make it sure, and only for that week`() {
        fun VoucherPurse.sure(atMs: Long) = isSure(VoucherKind.FILES, atMs)
        val offer = offer(8, "k8", "k7")
        val once = VoucherPurse().looks(offer, 8 * week)
        val atOnce = once.looks(offer, 8 * week + 4_999)
        assertEquals(listOf(false, false, false), listOf(VoucherPurse(), once, atOnce).map { it.sure(8 * week + 5_000) })
        val twice = atOnce.looks(offer, 8 * week + 5_000)
        assertTrue(twice.sure(9 * week - 1))
        assertEquals(false, twice.sure(9 * week))
        assertEquals(false, twice.looks(offer(9, "k9", "k8"), 9 * week).sure(9 * week))
        // For pieces that are passed on, there is a key for each day.
        val passing = VoucherPurse().looks(offer(60, "k60", "k59"), 60 * day).looks(offer(60, "k60", "k59"), 60 * day + 9_000)
        assertEquals(listOf(true, false), listOf(61 * day - 1, 61 * day).map { passing.isSure(VoucherKind.PASSING, it) })
    }

    @Test
    fun `one look is enough at what another server got for everybody`() {
        val purse = assertNotNull(VoucherPurse().with(offer(8, "k8", "k7"), 8 * week, forEverybody = true))
        assertTrue(purse.isSure(VoucherKind.FILES, 8 * week))
        assertNull(purse.with(offer(8, "other", "k7"), 8 * week, forEverybody = true))
        assertNull(purse.with(offer(8, "other", "k7"), 8 * week), "nor from the server itself")
    }

    /** It gives everybody who looks a key of their own, and has to say the same one to the same phone without knowing who it is. */
    @Test
    fun `a server that marks phones is caught before the account asks`() {
        val phones = List(5) { VoucherPurse().looks(offer(8, "for look $it", "k7"), 8 * week) }
        val seenAgain = phones.mapIndexed { i, purse -> purse.with(offer(8, "for look ${(i + 1) % 5}", "k7"), 8 * week + day) }
        assertEquals(List<VoucherPurse?>(5) { null }, seenAgain)
    }

    private class Payments(var left: Int) : FilePayments {
        val back = mutableListOf<String>()
        override suspend fun take(server: String, bytes: Int) = if (left-- > 0) Payment("paid$left", emptyList()) else null
        override suspend fun giveBack(server: String, payment: Payment) { back += payment.header }
    }

    /** What was sent and the answer, for a server that answers with [codes]. */
    private fun send(payments: Payments, bytes: Int, vararg codes: Int) = runBlocking {
        val sent = mutableListOf<String?>()
        val answer = payments.sendPaid("s", bytes) { header -> UploadAnswer(codes[sent.size]).also { sent += header } }
        answer.code to sent
    }

    @Test
    fun `only small files go without vouchers, as long as there is room`() {
        val payments = Payments(2)
        assertEquals(201 to listOf<String?>(null), send(payments, 1000, 201))
        assertEquals(201 to listOf(null, "paid1"), send(payments, 1000, 507, 201))
        assertEquals(201 to listOf<String?>("paid0"), send(payments, 1_000_000, 201))
        assertEquals(emptyList(), payments.back)
    }

    @Test
    fun `the first part of a file needs no voucher, and a full chat is not asked again on that day`() {
        var now = 0L
        val full = FullChats { now }
        val sent = mutableListOf<String?>()
        fun part(chat: String, bytes: Int) = runBlocking {
            object : FilePayments by Payments(9) {
                override fun isChatFull(server: String) = full.isFull(chat, server)
                override fun noteChatFull(server: String) = full.note(chat, server)
            }.sendPaid("s", bytes) { header -> sent += header; if (header == null && chat == "full") UploadAnswer(507, NoRoom.CHAT_FULL) else UploadAnswer(201) }
        }
        part("empty", FilePieces.FIRST_PART)
        assertEquals(listOf<String?>(null), sent)
        repeat(3) { part("full", FilePieces.FIRST_PART) }
        assertEquals(listOf(null, "paid8", "paid8", "paid8"), sent.drop(1))
        sent.clear()
        now += 24 * 3_600_000L
        part("full", FilePieces.FIRST_PART)
        part("empty", FilePieces.PART)
        assertEquals(listOf(null, "paid8", "paid8"), sent)
    }

    @Test
    fun `without vouchers a large file still gets the little room that each chat has`() {
        assertEquals(201 to listOf<String?>(null), send(Payments(0), 1_000_000, 201))
        assertEquals(507 to listOf<String?>(null), send(Payments(0), 1000, 507))
        assertEquals(201 to listOf("paid0", null), send(Payments(1), 1_000_000, 402, 201))
    }

    @Test
    fun `vouchers come back when the file was not stored, but not if the server refused them`() {
        val payments = Payments(3)
        assertEquals(503, send(payments, 1_000_000, 503).first)
        assertEquals(402, send(payments, 1_000_000, 402, 402).first)
        assertFailsWith<IOException> { runBlocking { payments.sendPaid("s", 1_000_000) { throw IOException("gone") } } }
        assertEquals(listOf("paid2", "paid0"), payments.back)
    }

    private fun reason(word: String, left: Long? = null) = NoRoomAnswer.from("""{"why":"$word"${left?.let { ""","left_bytes":$it""" }.orEmpty()}}""")

    @Test
    fun `each reason of a server has its message, and an unknown one is a full server`() {
        val said = mapOf(
            "server_full" to HaydnErrorCopy.NO_ROOM_ON_SERVERS,
            "account_full" to HaydnErrorCopy.NO_ROOM_FOR_ME,
            "too_many_files" to HaydnErrorCopy.NO_ROOM_FOR_ME,
            "chat_full" to HaydnErrorCopy.NO_ROOM_ON_SERVERS,
            "other_key" to HaydnErrorCopy.SERVER_SHOWED_OTHER_KEY,
            "something_new" to HaydnErrorCopy.NO_ROOM_ON_SERVERS,
        )
        assertEquals(NoRoom.entries.size + 1, said.size)
        for ((word, message) in said) {
            assertEquals(message, reason(word).why.message, word)
            assertEquals(message, HaydnErrorCopy.send(NotDoneException(message), "Couldn’t send."), word)
        }
        for (body in listOf("", "no room", "{}")) assertEquals(NoRoomAnswer(), NoRoomAnswer.from(body))
        assertEquals(3_000_000, reason("account_full", 3_000_000).leftBytes)
    }

    @Test
    fun `a chat without room gets vouchers, and says why if there are none`() {
        val full = UploadAnswer(507, NoRoom.CHAT_FULL)
        fun send(why: NoRoom?, bytes: Int, answer: UploadAnswer = full) = runBlocking {
            object : FilePayments by Payments(0) { override suspend fun whyNone(server: String) = why }.sendPaid("s", bytes) { answer }
        }
        for (bytes in listOf(1000, 1_000_000)) {
            assertEquals(NoRoom.TOO_MANY_FILES, send(NoRoom.TOO_MANY_FILES, bytes).why)
            assertEquals(NoRoom.CHAT_FULL, send(null, bytes).why)
            assertEquals(NoRoom.SERVER_FULL, send(NoRoom.ACCOUNT_FULL, bytes, UploadAnswer(507, NoRoom.SERVER_FULL)).why)
        }
        // With one there is room again.
        assertEquals(201, runBlocking { Payments(1).sendPaid("s", 1000) { if (it == null) full else UploadAnswer(201) } }.code)
    }

    @Test
    fun `when fewer vouchers are left, the phone asks for those at once`() {
        val now = 5 * day + 1
        fun refused(kind: VoucherKind, word: String, left: Long?) =
            VoucherPurse().refused(kind, kind.atOnce, 1000, VoucherAnswer(507, null, reason(word, left)), now)
        for (kind in VoucherKind.entries) {
            assertEquals(3, refused(kind, "account_full", 3999).second)
            assertEquals(0, refused(kind, "account_full", 999).second)
            assertEquals(0, refused(kind, "server_full", null).second)
            // Never the same number again, or it would go on forever.
            assertEquals(0, refused(kind, "account_full", 1_000_000).second)
        }
        val files = refused(VoucherKind.FILES, "server_full", null).first
        assertEquals(now + day / 4 to NoRoom.SERVER_FULL, files.noneUntilMs to files.why)
        // Those of a day come back when it ends.
        val passing = refused(VoucherKind.PASSING, "account_full", 0).first
        assertTrue(passing.isUsedUp && passing.noneUntilMs in 6 * day..6 * day + 600_000)
        val other = VoucherPurse(why = NoRoom.ACCOUNT_FULL).refused(VoucherKind.FILES, 10, 1000, VoucherAnswer(409, null), now).first
        assertEquals(now + 60_000 to null, other.noneUntilMs to other.why)
    }

    @Test
    fun `a broken voucher answer or bad hex throws an IOException`() = runBlocking<Unit> {
        val before = WayOut.now
        WayOut.now = Way()
        val server = java.net.ServerSocket(0, 10, java.net.InetAddress.getByName("127.0.0.1"))
        val url = "http://127.0.0.1:${server.localPort}"
        val client = HttpRelayClient(listOf(url), liveWay = { WayOut.current() }, longestMs = 2_000)
        try {
            fun answer(body: String) = kotlin.concurrent.thread(isDaemon = true) {
                server.accept().use { socket ->
                    val input = socket.getInputStream().bufferedReader()
                    var contentLength = 0
                    while (true) {
                        val line = input.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    repeat(contentLength) { if (input.read() < 0) return@use }
                    val bytes = body.encodeToByteArray()
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".encodeToByteArray() + bytes)
                }
            }
            for (bad in listOf("{", """{"week":1}""")) {
                val t = answer(bad)
                assertFailsWith<IOException>(bad) { client.voucherOffer(url) }
                t.join(5_000)
            }
            for (bad in listOf("{", """{"signed":[]}""")) {
                val t = answer(bad)
                assertFailsWith<IOException>(bad) {
                    client.askForVouchers(url, VoucherKind.FILES, 1, emptyList()) { { "proof" } }
                }
                t.join(5_000)
            }
            assertFailsWith<IOException> { readVouchers { "zz".hexToBytes() } }
            assertFailsWith<IOException> { readVouchers { "abc".hexToBytes() } }
        } finally {
            server.close()
            WayOut.now = before
        }
    }
}
