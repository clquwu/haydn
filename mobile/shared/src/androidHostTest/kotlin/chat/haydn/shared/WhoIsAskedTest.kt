package chat.haydn.shared

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking

/** Servers with https addresses that only exist in this process. All others work as usual. */
internal object MadeUpServers {
    class Asked(val url: URL, val headers: Map<String, String>, val method: String, val body: ByteArray, val readTimeoutMs: Int)

    val hosts = ConcurrentHashMap<String, (Asked) -> Pair<Int, ByteArray>>()

    private class Connection(url: URL, private val answer: (Asked) -> Pair<Int, ByteArray>) : HttpURLConnection(url) {
        private val sent = HashMap<String, String>()
        private val body = ByteArrayOutputStream()
        private val reply by lazy { answer(Asked(url, sent, requestMethod, body.toByteArray(), readTimeout)) }
        override fun setRequestProperty(key: String, value: String) { sent[key.lowercase()] = value }
        override fun addRequestProperty(key: String, value: String) = setRequestProperty(key, value)
        override fun getOutputStream() = body
        override fun getResponseCode() = reply.first
        override fun getInputStream() = if (reply.first >= 400) throw IOException("HTTP ${reply.first}") else ByteArrayInputStream(reply.second)
        override fun getErrorStream() = ByteArrayInputStream(reply.second)
        override fun getHeaderField(name: String): String? = null
        override fun getContentLengthLong() = reply.second.size.toLong()
        override fun getContentLength() = reply.second.size
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
    }

    init {
        val usual = URL("https://usual.example")
        URL.setURLStreamHandlerFactory { protocol ->
            if (protocol != "https") null else object : URLStreamHandler() {
                override fun getDefaultPort() = 443
                override fun openConnection(url: URL): URLConnection =
                    hosts[url.host]?.let { Connection(url, it) } ?: URL(usual, url.toString()).openConnection()
                override fun openConnection(url: URL, proxy: Proxy): URLConnection =
                    hosts[url.host]?.let { Connection(url, it) } ?: URL(usual, url.toString()).openConnection(proxy)
            }
        }
    }
}

/** Goes through all kinds of requests, and looks at what the network sees. Call credentials need the clock of a phone. */
class WhoIsAskedTest {
    private fun at(name: String) = "https://$name.made-up.example"
    private val operators = mapOf("a" to "Haydn", "b" to "Haydn", "c" to "Club", "e" to "School")
    private fun listed(names: String) = ServerList(1, 1, names.map { "$it" }.map { name ->
        ListedServer(at(name), operators.getValue(name), "", "0a".repeat(32), known = operators[name] == "Haydn", job = if (name == "e") "keeps" else "")
    })
    /** Club only passes requests on, School keeps chats together with us. */
    private var list = listed("abce")
    private class Seen(val by: String, val target: String, val path: String) {
        /** Says nothing about an account: a server's key, or the one for vouchers. */
        val isHarmless get() = path.startsWith("/v1/forward/")
    }
    private val seen = CopyOnWriteArrayList<Seen>()
    private val down = ConcurrentHashMap.newKeySet<String>()
    private var forVouchers = 502 to ByteArray(0)
    /** These lose real requests on the way, but still name keys. */
    private val losing = ConcurrentHashMap.newKeySet<String>()

    @BeforeTest
    fun start() {
        for (name in "abce".map(Char::toString)) MadeUpServers.hosts["$name.made-up.example"] = { asked ->
            val target = asked.headers["x-haydn-forward-to"].orEmpty().removePrefix("https://").substringBefore('.')
            seen += Seen(name, target, asked.url.path)
            if (name in down || name in losing && asked.url.path == "/v1/forward") throw IOException("down")
            if (target in down) 502 to ByteArray(0)
            else if (asked.url.path.endsWith("/vouchers")) forVouchers
            else if (asked.url.path.endsWith("/key")) 200 to """{"identity_hex":"${"0a".repeat(32)}","key_hex":"${"09" + "00".repeat(31)}"}""".toByteArray()
            // The server that it is for doesn't answer. What it is asked was sealed anyway.
            else 502 to ByteArray(0)
        }
    }

