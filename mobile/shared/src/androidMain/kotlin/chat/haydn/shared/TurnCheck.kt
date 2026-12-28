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
 * a server for calls sees the IP address and the account, and the others don't have to.
 */
internal fun callServers(accountIdHex: String, pool: OperatorFailoverPool, nowMs: Long): List<String> {
    val healthy = pool.healthyFor(OperatorCapability.TURN, nowMs)
    return pool.operators.sortedBy { PlatformCrypto.sha256("$accountIdHex|$it".toByteArray()).toHexLower() }.sortedBy { it !in healthy }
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

internal suspend fun withoutNeedlessTcp(
    servers: List<TurnCredentials>, network: Int = NetworkWatch.returns.value,
): List<TurnCredentials> = withContext(Dispatchers.IO) {
    lastChecked?.takeIf { it.servers == servers && it.network == network }?.let { return@withContext it.result }
    coroutineScope {
        servers.map { server ->
            async {
                val udp = server.urls.filter { turnUdpAddress(it) != null }
                if (udp.size < server.urls.size && udp.any { answersOverUdp(turnUdpAddress(it)!!) }) server.copy(urls = udp) else server
            }
        }.awaitAll()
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
    ours: List<Pair<String, Int>>, public: List<String>, accountIdHex: String, answers: (Pair<String, Int>) -> Boolean = ::tellsAddress,
): String? = withContext(Dispatchers.IO) {
    fun Pair<String, Int>.text() = if (':' in first) "[$first]:$second" else "$first:$second"
    val own = ours.distinct().map { it.text() to it }
    val others = public.distinct().sortedBy { PlatformCrypto.sha256("$accountIdHex|$it".toByteArray()).toHexLower() }
        .mapNotNull { address -> turnUdpAddress("turn:$address")?.let { address to it } }
    val places = (own + others).toMap()
    firstAnswers(own.map { it.first }, SERVERS_PER_CALL) { name -> name.takeIf { answers(places.getValue(it)) } }.firstOrNull()
        ?: firstAnswers(others.map { it.first }, 1) { name -> name.takeIf { answers(places.getValue(it)) } }.firstOrNull()
}
