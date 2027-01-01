package chat.haydn.shared

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

/*
 * WebRTC reserves a place on a forwarding server for every address it is given, over UDP and TCP at once. TCP is only
 * needed where a network blocks UDP, so a call first asks the server over UDP. It answers even without a password.
 */

/** One can go down during a call. More would only be reserved for nothing. */
internal const val SERVERS_PER_CALL = 2
private const val TRIES = 2
private const val ANSWER_MS = 400

/**
 * In an order of its own for each account, so that not everybody calls through the same two. It stays the same, because
 * a server for calls sees the IP address and the account, and the others don't have to. With [delays], close ones come first.
 * [alsoAt] are servers that only pass requests on otherwise. The first two have different operators if there are any: which one
 * is closer shows once they are asked, see [withoutNeedlessTcp].
 */
internal fun callServers(
    accountIdHex: String, pool: OperatorFailoverPool, nowMs: Long, choice: ServerChoice = ServerChoice(null), delays: ServerDelays = ServerDelays(),
    alsoAt: List<String> = emptyList(),
): List<String> {
    val healthy = pool.healthyFor(OperatorCapability.TURN, nowMs)
    val order = choice.nearestFirst((pool.operators + alsoAt).distinct(), accountIdHex, delays::to).sortedBy { it !in healthy && it !in alsoAt }
    if (alsoAt.isEmpty()) return order
    val second = order.drop(1).firstOrNull { choice.operatorOf(it) != choice.operatorOf(order[0]) } ?: return order
    return listOf(order[0], second) + (order - order[0] - second)
}

/** Up to [needed] answers in the order of [servers]. Asks only as many at once as are still missing. */
internal suspend fun <T : Any> firstAnswers(servers: List<String>, needed: Int, ask: suspend (String) -> T?): List<T> {
    val answers = mutableListOf<T>()
    var next = 0
    while (answers.size < needed && next < servers.size) {
        val asked = servers.drop(next).take(needed - answers.size)
        next += asked.size
        answers += coroutineScope { asked.map { async { ask(it) } }.awaitAll() }.filterNotNull()
    }
    return answers
}

private class Checked(val servers: List<TurnCredentials>, val network: Int, val result: List<TurnCredentials>)

/** The same servers are used for many calls. Another network can block something else. */
@Volatile private var lastChecked: Checked? = null

/** Only what a call can use, and no more than any honest server names. */
internal fun TurnCredentials.checked(): TurnCredentials = copy(
    urls = urls.filter { turnUdpAddress(it) != null || turnTcpAddress(it) != null || it.startsWith("turns:") }.distinct().take(8),
    ttlSeconds = ttlSeconds.coerceIn(0, 86_400),
)

internal suspend fun withoutNeedlessTcp(
    servers: List<TurnCredentials>, network: Int = NetworkWatch.returns.value,
    answers: (Pair<String, Int>) -> Boolean = ::answersOverUdp,
): List<TurnCredentials> = withContext(Dispatchers.IO) {
    lastChecked?.takeIf { it.servers == servers && it.network == network }?.let { return@withContext it.result }
    coroutineScope {
        servers.map { server ->
            async {
                val udp = server.urls.filter { turnUdpAddress(it) != null }
                if (udp.size >= server.urls.size) return@async server to Long.MAX_VALUE
                val started = System.nanoTime()
                val answered = udp.any { System.nanoTime() - started < 2_000_000_000L && answers(turnUdpAddress(it)!!) }
                if (answered) server.copy(urls = udp) to System.nanoTime() - started
                else server to Long.MAX_VALUE
            }
        }.awaitAll()
            // WebRTC mostly stays with the first server of each phone, so that has to be the closest one.
            .sortedBy { (_, took) -> took }.map { it.first }
    }.also { lastChecked = Checked(servers, network, it) }
}

/** This network blocks UDP, and nobody can tell a phone its address without it. Asking would only hold up each call. */
internal fun List<TurnCredentials>.needTcp(): Boolean = any { server -> server.urls.any { turnTcpAddress(it) != null } }

/** Host and port of a `turn:` address that uses UDP. */
internal fun turnUdpAddress(url: String): Pair<String, Int>? =
    if (url.substringAfter('?', "").let { it.isEmpty() || it == "transport=udp" }) turnAddress(url) else null

/** The same for one that uses TCP. */
internal fun turnTcpAddress(url: String): Pair<String, Int>? = if (url.substringAfter('?', "") == "transport=tcp") turnAddress(url) else null

private fun turnAddress(url: String): Pair<String, Int>? {
    if (!url.startsWith("turn:")) return null
    val place = url.removePrefix("turn:").substringBefore('?')
    val port = place.substringAfterLast(':', "").takeIf { ']' !in it }.orEmpty()
    val host = (if (port.isEmpty()) place else place.dropLast(port.length + 1)).trimEnd(':').removeSurrounding("[", "]")
    return if (host.isEmpty()) null else host to if (port.isEmpty()) 3478 else port.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
}

/** Any answer to a request for a place counts, also that a password is missing. */
internal fun answersOverUdp(address: Pair<String, Int>): Boolean =
    // Allocate, 8 bytes of attributes, the STUN cookie, an ID, and the attribute that asks for UDP (RFC 8656).
    asks(address, "000300082112a442".hexToBytes() + PlatformCrypto.randomBytes(12) + "0019000411000000".hexToBytes())