    @AfterTest
    fun stop() = "abce".forEach { MadeUpServers.hosts.remove("$it.made-up.example") }

    private fun client(own: String, noRoom: String = "", proxy: String = "", outages: ServerOutages = ServerOutages(), passing: PassingOn = PassingOn()) = HttpRelayClient(
        own.map { at("$it") }, socks5ProxyAddress = proxy, keyring = ServerKeyring({ list }), outages = outages, roomOf = { server -> if (noRoom.any { at("$it") == server }) Room.FULL else Room.FREE }, passing = passing,
    )

    private val id = "ab".repeat(32)
    private val proof: OperatorProofSigner = { "proof" }

    /** Each with one server that it is for. */
    private fun requests(target: String): Map<String, suspend HttpRelayClient.() -> Any?> = mapOf(
        "health" to { health(target, null) },
        "chat messages" to { exchangeDeliveryBlocking(byteArrayOf(1, 2, 3), target) },
        "a chat's second server" to { putMirror(target, "/v1/delivery/groups/$id/mirror", ByteArray(2), proof) },
        "closing a chat" to { closeChats(target, "/v1/delivery/groups/$id/close", proof) },
        "invites" to { createInvite(ByteArray(2), proof, target) },
        "an answer to an invite" to { fetchInviteDecision("ab".repeat(16), proof, target) },
        "usernames" to { lookupExactHandleOnOperator("ada", target) },
        "own username" to { fetchOwnHandleOnOperator(id, target, proof) },
        "accounts" to { accountStatus(target, id) },
        "wake-ups" to { postWake(id, WakeKind.entries.first(), target) },
        "looking for wake-ups" to { checkWake(listOf(id), target) },
        "what changed" to { askWhatChanged(listOf(id), target) },
        "vouchers" to { voucherOffer(target) },
        "vouchers for pieces" to { voucherOffer(target, VoucherKind.PASSING) },
        "the key for vouchers" to { lookAtVouchers(target, VoucherKind.FILES) },
        "the key for vouchers for pieces" to { lookAtVouchers(target, VoucherKind.PASSING) },
        "a piece" to { putPiece(target, id, ByteArray(9), "1.2.3") },
        "taking a piece" to { takePiece(target, id) },
        "a piece that was taken" to { pieceTaken(target, id) },
        "waiting for a piece" to { awaitPiece(target, id, PieceIs.THERE, 1) },
        "group boxes" to { postToBox(GroupBox(target, id, id), ByteArray(9), 60) },
        "making a group box" to { makeBox(GroupBox(target, id, id)) { proof } },
        "app updates" to { fetchReleasePiece(target, "haydn-7.apk", 0) },
        "crash reports" to { sendCrashReport(target, ByteArray(9), "1") },
    )

    /** For these the app picks the servers itself. */
    private val others: Map<String, suspend HttpRelayClient.() -> Any?> = mapOf(
        "files" to { putEncryptedBlob(id, ByteArray(9), proof, false, emptyMap(), null) },
        "reading files" to { getEncryptedBlobChecked(id, emptyList()) { true } },
        "backups" to { putBackupSlot(id, 1, ByteArray(9), proof) },
        "reading backups" to { getBackupSlotCandidates(id, proof) {} },
        "backup pieces" to { putBackupChunk(id, ByteArray(9), proof) },
        "GIFs" to { searchGifs("cat") },
    )

    private fun HttpRelayClient.run(name: String, request: suspend HttpRelayClient.() -> Any?): List<Seen> {
        seen.clear()
        runBlocking { runCatching { request() } }
        assertTrue(seen.isNotEmpty(), "$name asked nobody")
        for (one in seen) assertTrue(one.target.isNotEmpty() && one.path.startsWith("/v1/forward"), "$name went directly to ${one.by}: ${one.path}")
        return seen.toList()
    }

    /** What an operator could put together: whose IP address it is, from passing on, and what is kept, from being asked. */
    private fun check(name: String, asked: List<Seen>, kept: String) {
        val keepers = kept.map { operators["$it"] }.toSet()
        for (one in asked) if (!one.isHarmless) assertFalse(operators[one.by] in keepers, "$name: ${one.by} keeps this and passed it on to ${one.target}")
        assertTrue(asked.any { !it.isHarmless || "key for vouchers" in name }, "$name asked only for keys")
    }

