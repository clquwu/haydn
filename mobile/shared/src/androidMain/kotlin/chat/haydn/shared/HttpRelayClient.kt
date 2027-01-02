package chat.haydn.shared

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private fun Pair<String, Long>?.asHeader() = listOfNotNull(this?.let { (slot, before) -> "X-Haydn-Backup-If" to "$slot=$before" })

/** A request stopped because somebody was waiting for it. */
internal class GaveWayException : IOException("Something more important came up")

private const val UNDISTURBED_MS = 2_000L

private val turnWatch by lazy {
    Executors.newSingleThreadScheduledExecutor { Thread(it, "turn-watch").apply { isDaemon = true } }
}

/** Cuts off [conn] once it takes long and [someoneWaits]. */
private class Turn(conn: HttpURLConnection, someoneWaits: () -> Boolean) {
    @Volatile var wasCutOff = false
        private set
    private val watch = turnWatch.scheduleWithFixedDelay({
        if (someoneWaits()) {
            wasCutOff = true
            conn.disconnect()
        }
    }, UNDISTURBED_MS, 250L, TimeUnit.MILLISECONDS)

    fun end() = watch.cancel(false)
}

/**
 * Ends a request that takes longer than any honest server needs. The timeouts of a connection start again with each byte,
 * and there is none for sending.
 */
private class Deadline(conn: HttpURLConnection, ms: Long) {
    private val endsAt = System.nanoTime() + ms * 1_000_000L
    // More than once, because a connection that is just being made can miss it.
    private val watch = turnWatch.scheduleWithFixedDelay({ conn.disconnect() }, ms, 1_000L, TimeUnit.MILLISECONDS)

    fun check() {
        if (System.nanoTime() - endsAt > 0) throw IOException("The server takes too long.")
    }

    fun end() = watch.cancel(false)
}

/** Enough for 1 MB at 5 KB a second. */
private const val LONGEST_REQUEST_MS = 4 * 60_000L
private const val LONGEST_FILE_MS = 30 * 60_000L
/** A signed list is small. */
private const val LONGEST_LIST_MS = 25_000L
private const val DAY_MS = 24 * 3_600_000L
/** A phone that changes from Wi-Fi to the mobile network is back much sooner. */
private const val BACK_ONLINE_MS = 10_000L
/** Larger ones say more about the connection than about the distance. */
private const val SMALL_BYTES = 8 * 1024

/** The server in between answered with [code] itself, or got no answer from the other one. */
private class NotPassedOnException(val code: Int) : IOException("The request was not passed on (HTTP $code)")

/** Only [server] answers, and it would see the IP address and the account together. So this waits for another one. */
class NoPairException(val server: String, cause: Throwable? = null) : IOException("No other server may pass this on right now", cause)

/**
 * Multi-operator Android HTTP client for `services/haydn-relay` with:
 * - Independent per-component partial failover across `[op1, op2]` (`haydn-nodes: docs/QUILIBRIUM-BETA-INFRA.md`).
 * - Origin-bound Falcon `RequestProof` signing derived strictly from TLS-authenticated URLs (Audit R3-H01 / R4-M04).
 * - Strict multi-operator AccountStatement agreement & lagging-operator repair (Audit R4-H02).
 * - Strict origin pinning on ALL stateful flows (invites, handles, enrollment mailboxes, owner RPC, delivery — Audit R4-H12 / H-13).
 * - Multi-operator discovery fan-in for `previewInvite`, `lookupExactHandle`, `listInviteRequestsChecked`, `listHandleRequestsChecked` (Audit Neon L-02).
 * - Zero cookies, zero redirects, bounded reads, redacted errors.
 */