/** Whether it tells a phone its address (RFC 8489). */
internal fun tellsAddress(address: Pair<String, Int>): Boolean =
    asks(address, "000100002112a442".hexToBytes() + PlatformCrypto.randomBytes(12), wanted = 0x0101)

private fun asks(address: Pair<String, Int>, question: ByteArray, /** Any if null. */ wanted: Int? = null): Boolean = runCatching {
    DatagramSocket().use { socket ->
        // UDP goes around every proxy.
        WayOut.begin({ it.proxy.isEmpty() }, socket::isClosed) { socket.close() }
        socket.soTimeout = ANSWER_MS
        socket.connect(InetSocketAddress(address.first, address.second))
        repeat(TRIES) {
            socket.send(DatagramPacket(question, question.size))
            val reply = DatagramPacket(ByteArray(1500), 1500)
            try {
                socket.receive(reply)
            } catch (_: java.net.SocketTimeoutException) {
                return@repeat
            }
            if (reply.length >= 20 && reply.data.copyOfRange(4, 20).contentEquals(question.copyOfRange(4, 20)) &&
                (wanted == null || reply.data[0].toInt() shl 8 or (reply.data[1].toInt() and 0xff) == wanted)
            ) return true
        }
        false
    }
}.getOrDefault(false)

/**
 * A server for calls also tells a phone the address that others can reach it at. When none can be used, this finds one that
 * does only that: ours if it still answers, and otherwise a public one. It sees the phone's IP address, but not who is called
 * or that it's Haydn. Always the same one for an account as long as it answers, so that not several companies see that.
 */
internal suspend fun findAddressServer(
    ours: List<Pair<String, Int>>, public: List<String>, accountIdHex: String, atOnce: Int = SERVERS_PER_CALL,
    answers: (Pair<String, Int>) -> Boolean = ::tellsAddress,
): String? = withContext(Dispatchers.IO) {
    fun Pair<String, Int>.text() = if (':' in first) "[$first]:$second" else "$first:$second"
    val own = ours.distinct().map { it.text() to it }
    val others = public.distinct().sortedBy { PlatformCrypto.sha256("$accountIdHex|$it".toByteArray()).toHexLower() }
        .mapNotNull { address -> turnUdpAddress("turn:$address")?.let { address to it } }
    val places = (own + others).toMap()
    val started = System.nanoTime()
    firstAnswers(own.map { it.first }, atOnce) { name ->
        if (System.nanoTime() - started >= 2_000_000_000L) null else name.takeIf { answers(places.getValue(it)) }
    }.firstOrNull()
        ?: firstAnswers(others.map { it.first }, 1) { name -> name.takeIf { answers(places.getValue(it)) } }.firstOrNull()
}

/** Where the server for calls on a server's own machine listens. */
private const val CALL_PORT = 3478

/**
 * Who can tell this phone its address for a file in one chat, the best first. A server that keeps this chat could guess by the
 * time that the question belongs to it, so those come last. The user's own servers see this phone's address anyway.
 */
internal fun placesForAddress(
    own: List<String>, listed: List<String>, ofChat: Collection<String>, accountIdHex: String, choice: ServerChoice = ServerChoice(null),
    isDown: (String) -> Boolean = { false },
): List<Pair<String, Int>> {
    val hosts = { servers: Collection<String> -> servers.mapNotNull { runCatching { java.net.URI(it.trim()).host }.getOrNull()?.lowercase()?.removeSurrounding("[", "]") }.toSet() }
    val mine = hosts(own)
    // Whoever runs one of them could compare it with the others, also while that one is down.
    val operators = ofChat.mapTo(HashSet(), choice::operatorOf)
    val here = hosts(ofChat.filterNot(isDown) + (own + listed).filter { choice.operatorOf(it) in operators })
    // Always the same order for an account, so that not each file asks another one.
    return (mine + hosts(listed) + here).sortedBy { PlatformCrypto.sha256("$accountIdHex|$it".toByteArray()).toHexLower() }
        .sortedWith(compareBy({ it in here }, { it !in mine })).map { it to CALL_PORT }
}

/** Finds who tells this phone its address for files, without asking for each file again. */
internal class AddressForFiles(
    private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() }, private val answers: (Pair<String, Int>) -> Boolean = ::tellsAddress,
) {
    private class Found(val asked: Any, val place: String?, val atMs: Long)

    @Volatile private var last: Found? = null

    /** Null if nobody answers. A public one is only asked when none of [ours] does. */
    suspend fun find(ours: List<Pair<String, Int>>, public: List<String>, accountIdHex: String, network: Int = NetworkWatch.returns.value): String? {
        val asked = Triple(ours, public, network)
        last?.takeIf { it.asked == asked && now() - it.atMs in 0 until GOOD_FOR_MS }?.let { return it.place }
        // One after the other: each one that is asked sees this phone's address.
        return findAddressServer(ours.take(MOST_ASKED), public, accountIdHex, atOnce = 1, answers).also { last = Found(asked, it, now()) }
    }

    private companion object {
        const val GOOD_FOR_MS = 10 * 60_000L
        const val MOST_ASKED = 3
    }
}