    /** All kinds of requests, to each server that something can be kept on. */
    private fun checkAll(own: String, kept: String) {
        for (target in kept) for ((name, request) in requests(at("$target"))) check("$name for $target", client(own).run("$name for $target", request), kept)
        for ((name, request) in others) check(name, client(own).run(name, request), kept)
    }

    @Test
    fun withOneOtherOperatorItSeesOnlyTheAddressAndWeOnlyTheChat() {
        list = listed("abc")
        checkAll("ab", kept = "ab")
        assertTrue(seen.none { it.target == "c" })
        // Somebody who removed one of ours is still protected.
        checkAll("a", kept = "a")
    }

    @Test
    fun withTwoOtherOperatorsAThirdOnePassesOn() = checkAll("abe", kept = "abe")

    @Test
    fun withOnlyOursTheOtherOnePassesOn() {
        list = listed("ab")
        for ((name, request) in requests(at("a"))) assertEquals(setOf("b"), client("ab").run(name, request).map { it.by }.toSet(), name)
    }

    /** A phone's connection stops for a moment all the time. That is no reason to go through our other server. */
    @Test
    fun aRequestThatGotLostDoesNotGoThroughUs() {
        losing += "c"
        for ((name, request) in requests(at("a"))) check(name, client("ab").run(name, request) + Seen("c", "a", "/v1/forward"), "ab")
        // Neither does it when the server that it is for is down.
        losing.clear()
        down += "a"
        for ((name, request) in requests(at("a"))) check(name, client("ab").run(name, request) + Seen("c", "a", "/v1/forward"), "ab")
    }

    /** Not one of ours, although it seems to be down: a request to it got lost, or somebody else couldn't reach it. */
    @Test
    fun aServerThatOnlySeemsToBeDownIsAskedAgainBeforeOneOfOurs() {
        for ((name, request) in requests(at("a"))) {
            val now = System.currentTimeMillis()
            val outages = ServerOutages().apply { failed(at("c"), now, now); answered(at("b"), now + 1) }
            assertTrue(outages.skip(at("c"), now + 1))
            val asked = client("ab", outages = outages).run(name, request)
            check(name, asked, "ab")
            assertTrue(asked.any { it.by == "c" && it.target == "a" }, "$name: $asked")
        }
    }

    /** What happens after a start: many things at once, on several servers, while requests get lost and servers are down. */
    @Test(timeout = 120_000)
    fun manyRequestsAtTheSameMomentNeverGoThroughUs() {
        repeat(6) { round ->
            down.clear(); losing.clear()
            if (round % 2 == 0) losing += "c" else down += listOf("a", "b", "e")[round / 2 % 3]
            val everything = "abe".flatMap { requests(at("$it")).entries.toList() } + others.entries
            seen.clear()
            val outages = ServerOutages()
            val passing = PassingOn()
            runBlocking {
                everything.shuffled().map { (_, request) ->
                    async(Dispatchers.IO) { runCatching { client("abe", outages = outages, passing = passing).request() } }
                }.awaitAll()
            }
            for (one in seen) if (!one.isHarmless) assertEquals("c", one.by, "round $round: ${one.by} passed on to ${one.target}, down: $down, losing: $losing")
        }
    }

    @Test
    fun refusalsAtTheSameMomentCountOnce() {
        var now = 1_000_000L
        val passing = PassingOn { now }
        repeat(50) { passing.refused("c") }
        assertTrue(passing.isFit("c"))
        repeat(2) { now += 25_000; passing.refused("c") }
        assertFalse(passing.isFit("c"))
    }

    @Test
    fun aServerThatNamesKeysButPassesNothingOnIsReplaced() {
        var now = 1_000_000L
        val passing = PassingOn { now }
        fun ask() = client("ab", passing = passing).run("accounts") { accountStatus(at("a"), id) }.filter { !it.isHarmless }.map { it.by }
        repeat(3) { assertEquals(setOf("c"), ask().toSet()); now += 25_000 }
        assertEquals("b", ask().first { it != "c" })
        now += 15 * 60_000
        assertEquals("c", ask().first(), "it gets another chance")
    }