class HttpRelayClient(
    val operatorUrls: List<String>,
    val failoverPool: OperatorFailoverPool = OperatorFailoverPool(operatorUrls),
    /** These two count only without a [liveWay]. */
    socks5ProxyAddress: String = "",
    ohttpGatewayUrl: String = "",
    val autoTwoHopOhttp: Boolean = true,
    /** Servers that may pass requests on to each other. Can be more than the ones this client talks to. */
    private val routingUrls: List<String> = operatorUrls,
    /** Servers of single chats. Only requests pinned to one of them go there. */
    private val otherChatServers: Set<String> = emptySet(),
    private val keyring: ServerKeyring = ServerKeyring(),
    private val outages: ServerOutages = ServerOutages(),
    /** Asked during a request that takes long. True cuts it off with a [GaveWayException]. */
    private val givesWay: (() -> Boolean)? = null,
    /** How long a request may take in all, except for a file. */
    private val longestMs: Long = LONGEST_REQUEST_MS,
    private val longestListMs: Long = LONGEST_LIST_MS,
    private val delays: DelayWatch? = null,
    /** What the servers last said about their room. */
    private val roomOf: (String) -> Room = { Room.FREE },
    /** Kept while the app runs, or it would learn nothing. */
    private val uploads: UploadChoice = UploadChoice(),
    /** Kept while the app runs, because all clients share these connections. */
    private val lines: QuestionLines? = null,
    /**
     * How long servers take, for files and calls. When a call can't go straight, WebRTC mostly stays with the first server of each phone, even if
     * another way is faster. With the closest one first on both phones, that is the shortest way for both together, and neither has to
     * tell the other how far away it is.
     */
    private val usualDelays: () -> ServerDelays = { ServerDelays() },
    /** Kept while the app runs, like [uploads]. */
    private val downloads: DownloadChoice = DownloadChoice(),
    /** The same. */
    private val passing: PassingOn = PassingOn(),
    /** The network settings as they are now. Each request looks again, because clients are kept for long tasks. */
    liveWay: (() -> Way)? = null,
    /** Hears of each request in builds for tests, see `RequestKinds`. */
    private val seen: ((method: String, url: String, body: ByteArray?) -> Unit)? = null,
    /** See [AccountWorks]. */
    private val compute: suspend (accountIdHex: String, bits: Int) -> String? = AccountWork::compute,
) {

    private val way: () -> Way = liveWay ?: Way(socks5ProxyAddress.trim(), ohttpGatewayUrl.trim()).let { fixed -> { fixed } }

    private val json = Json { ignoreUnknownKeys = true }
    /** Servers that miss an account's record, for example since they were restored from a backup, as `server|account`. */
    private val waitingForRecord: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun isWaitingForRecord(accountIdHex: String): Boolean = operatorUrls.any { "$it|$accountIdHex" in waitingForRecord }

    /** Accounts that were deleted on a server, as `server|account`. */
    private val deletedThere: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun saysDeleted(accountIdHex: String): Boolean = operatorUrls.any { "$it|$accountIdHex" in deletedThere }

    /** The status of a question for the newest account record. Null without an answer. */
    internal suspend fun accountStatus(server: String, accountIdHex: String): Int? = latestAnswer(server, accountIdHex)?.first

    /** Status and body of a question for the newest account record. Null without an answer. */
    internal suspend fun latestAnswer(server: String, accountIdHex: String): Pair<Int, ByteArray>? = withContext(Dispatchers.IO) {
        requireHex64(accountIdHex, "accountIdHex")
        try {
            getRaw("$server/v1/accounts/$accountIdHex/statements/latest", MAX_JSON_BYTES)
        } catch (_: IOException) {
            null
        }
    }

    /** The answer's status. [note] is sent with the user's own account only, never with a chat's. */
    internal suspend fun deleteAccount(
        server: String,
        accountIdHex: String,
        note: String? = null,
        proofForOp: OperatorProofSigner,
    ): Int = withContext(Dispatchers.IO) {
        requireHex64(accountIdHex, "accountIdHex")
        val headers = proofHeaderFor(server, proofForOp) + listOfNotNull(note?.let { DELETION_NOTE_HEADER to it })
        sendRaw("POST", "$server/v1/accounts/$accountIdHex/delete", ByteArray(0), null, readTimeoutMs = 30_000, extraHeaders = headers).first
    }

    private val cachedTurn = ConcurrentHashMap<String, TurnCredentials>()

    /** Refuses if the settings aren't [way] any more: who passes the request on was decided with them. */
    private fun openDirectConnection(url: String, way: Way) = WayOut.request(URL(url), way.proxy) { this.way() == way }

    /** Up to 1 MiB of a file of an app release. Null when this server doesn't have it. */
    suspend fun fetchReleasePiece(server: String, name: String, from: Long): ByteArray? = withContext(Dispatchers.IO) {
        val (code, piece) = getRaw("$server/v1/releases/$name?from=$from", 1024 * 1024)
        when (code) {
            200 -> piece
            404 -> null
            else -> throw IOException("HTTP $code")
        }
    }

    suspend fun getPairingRequest(sessionIdHex: String, strictOperatorUrl: String): ByteArray? =
        withContext(Dispatchers.IO) {
            requireHex32(sessionIdHex, "sessionIdHex")
            val base = strictOperatorUrl.trim().trimEnd('/')
            val (code, body) = getRaw("$base/v1/pairing/$sessionIdHex", 32 * 1024)
            when (code) {
                200 -> body
                404 -> null
                503 -> throw SubsystemUnavailableException(code)
                else -> throw IOException("Pairing poll failed (HTTP $code)")
            }
        }

    /** False when the server no longer knows this pairing. Throws when it is worth trying again. */
    suspend fun postPairingReply(sessionIdHex: String, ciphertext: ByteArray, strictOperatorUrl: String): Boolean =
        withContext(Dispatchers.IO) {
            requireHex32(sessionIdHex, "sessionIdHex")
            val base = strictOperatorUrl.trim().trimEnd('/')
            val (code, _) = sendRaw("POST", "$base/v1/pairing/$sessionIdHex/reply", ciphertext, "application/octet-stream")
            DevicePairingCrypto.replyArrived(code) ?: throw IOException("Pairing reply failed (HTTP $code)")
        }

    /** Tells the relay that something was sent on a wake [channel], without saying what. */
    suspend fun postWake(channel: String, kind: WakeKind, relayUrl: String) = withContext(Dispatchers.IO) {
        val body = buildJsonObject { put("channel", channel); put("kind", kind.wire) }
        postBytes("${relayUrl.trimEnd('/')}/v1/wake", body.toString().toByteArray(), "application/json")
        Unit
    }

    /** When something last happened on each of [channels]. */
    suspend fun checkWake(channels: List<String>, relayUrl: String): WakeReport =
        if (hasLineTo(relayUrl)) askOnLine(WakeQuestion(channels), relayUrl)
        else withContext(Dispatchers.IO) { checkWake(WakeQuestion(channels), relayUrl, null) }

    /** The same, once something is newer than [since], or after [seconds]. Without [since] the answer comes at once. */
    internal suspend fun awaitWake(channels: List<String>, relayUrl: String, since: Long?, seconds: Int): WakeReport =
        hold(if (since == null) 0 else seconds) { checkWake(WakeQuestion(channels, since, seconds), relayUrl, it) }

    private inline fun <reified T> read(text: String): T =
        try { json.decodeFromString<T>(text) } catch (e: IllegalArgumentException) { throw IOException("The server’s answer can’t be read", e) }

    private fun checkWake(question: WakeQuestion, relayUrl: String, held: HeldQuestion?): WakeReport {
        val url = "${relayUrl.trimEnd('/')}/v1/wake/check"
        val reply = postBytes(url, json.encodeToString(question).toByteArray(), "application/json", held = held)
        return read<WakeReport>(reply.toString(Charsets.UTF_8))
    }

    /** Whether questions to [relayUrl] can share a connection, one for each chat. Without a server in between that hides nothing. */
    internal fun hasLineTo(relayUrl: String): Boolean {
        // A connection of its own would go around the proxy.
        val way = way()
        if (lines == null || way.proxy.isNotBlank()) return false
        return runCatching { forwardersFor(OhttpRoutingPolicy.normalizeOrigin(relayUrl), way) }.getOrDefault(emptyList()).isNotEmpty()
    }

    /** [question] on the shared connection. The answer comes once there is news, however long that takes. Null [WakeQuestion.since] means now. */
    internal suspend fun askOnLine(question: WakeQuestion, relayUrl: String): WakeReport =
        read(askOnLine(relayUrl, "/v1/wake/check", json.encodeToString(question)))

    internal suspend fun askOnLine(question: ChangeQuestion, relayUrl: String, isDecoy: Boolean = false): ChangeReply =
        read(askOnLine(relayUrl, "/v1/changes", json.encodeToString(question), isDecoy))

    private suspend fun askOnLine(relayUrl: String, path: String, question: String, isDecoy: Boolean = false): String = withContext(Dispatchers.IO) {
        val target = OhttpRoutingPolicy.normalizeOrigin(relayUrl)
        seen?.invoke("ASK", "$target$path", question.toByteArray())
        val lines = requireNotNull(lines)
        requireNoOutage(target)
        val way = way()
        val forwarders = forwardersFor(target, way)
        var error: IOException? = null
        var refusedBy: String? = null
        for (forwarder in inOrder(target, forwarders, way, { oursHaveTo(target, way, refusedBy) }) { error !is ServerKeyChangedException }) {
            if (lines.hasRefused(forwarder, System.currentTimeMillis())) continue
            try {
                requireNoOutage(forwarder)
                // The second time with new keys, if the server has replaced its own.
                repeat(2) {
                    val keys = keyring.get(target) ?: lines.keysOf(target) { keysOf(target, forwarder, forwarders, way) }
                    val request = withContext(Dispatchers.IO) {
                        SealedRequest(keys, "POST", path, mapOf("content-type" to "application/json"), question.toByteArray())
                    }
                    val sentAtMs = System.currentTimeMillis()
                    val answer = lines.of(forwarder, target).ask(target, request.bytes, isDecoy, { it.proxy == way.proxy && this@HttpRelayClient.way() == way }) {
                        askAboutNothing({ PlatformCrypto.randomBytes(32).toHexLower() }) { askOnLine(it, target, isDecoy = true) }
                    }
                    outages.answered(forwarder, System.currentTimeMillis())
                    refusedBy = forwarder.takeIf { answer.code != 404 }
                    when (answer.code) {
                        200 -> {
                            val opened = request.open(answer.sealed)
                            passing.worked(forwarder)
                            outages.answered(target, System.currentTimeMillis())
                            outages.passedOn(target)
                            if (opened.status == 503) throw SubsystemUnavailableException(opened.status)
                            if (opened.status != 200) throw IOException("Question to ${safeHostLabel(target)} -> HTTP ${opened.status}")
                            return@withContext opened.body.toString(Charsets.UTF_8)
                        }
                        404 -> throw NoLineException(target)
                        421 -> keyring.forget(target, keys)
                        else -> {
                            if (answer.code == 502 || answer.code == 504) outages.failed(target, sentAtMs, System.currentTimeMillis())
                            throw IOException("The question was not passed on (HTTP ${answer.code})")
                        }
                    }
                }
                throw IOException("The server's keys keep changing.")
            } catch (e: NoLineException) {
                if (e.server == target) throw e
                lines.noteRefused(e.server, System.currentTimeMillis())
            } catch (e: IOException) {
                if (error !is ServerKeyChangedException) error = e
            }
        }
        throw error ?: NoLineException(forwarders.firstOrNull() ?: target)
    }

    /** Marks for all [names] at once. See [ChangeReply]. */
    suspend fun askWhatChanged(names: List<String>, relayUrl: String): ChangeReply =
        withContext(Dispatchers.IO) { askWhatChanged(ChangeQuestion(names), relayUrl, null) }

    /** The same, once the answer differs from an earlier one with [since] and [marks], or after [seconds]. */
    internal suspend fun awaitChanges(names: List<String>, relayUrl: String, since: String, marks: List<Long>, seconds: Int): ChangeReply =
        hold(seconds) { askWhatChanged(ChangeQuestion(names, since, marks, seconds), relayUrl, it) }

    private fun askWhatChanged(question: ChangeQuestion, relayUrl: String, held: HeldQuestion?): ChangeReply {
        val url = "${relayUrl.trimEnd('/')}/v1/changes"
        val reply = postBytes(url, json.encodeToString(question).toByteArray(), "application/json", held = held)
        return read<ChangeReply>(reply.toString(Charsets.UTF_8))
    }

    /** The name for one's own account in [askWhatChanged]. */
    suspend fun changeName(relayUrl: String, proofForOp: OperatorProofSigner): ChangeName = withContext(Dispatchers.IO) {
        val base = relayUrl.trimEnd('/')
        val (code, body) = getRaw("$base/v1/changes/name", 1024, extraHeaders = proofHeaderFor(base, proofForOp))
        if (code != 200) throw IOException("HTTP $code")
        read<ChangeName>(body.toString(Charsets.UTF_8))
    }

    /** Leaves one sealed message for a linked browser. [to] is `browser` or `phone`. */
    suspend fun postCompanion(to: String, tokenHex: String, ciphertext: ByteArray, relayUrl: String) =
        withContext(Dispatchers.IO) {
            postBytes(
                "${relayUrl.trimEnd('/')}/v1/companion/$to",
                ciphertext,
                "application/octet-stream",
                extraHeaders = mapOf("X-Haydn-Companion-Token" to tokenHex),
            )
            Unit
        }

    /** Reads sealed messages after [after]. The relay drops the ones up to it. */
    suspend fun pollCompanion(to: String, tokenHex: String, after: Long, relayUrl: String): List<Pair<Long, ByteArray>> =
        withContext(Dispatchers.IO) {
            val (code, body) = getRaw(
                "${relayUrl.trimEnd('/')}/v1/companion/$to?after=$after",
                1024 * 1024,
                extraHeaders = mapOf("X-Haydn-Companion-Token" to tokenHex),
            )
            if (code !in 200..299) throw IOException("Browser channel poll failed (HTTP $code)")
            val items = org.json.JSONArray(requireShallowJson(body.toString(Charsets.UTF_8)))
            List(items.length()) { i ->
                val item = items.getJSONObject(i)
                item.getLong("seq") to java.util.Base64.getDecoder().decode(item.getString("data"))
            }
        }

    /**
     * Unauthenticated, relay-proxied GIF search or trending lookup.
     * Routes through configured relay origin (and SOCKS5 / 2-hop OHTTP when enabled) so third-party
     * GIF providers never see the user's IP address or account ID.
     */
    suspend fun searchGifs(query: String, limit: Int = 20, pos: String? = null): GifSearchResponse =
        withContext(Dispatchers.IO) {
            val safeLimit = limit.coerceIn(1, 50)
            val trimmed = query.trim().truncateUtf8Bytes(MAX_GIF_QUERY_BYTES)
            val path = if (trimmed.isEmpty()) {
                "/v1/gifs/trending?limit=$safeLimit"
            } else {
                val enc = java.net.URLEncoder.encode(trimmed, "UTF-8")
                "/v1/gifs/search?q=$enc&limit=$safeLimit"
            }
            val from = pos?.let { "&pos=" + java.net.URLEncoder.encode(it, "UTF-8") }.orEmpty()
            fromAGifServer("$path$from", MAX_JSON_BYTES) { json.decodeFromString<GifSearchResponse>(it.toString(Charsets.UTF_8)) }
        }

    /**
     * Download a relay-proxied GIF strictly from `/v1/gifs/...` on the configured relay origin(s).
     * Refuses any external host, path traversal, or non-GIF path so the phone never contacts a third party directly.
     */
    suspend fun downloadRelayGif(pathOrUrl: String): ByteArray =
        withContext(Dispatchers.IO) {
            val relPath = normalizeRelayGifPath(pathOrUrl)
                ?: throw SecurityException("Refusing non-relay GIF URL")
            fromAGifServer(relPath, MAX_GIF_BYTES) { it.also { gif -> if (gif.isEmpty()) throw IOException("Empty GIF response") } }
        }

    /** Asks one server after the other. [failoverPool] doesn't hear how it went, because GIFs come from far away. */
    private suspend fun <T> fromAGifServer(path: String, maxResp: Int, read: (ByteArray) -> T): T {
        var lastError: Throwable? = null
        for (op in failoverPool.orderedFor(OperatorCapability.EDGE, System.currentTimeMillis())) {
            currentCoroutineContext().ensureActive()
            try {
                val (code, body) = getRaw(op.trim().trimEnd('/') + path, maxResp)
                if (code in 200..299) return read(body)
                lastError = IOException("GIFs failed (HTTP $code)")
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IOException("No relay available for GIFs")
    }

    internal fun normalizeRelayGifPath(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.code < 0x20 || it.code == 0x7F }) return null
        val pathAndQuery = if (trimmed.startsWith("/")) {
            trimmed
        } else {
            val parsed = runCatching { URL(trimmed) }.getOrNull() ?: return null
            val allowedAuthorities = operatorUrls.mapNotNull { runCatching { originAuthority(it) }.getOrNull() }.toSet()
            val targetAuthority = runCatching { originAuthority(trimmed) }.getOrNull() ?: return null
            if (targetAuthority !in allowedAuthorities) return null
            val q = parsed.query?.let { "?$it" }.orEmpty()
            "${parsed.path}$q"
        }
        val pathOnly = pathAndQuery.substringBefore('?').substringBefore('#')
        if (!pathOnly.startsWith("/v1/gifs/") || pathOnly.contains("..") || pathOnly.contains('\\')) return null
        return pathAndQuery.substringBefore('#')
    }

    companion object {
        /** A file that nobody waits for any more ends by itself, because Android can't stop such a request. */
        private val filesComing = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        internal fun joinerBody(accountIdHex: String): ByteArray = """{"account":"$accountIdHex"}""".toByteArray()

        private const val MAX_JSON_BYTES = 1 * 1024 * 1024
        private const val MAX_HANDLE_INBOX_BYTES = 4 * 1024 * 1024
        /** Half a megabyte, or one long message more. */
        private const val MAX_BOX_PAGE = 1024 * 1024
        private const val MAX_RPC_BYTES = 8 * 1024 * 1024
        private const val MAX_OWNER_RPC_BYTES = 2 * 1024 * 1024
        internal const val MAX_BLOB_BYTES = 8 * 1024 * 1024
        private const val MAX_GIF_BYTES = 7 * 1024 * 1024
        /** The server a sealed request is for. The rest of the request says nothing about it. */
        private const val FORWARD_TO = "X-Haydn-Forward-To"
        private val HEX_32 = Regex("^[0-9a-f]{32}$")
        private val HEX_64 = Regex("^[0-9a-f]{64}$")
        private val CHANNEL_SAFE = Regex("^[a-zA-Z0-9._-]{1,128}$")
    }

    private class SubsystemUnavailableException(val statusCode: Int) :
        IOException("Operator subsystem unavailable (HTTP $statusCode)")

    private fun requireHex32(v: String, name: String) {
        require(HEX_32.matches(v)) { "Invalid $name" }
    }

    private fun requireHex64(v: String, name: String) {
        require(HEX_64.matches(v)) { "Invalid $name" }
    }

    private fun safeHostLabel(url: String): String =
        runCatching { URL(url).host.ifEmpty { "operator" } }.getOrDefault("operator")

    /**
     * Audit R3-H01 / H-05 / R4-M04: derive canonical Falcon proof domain strictly from client-known URL
     * (`host[:port]` lowercased, default `:443`/`:80` stripped) — matches `haydn_relay::canonicalize_origin_authority`.
     */
    fun originAuthority(baseUrl: String): String {
        val parsed = URL(baseUrl.trim().trimEnd('/'))
        val host = parsed.host.lowercase()
        val port = parsed.port
        val defaultPort = if (parsed.protocol.equals("https", ignoreCase = true)) 443 else 80
        return if (port > 0 && port != defaultPort) "$host:$port" else host
    }

    private fun proofHeaderFor(baseUrl: String, proofForOp: OperatorProofSigner): Map<String, String> =
        mapOf("X-Haydn-Proof" to proofForOp(originAuthority(baseUrl)))

    /** All servers must answer, or with [allowOutage] at least half of them. */
    private fun enoughAnswers(answers: Int, allowOutage: Boolean): Boolean {
        val total = failoverPool.operators.size
        return if (allowOutage) answers > 0 && answers * 2 >= total else answers == total
    }

    /** Where to look up account records. [maySkip] leaves out servers that just failed, so they don't slow down every chat. */
    private fun recordServers(maySkip: Boolean): List<String> {
        val now = System.currentTimeMillis()
        val answering = failoverPool.withoutRecentFailure(OperatorCapability.QUIL_ANCHOR, now)
        return if (maySkip && enoughAnswers(answering.size, allowOutage = true)) answering
        else failoverPool.orderedFor(OperatorCapability.QUIL_ANCHOR, now)
    }

    /** Those that have to agree about an account. */
    internal fun serversForRecords(): List<String> = recordServers(maySkip = operatorUrls.size >= 2)

    private fun isKnownServer(url: String) = url in failoverPool.operators || url in otherChatServers

    /**
     * Audit R4-H13: when a stateful operation has a recorded issuing operator (`strictOperatorUrl`),
     * execute STRICTLY against that operator (must be in configured operators) — NEVER silently hop
     * local cursors, invite tokens, handle request IDs, or enrollment mailboxes onto another operator's DB!
     */
    private fun <T> executePinnedOrFailoverBlocking(
        capability: OperatorCapability,
        strictOperatorUrl: String?,
        block: (String) -> T,
    ): T {
        val clean = strictOperatorUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() }
        if (clean != null) {
            require(isKnownServer(clean)) { "Origin operator is not in configured operators. Failing closed." }
            val now = System.currentTimeMillis()
            return try {
                val res = block(clean)
                failoverPool.recordSuccess(clean, capability)
                res
            } catch (t: Throwable) {
                failoverPool.recordFailure(clean, capability, now)
                throw t
            }
        }
        return failoverCapabilityBlocking(capability, block)
    }

    /**
     * Audit R4-H12: bind Coppice delivery RPC strictly to the conversation's recorded origin replica
     * when present so replica-local arrival cursors never drift silently across un-replicated relays!
     */
    fun exchangeDeliveryBlocking(
        requestBytes: ByteArray,
        strictOperatorUrl: String? = null,
        secondUrl: String? = null,
        /** One of its two servers doesn't know this chat any more. */
        onLostChat: () -> Unit = {},
        /** No server of this chat knows it any more. */
        onRefused: () -> Unit = {},
        /** Which of its two servers has to answer when [requestBytes] asks for a server's list of messages, see [inboxServers]. */
        inboxOn: String? = null,
        /** That one didn't. Says whether it doesn't know the chat any more. */
        onNoInbox: (refused: Boolean) -> Unit = {},
    ): ByteArray {
        fun on(server: String?) = executePinnedOrFailoverBlocking(OperatorCapability.EDGE, server) { base ->
            val (code, reply) = sendRaw("POST", "$base/v1/delivery", requestBytes, "application/octet-stream", 12_000, MAX_RPC_BYTES)
            if (code >= 500) throw SubsystemUnavailableException(code)
            if (code !in 200..299) throw refusedOrFailed("POST ${safeHostLabel(base)}", code)
            reply
        }
        if (secondUrl == null) {
            return try {
                on(strictOperatorUrl)
            } catch (e: RefusedException) {
                onRefused()
                throw e
            }
        }
        if (inboxOn != null && asksForInbox(requestBytes)) {
            return try {
                on(inboxOn)
            } catch (e: IOException) {
                onNoInbox(e is RefusedException)
                throw e
            }
        }
        return try {
            on(strictOperatorUrl)
        } catch (first: IOException) {
            try {
                on(secondUrl).also { if (first is RefusedException) onLostChat() }
            } catch (second: IOException) {
                if (second is RefusedException) if (first is RefusedException) onRefused() else onLostChat()
                throw if (second is RefusedException) first else second
            }
        }
    }

    /** The server did answer, but didn't want the request. After a restore it may not know the chat any more. */
    private class RefusedException(message: String) : IOException(message)

    private fun refusedOrFailed(what: String, code: Int): IOException =
        if (code in 400..499 && code != 408 && code != 429) RefusedException("$what -> HTTP $code") else IOException("$what -> HTTP $code")

    /** Asks [server] to forget chats that this account made, see `close_group` in haydn-nodes. */
    suspend fun closeChats(server: String, target: String, proofForOp: OperatorProofSigner) = withContext(Dispatchers.IO) {
        val (code, _) = sendRaw("POST", "$server$target", ByteArray(0), null, extraHeaders = proofHeaderFor(server, proofForOp))
        when (code) {
            in 200..299 -> Unit
            else -> throw IOException("POST ${safeHostLabel(server)} -> HTTP $code")
        }
    }

    /** Tells [server] about the other server of a chat. */
    suspend fun putMirror(server: String, target: String, body: ByteArray, proofForOp: OperatorProofSigner) = withContext(Dispatchers.IO) {
        val (code, _) = sendRaw("PUT", "$server$target", body, "application/json", extraHeaders = proofHeaderFor(server, proofForOp))
        when (code) {
            in 200..299 -> Unit
            403, 404, 405 -> throw MirrorRefusedException(code)
            else -> throw IOException("PUT ${safeHostLabel(server)} -> HTTP $code")
        }
    }

    /**
     * Audit M-05 / R4-H13: uses a pre-fetched short-lived `X-Haydn-Owner-Session` token on the exact
     * origin operator so synchronous `CoppiceByteTransport` callbacks NEVER reenter `CoppiceAccount`!
     */
    fun forwardOwnerRpcBlocking(
        groupIdHex: String,
        sealedFrame: ByteArray,
        sessionToken: String,
        strictOperatorUrl: String? = null,
    ): ByteArray {
        requireHex64(groupIdHex, "groupIdHex")
        requireHex64(sessionToken, "sessionToken")
        return executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            postBytes(
                "$base/v1/owner/$groupIdHex/rpc",
                sealedFrame,
                "application/octet-stream",
                readTimeoutMs = 25_000,
                maxResp = MAX_OWNER_RPC_BYTES,
                extraHeaders = mapOf("X-Haydn-Owner-Session" to sessionToken),
            )
        }
    }

    suspend fun health(operatorUrl: String, expectedDeploymentHex: String? = null): RelayHealth =
        withContext(Dispatchers.IO) {
            val base = operatorUrl.trim().trimEnd('/')
            val body = getBytes("$base/v1/health", maxResp = MAX_JSON_BYTES)
            val parsed = json.decodeFromString<RelayHealth>(body.toString(Charsets.UTF_8))
            // Audit R8-L05: validate exact build-selected deployment before updating operator capability cache!
            val depOk = expectedDeploymentHex == null ||
                parsed.deployment.equals(expectedDeploymentHex, ignoreCase = true)
            if (depOk) {
                failoverPool.applyHealth(base, parsed.services, System.currentTimeMillis())
            } else {
                failoverPool.applyHealth(base, RelayServicesHealth(), System.currentTimeMillis())
            }
            parsed
        }

    suspend fun registerDeliveryGroup(
        serviceConfigBytes: ByteArray,
        ownerBindingB64: String,
        ownerGroupSigForOrigin: (originAuthority: String) -> String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ) = withContext(Dispatchers.IO) {
        val targets = if (!strictOperatorUrl.isNullOrBlank()) {
            val clean = strictOperatorUrl.trim().trimEnd('/')
            require(isKnownServer(clean)) { "Pinned delivery operator not configured" }
            listOf(clean)
        } else {
            failoverPool.orderedFor(OperatorCapability.EDGE, System.currentTimeMillis())
        }
        var anyOk = false
        var lastErr: Throwable? = null
        for (base in targets) {
            try {
                val origin = originAuthority(base)
                val headers = proofHeaderFor(base, proofForOp) +
                    ("X-Haydn-Owner-Binding" to ownerBindingB64) +
                    ("X-Haydn-Owner-Group-Sig" to ownerGroupSigForOrigin(origin))
                postBytes("$base/v1/delivery/groups", serviceConfigBytes, "application/octet-stream", extraHeaders = headers)
                failoverPool.recordSuccess(base, OperatorCapability.EDGE)
                anyOk = true
            } catch (t: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.EDGE, System.currentTimeMillis())
                lastErr = t
            }
        }
        if (!anyOk) throw (lastErr ?: IOException("No relay operators configured"))
    }

    /** Audit Codex R11-M03: explicit owner cleanup for abandoned never-finalized delivery group. */
    suspend fun deleteUnfinalizedDeliveryGroup(
        groupIdHex: String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        requireHex64(groupIdHex, "groupIdHex")
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            val (code, _) = sendRaw(
                method = "DELETE",
                url = "$base/v1/delivery/groups/$groupIdHex",
                body = null,
                contentType = null,
                extraHeaders = proofHeaderFor(base, proofForOp),
            )
            when (code) {
                200, 204, 404 -> true
                409 -> false
                503 -> throw SubsystemUnavailableException(code)
                else -> throw IOException("Delete unfinalized delivery group failed (HTTP $code)")
            }
        }
    }

    /** Lets [accountIdHex] be the other side of a chat. The server takes that from whoever made it, until somebody joined. */
    suspend fun letIn(groupIdHex: String, accountIdHex: String, proofForOp: OperatorProofSigner, strictOperatorUrl: String?): Unit = withContext(Dispatchers.IO) {
        requireHex64(groupIdHex, "groupIdHex")
        requireHex64(accountIdHex, "accountIdHex")
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            val (code, _) = sendRaw(
                method = "PUT",
                url = "$base/v1/delivery/groups/$groupIdHex/joiner",
                body = joinerBody(accountIdHex),
                contentType = "application/json",
                extraHeaders = proofHeaderFor(base, proofForOp),
            )
            if (code == 503) throw SubsystemUnavailableException(code)
            if (code !in 200..299) throw IOException("Letting somebody into a chat failed (HTTP $code)")
        }
    }

    /**
     * Audit R4-H02: when `requireAllOperators = true` (revocation / restore / multi-op confirmation),
     * EVERY configured anchor operator MUST accept (`200`/`201`) the exact statement!
     */
    suspend fun publishAccountStatement(
        accountIdHex: String,
        statementJson: String,
        requireAllOperators: Boolean = false,
        /** With [requireAllOperators]: a server that can't be reached doesn't count while at least half of them accept it. */
        allowOutage: Boolean = false,
        /** It is only for one chat. Those have places of their own on a server. */
        forChat: Boolean = false,
        /** Earlier signed revisions (e.g., after restore) to replay in order if a new server returns 409. */
        earlierStatements: List<String> = emptyList(),
        /** Optional body-bound RequestProof signer attached when posting with `chat=1`. */
        proofForOp: ((ByteArray) -> OperatorProofSigner)? = null,
    ) = withContext(Dispatchers.IO) {
        requireHex64(accountIdHex, "accountIdHex")
        val operators = failoverPool.orderedFor(OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
        require(operators.isNotEmpty()) { "No anchor operators configured" }
        var okCount = 0
        var failCount = 0
        var lastErr: Throwable? = null
        val ordered = if (earlierStatements.isEmpty()) emptyList() else {
            (earlierStatements + statementJson).mapNotNull { raw ->
                runCatching { json.readAnswer(raw).jsonObject["revision"]?.jsonPrimitive?.content?.toLongOrNull()?.let { it to raw } }.getOrNull()
            }.distinctBy { it.first }.sortedBy { it.first }
        }
        val targetRev = ordered.lastOrNull()?.first
        var work: String? = null
        suspend fun postWithWork(base: String, stmt: String, markChat: Boolean): Pair<Int, ByteArray> {
            val url = "$base/v1/accounts/$accountIdHex/statements"
            val bytes = stmt.toByteArray(Charsets.UTF_8)
            fun query() = listOfNotNull("chat=1".takeIf { markChat }, work?.let { "work=$it" }).joinToString("&").let { if (it.isEmpty()) "" else "?$it" }
            // Only sign `?chat=1` for the current statementJson; older replayed revisions don't list this device's key and cannot be signed.
            fun headers() = if (markChat && proofForOp != null && stmt == statementJson) proofHeaderFor(base, proofForOp(bytes)) else emptyMap()
            var (code, reply) = sendRaw("POST", url + query(), bytes, "application/json", 12_000, extraHeaders = headers())
            var rounds = 0
            while (code == 428 && rounds++ < AccountWork.MOST_ROUNDS) {
                // New here. The same result counts on every server, unless one asks for more.
                val bits = workAsked(reply) ?: throw IOException("This server didn’t say how much to compute")
                work = compute(accountIdHex, bits) ?: throw IOException("This server asks for too much computing")
                val next = sendRaw("POST", url + query(), bytes, "application/json", 12_000, extraHeaders = headers())
                code = next.first
                reply = next.second
            }
            return code to reply
        }
        for (base in operators) {
            try {
                val url = "$base/v1/accounts/$accountIdHex/statements"
                var (code, reply) = postWithWork(base, statementJson, markChat = forChat)
                if (code == 409 && ordered.size > 1) {
                    val serverRev = runCatching {
                        val (gCode, gBody) = getRaw("$base/v1/accounts/$accountIdHex/statements/latest", MAX_JSON_BYTES)
                        when (gCode) {
                            200 -> json.readAnswer(gBody.toString(Charsets.UTF_8)).jsonObject["revision"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
                            404 -> 0L
                            else -> 0L
                        }
                    }.getOrDefault(0L)
                    for ((rev, stmt) in ordered) {
                        if (rev <= serverRev) continue
                        val (rCode, rReply) = postWithWork(base, stmt, markChat = forChat && rev == 1L)
                        code = rCode
                        reply = rReply
                        if (code in 200..299) continue
                        if (code == 409 && targetRev != null && rev < targetRev) continue
                        break
                    }
                }
                if (code == 503) throw SubsystemUnavailableException(code)
                if (code == 429 && manyNewAccounts(reply)) throw NewAccountsLaterException()
                if (code !in 200..299) throw refusedOrFailed("POST ${safeHostLabel(url)}", code)
                failoverPool.recordSuccess(base, OperatorCapability.QUIL_ANCHOR)
                okCount++
            } catch (t: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
                failCount++
                if (lastErr !is RefusedException && lastErr !is NewAccountsLaterException) lastErr = t
            }
        }
        // A server that did answer and didn't want it may know a newer record.
        val outageOnly = allowOutage && lastErr !is RefusedException && enoughAnswers(okCount, allowOutage = true)
        if (okCount == 0 || (requireAllOperators && failCount > 0 && !outageOnly)) {
            throw (lastErr ?: IOException("Statement publication failed on $failCount/${operators.size} operators"))
        }
    }

    /** Fetches signed statement revisions starting at [fromRevision] from the first answering operator. */
    suspend fun fetchAccountStatementsFrom(accountIdHex: String, fromRevision: Long = 1L): List<String> = withContext(Dispatchers.IO) {
        requireHex64(accountIdHex, "accountIdHex")
        val operators = failoverPool.orderedFor(OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
        for (base in operators) {
            val res = runCatching {
                val (code, body) = getRaw("$base/v1/accounts/$accountIdHex/statements?from_revision=$fromRevision", MAX_JSON_BYTES)
                if (code != 200) return@runCatching null
                val arr = json.readAnswer(body.toString(Charsets.UTF_8)).jsonArray
                arr.map { it.toString() }
            }.getOrNull()
            if (!res.isNullOrEmpty()) return@withContext res
        }
        emptyList()
    }

    /**
     * Signature-verified latest AccountStatement lookup across all configured anchor operators
     * (Audit Neon H-06 / Codex R2-H05 / R4-H02):
     * - Verifies Falcon signature via [verifier] BEFORE trusting revision or checking divergence!
     * - When `requireAllOperators == true`: requires EVERY operator to respond cleanly AND either
     *   agree on the exact highest `(revision, digest)` or catch up when single-step lagging!
     */
    suspend fun fetchLatestAccountStatementChecked(
        accountIdHex: String,
        verifier: StatementSignatureVerifier,
        requireAllOperators: Boolean = false,
        /** With [requireAllOperators]: a server that can't be reached doesn't count while at least half of them answer. */
        allowOutage: Boolean = false,
    ): StatementFetchResult = withContext(Dispatchers.IO) {
        requireHex64(accountIdHex, "accountIdHex")
        val operators = recordServers(requireAllOperators && allowOutage)
        if (operators.isEmpty()) return@withContext StatementFetchResult.NetworkError("No anchor operators configured")

        val verifiedDigestByRev = mutableMapOf<Long, String>()
        val perOperatorRev = mutableMapOf<String, Long>() // -1L for 404
        var bestJson: String? = null
        var bestRev = -1L
        var bestDigest = ""
        var notFoundCount = 0
        var failureCount = 0
        var lastErr: String? = null

        val answers = operators.map { base ->
            async { runCatching { getRaw("$base/v1/accounts/$accountIdHex/statements/latest", MAX_JSON_BYTES) } }
        }.awaitAll()
        for ((base, answer) in operators.zip(answers)) {
            try {
                val (code, body) = answer.getOrThrow()
                when (code) {
                    200 -> {
                        deletedThere -= "$base|$accountIdHex"
                        val txt = body.toString(Charsets.UTF_8)
                        val obj = JSONObject(requireShallowJson(txt))
                        val rev = obj.getLong("revision")
                        val canonicalDigest = verifier(accountIdHex, txt)
                        failoverPool.recordSuccess(base, OperatorCapability.QUIL_ANCHOR)
                        val prior = verifiedDigestByRev[rev]
                        if (prior != null && prior != canonicalDigest) {
                            return@withContext StatementFetchResult.Divergent(
                                "Two signed statements conflict at revision $rev",
                            )
                        }
                        verifiedDigestByRev[rev] = canonicalDigest
                        perOperatorRev[base] = rev
                        if (rev > bestRev) {
                            bestRev = rev
                            bestJson = txt
                            bestDigest = canonicalDigest
                        }
                    }
                    404 -> {
                        failoverPool.recordSuccess(base, OperatorCapability.QUIL_ANCHOR)
                        perOperatorRev[base] = 0L
                        notFoundCount++
                    }
                    410 -> {
                        deletedThere += "$base|$accountIdHex"
                        failureCount++
                        lastErr = "deleted"
                    }
                    else -> {
                        failoverPool.recordFailure(base, OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
                        failureCount++
                        lastErr = "HTTP $code"
                    }
                }
            } catch (t: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
                failureCount++
                lastErr = t.message ?: "network/verification error"
            }
        }

        if (requireAllOperators && !enoughAnswers(operators.size - failureCount, allowOutage)) {
            return@withContext StatementFetchResult.NetworkError(
                "Anchor quorum incomplete ($failureCount/${operators.size} failed: ${lastErr ?: "error"})",
            )
        }
        // Audit R4-H02 / R5-H08: when requireAllOperators && bestJson != null, repair ANY lagging operator
        // (even multi-revision lag!) consecutively from its verified head AND verify exact (rev, digest) readback on ALL operators!
        if (requireAllOperators && bestJson != null && bestRev > 0L) {
            val donorBase = operators.firstOrNull { (perOperatorRev[it] ?: 0L) == bestRev }
            for ((base, opRev) in perOperatorRev.toMap()) {
                // Not one of this person's servers. It shouldn't even learn that we know them.
                if (opRev == 0L) waitingForRecord += "$base|$accountIdHex"
                else if (opRev < bestRev) {
                    val repaired = runCatching {
                        if (opRev + 1L == bestRev) {
                            postBytes(
                                "$base/v1/accounts/$accountIdHex/statements",
                                bestJson.toByteArray(Charsets.UTF_8),
                                "application/json",
                            )
                        } else if (donorBase != null) {
                            // Fetch full missing consecutive chain from donor operator and replay in order
                            var cur = opRev + 1L
                            var pg = 0
                            while (cur <= bestRev && pg < 64) {
                                val (cCode, cBody) = getRaw(
                                    "$donorBase/v1/accounts/$accountIdHex/statements?from_revision=$cur",
                                    MAX_JSON_BYTES,
                                )
                                if (cCode != 200) throw IOException("Donor repair fetch HTTP $cCode")
                                val arr = JSONArray(requireShallowJson(cBody.toString(Charsets.UTF_8)))
                                if (arr.length() == 0) break
                                var maxR = cur - 1L
                                for (i in 0 until arr.length()) {
                                    val stObj = arr.getJSONObject(i)
                                    val r = stObj.getLong("revision")
                                    val sStr = stObj.toString()
                                    verifier(accountIdHex, sStr)
                                    postBytes(
                                        "$base/v1/accounts/$accountIdHex/statements",
                                        sStr.toByteArray(Charsets.UTF_8),
                                        "application/json",
                                    )
                                    if (r > maxR) maxR = r
                                }
                                if (maxR < cur) throw IOException("Non-advancing donor repair page")
                                cur = maxR + 1L
                                pg++
                            }
                        } else {
                            error("No up-to-date donor operator available for repair")
                        }
                        // Mandatory final exact (revision, digest) readback verification on repaired operator!
                        val (rbCode, rbBody) = getRaw("$base/v1/accounts/$accountIdHex/statements/latest", MAX_JSON_BYTES)
                        if (rbCode != 200) throw IOException("Post-repair readback HTTP $rbCode")
                        val rbTxt = rbBody.toString(Charsets.UTF_8)
                        val rbRev = JSONObject(requireShallowJson(rbTxt)).getLong("revision")
                        val rbDigest = verifier(accountIdHex, rbTxt)
                        rbRev == bestRev && rbDigest == bestDigest
                    }.getOrDefault(false)
                    if (!repaired) {
                        return@withContext StatementFetchResult.NetworkError(
                            "Anchor operator ${safeHostLabel(base)} lags at rev $opRev < $bestRev; exact agreement readback failed",
                        )
                    }
                }
            }
        }
        when {
            bestJson != null -> StatementFetchResult.Found(bestJson, bestRev, bestDigest)
            notFoundCount == operators.size && failureCount == 0 -> StatementFetchResult.NotFound
            else -> StatementFetchResult.NetworkError(lastErr ?: "Could not verify account status across operators")
        }
    }

    /**
     * Audit R4-H02 / R5-H08:
     * - Rejects non-advancing statement pages (`maxPageRev < cursor` throws instead of silent exhaustion!).
     * - When `requireAllOperators == true`: verifies EVERY operator's ACTUAL current `/latest` head `(rev, digest)`
     *   (never assuming an empty suffix implies prior agreement!), repairs any lagging operator consecutively
     *   from its verified head, and confirms exact final `(rev, digest)` readback on EVERY operator!
     */
    suspend fun fetchAccountStatementsFromChecked(
        accountIdHex: String,
        fromRevision: Long,
        verifier: StatementSignatureVerifier,
        requireAllOperators: Boolean = false,
        expectedMinRevision: Long = 0L,
        expectedDigestAtMinRev: String? = null,
        /** With [requireAllOperators]: a server that can't be reached doesn't count while at least half of them answer. */
        allowOutage: Boolean = false,
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            requireHex64(accountIdHex, "accountIdHex")
            var operators = recordServers(requireAllOperators && allowOutage)
            require(operators.isNotEmpty()) { "No anchor operators configured" }

            // Audit R5-H08 / R7-H06 / R8-H07 / Neon R8-M03:
            // Maintain ONE unified `digestByRevision` map tying local checkpoint, EVERY `/latest` head,
            // and EVERY history entry together so a newer head and returned history can NEVER disagree!
            // In multi-operator mode (`operators.size >= 2`), record lagging operators (rev < expectedMinRevision or 404)
            // instead of aborting early so the donor-repair loop below can heal them consecutively!
            val opHeadRev = mutableMapOf<String, Long>()
            val opHeadDigest = mutableMapOf<String, String>()
            val digestByRevision = mutableMapOf<Long, String>()
            if (expectedMinRevision > 0L && !expectedDigestAtMinRev.isNullOrEmpty()) {
                digestByRevision[expectedMinRevision] = expectedDigestAtMinRev
            }
            var highestObservedRev = 0L
            var highestObservedDigest = ""
            var strangers = emptyList<String>()
            val mustCheckHeads = requireAllOperators || expectedMinRevision > 0L
            val allowLaggingForRepair = requireAllOperators && operators.size >= 2
            if (mustCheckHeads) {
                var headOkCount = 0
                var headFailErr: Throwable? = null
                val answers = operators.map { base ->
                    async { runCatching { getRaw("$base/v1/accounts/$accountIdHex/statements/latest", MAX_JSON_BYTES) } }
                }.awaitAll()
                for ((base, answer) in operators.zip(answers)) {
                    try {
                        val (code, body) = answer.getOrThrow()
                        if (code == 409) waitingForRecord += "$base|$accountIdHex" else waitingForRecord -= "$base|$accountIdHex"
                        when (code) {
                            200 -> {
                                deletedThere -= "$base|$accountIdHex"
                                val txt = body.toString(Charsets.UTF_8)
                                val rev = JSONObject(requireShallowJson(txt)).getLong("revision")
                                val digest = verifier(accountIdHex, txt)
                                val prevAtRev = digestByRevision[rev]
                                if (prevAtRev != null && prevAtRev != digest) {
                                    error("Operator ${safeHostLabel(base)} head digest diverged at revision $rev")
                                }
                                digestByRevision[rev] = digest
                                opHeadRev[base] = rev
                                opHeadDigest[base] = digest
                                if (expectedMinRevision > 0L && rev < expectedMinRevision && !allowLaggingForRepair) {
                                    throw IOException("Operator ${safeHostLabel(base)} head revision ($rev) is behind local trusted checkpoint ($expectedMinRevision)")
                                }
                                if (rev > highestObservedRev) {
                                    highestObservedRev = rev
                                    highestObservedDigest = digest
                                }
                                headOkCount++
                            }
                            404 -> {
                                if (expectedMinRevision > 0L && !allowLaggingForRepair) {
                                    throw IOException("Operator ${safeHostLabel(base)} missing account history (expected >= rev $expectedMinRevision)")
                                }
                                opHeadRev[base] = 0L
                                opHeadDigest[base] = ""
                                headOkCount++
                            }
                            410 -> {
                                deletedThere += "$base|$accountIdHex"
                                headFailErr = IOException("The account was deleted on ${safeHostLabel(base)}")
                            }
                            else -> throw IOException("Head verification failed on ${safeHostLabel(base)} (HTTP $code)")
                        }
                    } catch (t: Throwable) {
                        if (t is IllegalStateException) throw t // Propagate verified fork immediately!
                        failoverPool.recordFailure(base, OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
                        headFailErr = t
                        if (requireAllOperators && !allowOutage) throw t
                    }
                }
                if (headOkCount == 0 || (requireAllOperators && !enoughAnswers(headOkCount, allowOutage))) {
                    throw (headFailErr ?: IOException("No operator verified account head >= rev $expectedMinRevision"))
                }
                if (expectedMinRevision > 0L && highestObservedRev < expectedMinRevision) {
                    throw IOException(
                        "No operator reached local trusted checkpoint (highest head=$highestObservedRev < expected=$expectedMinRevision)",
                    )
                }
                if (expectedMinRevision > 0L && highestObservedRev == expectedMinRevision &&
                    !expectedDigestAtMinRev.isNullOrEmpty() && highestObservedDigest != expectedDigestAtMinRev
                ) {
                    error("Account head digest diverged from local trusted checkpoint at revision $expectedMinRevision")
                }
                // The others didn't answer, and there are enough without them.
                if (requireAllOperators) operators = operators.filter { it in opHeadRev }
                // Somebody else's account isn't on all of our servers. Those shouldn't even learn that we know them.
                if (highestObservedRev > 0L) {
                    strangers = operators.filter { opHeadRev[it] == 0L }
                    strangers.forEach { waitingForRecord += "$it|$accountIdHex" }
                    operators = operators - strangers.toSet()
                }
                // Benchmark optimization (zero security tradeoff):
                // When EVERY configured operator returned 200 on `/latest` at `expectedMinRevision` with the
                // exact expected verified digest (zero lagging operators, zero newer revisions) and the caller
                // only asked for `fromRevision == expectedMinRevision + 1`, `?from_revision=` is guaranteed to
                // be empty — skip the redundant second HTTP round-trip on every send and 1.5s active-chat poll!
                val allOperatorsVerifiedAtCheckpoint =
                    expectedMinRevision > 0L &&
                    fromRevision == expectedMinRevision + 1L &&
                    highestObservedRev == expectedMinRevision &&
                    !expectedDigestAtMinRev.isNullOrEmpty() &&
                    operators.all {
                        opHeadRev[it] == expectedMinRevision &&
                            opHeadDigest[it] == expectedDigestAtMinRev
                    }
                if (allOperatorsVerifiedAtCheckpoint) {
                    return@runCatching emptyList()
                }
            }

            val byRevision = java.util.TreeMap<Long, String>() // A SortedMap has no lastEntry() before Android 15.
            val opMaxRev = mutableMapOf<String, Long>()
            var healthyOperators = 0
            var failedOperators = 0
            var lastErr: Throwable? = null

            for (base in operators) {
                try {
                    var cursor = fromRevision
                    var pages = 0
                    var exhausted = false
                    var highestForOp = opHeadRev[base] ?: (fromRevision - 1L)
                    while (pages < 64) {
                        val (code, body) = getRaw(
                            "$base/v1/accounts/$accountIdHex/statements?from_revision=$cursor",
                            MAX_JSON_BYTES,
                        )
                        if (code == 410) deletedThere += "$base|$accountIdHex"
                        if (code != 200) {
                            throw if (code == 503) SubsystemUnavailableException(503)
                            else IOException("Statement list failed (HTTP $code)")
                        }
                        deletedThere -= "$base|$accountIdHex"
                        val arr = JSONArray(requireShallowJson(body.toString(Charsets.UTF_8)))
                        if (arr.length() == 0) {
                            exhausted = true
                            break
                        }
                        var maxPageRev = cursor - 1
                        for (i in 0 until arr.length()) {
                            val obj = arr.getJSONObject(i)
                            val rev = obj.getLong("revision")
                            val rawStmt = obj.toString()
                            val verifiedDigest = verifier(accountIdHex, rawStmt)
                            val prevDigest = digestByRevision[rev]
                            if (prevDigest != null && prevDigest != verifiedDigest) {
                                error("Divergent signed AccountStatements detected at revision $rev")
                            }
                            digestByRevision[rev] = verifiedDigest
                            byRevision[rev] = rawStmt
                            if (rev > maxPageRev) maxPageRev = rev
                        }
                        // Audit R4-H02: reject non-advancing non-empty page instead of silently treating as exhaustion!
                        if (maxPageRev < cursor) {
                            throw IOException("Non-advancing statement page from ${safeHostLabel(base)} (cursor=$cursor, max=$maxPageRev)")
                        }
                        highestForOp = maxOf(highestForOp, maxPageRev)
                        cursor = maxPageRev + 1
                        pages++
                    }
                    if (!exhausted) {
                        throw IOException("Account statement history exceeded 64-page safety ceiling")
                    }
                    // Audit R8-H07 / Codex R9-M06 / Codex R10-L07: if history moved past our initial /latest head during pagination,
                    // require a verified /latest head at least as recent as `highestForOp` (with bounded retries catching
                    // transient transport exceptions while propagating verified signed forks immediately!).
                    if (highestForOp > (opHeadRev[base] ?: 0L)) {
                        var recheckOk = false
                        var recheckErr: Throwable? = null
                        for (attempt in 0 until 2) {
                            try {
                                val (reCode, reBody) = getRaw("$base/v1/accounts/$accountIdHex/statements/latest", MAX_JSON_BYTES)
                                if (reCode == 200) {
                                    val reTxt = reBody.toString(Charsets.UTF_8)
                                    val reRev = JSONObject(requireShallowJson(reTxt)).getLong("revision")
                                    val reDigest = verifier(accountIdHex, reTxt)
                                    val prevAtRe = digestByRevision[reRev]
                                    if (prevAtRe != null && prevAtRe != reDigest) {
                                        error("Divergent signed AccountStatements detected on head recheck at revision $reRev")
                                    }
                                    digestByRevision[reRev] = reDigest
                                    opHeadRev[base] = reRev
                                    opHeadDigest[base] = reDigest
                                    if (reRev > highestObservedRev) {
                                        highestObservedRev = reRev
                                        highestObservedDigest = reDigest
                                    }
                                    if (reRev >= highestForOp) {
                                        recheckOk = true
                                        break
                                    } else {
                                        recheckErr = IOException(
                                            "Head recheck on ${safeHostLabel(base)} lagged history ($reRev < $highestForOp)",
                                        )
                                    }
                                } else {
                                    recheckErr = IOException("Head recheck on ${safeHostLabel(base)} returned HTTP $reCode")
                                }
                            } catch (t: Throwable) {
                                if (t is IllegalStateException) throw t // Propagate verified signed fork immediately!
                                recheckErr = t
                            }
                        }
                        if (!recheckOk) {
                            throw (recheckErr ?: IOException("Head recheck incomplete on ${safeHostLabel(base)}"))
                        }
                    }
                    opMaxRev[base] = highestForOp
                    failoverPool.recordSuccess(base, OperatorCapability.QUIL_ANCHOR)
                    healthyOperators++
                } catch (t: Throwable) {
                    if (t is IllegalStateException) throw t // Propagate verified signed fork immediately!
                    failoverPool.recordFailure(base, OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
                    failedOperators++
                    lastErr = t
                }
            }
            if (healthyOperators == 0 || (requireAllOperators && !enoughAnswers(healthyOperators + strangers.size, allowOutage))) {
                throw (lastErr ?: IOException("Anchor quorum failed ($failedOperators/${operators.size} operators unreachable)"))
            }
            // Audit R4-H02 / R5-H08 / R8-H07: verify EVERY operator reaches exact (targetMaxRev, targetMaxDigest),
            // repairing any lagging operator consecutively from its verified head and confirming exact `/latest` readback!
            val targetMaxRev = maxOf(
                highestObservedRev,
                byRevision.lastEntry()?.key ?: 0L,
            )
            val targetMaxDigest = digestByRevision[targetMaxRev] ?: highestObservedDigest
            if (requireAllOperators) {
                if (targetMaxRev > 0L) {
                    val donorBase = operators.firstOrNull { (opMaxRev[it] ?: 0L) >= targetMaxRev }
                    for (base in operators.filter { it in opMaxRev }) {
                        val hadRev = opHeadRev[base] ?: 0L
                        val hadDigest = opHeadDigest[base].orEmpty()
                        if (hadRev < targetMaxRev || hadDigest != targetMaxDigest) {
                            // Audit Neon R6-M04: bound remote donor HTTP fetches separately from local `byRevision` postings
                            // so operators lagging by >64 revisions (up to MAX_STATEMENTS_PER_ACCOUNT) heal completely!
                            var cur = hadRev + 1L
                            var localSteps = 0
                            var remotePages = 0
                            while (cur <= targetMaxRev && localSteps < 512 && remotePages < 64) {
                                val localStmt = byRevision[cur]
                                if (localStmt != null) {
                                    postBytes(
                                        "$base/v1/accounts/$accountIdHex/statements",
                                        localStmt.toByteArray(Charsets.UTF_8),
                                        "application/json",
                                    )
                                    cur++
                                    localSteps++
                                } else if (donorBase != null) {
                                    remotePages++
                                    val (dCode, dBody) = getRaw(
                                        "$donorBase/v1/accounts/$accountIdHex/statements?from_revision=$cur",
                                        MAX_JSON_BYTES,
                                    )
                                    if (dCode != 200) throw IOException("Donor history repair HTTP $dCode")
                                    val arr = JSONArray(requireShallowJson(dBody.toString(Charsets.UTF_8)))
                                    if (arr.length() == 0) break
                                    var maxR = cur - 1L
                                    for (i in 0 until arr.length()) {
                                        val stObj = arr.getJSONObject(i)
                                        val r = stObj.getLong("revision")
                                        val sStr = stObj.toString()
                                        val d = verifier(accountIdHex, sStr)
                                        val prevD = digestByRevision[r]
                                        if (prevD != null && prevD != d) {
                                            error("Divergent signed AccountStatements during donor repair at revision $r")
                                        }
                                        digestByRevision[r] = d
                                        postBytes(
                                            "$base/v1/accounts/$accountIdHex/statements",
                                            sStr.toByteArray(Charsets.UTF_8),
                                            "application/json",
                                        )
                                        if (r > maxR) maxR = r
                                    }
                                    if (maxR < cur) throw IOException("Non-advancing donor history repair page")
                                    cur = maxR + 1L
                                } else {
                                    throw IOException("Cannot heal lagging operator ${safeHostLabel(base)}: missing revision $cur")
                                }
                            }
                            // Final exact head readback verification!
                            val (rbCode, rbBody) = getRaw("$base/v1/accounts/$accountIdHex/statements/latest", MAX_JSON_BYTES)
                            if (rbCode != 200) throw IOException("Post-repair head readback HTTP $rbCode")
                            val rbTxt = rbBody.toString(Charsets.UTF_8)
                            val rbRev = JSONObject(requireShallowJson(rbTxt)).getLong("revision")
                            val rbDigest = verifier(accountIdHex, rbTxt)
                            if (rbRev != targetMaxRev || (targetMaxDigest.isNotEmpty() && rbDigest != targetMaxDigest)) {
                                error("Exact operator head agreement failed on ${safeHostLabel(base)} ($rbRev != $targetMaxRev)")
                            }
                        }
                    }
                }
            }
            // Audit R7-H06 / R8-H07: verify returned chain is strictly contiguous from `fromRevision` through `targetMaxRev`
            // AND that the highest returned revision matches the verified `/latest` head digest!
            if (targetMaxRev >= fromRevision) {
                for (expectedRev in fromRevision..targetMaxRev) {
                    if (!byRevision.containsKey(expectedRev)) {
                        throw IOException("Non-contiguous AccountStatement history: missing revision $expectedRev")
                    }
                }
                val historyTopDigest = digestByRevision[targetMaxRev]
                if (highestObservedRev == targetMaxRev &&
                    highestObservedDigest.isNotEmpty() &&
                    historyTopDigest != highestObservedDigest
                ) {
                    error("Account head digest mismatch against returned history at revision $targetMaxRev")
                }
            }
            byRevision.values.toList()
        }
    }

    // --- Single-Use NTRU-Sealed Private Invitations (Strict Origin Pinning — Audit M-10 / R4-H13 / Neon L-02) ---

    suspend fun createInvite(bodyBytes: ByteArray, proofForOp: OperatorProofSigner, strictOperatorUrl: String? = null): String =
        withContext(Dispatchers.IO) {
            executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
                postBytes("$base/v1/invites", bodyBytes, "application/json", extraHeaders = proofHeaderFor(base, proofForOp))
                base
            }
        }

    suspend fun previewInvite(
        token: String,
        strictOperatorUrl: String? = null,
    ): InvitePreview? =
        withContext(Dispatchers.IO) {
            requireHex32(token, "invite token")
            // Audit R5-M03: when an invitation link specifies an explicit origin (`strictOperatorUrl`),
            // query ONLY that configured operator (never silently hopping to another operator!).
            val candidates = if (!strictOperatorUrl.isNullOrBlank()) {
                val clean = strictOperatorUrl.trim().trimEnd('/')
                require(isKnownServer(clean)) {
                    "Invitation link origin is not in your configured operators. Failing closed."
                }
                listOf(clean)
            } else {
                failoverPool.orderedFor(OperatorCapability.EDGE, System.currentTimeMillis())
            }
            require(candidates.isNotEmpty()) { "No relay operators configured" }
            var lastErr: Throwable? = null
            var sawNotFound = false
            for (base in candidates) {
                ensureActive()
                try {
                    val (code, body) = getRaw("$base/v1/invites/$token", MAX_JSON_BYTES)
                    when (code) {
                        200 -> {
                            failoverPool.recordSuccess(base, OperatorCapability.EDGE)
                            return@withContext json
                                .decodeFromString<InvitePreview>(body.toString(Charsets.UTF_8))
                                .copy(originOperatorUrl = base)
                        }
                        404 -> {
                            failoverPool.recordSuccess(base, OperatorCapability.EDGE)
                            sawNotFound = true
                        }
                        503 -> {
                            failoverPool.recordFailure(base, OperatorCapability.EDGE, System.currentTimeMillis())
                            lastErr = SubsystemUnavailableException(code)
                        }
                        else -> {
                            failoverPool.recordFailure(base, OperatorCapability.EDGE, System.currentTimeMillis())
                            lastErr = IOException("Invite preview failed (HTTP $code)")
                        }
                    }
                } catch (t: Throwable) {
                    failoverPool.recordFailure(base, OperatorCapability.EDGE, System.currentTimeMillis())
                    lastErr = t
                }
            }
            if (sawNotFound) null else throw (lastErr ?: IOException("Invite preview failed across all operators"))
        }

    suspend fun reserveInvite(
        token: String,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        requireHex32(token, "invite token")
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            val (code, _) = sendRaw(
                method = "POST",
                url = "$base/v1/invites/$token/reserve",
                body = bodyBytes,
                contentType = "application/json",
                extraHeaders = proofHeaderFor(base, proofForOp),
            )
            when (code) {
                200 -> true to base
                410 -> false to base
                503 -> throw SubsystemUnavailableException(code)
                else -> throw IOException("Invite reserve failed (HTTP $code)")
            }
        }
    }

    suspend fun listInviteRequestsChecked(
        creatorAccount: String,
        proofForOp: OperatorProofSigner,
        /** Servers outside the user's own list that also hold invites of this account. */
        chatServerUrls: Set<String> = emptySet(),
    ): InboxFetchResult<PendingInviteRequest> = withContext(Dispatchers.IO) {
        requireHex64(creatorAccount, "creatorAccount")
        // Audit Neon L-02 / R4-H13 / Codex R11-M05: aggregate invite inbox across ALL healthy operators
        // AND report exact succeeded vs failed origins so partial outages never drop cached items/keys!
        val operators = failoverPool.orderedFor(OperatorCapability.EDGE, System.currentTimeMillis()) + (chatServerUrls intersect otherChatServers)
        require(operators.isNotEmpty()) { "No relay operators configured" }
        val merged = linkedMapOf<String, PendingInviteRequest>()
        val succeeded = linkedSetOf<String>()
        val failed = linkedSetOf<String>()
        var lastErr: Throwable? = null
        for (base in operators) {
            ensureActive()
            try {
                val (code, body) = getRaw(
                    "$base/v1/invites/inbox/$creatorAccount",
                    MAX_JSON_BYTES,
                    extraHeaders = proofHeaderFor(base, proofForOp),
                )
                if (code == 503) throw SubsystemUnavailableException(code)
                if (code !in 200..299) throw IOException("Invite inbox failed (HTTP $code)")
                // Audit Codex R12-M06: decode response COMPLETELY BEFORE marking operator succeeded so
                // `succeeded` and `failed` are ALWAYS strictly disjoint!
                val list: List<PendingInviteRequest> = json.decodeFromString(body.toString(Charsets.UTF_8))
                failoverPool.recordSuccess(base, OperatorCapability.EDGE)
                succeeded.add(base)
                for (item in list) {
                    merged.putIfAbsent(item.token, item.copy(originOperatorUrl = base))
                }
            } catch (t: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.EDGE, System.currentTimeMillis())
                failed.add(base)
                lastErr = t
            }
        }
        if (succeeded.isEmpty()) throw (lastErr ?: IOException("All operators failed for invite inbox"))
        InboxFetchResult(
            items = merged.values.toList(),
            succeededOrigins = succeeded,
            failedOrigins = failed,
        )
    }

    suspend fun decideInvite(
        token: String,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ) = withContext(Dispatchers.IO) {
        requireHex32(token, "invite token")
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            postBytes(
                "$base/v1/invites/$token/decision",
                bodyBytes,
                "application/json",
                extraHeaders = proofHeaderFor(base, proofForOp),
            )
        }
        Unit
    }

    suspend fun fetchInviteDecision(
        token: String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ): InviteDecisionResponse? = withContext(Dispatchers.IO) {
        requireHex32(token, "invite token")
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            val (code, body) = getRaw(
                "$base/v1/invites/$token/decision",
                MAX_JSON_BYTES,
                extraHeaders = proofHeaderFor(base, proofForOp),
            )
            when (code) {
                200 -> json.decodeFromString<InviteDecisionResponse>(body.toString(Charsets.UTF_8))
                404 -> null
                503 -> throw SubsystemUnavailableException(code)
                else -> throw IOException("Invite decision poll failed (HTTP $code)")
            }
        }
    }

    // --- Optional Exact-Match Public Handles ---

    /** Audit Codex R11-H04: returns exact operator origins that confirmed handle registration. */
    suspend fun registerExactHandle(
        handle: String,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
    ): List<String> = withContext(Dispatchers.IO) {
        val clean = requireNotNull(HandlePolicy.normalizeExact(handle)) { "Invalid handle" }
        val operators = failoverPool.orderedFor(OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
        require(operators.isNotEmpty()) { "No anchor operators configured" }
        val succeededOrigins = mutableListOf<String>()
        var lastErr: Throwable? = null
        for (base in operators) {
            try {
                val (code, _) = sendRaw(
                    method = "PUT",
                    url = "$base/v1/handles/$clean",
                    body = bodyBytes,
                    contentType = "application/json",
                    extraHeaders = proofHeaderFor(base, proofForOp),
                )
                if (code == 503) throw SubsystemUnavailableException(code)
                if (code == 409) {
                    failoverPool.recordSuccess(base, OperatorCapability.QUIL_ANCHOR)
                    throw UsernameTakenException(mayHaveIt = operators.takeWhile { it != base })
                }
                if (code !in 200..299) throw IOException("Register handle failed (HTTP $code)")
                failoverPool.recordSuccess(base, OperatorCapability.QUIL_ANCHOR)
                succeededOrigins.add(base)
            } catch (taken: UsernameTakenException) {
                throw taken
            } catch (t: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
                lastErr = t
            }
        }
        if (succeededOrigins.isEmpty()) throw (lastErr ?: IOException("Register handle failed across all operators"))
        succeededOrigins
    }

    /** Audit Codex R12-H04: origin-specific handle lookup for reconciling ambiguous PUT outcomes. */
    suspend fun lookupExactHandleOnOperator(handle: String, originUrl: String): ExactHandleLookup? =
        withContext(Dispatchers.IO) {
            val clean = HandlePolicy.normalizeExact(handle) ?: return@withContext null
            val base = requireNotNull(canonicalizeOperatorOriginUrl(originUrl)) { "Invalid origin URL" }
            val (code, body) = getRaw("$base/v1/handles/$clean", MAX_JSON_BYTES)
            when (code) {
                200 -> json.decodeFromString<ExactHandleLookup>(body.toString(Charsets.UTF_8))
                    .copy(originOperatorUrl = base)
                404 -> null
                503 -> throw SubsystemUnavailableException(code)
                else -> throw IOException("Handle lookup on $base failed (HTTP $code)")
            }
        }

    /** Audit Neon R13-H02 / Codex R13-H04: authenticated self-discovery of our own published handle by account ID on a specific operator. */
    suspend fun fetchOwnHandleOnOperator(
        accountIdHex: String,
        originUrl: String,
        proofForOp: OperatorProofSigner,
    ): ExactHandleLookup? = withContext(Dispatchers.IO) {
        requireHex64(accountIdHex, "accountIdHex")
        val base = requireNotNull(canonicalizeOperatorOriginUrl(originUrl)) { "Invalid origin URL" }
        val (code, body) = getRaw(
            "$base/v1/handles/account/$accountIdHex",
            MAX_JSON_BYTES,
            extraHeaders = proofHeaderFor(base, proofForOp),
        )
        when (code) {
            200 -> json.decodeFromString<ExactHandleLookup>(body.toString(Charsets.UTF_8))
                .copy(originOperatorUrl = base)
                // Nothing could be done with it, not even remove it.
                .also { if (HandlePolicy.normalizeExact(it.handle) != it.handle) throw IOException("$base has an impossible username") }
            404 -> null
            503 -> throw SubsystemUnavailableException(code)
            else -> throw IOException("Own handle self-discovery on $base failed (HTTP $code)")
        }
    }

    /** See [oneAccount]. */
    suspend fun lookupExactHandle(
        handle: String, asked: Set<String> = emptySet(), isSameOperator: (String, String) -> Boolean = { _, _ -> false },
    ): ExactHandleLookup? =
        withContext(Dispatchers.IO) {
            val clean = HandlePolicy.normalizeExact(handle) ?: return@withContext null
            val operators = failoverPool.orderedFor(OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
            require(operators.isNotEmpty()) { "No anchor operators configured" }
            var sawNotFound = false
            var lastErr: Throwable? = null
            // Each server gives out names by itself, so all of them are asked.
            val found = mutableListOf<ExactHandleLookup>()
            val answered = mutableSetOf<String>()
            for (base in operators) {
                ensureActive()
                try {
                    val (code, body) = getRaw("$base/v1/handles/$clean", MAX_JSON_BYTES)
                    when (code) {
                        200 -> {
                            failoverPool.recordSuccess(base, OperatorCapability.QUIL_ANCHOR)
                            found += json
                                .decodeFromString<ExactHandleLookup>(body.toString(Charsets.UTF_8))
                                .copy(originOperatorUrl = base)
                            answered += base
                        }
                        404 -> {
                            failoverPool.recordSuccess(base, OperatorCapability.QUIL_ANCHOR)
                            sawNotFound = true
                            answered += base
                        }
                        503 -> {
                            failoverPool.recordFailure(base, OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
                            lastErr = SubsystemUnavailableException(code)
                        }
                        else -> {
                            failoverPool.recordFailure(base, OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
                            lastErr = IOException("Handle lookup failed (HTTP $code)")
                        }
                    }
                } catch (t: Throwable) {
                    failoverPool.recordFailure(base, OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
                    lastErr = t
                }
            }
            if (found.isNotEmpty()) oneAccount(clean, found, silent = operators - answered, asked, isSameOperator) else if (sawNotFound && lastErr == null) null else throw (lastErr ?: IOException("Handle lookup failed across all operators"))
        }

    /** Audit Codex R11-H04: delete handle on explicit target origins (even if removed from active relays), returning (confirmed, failed). */
    suspend fun deleteExactHandleOnOperators(
        handle: String,
        targetOrigins: List<String>,
        proofForOp: OperatorProofSigner,
    ): Pair<Set<String>, Set<String>> = withContext(Dispatchers.IO) {
        // Audit M-10 / Codex R11-H04: delete handle on explicit operator origins (including previously removed relays)
        // and report exact (confirmedRemoved, failed) sets so unconfirmed obligations are NEVER lost!
        val clean = requireNotNull(HandlePolicy.normalizeExact(handle)) { "Invalid handle" }
        val normalizedTargets = targetOrigins.mapNotNull { canonicalizeOperatorOriginUrl(it) }.distinct()
        val confirmed = linkedSetOf<String>()
        val failed = linkedSetOf<String>()
        for (base in normalizedTargets) {
            try {
                val (code, _) = sendRaw(
                    method = "DELETE",
                    url = "$base/v1/handles/$clean",
                    body = null,
                    contentType = null,
                    extraHeaders = proofHeaderFor(base, proofForOp),
                )
                if (code == 503) throw SubsystemUnavailableException(code)
                if (code !in 200..299 && code != 404) throw IOException("Delete handle failed (HTTP $code)")
                if (operatorUrls.contains(base)) {
                    failoverPool.recordSuccess(base, OperatorCapability.QUIL_ANCHOR)
                }
                confirmed.add(base)
            } catch (_: Throwable) {
                if (operatorUrls.contains(base)) {
                    failoverPool.recordFailure(base, OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
                }
                failed.add(base)
            }
        }
        confirmed to failed
    }

    suspend fun submitHandleRequest(
        handle: String,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ): HandleSubmitResult = withContext(Dispatchers.IO) {
        val clean = requireNotNull(HandlePolicy.normalizeExact(handle)) { "Invalid handle" }
        executePinnedOrFailoverBlocking(OperatorCapability.QUIL_ANCHOR, strictOperatorUrl) { base ->
            val (code, respBody) = sendRaw(
                method = "POST",
                url = "$base/v1/handles/$clean/request",
                body = bodyBytes,
                contentType = "application/json",
                extraHeaders = proofHeaderFor(base, proofForOp),
            )
            when (code) {
                201, 202 -> {
                    val authReqId = runCatching {
                        JSONObject(requireShallowJson(respBody.toString(Charsets.UTF_8))).optString("request_id", "")
                    }.getOrDefault("")
                    HandleSubmitResult.Accepted(originOperatorUrl = base, requestId = authReqId)
                }
                404 -> HandleSubmitResult.NotFound(originOperatorUrl = base)
                429 -> {
                    val why = runCatching {
                        json.readAnswer(respBody.toString(Charsets.UTF_8)).jsonObject["why"]?.jsonPrimitive?.content?.ifEmpty { null }
                    }.getOrNull()
                    HandleSubmitResult.RateLimited(originOperatorUrl = base, why = why)
                }
                503 -> throw SubsystemUnavailableException(code)
                else -> throw IOException("Handle request failed (HTTP $code)")
            }
        }
    }

    suspend fun listHandleRequestsChecked(
        accountIdHex: String,
        proofForOp: OperatorProofSigner,
    ): InboxFetchResult<PendingHandleRequest> = withContext(Dispatchers.IO) {
        requireHex64(accountIdHex, "accountIdHex")
        // Audit Neon L-02 / R4-H13 / Codex R11-M05: aggregate handle inbox across ALL healthy operators
        // AND return exact succeeded vs failed origins so partial outages never corrupt cache/notifications!
        val operators = failoverPool.orderedFor(OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
        require(operators.isNotEmpty()) { "No anchor operators configured" }
        val merged = linkedMapOf<Pair<String, Long>, PendingHandleRequest>()
        val succeeded = linkedSetOf<String>()
        val failed = linkedSetOf<String>()
        var lastErr: Throwable? = null
        for (base in operators) {
            ensureActive()
            try {
                val (code, body) = getRaw(
                    "$base/v1/handles/inbox/$accountIdHex",
                    MAX_HANDLE_INBOX_BYTES,
                    extraHeaders = proofHeaderFor(base, proofForOp),
                )
                if (code == 503) throw SubsystemUnavailableException(code)
                if (code !in 200..299) throw IOException("Handle inbox failed (HTTP $code)")
                // Audit Codex R12-M06: decode response COMPLETELY BEFORE marking operator succeeded so
                // `succeeded` and `failed` are ALWAYS strictly disjoint!
                val list: List<PendingHandleRequest> = json.decodeFromString(body.toString(Charsets.UTF_8))
                failoverPool.recordSuccess(base, OperatorCapability.QUIL_ANCHOR)
                succeeded.add(base)
                for (item in list) {
                    merged.putIfAbsent(base to item.id, item.copy(originOperatorUrl = base))
                }
            } catch (t: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
                failed.add(base)
                lastErr = t
            }
        }
        if (succeeded.isEmpty()) throw (lastErr ?: IOException("All operators failed for handle inbox"))
        InboxFetchResult(
            items = merged.values.toList(),
            succeededOrigins = succeeded,
            failedOrigins = failed,
        )
    }

    suspend fun decideHandleRequest(
        reqId: Long,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ) = withContext(Dispatchers.IO) {
        executePinnedOrFailoverBlocking(OperatorCapability.QUIL_ANCHOR, strictOperatorUrl) { base ->
            val (code, _) = sendRaw(
                method = "POST",
                url = "$base/v1/handles/requests/$reqId/decision",
                body = bodyBytes,
                contentType = "application/json",
                extraHeaders = proofHeaderFor(base, proofForOp),
            )
            if (code == 503) throw SubsystemUnavailableException(code)
            if (code !in 200..299) throw IOException("Decide handle request failed (HTTP $code)")
        }
    }

    /** Requests that were declined from this account may come again. */
    suspend fun unblockSender(accountIdHex: String, proofForOp: OperatorProofSigner, server: String) = withContext(Dispatchers.IO) {
        requireHex64(accountIdHex, "accountIdHex")
        executePinnedOrFailoverBlocking(OperatorCapability.QUIL_ANCHOR, server) { base ->
            val (code, _) = sendRaw("DELETE", "$base/v1/handles/blocks/$accountIdHex", null, null, extraHeaders = proofHeaderFor(base, proofForOp))
            if (code == 503) throw SubsystemUnavailableException(code)
            if (code !in 200..299) throw IOException("Unblocking failed (HTTP $code)")
        }
    }

    suspend fun fetchHandleDecision(
        handle: String,
        proofForOp: OperatorProofSigner,
        requestId: String? = null,
        strictOperatorUrl: String? = null,
    ): HandleDecisionResponse? = withContext(Dispatchers.IO) {
        val clean = HandlePolicy.normalizeExact(handle) ?: return@withContext null
        val cleanReqId = requestId?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (cleanReqId != null) requireHex64(cleanReqId, "requestId")
        val suffix = if (cleanReqId != null) "?request_id=$cleanReqId" else ""
        executePinnedOrFailoverBlocking(OperatorCapability.QUIL_ANCHOR, strictOperatorUrl) { base ->
            val (code, body) = getRaw(
                "$base/v1/handles/outgoing/$clean/decision$suffix",
                MAX_JSON_BYTES,
                extraHeaders = proofHeaderFor(base, proofForOp),
            )
            when (code) {
                200 -> json.decodeFromString<HandleDecisionResponse>(body.toString(Charsets.UTF_8))
                404 -> null
                503 -> throw SubsystemUnavailableException(code)
                else -> throw IOException("Handle decision poll failed (HTTP $code)")
            }
        }
    }

    // --- Ephemeral TURN REST Credentials ---

    /** Where the servers for calls were that this phone was last told about. */
    fun knownCallServers(): List<Pair<String, Int>> = cachedTurn.values.flatMap { it.urls }.mapNotNull(::turnUdpAddress).distinct()

    /** From the closest operators, and from those that know this account [alsoAt] other servers. */
    suspend fun fetchAllTurnCredentials(accountIdHex: String, proofForOp: OperatorProofSigner, alsoAt: List<String> = emptyList()): List<TurnCredentials> =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val sinceStart = SystemClock.elapsedRealtime()
            val signing = Any()
            val results = firstAnswers(callServers(accountIdHex, failoverPool, now, keyring.choice, usualDelays(), alsoAt.filterNot { outages.isDown(OhttpRoutingPolicy.normalizeOrigin(it)) }), SERVERS_PER_CALL) { base ->
                // The relay issues only a few credentials per account in each lifetime, so reuse one
                // across calls while at least half of its lifetime is left.
                val held = cachedTurn["$accountIdHex|$base"]?.takeIf { sinceStart < it.goodUntilMs - it.ttlSeconds * 1000 / 2 }
                if (held != null) return@firstAnswers held
                runCatching {
                    // Signing uses the account, which only one thread at a time may.
                    val proof = synchronized(signing) { proofHeaderFor(base, proofForOp) }
                    val (code, body) = getRaw("$base/v1/turn/credentials", MAX_JSON_BYTES, extraHeaders = proof)
                    when (code) {
                        200 -> {
                            val creds = json.decodeFromString<TurnCredentials>(body.toString(Charsets.UTF_8)).checked()
                                .let { it.copy(goodUntilMs = sinceStart + it.ttlSeconds * 1000) }
                            if (creds.urls.isNotEmpty()) {
                                failoverPool.recordSuccess(base, OperatorCapability.TURN)
                                cachedTurn["$accountIdHex|$base"] = creds
                                return@firstAnswers creds
                            }
                        }
                        503 -> failoverPool.recordFailure(base, OperatorCapability.TURN, now)
                    }
                }.onFailure {
                    failoverPool.recordFailure(base, OperatorCapability.TURN, now)
                }
                null
            }
            // Asking over UDP which way works would already go around the proxy.
            val proxy = way().proxy
            if (proxy.isNotBlank()) CallTunnels.through(proxy, results) else withoutNeedlessTcp(results)
        }

    // --- Enrollment Mailboxes & Owner RPC Bridge (Strict Origin Pinning — Audit M-05, M-10, R4-H13) ---

    /** Mailboxes for the setup of a chat, one each way: whoever has the key may use them, and the server doesn't learn which chat they belong to. */
    suspend fun registerMailboxCaps(
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ) = withContext(Dispatchers.IO) {
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            postBytes(
                "$base/v1/mailbox/caps",
                bodyBytes,
                "application/json",
                extraHeaders = proofHeaderFor(base, proofForOp),
            )
        }
        Unit
    }

    suspend fun postMailbox(
        channelId: String,
        bodyBytes: ByteArray,
        strictOperatorUrl: String? = null,
        mailboxCapTokenHex: String,
    ): Long = withContext(Dispatchers.IO) {
        require(CHANNEL_SAFE.matches(channelId)) { "Invalid channelId" }
        requireHex64(mailboxCapTokenHex, "mailboxCapTokenHex")
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            val headers = mapOf("X-Haydn-Mailbox-Cap" to mailboxCapTokenHex)
            val resp = postBytes(
                "$base/v1/mailbox/$channelId",
                bodyBytes,
                "application/json",
                extraHeaders = headers,
            )
            JSONObject(requireShallowJson(resp.toString(Charsets.UTF_8))).getLong("seq")
        }
    }

    suspend fun pollMailbox(
        channelId: String,
        afterSeq: Long,
        strictOperatorUrl: String? = null,
        mailboxCapTokenHex: String,
    ): List<MailboxMessage> = withContext(Dispatchers.IO) {
        require(CHANNEL_SAFE.matches(channelId)) { "Invalid channelId" }
        requireHex64(mailboxCapTokenHex, "mailboxCapTokenHex")
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            val headers = mapOf("X-Haydn-Mailbox-Cap" to mailboxCapTokenHex)
            val (code, body) = getRaw(
                "$base/v1/mailbox/$channelId?after=$afterSeq",
                MAX_OWNER_RPC_BYTES,
                extraHeaders = headers,
            )
            if (code == 503) throw SubsystemUnavailableException(code)
            if (code !in 200..299) throw IOException("Mailbox poll failed (HTTP $code)")
            json.decodeFromString(body.toString(Charsets.UTF_8))
        }
    }

    suspend fun createOwnerRpcSession(
        groupIdHex: String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        requireHex64(groupIdHex, "groupIdHex")
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            val resp = postBytes(
                "$base/v1/owner/$groupIdHex/session",
                ByteArray(0),
                "application/octet-stream",
                extraHeaders = proofHeaderFor(base, proofForOp),
            )
            val tok = JSONObject(requireShallowJson(resp.toString(Charsets.UTF_8))).getString("session_token")
            requireHex64(tok, "session_token")
            tok to base
        }
    }

    suspend fun pollPendingOwnerRpcs(
        groupIdHex: String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ): List<PendingOwnerRpcItem> = withContext(Dispatchers.IO) {
        requireHex64(groupIdHex, "groupIdHex")
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            val (code, body) = getRaw(
                "$base/v1/owner/$groupIdHex/pending",
                MAX_OWNER_RPC_BYTES,
                extraHeaders = proofHeaderFor(base, proofForOp),
            )
            if (code == 503) throw SubsystemUnavailableException(code)
            if (code !in 200..299) throw IOException("Owner pending poll failed (HTTP $code)")
            json.decodeFromString(body.toString(Charsets.UTF_8))
        }
    }

    suspend fun replyOwnerRpc(
        groupIdHex: String,
        reqId: Long,
        sealedReply: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ) = withContext(Dispatchers.IO) {
        requireHex64(groupIdHex, "groupIdHex")
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            postBytes(
                "$base/v1/owner/$groupIdHex/reply/$reqId",
                sealedReply,
                "application/octet-stream",
                extraHeaders = proofHeaderFor(base, proofForOp),
            )
        }
        Unit
    }

    // --- 7-Day Encrypted Media Blobs ---

    suspend fun putEncryptedBlob(
        objectIdHex: String,
        ciphertext: ByteArray,
        proofForOp: OperatorProofSigner,
        mirrorAllHealthy: Boolean = false,
        /** The servers each account in the chat uses for it. Fails only when none of them could fetch the file. */
        recipients: Map<String, Set<String>> = emptyMap(),
        /** For the account of a chat, which has hardly any room by itself. */
        payments: FilePayments? = null,
        partOf: WholeFile? = null,
    ): StoredFile = withContext(Dispatchers.IO) {
        requireHex64(objectIdHex, "objectIdHex")
        val before = partOf?.servers.orEmpty()
        val lostBy = partOf?.lostBy.orEmpty().mapTo(HashSet()) { OhttpRoutingPolicy.normalizeOrigin(it) }
        // Small ones go to every server of the chat.
        val onOne = !mirrorAllHealthy
        val now = System.currentTimeMillis().let { UploadChoice.Now(it, NetworkWatch.returns.value, ::wayTo, roomOf, keyring.choice::isKnown) }
        fun works(server: String) = failoverPool.isHealthy(server, OperatorCapability.SIA, now.atMs) && !outages.isDown(OhttpRoutingPolicy.normalizeOrigin(server))
        // The others may not use any of our own servers, but each of them uses the server of the chat with them.
        val placement = MediaPlacement(
            recipients = recipients.mapValues { (_, servers) -> servers.map { it.trim().trimEnd('/') }.filter(::isKnownServer).toSet() },
            own = failoverPool.operators,
            copies = if (onOne) UploadChoice.COPIES else 2,
            onAll = !onOne,
            order = { servers ->
                // Only the first part of a file is a reason to try another server.
                uploads.order(servers, if (before.isEmpty()) partOf?.bytes ?: ciphertext.size else 0, now)
                    .sortedBy { !works(it) }.sortedBy { it !in before }.sortedBy { !uploads.isThere(it, objectIdHex, now.atMs) }
                    .sortedBy { OhttpRoutingPolicy.normalizeOrigin(it) in lostBy }
            },
            mayTake = { works(it) && uploads.mayTake(it, now) },
        )
        var lastError: Throwable? = null
        var noRoom: NoRoom? = null
        val refused = mutableListOf<String>()
        while (true) {
            ensureActive()
            val base = placement.next() ?: break
            if (uploads.isThere(base, objectIdHex, now.atMs) && OhttpRoutingPolicy.normalizeOrigin(base) !in lostBy) {
                placement.accepted += base
                continue
            }
            try {
                val answer = uploads.during(ciphertext.size) { upload ->
                    val send: suspend (String?) -> UploadAnswer = { vouchers ->
                        val headers = proofHeaderFor(base, proofForOp) + listOfNotNull(
                            vouchers?.let { "x-haydn-vouchers" to it },
                            // Once this person has it, it may go before others when the server runs out of room.
                            ("x-haydn-readers" to "1").takeIf { recipients.size == 1 },
                        )
                        val startedAt = System.nanoTime()
                        try {
                            val (code, reply) = sendRaw("PUT", "$base/v1/blobs/$objectIdHex", ciphertext, "application/octet-stream", extraHeaders = headers)
                            if (code in 200..299) upload.arrived(base, objectIdHex, ciphertext.size, (System.nanoTime() - startedAt) / 1_000_000, now.later())
                            UploadAnswer(code, if (code == 507) NoRoomAnswer.from(reply.toString(Charsets.UTF_8)).why else null)
                        } catch (e: IOException) {
                            if (!onOne || !mayHaveArrived(e) || !hasFile(base, objectIdHex)) throw e
                            upload.arrived(base, objectIdHex, ciphertext.size, 0, now.later())
                            UploadAnswer(200)
                        }
                    }
                    if (payments == null) send(null) else payments.sendPaid(base, ciphertext.size, send)
                }
                val code = answer.code
                if (code == 503) throw SubsystemUnavailableException(code)
                if (code == 507) {
                    // The server works, there is only no room for this one.
                    // Of several, a reason that has to do with this account says more than that they are full.
                    noRoom = listOfNotNull(noRoom, answer.why).firstOrNull { it.message != HaydnErrorCopy.NO_ROOM_ON_SERVERS } ?: answer.why
                    lastError = NotDoneException((noRoom ?: NoRoom.SERVER_FULL).message)
                    refused += base
                    continue
                }
                if (code !in 200..299) throw if (code in 400..499 && code != 408 && code != 429) NotTakenException(code) else IOException("Blob PUT failed (HTTP $code)")
                failoverPool.recordSuccess(base, OperatorCapability.SIA)
                placement.accepted += base
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                failoverPool.recordFailure(base, OperatorCapability.SIA, System.currentTimeMillis())
                refused += base
                lastError = t
            }
        }
        if (onOne && placement.accepted.isNotEmpty()) refused.forEach { uploads.refused(it, now.later()) }
        placement.result() ?: throw lastError ?: IOException("No Sia media operators configured")
    }

    private fun UploadChoice.Now.later() = UploadChoice.Now(System.currentTimeMillis(), network, way, roomOf, isKnown)

    /** The whole way of a file to [server]: whoever usually passes it on, and the server itself. */
    private fun wayTo(server: String): String = ServerDelays.wayOf(betweenHereAnd(server), server)

    /** Empty if nobody passes requests on. */
    private fun betweenHereAnd(server: String): String {
        val target = OhttpRoutingPolicy.normalizeOrigin(server)
        return runCatching { way().let { inOrder(target, forwardersFor(target, it), it, { true }) { false } }.firstOrNull() }.getOrNull().orEmpty()
    }

    /** Whether only the answer to an upload could have got lost. */
    private fun mayHaveArrived(e: IOException): Boolean = when (e) {
        is ConnectException, is UnknownHostException, is NoPairException, is ServerKeyChangedException -> false
        is NotPassedOnException -> e.code == 502 || e.code == 504
        else -> true
    }

    /** Asks [server] without loading the file. False as well when it can't be asked. */
    private suspend fun hasFile(server: String, objectIdHex: String): Boolean {
        // Mostly it was the phone that lost its connection.
        withTimeoutOrNull(BACK_ONLINE_MS) { NetworkWatch.online.first { it } }
        repeat(2) { again ->
            if (again > 0) delay(1_000)
            try {
                val url = "$server/v1/blobs/$objectIdHex"
                val way = way()
                val between = forwardersFor(url, way)
                val (code, _) =
                    if (between.isNotEmpty()) sendSealed(way, between, "HEAD", url, null, null, 10_000, MAX_JSON_BYTES, emptyMap())
                    else sendRawDirect(way, "HEAD", url)
                return code == 200
            } catch (e: IOException) {
                if (!mayHaveArrived(e) || e is NotPassedOnException) return false
            }
        }
        return false
    }

    /**
     * This phone has these files. A server only needs to know it for files that were for one person, and ignores the rest.
     * Older ones don't know the question, and nothing depends on the answer.
     */
    internal suspend fun noteReceived(objectIds: List<String>, servers: List<String>) = withContext(Dispatchers.IO) {
        for (server in servers.mapNotNull { canonicalizeOperatorOriginUrl(it, allowLanHttp = true) }.filter(::isKnownServer).distinct()) {
            for (some in objectIds.chunked(64)) {
                runCatching { sendRaw("POST", "$server/v1/received-files", json.encodeToString(some).toByteArray(), "application/json") }
                    .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            }
        }
    }

    /** Only sealed, so it needs another server. [number] is what the phone computed for it. The answer's status. */
    internal suspend fun sendCrashReport(server: String, report: ByteArray, number: String): Int = withContext(Dispatchers.IO) {
        sendRaw("POST", "$server/v1/crash-reports", report, "application/json", extraHeaders = mapOf("x-haydn-work" to number)).first
    }

    /** Null from a server without vouchers. */
    private fun VoucherKind.offerIn(text: String): VoucherOffer = readVouchers {
        if (this == VoucherKind.FILES) json.decodeFromString<VoucherOffer>(text) else json.decodeFromString<PassingOffer>(text).asOffer()
    }

    internal suspend fun voucherOffer(server: String, kind: VoucherKind = VoucherKind.FILES): VoucherOffer? = withContext(Dispatchers.IO) {
        val (code, body) = getRaw(server + kind.path, 1024)
        when (code) {
            200 -> kind.offerIn(body.toString(Charsets.UTF_8))
            404, 405 -> null
            else -> throw IOException("HTTP $code")
        }
    }

    /**
     * The key of [server], as another server got it once for everybody, so [server] can't make one for this phone alone. If that
     * one doesn't do this yet, [server] itself is asked by way of it. A null [SeenOffer.offer] means that there are no vouchers.
     */
    internal suspend fun lookAtVouchers(server: String, kind: VoucherKind): SeenOffer = withContext(Dispatchers.IO) {
        val way = way()
        val target = OhttpRoutingPolicy.normalizeOrigin(server)
        val between = forwardersFor(server + kind.path, way)
        var error: IOException? = null
        var answered = false
        for (forwarder in inOrder(target, between, way, { oursHaveTo(target, way) }) { !answered }) {
            val (code, body) = try {
                sendRawDirect(way, "GET", forwarder + kind.path.replaceFirst("/v1/", "/v1/forward/"), maxResp = 1024, extraHeaders = mapOf(FORWARD_TO to target))
            } catch (e: OldWayException) {
                throw e
            } catch (e: IOException) {
                error = e
                continue
            }
            when (code) {
                200 -> return@withContext SeenOffer(kind.offerIn(body.toString(Charsets.UTF_8)), forEverybody = true)
                204 -> return@withContext SeenOffer(null, forEverybody = true)
                409 -> throw OtherVoucherKeyException(server)
                // It doesn't know this question. The other server can't bring that about.
                404 -> { answered = true; break }
                else -> error = IOException("HTTP $code")
            }
        }
        if (!answered && between.isNotEmpty()) throw error ?: noPair(target)
        SeenOffer(voucherOffer(server, kind), forEverybody = false)
    }

    internal suspend fun askForVouchers(server: String, kind: VoucherKind, week: Long, shown: List<String>, proof: (ByteArray) -> OperatorProofSigner): VoucherAnswer = withContext(Dispatchers.IO) {
        val ask = if (kind == VoucherKind.FILES) json.encodeToString(VoucherAsk(week, shown)) else json.encodeToString(PassingAsk(week, shown))
        val body = ask.toByteArray()
        val (code, reply) = sendRaw("POST", server + kind.path, body, "application/json", extraHeaders = proofHeaderFor(server, proof(body)))
        val text = reply.toString(Charsets.UTF_8)
        when (code) {
            200 -> VoucherAnswer(code, readVouchers { json.decodeFromString<VouchersGiven>(text) })
            507 -> VoucherAnswer(code, null, NoRoomAnswer.from(text))
            else -> VoucherAnswer(code, null)
        }
    }

    /** One piece of a large file that [server] passes on. The answer's status. */
    internal suspend fun putPiece(server: String, name: String, sealed: ByteArray, voucher: String): Int = withContext(Dispatchers.IO) {
        sendRaw("PUT", "$server/v1/passing/$name", sealed, "application/octet-stream", extraHeaders = mapOf("x-haydn-voucher" to voucher)).first
    }

    /** Null if it isn't there any more. */
    internal suspend fun takePiece(server: String, name: String): ByteArray? = withContext(Dispatchers.IO) {
        val (code, piece) = getRaw("$server/v1/passing/$name", LargeFileFormat.MOST_SEALED)
        when (code) {
            200 -> piece
            404 -> null
            else -> throw IOException("HTTP $code")
        }
    }

    /** This phone kept it. */
    internal suspend fun pieceTaken(server: String, name: String) = withContext(Dispatchers.IO) {
        val code = sendRaw("POST", "$server/v1/passing/$name/taken", ByteArray(0), null).first
        if (code !in 200..299) throw IOException("HTTP $code")
    }

    /** How it is with a piece, once it is [awaited] or can't be any more, or after [seconds]. */
    internal suspend fun awaitPiece(server: String, name: String, awaited: PieceIs, seconds: Int): PieceAnswer = hold(seconds) { held ->
        val url = "$server/v1/passing/$name/wait?for=${awaited.name.lowercase()}&seconds=$seconds"
        val (code, reply) = sendRaw("GET", url, null, null, held.readTimeoutMs, extraHeaders = emptyMap(), held = held)
        if (code != 200) throw IOException("HTTP $code")
        json.decodeFromString<PieceAnswer>(reply.toString(Charsets.UTF_8))
    }

    internal suspend fun makeBox(box: GroupBox, proof: (ByteArray) -> OperatorProofSigner) = withContext(Dispatchers.IO) {
        val token = PlatformCrypto.sha256(box.token.hexToBytes()).toHexLower()
        val body = buildJsonObject { put("id", box.id); put("token", token) }.toString().toByteArray()
        val code = sendRaw("POST", "${box.server}/v1/boxes", body, "application/json", extraHeaders = proofHeaderFor(box.server, proof(body))).first
        if (code != 201) throw IOException("HTTP $code")
    }

    /** It was replaced, so it makes no more room for new messages by deleting old ones. */
    internal suspend fun closeBox(box: GroupBox, proof: OperatorProofSigner) = withContext(Dispatchers.IO) {
        val code = sendRaw("POST", "${box.server}/v1/boxes/${box.id}/close", ByteArray(0), null, extraHeaders = proofHeaderFor(box.server, proof)).first
        if (code !in 200..299 && code != 404) throw IOException("HTTP $code")
    }

    /** The number that the message has there. Null if the box is gone. The server wakes [along] once it has saved it. */
    internal suspend fun postToBox(box: GroupBox, message: ByteArray, keepSeconds: Int, along: WakeAlong? = null): Long? = withContext(Dispatchers.IO) {
        val url = "${box.server}/v1/boxes/${box.id}/messages" + if (keepSeconds > 0) "?seconds=$keepSeconds" else ""
        val headers = mapOf("X-Haydn-Box" to box.token) + listOfNotNull(along?.let { "X-Haydn-Wake" to it.header })
        val (code, reply) = sendRaw("POST", url, message, "application/octet-stream", extraHeaders = headers)
        when (code) {
            200 -> json.readAnswer(reply.toString(Charsets.UTF_8)).jsonObject.getValue("number").jsonPrimitive.content.toLong()
            404 -> null
            507 -> throw BoxIsFull()
            else -> throw IOException("HTTP $code")
        }
    }

    /** What came after message number [after]. Null if the box is gone. */
    internal suspend fun readBox(box: GroupBox, after: Long): GroupBoxFormat.Page? = withContext(Dispatchers.IO) {
        val (code, reply) = getRaw("${box.server}/v1/boxes/${box.id}/messages?after=$after", MAX_BOX_PAGE, mapOf("X-Haydn-Box" to box.token))
        when (code) {
            200 -> try { GroupBoxFormat.page(reply) } catch (e: IllegalArgumentException) { throw IOException("Not an answer from a box", e) }
            404 -> null
            else -> throw IOException("HTTP $code")
        }
    }

    /**
     * Audit R7-M20 / R8-M17: check what arrives INSIDE the mirror iteration so a corrupted mirror
     * falls through to healthy mirrors; distinguish authoritative 404/410 from unconfigured mirrors,
     * corruption, and transient operator unavailability!
     */
    fun isOut(server: String): Boolean = outages.isDown(OhttpRoutingPolicy.normalizeOrigin(server))

    suspend fun getEncryptedBlobChecked(
        objectIdHex: String,
        mirrorOperators: List<String> = emptyList(),
        /** Whether this is what was asked for. If not, the next server is asked. */
        isRight: (ByteArray) -> Boolean,
    ): MediaDownloadResult = withContext(Dispatchers.IO) {
        requireHex64(objectIdHex, "objectIdHex")
        val now = System.currentTimeMillis()
        // Audit Neon M-07 / R8-M17: NEVER dial arbitrary peer-supplied mirror URLs — strictly intersect with user's configured operators,
        // and track unconfigured mirrors so unrelated operators returning 404 do not falsely claim expiration!
        val configuredSet = (failoverPool.operators + otherChatServers).map { canonicalizeOperatorOriginUrl(it, allowLanHttp = true) ?: it.trim().trimEnd('/') }.toSet()
        val normalizedMirrors = mirrorOperators.mapNotNull { canonicalizeOperatorOriginUrl(it, allowLanHttp = true) }
        val safeMirrors = normalizedMirrors.filter { it in configuredSet }
        val unconfiguredMirrors = normalizedMirrors.filterNot { it in configuredSet }
        // One that just failed comes last, or every picture of a chat would wait for it again.
        val (failing, others) = safeMirrors.partition { failoverPool.justFailed(it, OperatorCapability.SIA, now) }
        val choice = DownloadChoice.Now(now, NetworkWatch.returns.value, ::wayTo) { server -> usualDelays().through(betweenHereAnd(server), server) }
        val candidates = (downloads.order(others, choice) + failoverPool.orderedFor(OperatorCapability.SIA, now).filterNot { it in failing } + failing).distinct()
        var lastError: Throwable? = null
        val notThere = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        var sawNotFound = false
        var hadUnavailable = false
        var hadCorrupted = false

        val good = downloads.load(
            candidates, have = others.toSet(), choice, filesComing,
            ask = { base -> runCatching { blobFrom(base, objectIdHex, isRight, now) }.getOrElse { FromServer.Failed(it) }.also { if (it == FromServer.NotThere) notThere += base } },
            isGood = { it is FromServer.Good },
            failed = { got ->
                when (got) {
                    is FromServer.Good -> Unit
                    FromServer.NotThere -> sawNotFound = true
                    FromServer.Corrupted -> hadCorrupted = true
                    is FromServer.Failed -> { hadUnavailable = true; lastError = got.error }
                }
            },
        )
        if (good is FromServer.Good) return@withContext MediaDownloadResult.Ok(good.bytes)
        when {
            // Whether some other server answers doesn't matter then.
            safeMirrors.isNotEmpty() && unconfiguredMirrors.isEmpty() && notThere.containsAll(safeMirrors) -> MediaDownloadResult.NotFoundOrExpired
            hadUnavailable -> MediaDownloadResult.Unavailable(
                lastError?.message ?: "Media storage operator temporarily unavailable. Try again shortly.",
            )
            hadCorrupted -> MediaDownloadResult.Corrupted(
                "Encrypted media digest mismatch across available mirrors. Refusing corrupted/tampered blob.",
            )
            unconfiguredMirrors.isNotEmpty() -> MediaDownloadResult.Unavailable(
                "File is hosted on an unconfigured operator (${safeHostLabel(unconfiguredMirrors.first())}).",
            )
            sawNotFound -> MediaDownloadResult.NotFoundOrExpired
            else -> MediaDownloadResult.Unavailable("No configured media operators available.")
        }
    }

    private sealed interface FromServer {
        class Good(val bytes: ByteArray) : FromServer
        data object NotThere : FromServer
        data object Corrupted : FromServer
        class Failed(val error: Throwable) : FromServer
    }

    private fun blobFrom(base: String, objectIdHex: String, isRight: (ByteArray) -> Boolean, now: Long): FromServer {
        val answer = runCatching { getRaw("$base/v1/blobs/$objectIdHex", MAX_BLOB_BYTES) }.mapCatching { (code, body) ->
            when (code) {
                200 -> if (isRight(body)) FromServer.Good(body) else FromServer.Corrupted
                404, 410 -> FromServer.NotThere
                503 -> throw SubsystemUnavailableException(code)
                else -> throw IOException("Blob GET failed (HTTP $code)")
            }
        }.getOrElse { FromServer.Failed(it) }
        when (answer) {
            is FromServer.Good -> failoverPool.recordSuccess(base, OperatorCapability.SIA)
            is FromServer.Failed, FromServer.Corrupted -> failoverPool.recordFailure(base, OperatorCapability.SIA, now)
            FromServer.NotThere -> Unit
        }
        return answer
    }

    suspend fun putBackupSlot(
        slotIdHex: String,
        revision: Long,
        ciphertext: ByteArray,
        proofForOp: OperatorProofSigner,
        /** Fails like an old revision unless this slot still has this revision, 0 for none. */
        onlyIf: Pair<String, Long>? = null,
    ): List<String> = withContext(Dispatchers.IO) {
        requireHex64(slotIdHex, "slotIdHex")
        require(revision >= 1L) { "Backup slot revision must be >= 1" }
        val operators = failoverPool.orderedFor(OperatorCapability.SIA, System.currentTimeMillis())
        require(operators.isNotEmpty()) { "No backup operators configured" }
        val succeeded = mutableListOf<String>()
        var lastErr: Throwable? = null
        var conflict: IllegalStateException? = null
        val now = System.currentTimeMillis()
        // Signed one after the other, then all servers get it at once.
        val proofs = operators.associateWith { runCatching { proofForOp(originAuthority(it)) } }
        proofs.values.firstNotNullOfOrNull { it.exceptionOrNull() as? IllegalStateException }?.let { throw it }
        val answers = operators.map { base ->
            async {
                runCatching {
                    sendRaw(
                        method = "PUT",
                        url = "$base/v1/backup/slots/$slotIdHex",
                        body = ciphertext,
                        contentType = "application/octet-stream",
                        readTimeoutMs = 15_000,
                        maxResp = MAX_JSON_BYTES,
                        extraHeaders = mapOf(
                            "X-Haydn-Proof" to proofs.getValue(base).getOrThrow(),
                            "X-Haydn-Backup-Revision" to revision.toString(),
                        ) + onlyIf.asHeader(),
                    ).first
                }
            }
        }.awaitAll()
        for ((base, answer) in operators.zip(answers)) {
            try {
                val code = answer.getOrThrow()
                if (code in 200..299) {
                    failoverPool.recordSuccess(base, OperatorCapability.SIA)
                    succeeded += base
                } else if (code == 409) {
                    failoverPool.recordSuccess(base, OperatorCapability.SIA)
                    conflict = IllegalStateException("Backup slot revision conflict on ${safeHostLabel(base)}")
                } else {
                    throw IOException("PUT backup slot -> HTTP $code")
                }
            } catch (t: Throwable) {
                if (t is IllegalStateException) throw t
                failoverPool.recordFailure(base, OperatorCapability.SIA, now)
                lastErr = t
            }
        }
        if (succeeded.isEmpty()) {
            throw (conflict ?: lastErr ?: IOException("Failed to store encrypted backup slot on any operator"))
        }
        succeeded
    }

    /** Returns `(revision, opaqueCiphertext)` candidates from reachable operators sorted highest-revision first. */
    suspend fun getBackupSlotCandidates(
        slotIdHex: String,
        proofForOp: OperatorProofSigner,
        /** Called with each server that didn't say whether it has one. */
        onUnreachable: (String) -> Unit = {},
    ): List<Pair<Long, ByteArray>> = withContext(Dispatchers.IO) {
        requireHex64(slotIdHex, "slotIdHex")
        val operators = failoverPool.orderedFor(OperatorCapability.SIA, System.currentTimeMillis())
        val candidates = mutableListOf<Pair<Long, ByteArray>>()
        val now = System.currentTimeMillis()
        // Signed one after the other, then all servers are asked at once.
        val proofs = operators.associateWith { runCatching { proofForOp(originAuthority(it)) } }
        ensureActive()
        val answers = operators.map { base ->
            async(Dispatchers.IO) {
                runCatching {
                    var revision = 0L
                    val (code, body) = getRaw(
                        "$base/v1/backup/slots/$slotIdHex", 256 * 1024, mapOf("X-Haydn-Proof" to proofs.getValue(base).getOrThrow()),
                        onBackupRevision = { revision = it },
                    )
                    Triple(code, body, revision)
                }
            }
        }.awaitAll()
        for ((base, answer) in operators.zip(answers)) {
            try {
                val (code, body, revision) = answer.getOrThrow()
                when (code) {
                    200 -> {
                        failoverPool.recordSuccess(base, OperatorCapability.SIA)
                        if (revision >= 1L && body.isNotEmpty()) {
                            candidates += revision to body
                        } else {
                            // It has something, but what it sent is of no use.
                            onUnreachable(base)
                        }
                    }
                    404 -> failoverPool.recordSuccess(base, OperatorCapability.SIA)
                    else -> {
                        failoverPool.recordFailure(base, OperatorCapability.SIA, now)
                        onUnreachable(base)
                    }
                }
            } catch (e: GaveWayException) {
                throw e
            } catch (_: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.SIA, now)
                onUnreachable(base)
            }
        }
        candidates.sortedByDescending { it.first }
    }

    suspend fun deleteBackupSlot(
        slotIdHex: String,
        proofForOp: OperatorProofSigner,
    ): Boolean = withContext(Dispatchers.IO) {
        requireHex64(slotIdHex, "slotIdHex")
        var anyOk = false
        for (base in operatorUrls) {
            runCatching {
                val proof = proofForOp(originAuthority(base))
                val (code, _) = sendRaw(
                    method = "DELETE",
                    url = "$base/v1/backup/slots/$slotIdHex",
                    body = null,
                    contentType = null,
                    readTimeoutMs = 10_000,
                    maxResp = MAX_JSON_BYTES,
                    extraHeaders = mapOf("X-Haydn-Proof" to proof),
                )
                if (code == 204 || code == 200 || code == 404) {
                    anyOk = true
                }
            }.onFailure { if (it is GaveWayException) throw it }
        }
        anyOk
    }

    suspend fun putBackupChunk(
        objectIdHex: String,
        ciphertext: ByteArray,
        proofForOp: OperatorProofSigner,
    ): List<String> = withContext(Dispatchers.IO) {
        requireHex64(objectIdHex, "objectIdHex")
        val operators = failoverPool.orderedFor(OperatorCapability.SIA, System.currentTimeMillis())
        require(operators.isNotEmpty()) { "No backup operators configured" }
        val succeeded = mutableListOf<String>()
        var lastErr: Throwable? = null
        var conflict: IllegalStateException? = null
        val now = System.currentTimeMillis()
        for (base in operators) {
            try {
                val proof = proofForOp(originAuthority(base))
                val (code, reply) = sendRaw(
                    method = "PUT",
                    url = "$base/v1/backup/chunks/$objectIdHex",
                    body = ciphertext,
                    contentType = "application/octet-stream",
                    readTimeoutMs = 15_000,
                    maxResp = MAX_JSON_BYTES,
                    extraHeaders = mapOf("X-Haydn-Proof" to proof),
                )
                if (code in 200..299) {
                    failoverPool.recordSuccess(base, OperatorCapability.SIA)
                    succeeded += base
                } else if (code == 409) {
                    failoverPool.recordSuccess(base, OperatorCapability.SIA)
                    conflict = IllegalStateException("${safeHostLabel(base)} has another backup chunk with this name")
                } else if (code == 507) {
                    // It works, so it isn't left alone for anything else.
                    failoverPool.recordSuccess(base, OperatorCapability.SIA)
                    lastErr = NotDoneException(HaydnErrorCopy.NO_ROOM_FOR_BACKUP)
                } else {
                    throw IOException("PUT backup chunk -> HTTP $code")
                }
            } catch (t: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.SIA, now)
                lastErr = t
            }
        }
        if (succeeded.isEmpty()) {
            throw (conflict ?: lastErr ?: IOException("Failed to upload encrypted archive chunk"))
        }
        succeeded
    }

    suspend fun getBackupChunk(
        objectIdHex: String,
        proofForOp: OperatorProofSigner,
        onUnreachable: (String) -> Unit = {},
        /** Called with the server that had it. */
        onFound: (String) -> Unit = {},
        /** With this, a server whose copy is damaged counts as unreachable, and the next one is asked. */
        expectedSha256Hex: String? = null,
    ): ByteArray? = withContext(Dispatchers.IO) {
        requireHex64(objectIdHex, "objectIdHex")
        val operators = failoverPool.orderedFor(OperatorCapability.SIA, System.currentTimeMillis())
        val now = System.currentTimeMillis()
        for (base in operators) {
            ensureActive()
            try {
                val proof = proofForOp(originAuthority(base))
                val (code, body) = getRaw(
                    url = "$base/v1/backup/chunks/$objectIdHex",
                    maxResp = 256 * 1024,
                    extraHeaders = mapOf("X-Haydn-Proof" to proof),
                )
                when (code) {
                    200 -> {
                        if (expectedSha256Hex != null && !PlatformCrypto.sha256(body).toHexLower().equals(expectedSha256Hex, ignoreCase = true)) {
                            throw IOException("Damaged backup chunk")
                        }
                        failoverPool.recordSuccess(base, OperatorCapability.SIA)
                        onFound(base)
                        return@withContext body
                    }
                    404 -> failoverPool.recordSuccess(base, OperatorCapability.SIA)
                    else -> {
                        failoverPool.recordFailure(base, OperatorCapability.SIA, now)
                        onUnreachable(base)
                    }
                }
            } catch (e: GaveWayException) {
                throw e
            } catch (_: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.SIA, now)
                onUnreachable(base)
            }
        }
        null
    }

    suspend fun deleteBackupChunk(
        objectIdHex: String,
        proofForOp: OperatorProofSigner,
        /** False unless this slot still has this revision. */
        onlyIf: Pair<String, Long>? = null,
    ): Boolean = withContext(Dispatchers.IO) {
        requireHex64(objectIdHex, "objectIdHex")
        var anyOk = false
        for (base in operatorUrls) {
            runCatching {
                val proof = proofForOp(originAuthority(base))
                val (code, _) = sendRaw(
                    method = "DELETE",
                    url = "$base/v1/backup/chunks/$objectIdHex",
                    body = null,
                    contentType = null,
                    readTimeoutMs = 10_000,
                    maxResp = MAX_JSON_BYTES,
                    extraHeaders = mapOf("X-Haydn-Proof" to proof) + onlyIf.asHeader(),
                )
                if (code == 204 || code == 200 || code == 404) {
                    anyOk = true
                }
            }.onFailure { if (it is GaveWayException) throw it }
        }
        anyOk
    }

    private fun <T> failoverCapabilityBlocking(
        capability: OperatorCapability,
        block: (String) -> T,
    ): T {
        val now = System.currentTimeMillis()
        val urls = failoverPool.orderedFor(capability, now)
        require(urls.isNotEmpty()) { "No relay operators configured" }
        var lastError: Throwable? = null
        for (url in urls) {
            try {
                val result = block(url)
                failoverPool.recordSuccess(url, capability)
                return result
            } catch (t: Throwable) {
                failoverPool.recordFailure(url, capability, now)
                lastError = t
            }
        }
        throw (lastError ?: IOException("All operators failed for $capability"))
    }

    private fun getBytes(url: String, maxResp: Int): ByteArray {
        val (code, body) = getRaw(url, maxResp)
        if (code == 503) throw SubsystemUnavailableException(code)
        if (code !in 200..299) throw IOException("GET ${safeHostLabel(url)} -> HTTP $code")
        return body
    }

    private fun connectTimeoutFor(url: String): Int {
        val host = runCatching { URL(url).host.lowercase() }.getOrDefault("")
        return if (host == "127.0.0.1" || host == "10.0.2.2" || host == "localhost") 1_500 else 5_000
    }

    /** A large file on a slow connection takes a while, and the server may have to fetch it from elsewhere first. */
    private fun readTimeoutFor(url: String, usual: Int) = if (isFile(url)) maxOf(usual, 75_000) else usual

    private fun isList(url: String) = "/v1/releases/" in url && url.substringBefore('?').endsWith(".json")
    private fun longestFor(url: String): Long = when {
        isList(url) -> longestListMs
        isFile(url) -> LONGEST_FILE_MS
        else -> longestMs
    }

    /** A GIF comes from far away. One that takes long says nothing about the server. */
    private fun isFile(url: String) = !isList(url) && ("/v1/blobs/" in url || "/v1/releases/" in url || "/v1/gifs/media" in url || PASSED_PIECE.containsMatchIn(url))

    private fun requireNoOutage(server: String) {
        if (outages.skip(server, System.currentTimeMillis())) throw IOException("${safeHostLabel(server)} didn't answer a moment ago")
    }

    private fun forwardersFor(url: String, way: Way): List<String> {
        val forwarders = OhttpRoutingPolicy.resolveGatewaysForTarget(
            targetUrl = url,
            configuredRelayUrls = routingUrls,
            explicitGatewayUrl = way.gateway,
            autoTwoHopEnabled = autoTwoHopOhttp,
        ).let { if (way.gateway.isBlank() && autoTwoHopOhttp) it.withThoseWhoPassOn(url) else it }
        // Never directly instead. Only a proxy hides the IP address as well.
        if (forwarders.isEmpty() && way.gateway.isNotBlank() && way.proxy.isBlank()) {
            throw IOException("No other server can pass requests on to the gateway ${safeHostLabel(url)}.")
        }
        return forwarders
    }

    /** Servers on the list that keep nothing and only do this. Somebody with a server that isn't on the list doesn't need them. */
    private fun List<String>.withThoseWhoPassOn(url: String): List<String> {
        val target = OhttpRoutingPolicy.normalizeOrigin(url)
        val choice = keyring.choice
        if (!choice.isListed(target) || !routingUrls.all(choice::isListed)) return this
        return (this + choice.passers.filter { it != target && OhttpRoutingPolicy.isProductionHttpsOrigin(it) }).distinct()
    }

    private fun getRaw(
        url: String,
        maxResp: Int,
        extraHeaders: Map<String, String> = emptyMap(),
        onBackupRevision: (Long) -> Unit = {},
    ): Pair<Int, ByteArray> = sendRaw("GET", url, null, null, maxResp = maxResp, extraHeaders = extraHeaders, onBackupRevision = onBackupRevision)

    private fun postBytes(
        url: String,
        body: ByteArray,
        contentType: String,
        readTimeoutMs: Int = 12_000,
        maxResp: Int = MAX_JSON_BYTES,
        extraHeaders: Map<String, String> = emptyMap(),
        held: HeldQuestion? = null,
    ): ByteArray {
        val (code, resp) = sendRaw("POST", url, body, contentType, held?.readTimeoutMs ?: readTimeoutMs, maxResp, extraHeaders, held)
        if (code == 503) throw SubsystemUnavailableException(code)
        if (code !in 200..299) {
            throw IOException("POST ${safeHostLabel(url)} -> HTTP $code")
        }
        return resp
    }

    private fun sendRaw(
        method: String,
        url: String,
        body: ByteArray?,
        contentType: String?,
        readTimeoutMs: Int = 10_000,
        maxResp: Int = MAX_JSON_BYTES,
        extraHeaders: Map<String, String> = emptyMap(),
        held: HeldQuestion? = null,
        onBackupRevision: (Long) -> Unit = {},
    ): Pair<Int, ByteArray> {
        seen?.invoke(method, url, body)
        val way = way()
        val gateways = forwardersFor(url, way)
        if (gateways.isNotEmpty()) {
            return sendSealed(way, gateways, method, url, body, contentType, readTimeoutFor(url, readTimeoutMs), maxResp, extraHeaders, onBackupRevision, held)
        }
        return sendRawDirect(way, method, url, body, contentType, readTimeoutFor(url, readTimeoutMs), maxResp, extraHeaders, held, onBackupRevision)
    }

    private fun sendRawDirect(
        way: Way,
        method: String,
        url: String,
        body: ByteArray? = null,
        contentType: String? = null,
        readTimeoutMs: Int = 10_000,
        maxResp: Int = MAX_JSON_BYTES,
        extraHeaders: Map<String, String> = emptyMap(),
        held: HeldQuestion? = null,
        onBackupRevision: (Long) -> Unit = {},
        /** Through a forwarding server, [url] doesn't say so. */
        isFile: Boolean = isFile(url),
        /** Also right after a request to it failed. */
        inAnyCase: Boolean = false,
        longest: Long = longestFor(url),
    ): Pair<Int, ByteArray> {
        val server = OhttpRoutingPolicy.normalizeOrigin(url)
        if (!inAnyCase) requireNoOutage(server)
        // Sending something large says little about whether the server is up, and neither does an answer that may take long.
        val quick = held == null && !isFile && (body?.size ?: 0) < 64 * 1024
        val request = openDirectConnection(url, way)
        val conn = request.connection.apply {
            requestMethod = method
            connectTimeout = if (inAnyCase) connectTimeoutFor(url) else outages.timeoutMs(server, connectTimeoutFor(url))
            readTimeout = if (quick && !inAnyCase) outages.timeoutMs(server, readTimeoutMs) else readTimeoutMs
            useCaches = false
            instanceFollowRedirects = false
            if (contentType != null) setRequestProperty("Content-Type", contentType)
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                setFixedLengthStreamingMode(body.size)
            }
        }
        val sentAtMs = System.currentTimeMillis()
        val turn = givesWay?.takeIf { held == null && !isFile }?.let { Turn(conn, it) }
        val deadline = Deadline(conn, longest + (held?.readTimeoutMs ?: 0))
        return try {
            held?.started(conn)
            if (body != null) {
                conn.outputStream.use { it.write(body) }
            }
            held?.sent()
            val code = conn.responseCode
            PhoneClock.heard(server, conn.date, sentAtMs)
            conn.getHeaderField("X-Haydn-Backup-Revision")?.trim()?.toLongOrNull()?.let(onBackupRevision)
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.use { readBounded(it, maxResp, deadline) } ?: ByteArray(0)
            // Not before, or a server that stops in the middle each time would always count as working.
            outages.answered(server, System.currentTimeMillis())
            held?.answered()
            code to resp
        } catch (t: Throwable) {
            PhoneClock.failed(server, t)
            runCatching { conn.disconnect() }
            if (request.isOld) throw OldWayException()
            if (turn?.wasCutOff == true) throw GaveWayException()
            if (held?.arrived == true && t is SocketTimeoutException) throw NoAnswerException()
            if (t is IOException && (quick || held?.arrived == false)) outages.failed(server, sentAtMs, System.currentTimeMillis())
            throw t
        } finally {
            turn?.end()
            deadline.end()
            request.over()
        }
    }

    private fun sendSealed(
        way: Way,
        forwarders: List<String>,
        method: String,
        targetUrl: String,
        body: ByteArray?,
        contentType: String?,
        readTimeoutMs: Int,
        maxResp: Int,
        extraHeaders: Map<String, String>,
        onBackupRevision: (Long) -> Unit = {},
        held: HeldQuestion? = null,
    ): Pair<Int, ByteArray> {
        val target = OhttpRoutingPolicy.normalizeOrigin(targetUrl)
        requireNoOutage(target)
        val path = URL(targetUrl).file.ifEmpty { "/" }
        val headers = extraHeaders + listOfNotNull(contentType?.let { "content-type" to it })
        var error: IOException? = null
        var answered = false
        var refusedBy: String? = null
        for (forwarder in inOrder(target, forwarders, way, { error !is ServerKeyChangedException && oursHaveTo(target, way, refusedBy) }) { !answered && error !is ServerKeyChangedException }) {
            try {
                // The second time with new keys, if the server has replaced its own.
                repeat(2) {
                    val request = SealedRequest(keysOf(target, forwarder, forwarders, way), method, path, headers, body ?: ByteArray(0))
                    val sentAtMs = System.currentTimeMillis()
                    val (code, reply) = sendRawDirect(
                        way,
                        method = "POST",
                        url = "$forwarder/v1/forward",
                        body = request.bytes,
                        contentType = SEALED_TYPE,
                        readTimeoutMs = readTimeoutMs + 5_000,
                        maxResp = maxResp + SealedRequest.OVERHEAD_BYTES,
                        extraHeaders = mapOf(FORWARD_TO to target) + listOfNotNull(held?.let { WAIT_HEADER to "${HoldTimes.MOST_SECONDS}" }),
                        held = held,
                        isFile = isFile(targetUrl),
                        longest = longestFor(targetUrl),
                    )
                    answered = true
                    refusedBy = forwarder
                    if (code == 200) {
                        if (held == null && way.proxy.isBlank() && request.bytes.size <= SMALL_BYTES && reply.size <= SMALL_BYTES) {
                            val now = System.currentTimeMillis()
                            delays?.took(forwarder, target, now - sentAtMs, now / DAY_MS)
                        }
                        val opened = request.open(reply)
                        passing.worked(forwarder)
                        if (opened.body.size > maxResp) throw IOException("The reply is too large.")
                        outages.answered(target, System.currentTimeMillis())
                        outages.passedOn(target)
                        opened.backupRevision.takeIf { it > 0L }?.let(onBackupRevision)
                        return opened.status to opened.body
                    }
                    if (held == null && (code == 502 || code == 504)) outages.failed(target, sentAtMs, System.currentTimeMillis())
                    if (code != 421) throw NotPassedOnException(code)
                    keyring.forgetCurrent(target)
                }
                throw IOException("The server's keys keep changing.")
            } catch (e: GaveWayException) {
                throw e
            } catch (e: OldWayException) {
                throw e
            } catch (e: IOException) {
                // Through another server it could take as long again.
                if (e is NoAnswerException) throw e
                if (error !is ServerKeyChangedException) error = e
            }
        }
        // Never directly: the user asked for the IP address to stay hidden. A proxy hides it from the server itself.
        if (!answered && error !is ServerKeyChangedException && way.gateway.isBlank() && onlyOneCouldDoIt(target)) {
            if (way.proxy.isBlank()) throw noPair(target, error)
            return sendRawDirect(way, method, targetUrl, body, contentType, readTimeoutMs, maxResp, extraHeaders, held, onBackupRevision)
        }
        throw error ?: if (way.gateway.isBlank()) noPair(target) else IOException("No server can pass the request on.")
    }

    private fun noPair(target: String, cause: Throwable? = null): NoPairException {
        outages.hasNobodyToPassOn(target, System.currentTimeMillis())
        return NoPairException(target, cause)
    }

    /** Whoever passes a request on sees the IP address, so [ServerChoice] decides. A gateway named for this client comes first. */
    private fun inOrder(target: String, forwarders: List<String>, way: Way, mayAskOurs: () -> Boolean, mayAskOthers: () -> Boolean): Sequence<String> =
        if (way.gateway.isNotBlank()) forwarders.asSequence()
        else keyring.choice.forwarders(target, routingUrls, mayAskOthers, mayAskOurs, { outages.isSilentNow(it, System.currentTimeMillis()) || !passing.isFit(it) }) { outages.isSilent(it) }

    /**
     * Threads of their own for questions that a request waits for. Requests already wait on the shared ones, and if many do at
     * once, none would be left for the answers, and all of them would wait forever.
     */
    private fun roomFor(questions: Int) = Dispatchers.IO.limitedParallelism(questions.coerceAtLeast(1))

    /**
     * Whether one of our servers has to pass a request on to [target], although the same people then see both the IP address and
     * the chat. Only if those who should do it can't. A phone that had no connection for a moment looks the same, and so does a
     * server that says that [target] is down. So both are asked for its key, which says nothing about an account. One that only
     * answers that, but was [refusedBy] and passes no real requests on, is left alone after some times.
     */
    private fun oursHaveTo(target: String, way: Way, refusedBy: String? = null): Boolean {
        val choice = keyring.choice
        val others = (choice.passers + routingUrls.map(OhttpRoutingPolicy::normalizeOrigin)).distinct().filter { choice.passing(it, target) == Pairing.BEST }
        val ours = routingUrls.map(OhttpRoutingPolicy::normalizeOrigin).filter { choice.passing(it, target) == Pairing.ONLY_OURS }
        if (others.isEmpty() || ours.isEmpty() || others.none(passing::isFit)) return true
        return passing.haveTo(target) {
            // Really asked, whatever is known about it: one lost request, or another server that couldn't reach it, says too little.
            fun canPassOn(server: String) = runCatching { askForKeys(server, target, way, inAnyCase = true) }.isSuccess
            runBlocking {
                val room = roomFor(others.size + ours.size)
                val (theirs, own) = listOf(others.filter(passing::isFit), ours).map { some -> some.map { async(room) { canPassOn(it) } } }
                when {
                    own.awaitAll().none { it } -> false
                    theirs.awaitAll().none { it } -> true
                    else -> false.also { if (refusedBy != null && refusedBy in others) passing.refused(refusedBy) }
                }
            }
        }
    }

    /** [target] is a server that we don't know, and none that we know answers. */
    private fun onlyOneCouldDoIt(target: String): Boolean = keyring.choice.run {
        isListed(target) && !isKnown(target) && routingUrls.filter(::isKnown).all { outages.isSilent(OhttpRoutingPolicy.normalizeOrigin(it)) }
    }

    /** Whether everybody failed who may pass a request on to [server]. Perhaps it answers all the same, see [answers]. */
    internal fun nobodyPassesOnTo(server: String): Boolean {
        if (way().gateway.isNotBlank()) return false
        val choice = keyring.choice
        return (choice.passers + routingUrls.map(OhttpRoutingPolicy::normalizeOrigin)).distinct()
            .filter { choice.passing(it, server) !in setOf(Pairing.NEVER, Pairing.BOTH_OUTSIDE) }.all(outages::isSilent)
    }

    /** Whether [server] answers, asked as if it should pass something on: it sees the IP address, but nothing about an account. */
    internal suspend fun answers(server: String): Boolean = withContext(Dispatchers.IO) {
        try { sendRawDirect(way(), "GET", "$server/v1/sealed/key", maxResp = 8 * 1024).first == 200 } catch (_: IOException) { false }
    }

    /** The keys of [target], asked through [forwarder] if this phone already knows which identity belongs to it. */
    private fun keysOf(target: String, forwarder: String, forwarders: List<String>, way: Way): SealedServerKeys {
        keyring.get(target)?.let { return it }
        val keys = if (keyring.identityOf(target) != null) askForKeys(forwarder, target, way) else firstKeysOf(target, forwarders, way)
        keyring.remember(target, keys)
        return keys
    }

    /**
     * One forwarder alone could name its own key, and then read everything. So two have to agree, or one of the user's own
     * servers is asked itself, once. That request says nothing about the account, and TLS shows that it is that server.
     */
    private fun firstKeysOf(target: String, forwarders: List<String>, way: Way): SealedServerKeys {
        var error: IOException? = null
        fun ask(servers: List<String>): Map<String, SealedServerKeys> = runBlocking {
            val room = roomFor(servers.size)
            servers.map { async(room) { it to runCatching { askForKeys(it, target, way) } } }.awaitAll()
        }.mapNotNull { (server, result) -> result.getOrElse { error = it as? IOException ?: throw it; null }?.let { server to it } }.toMap()

        val isOwn = target in routingUrls.map(OhttpRoutingPolicy::normalizeOrigin)
        // A gateway named for this client is the only way, and nothing may go around it.
        val trustsOne = way.gateway.isNotBlank()
        val named = ask(forwarders)
        fun operators(servers: Collection<String>) = servers.distinctBy(keyring.choice::operatorOf).size
        val independent = operators(named.keys) >= minOf(2, operators(forwarders))
        return firstKeys(target, named.values.toList(), trustsOne, independent, if (isOwn && !trustsOne) ({ ask(listOf(target))[target] }) else null)
            ?: throw error ?: IOException("Too few servers could name the keys of ${safeHostLabel(target)}.")
    }

    /** [from] passes the question on, unless it is [target] itself. */
    private fun askForKeys(from: String, target: String, way: Way, inAnyCase: Boolean = false): SealedServerKeys {
        val (code, body) = if (from == target) sendRawDirect(way, "GET", "$target/v1/sealed/key", maxResp = 8 * 1024, inAnyCase = inAnyCase)
            else sendRawDirect(way, "GET", "$from/v1/forward/key", maxResp = 8 * 1024, extraHeaders = mapOf(FORWARD_TO to target), inAnyCase = inAnyCase)
        if (code != 200) throw IOException("The server's keys are not available (HTTP $code)")
        return try {
            val reply = json.readAnswer(body.decodeToString()).jsonObject
            fun key(name: String) = reply.getValue(name).jsonPrimitive.content.also { require(HEX_64.matches(it)) }.hexToBytes()
            SealedServerKeys(key("identity_hex"), key("key_hex"))
        } catch (e: Exception) {
            throw IOException("The server's keys can't be read.", e)
        }
    }

    private fun readBounded(stream: InputStream, maxBytes: Int, deadline: Deadline): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            deadline.check()
            total += n
            if (total > maxBytes) throw IOException("Relay response exceeded $maxBytes byte ceiling")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