    /** The server itself never hears that this phone looks. */
    @Test
    fun anotherServerNamesTheKeyForVouchers() {
        val offer = """{"week":7,"key":"k7","key_before":"k6","unit":1000,"until_ms":9}""".toByteArray()
        fun look(code: Int, body: ByteArray = ByteArray(0)): Result<SeenOffer> {
            forVouchers = code to body
            seen.clear()
            return runBlocking { runCatching { client("ab").lookAtVouchers(at("a"), VoucherKind.FILES) } }
        }
        val found = look(200, offer).getOrThrow()
        assertEquals(VoucherOffer(7, "k7", "k6", 1000, 9) to true, found.offer to found.forEverybody)
        assertEquals(listOf("/v1/forward/vouchers" to "a"), seen.map { it.path to it.target })
        assertEquals("c", seen.single().by)
        assertEquals(null to true, look(204).getOrThrow().let { it.offer to it.forEverybody })
        assertTrue(look(409).exceptionOrNull() is OtherVoucherKeyException)
        assertEquals(1, seen.size)
        // No answer about it isn't a reason to believe the server itself.
        look(502)
        assertTrue(seen.all { it.isHarmless && it.target == "a" }, seen.map { it.path }.toString())
        // A server that doesn't know this question passes one on.
        look(404)
        assertEquals("/v1/forward/vouchers", seen.first().path)
        assertTrue(seen.drop(1).isNotEmpty() && seen.drop(1).all { it.path in setOf("/v1/forward/key", "/v1/forward") }, seen.map { it.path }.toString())
    }

    @Test
    fun aFullOtherServerIsntAskedForRoomButItsRequestsStillGoThroughTheThird() {
        val asked = client("abe", noRoom = "e").run("files", others.getValue("files"))
        assertTrue(asked.first { !it.isHarmless }.target in setOf("a", "b"), "the file goes to one of ours first")
        check("files", asked, "abe")
    }

    @Test
    fun oursTogetherOnlyWhileNobodyElsePassesOn() {
        down += "c"
        for (names in arrayOf("abc" to "ab", "abce" to "abe")) {
            list = listed(names.first)
            for ((name, request) in requests(at("a"))) {
                val real = client(names.second).run(name, request).map { it.by }
                assertTrue("b" in real && real.indexOf("c") < real.lastIndexOf("b"), "$name: $real")
                assertTrue("e" !in client(names.second).run(name, request).filter { !it.isHarmless }.map { it.by }, "$name: it keeps chats")
            }
        }
        // Back again, without waiting for the outage to be forgotten.
        down.clear()
        for ((name, request) in requests(at("a"))) check(name, client("ab").run(name, request), "ab")
    }

    @Test
    fun withBothOfOursDownTheOthersShareTheWork() {
        down += setOf("a", "b")
        for ((name, request) in requests(at("e"))) assertEquals(setOf("c"), client("abe").run(name, request).filter { !it.isHarmless }.map { it.by }.toSet() + "c", name)
        // With only one other server nothing goes there: it would see everything.
        list = listed("abc")
        for ((name, request) in requests(at("a"))) assertTrue(client("ab").run(name, request).none { it.target == "c" }, name)
    }

    /** The app waits then, because the last one would see the IP address and the chat. */
    @Test
    fun withTheOneThatPassesOnAndOneOfOursDownNothingGoesToTheLastOne() {
        list = listed("abc")
        down += setOf("b", "c")
        val outages = ServerOutages()
        assertFalse(client("ab", outages = outages).nobodyPassesOnTo(at("a")), "nothing was tried yet")
        for ((name, request) in requests(at("a"))) {
            assertTrue(client("ab", outages = outages).run(name, request).none { it.by == "a" }, name)
            // The app says that it waits when it sees this, and the last one answers.
            assertTrue(client("ab", outages = outages).nobodyPassesOnTo(at("a")), "already after $name")
        }
        assertFailsWith<NoPairException> { runBlocking { client("ab", outages = outages).voucherOffer(at("a")) } }
        // Either of the two is enough.
        for (back in listOf("b", "c")) {
            down -= back
            for ((name, request) in requests(at("a"))) {
                val after = ServerOutages()
                assertTrue(client("ab", outages = after).run(name, request).any { (!it.isHarmless || "key for vouchers" in name) && it.by == back && it.target == "a" }, "$name with $back")
                assertFalse(client("ab", outages = after).nobodyPassesOnTo(at("a")), "$name with $back")
            }
            down += back
        }
    }

    @Test
    fun oneOutsideServerAloneIsNeverEnough() {
        down += setOf("a", "b", "c")
        for ((name, request) in requests(at("e"))) assertTrue(client("abe").run(name, request).none { it.by == "e" }, name)
        // It isn't down, but groups have to know that nothing gets there, so that they go on over Quilibrium.
        val outages = ServerOutages()
        assertFailsWith<NoPairException> { runBlocking { client("abe", outages = outages).voucherOffer(at("e")) } }
        val now = System.currentTimeMillis()
        assertTrue(outages.isAlone(at("e"), now))
        assertFalse(outages.isSilent(at("e")))
        assertFalse(outages.isAlone(at("e"), now + 10 * 60_000L), "it is asked again before")
        outages.passedOn(at("e"))
        assertFalse(outages.isAlone(at("e"), now))
    }

    /** Behind a proxy it may be asked directly. A question that the server holds needs as long there as through others. */
    @Test
    fun aHeldQuestionGetsItsTimeAlsoWhenTheLastServerIsAskedDirectly() {
        down += setOf("a", "b", "c")
        val usual = MadeUpServers.hosts.getValue("e.made-up.example")
        val direct = CopyOnWriteArrayList<Pair<String, Int>>()
        MadeUpServers.hosts["e.made-up.example"] = { asked ->
            if (asked.url.path.startsWith("/v1/passing/")) { direct += asked.method to asked.readTimeoutMs; 200 to """{"is":"there"}""".toByteArray() } else usual(asked)
        }
        val outages = ServerOutages()
        repeat(2) { runBlocking { runCatching { client("abe", proxy = "127.0.0.1:9", outages = outages).awaitPiece(at("e"), id, PieceIs.THERE, 60) } } }
        assertEquals(setOf("GET" to 80_000), direct.toSet())
    }

    @Test
    fun keyProbeGivesClubAndOursTheSameTimeoutEvenWhenClubCountedAsDown() {
        val timeouts = CopyOnWriteArrayList<Pair<String, Int>>()
        for (name in listOf("b", "c")) {
            val base = MadeUpServers.hosts.getValue("$name.made-up.example")
            MadeUpServers.hosts["$name.made-up.example"] = { asked ->
                if (asked.url.path == "/v1/forward/key") timeouts += name to asked.readTimeoutMs
                base(asked)
            }
        }
        // Club counts as down (silent while another server answered), target a is silent/down.
        val outages = ServerOutages()
        val now = System.currentTimeMillis()
        outages.failed(at("c"), now - 1_000L, now)
        outages.answered(at("b"), now)
        assertTrue(outages.isDown(at("c")))
        // Ensure c is still tried when probing keys so Club and ours get the exact same timeout.
        down += "a"
        list = listed("abc")
        val asked = client("ab", outages = outages).run("accounts") { accountStatus(at("a"), id) }
        val cKey = timeouts.filter { it.first == "c" }.map { it.second }
        val bKey = timeouts.filter { it.first == "b" }.map { it.second }
        assertTrue(cKey.isNotEmpty() && bKey.isNotEmpty(), "expected key probes to both c and b, got $timeouts")
        assertEquals(bKey.toSet(), cKey.toSet(), "Club and ours must get the same readTimeoutMs in key probes")
        assertTrue(asked.filter { it.by == "b" }.all { it.path == "/v1/forward/key" }, "nothing except /v1/forward/key should go through b: ${asked.map { it.by to it.path }}")
    }
}
