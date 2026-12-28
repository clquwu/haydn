package chat.haydn.shared

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** What a hub takes. The phone makes them much smaller. */
internal const val MAX_SPACE_ICON_BYTES = 64 * 1024

/**
 * Multi-hub Android HTTP client for `services/haydn-space-node` with:
 * - Post-quantum Falcon-512 `AccountStatement` + origin-bound `RequestProof` authentication (`/v1/session`)
 *   and mandatory Falcon-512 signatures on `PublicSigned` messages.
 * - Automatic failover across ordered hubs `[Big Primary, Backup 1, Backup 2]`.
 * - Shared per-hub HMAC-SHA256 session token caching (`tokensByHub`) with automatic 401 refresh.
 * - Optional fail-closed SOCKS5 proxy support.
 */
internal class SpaceHttpStatusException(
    val statusCode: Int,
    message: String,
    /** What a hub that doesn't know this account wants computed first. */
    val work: Int? = null,
) : IOException(message)

/** Made by this account, but this phone didn't hear of it. Another phone may have changed it already. */
internal fun SpaceManifestInfo.isNewSpace(me: String, name: String, known: Set<String>): Boolean =
    founderAccountHex == me && this.name == name && spaceId !in known

/** How a try to make a Space is saved. */
internal fun creationOf(name: String, hub: String): String = "$hub $name"

/**
 * A hub may have made a Space although its answer got lost. Asking another hub, or asking again, would make a second one.
 * The one it made is new in the [list]: another Space can have the same name. So what the hub had [before] an earlier try
 * is saved with [note] first, and stays until it is certain that the hub made none, or until the Space is saved here.
 */
internal suspend fun makeOnce(
    before: Set<String>?, note: suspend (Set<String>?) -> Unit,
    list: () -> List<SpaceManifestInfo>, isNew: (SpaceManifestInfo) -> Boolean, make: () -> SpaceManifestInfo,
): SpaceManifestInfo {
    fun unclear() = NotDoneException("The server didn’t say whether it made the Space. Check your connection and try again.")
    val now = try {
        list()
    } catch (e: IOException) {
        // Without an answer about the last try, another hub must not make a second one.
        if (before == null || e is SpaceHttpStatusException && e.statusCode in 400..499) throw e
        throw unclear()
    }
    val had = before ?: now.map { it.spaceId }.toSet()
    fun made(spaces: List<SpaceManifestInfo>) = spaces.firstOrNull { it.spaceId !in had && isNew(it) }
    if (before != null) made(now)?.let { return it }
    // Also when the app is closed before the answer comes.
    note(had)
    return try {
        make()
    } catch (e: Exception) {
        val refused = e is SpaceHttpStatusException && e.statusCode in 400..499
        val after = if (refused) emptyList() else try { list() } catch (_: Exception) { throw unclear() }
        made(after)?.let { return it }
        note(null)
        throw e
    }
}

/** What an answer may take. A list of several hundred Spaces fits, and what a search finds with a thousand reactions to each post. */
private const val MAX_ANSWER_BYTES = 8 * 1024 * 1024

/** A search cut short would find something else than what was asked for. */
internal fun spaceSearchTerm(query: String): String = query.trim().also {
    if (it.encodeToByteArray().size > MAX_SEARCH_BYTES) throw NotDoneException("That search is too long. Use fewer words.")
}

/** What a hub takes. */
private const val MAX_SEARCH_BYTES = 400

internal fun postRequest(body: String, clientEventId: String, replyToEventId: String?, mentions: List<SpaceMention> = emptyList(), files: List<SpacePostFile> = emptyList()): ByteArray = buildJsonObject {
    put("body", body)
    put("client_event_id", clientEventId)
    if (replyToEventId != null) put("reply_to_event_id", replyToEventId)
    if (mentions.isNotEmpty()) putJsonArray("mentions") {
        for (mention in mentions) addJsonObject {
            put("account", mention.account)
            put("name", mention.name)
        }
    }
    putFiles(files)
}.toString().toByteArray(Charsets.UTF_8)

private fun JsonObjectBuilder.putFiles(files: List<SpacePostFile>) {
    if (files.isNotEmpty()) putJsonArray("files") {
        for (file in files) addJsonObject {
            put("id", file.id)
            put("size", file.size)
            put("info", file.info)
        }
    }
}

/** A file that a post names and that a hub doesn't have. */
@Serializable
internal data class MissingFile(@SerialName("channel_id") val channelId: String, val id: String, val size: Long)

/** One part of a Space from one hub for another. What the phone doesn't look at goes on as it came. */
internal class SpaceExport(val raw: String, val head: Head) {
    @Serializable
    data class Head(
        val manifest: SpaceManifestInfo,
        @SerialName("channel_events") val messages: Map<String, JsonArray> = emptyMap(),
        /** Damaged channels, whose messages are missing here. */
        val unreadable: List<String> = emptyList(),
        @SerialName("next_page") val nextPage: String = "",
    )
}

class HttpSpaceClient(
    private val socks5ProxyAddress: String = "",
    private val statementJsonProvider: () -> String? = { null },
    private val proofSigner: (method: String, originAuthority: String, routeTarget: String, body: ByteArray) -> String = { _, _, _, _ ->
        throw IOException("Missing Falcon proof signer")
    },
    private val tokensByHub: ConcurrentHashMap<String, Pair<String, Long>> = ConcurrentHashMap(),
    private val outages: ServerOutages = ServerOutages(),
) {
    private val json = Json { ignoreUnknownKeys = true }

    internal fun requireSafeId(raw: String, label: String): String {
        val clean = raw.trim()
        require(SAFE_ID_RE.matches(clean)) { "Invalid $label" }
        return clean
    }

    internal fun requireHexAccount(raw: String, label: String): String {
        val clean = raw.trim().lowercase()
        require(HEX_ACCOUNT_RE.matches(clean)) { "Invalid $label" }
        return clean
    }

    fun evictSessionToken(hubUrl: String) {
        val hubPrefix = hubUrl.trim().trimEnd('/') + "|"
        tokensByHub.keys.removeIf { it.startsWith(hubPrefix) }
    }

    @Serializable
    private data class JoinResponseWire(
        val manifest: SpaceManifestInfo,
        val proof: SpaceMerkleProof,
    )

    @Serializable
    private data class LeftOut(@SerialName("left_out") val leftOut: Int = 0)

    private fun resolveProxy(): Proxy? {
        val trimmed = socks5ProxyAddress.trim()
        if (trimmed.isEmpty()) return null
        val (host, port) = RelayAttestationVerifier.parseSocks5Address(trimmed)
            ?: throw IOException("Invalid SOCKS5 proxy address: $trimmed")
        return Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(host, port))
    }

    internal fun originAuthority(baseUrl: String): String {
        val parsed = URL(baseUrl.trim().trimEnd('/'))
        val host = parsed.host.lowercase()
        val port = parsed.port
        val defaultPort = if (parsed.protocol.equals("https", ignoreCase = true)) 443 else 80
        return if (port > 0 && port != defaultPort) "$host:$port" else host
    }

    private fun openConn(
        url: String,
        method: String,
        token: String? = null,
        proofHeader: String? = null,
    ): HttpURLConnection {
        val proxy = resolveProxy()
        val u = URL(url)
        return NetworkWatch.watch((if (proxy != null) u.openConnection(proxy) else u.openConnection()) as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 4_000
            readTimeout = 8_000
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            if (token != null) setRequestProperty("X-Haydn-Session", token)
            if (proofHeader != null) setRequestProperty("X-Haydn-Proof", proofHeader)
        }
    }

    private fun readBounded(stream: InputStream, maxBytes: Int = MAX_ANSWER_BYTES): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) throw IOException("Space node response exceeded $maxBytes bytes")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun requestJsonBytes(
        method: String,
        url: String,
        bodyBytes: ByteArray? = null,
        token: String? = null,
        proofHeader: String? = null,
        maxBytes: Int = MAX_ANSWER_BYTES,
        held: HeldQuestion? = null,
    ): String = requestBytes(method, url, bodyBytes, token, proofHeader, maxBytes, held).toString(Charsets.UTF_8)

    private fun requestBytes(
        method: String,
        url: String,
        bodyBytes: ByteArray? = null,
        token: String? = null,
        proofHeader: String? = null,
        maxBytes: Int = MAX_ANSWER_BYTES,
        held: HeldQuestion? = null,
        isFile: Boolean = false,
    ): ByteArray {
        val conn = openConn(url, method, token, proofHeader)
        val hub = url.substringBefore("/v1/")
        val sentAtMs = System.currentTimeMillis()
        // After a failure the next question gets less time, so that the other hub gets its turn.
        val quick = method == "GET" && maxBytes <= MAX_ANSWER_BYTES && !isFile
        if (quick) conn.readTimeout = outages.timeoutMs(hub, conn.readTimeout)
        if (held != null) conn.readTimeout = held.readTimeoutMs
        // The read timeout restarts with every byte, so a hub could keep a request open for good.
        val large = maxBytes > MAX_ANSWER_BYTES || (bodyBytes?.size ?: 0) > 256 * 1024
        val tooLong = watchdog.schedule({ runCatching { conn.disconnect() } }, (if (isFile) 300L else if (large) 90L else 20L) + (held?.readTimeoutMs ?: 0) / 1000, TimeUnit.SECONDS)
        try {
            held?.started(conn)
            if (bodyBytes != null) {
                conn.setRequestProperty("Content-Type", if (isFile) "application/octet-stream" else "application/json")
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(bodyBytes.size)
                conn.outputStream.use { it.write(bodyBytes) }
            }
            held?.sent()
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.use { readBounded(it, maxBytes) } ?: ByteArray(0)
            outages.answered(hub, System.currentTimeMillis())
            held?.answered()
            if (code == 401 && token != null) {
                // Evict stale session token so the next attempt re-authenticates via Falcon-512.
                val hubPrefix = url.substringBefore("/v1/") + "|"
                tokensByHub.keys.removeIf { it.startsWith(hubPrefix) }
            }
            if (code !in 200..299) {
                if (code == 429 && manyNewAccounts(resp)) throw NotDoneException(HaydnErrorCopy.MANY_NEW_ACCOUNTS)
                val work = if (code == 428) workAsked(resp) else null
                throw SpaceHttpStatusException(code, "Space node HTTP $code", work)
            }
            return resp
        } catch (e: IOException) {
            if (held?.arrived == true && e is java.net.SocketTimeoutException) throw NoAnswerException()
            if (quick && e !is SpaceHttpStatusException) outages.failed(hub, sentAtMs, System.currentTimeMillis())
            throw e
        } finally {
            tooLong.cancel(false)
            runCatching { conn.disconnect() }
        }
    }

    private fun requestJson(
        method: String,
        url: String,
        body: String? = null,
        token: String? = null,
        proofHeader: String? = null,
        maxBytes: Int = MAX_ANSWER_BYTES,
    ): String = requestJsonBytes(
        method = method,
        url = url,
        bodyBytes = body?.toByteArray(Charsets.UTF_8),
        token = token,
        proofHeader = proofHeader,
        maxBytes = maxBytes,
    )

    private fun sessionTokenFor(hubUrl: String, accountIdHex: String): String {
        val hub = hubUrl.trim().trimEnd('/')
        val cacheKey = "$hub|$accountIdHex"
        fun cached() = tokensByHub[cacheKey]?.takeIf { System.currentTimeMillis() + 60_000L < it.second }?.first
        cached()?.let { return it }
        // Several requests start together when a Space opens. The first one signs in for all of them.
        val own = FutureTask { cached() ?: signInTo(hub, accountIdHex).also { tokensByHub[cacheKey] = it }.first }
        val first = signingIn.putIfAbsent(cacheKey, own)
        if (first == null) try { own.run() } finally { signingIn.remove(cacheKey, own) }
        return try { (first ?: own).get() } catch (e: ExecutionException) { throw e.cause ?: e }
    }

    /** Returns the token, and until when it is good. */
    private fun signInTo(hub: String, accountIdHex: String): Pair<String, Long> {
        val stmtJson = statementJsonProvider()?.takeIf { it.isNotBlank() }
            ?: throw IOException("Missing signed Falcon account statement")
        val bodyBytes = buildJsonObject { put("statement", json.parseToJsonElement(stmtJson)) }.toString().toByteArray(Charsets.UTF_8)
        fun signIn(query: String): String {
            val proof = proofSigner("POST", originAuthority(hub), "/v1/session", bodyBytes)
            return requestJsonBytes("POST", "$hub/v1/session$query", bodyBytes, token = null, proofHeader = proof)
        }
        fun signInWorking(query: String, rounds: Int): String = try {
            signIn(query)
        } catch (e: SpaceHttpStatusException) {
            // New here. It can ask again, for more, when many others came meanwhile.
            val bits = e.work?.takeIf { rounds > 0 } ?: throw e
            val work = runBlocking { AccountWork.compute(accountIdHex, bits) } ?: throw IOException("This hub asks for too much computing")
            signInWorking("?work=$work", rounds - 1)
        }
        val raw = signInWorking("", AccountWork.MOST_ROUNDS)
        val answer = json.parseToJsonElement(raw).jsonObject
        return answer.getValue("token").jsonPrimitive.content to answer.getValue("expires_at_ms").jsonPrimitive.long
    }

    suspend fun obtainSessionToken(hubUrl: String, accountIdHex: String): String =
        withContext(Dispatchers.IO) {
            sessionTokenFor(hubUrl, accountIdHex)
        }

    private suspend fun <T> withHubFailover(
        hubs: List<String>,
        block: suspend (hub: String) -> T,
    ): Pair<String, T> = withContext(Dispatchers.IO) {
        var lastErr: Throwable? = null
        for (rawHub in hubs) {
            val hub = rawHub.trim().trimEnd('/')
            if (hub.isEmpty()) continue
            // Whoever gave up doesn't want it from another hub either.
            ensureActive()
            try {
                return@withContext hub to block(hub)
            } catch (e: SpaceHttpStatusException) {
                // Audit H-10: on 401, token was evicted; retry ONCE on the same hub with a fresh Falcon session!
                if (e.statusCode == 401) {
                    ensureActive()
                    try {
                        return@withContext hub to block(hub)
                    } catch (retryErr: SpaceHttpStatusException) {
                        if (retryErr.statusCode in 400..499) throw retryErr
                        lastErr = retryErr
                        continue
                    } catch (retryErr: NotDoneException) {
                        throw retryErr
                    } catch (retryErr: Throwable) {
                        lastErr = retryErr
                        continue
                    }
                }
                // Audit H12: NEVER fail over deterministic 4xx client/permission/rate-limit errors to another hub!
                if (e.statusCode in 400..499) throw e
                lastErr = e
            } catch (e: NotDoneException) {
                throw e
            } catch (t: Throwable) {
                lastErr = t
            }
        }
        throw lastErr ?: IOException("No reachable Space hub configured")
    }

    suspend fun createSpace(
        hubs: List<String>,
        accountIdHex: String,
        name: String,
        description: String,
        founderDisplayName: String,
        /** The Spaces that are on this phone. */
        known: Set<String>,
        /** Read and save what a hub had before a try, see [makeOnce]. */
        unsure: suspend (attempt: String) -> Set<String>?,
        note: suspend (attempt: String, had: Set<String>?) -> Unit,
    ): Pair<String, SpaceManifestInfo> = withHubFailover(
        // One that may have made it in an earlier try is asked first, so that no other makes a second one.
        hubs.partition { unsure(creationOf(name, it)) != null }.let { (tried, others) -> tried + others },
    ) { hub ->
        // The one that has it comes first, because the others get their copy from there.
        val body = buildJsonObject {
            put("name", name)
            put("description", description)
            put("founder_display_name", founderDisplayName)
            putJsonArray("active_hubs") { (listOf(hub) + (hubs - hub)).forEach { add(it) } }
        }.toString()
        val attempt = creationOf(name, hub)
        makeOnce(
            unsure(attempt), note = { note(attempt, it) },
            list = { spacesOn(hub, accountIdHex) },
            isNew = { it.isNewSpace(accountIdHex, name, known) },
            make = { json.decodeFromString<SpaceManifestInfo>(requestJson("POST", "$hub/v1/spaces", body, sessionTokenFor(hub, accountIdHex))) },
        )
    }

    suspend fun joinSpace(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        inviteCode: String,
        displayName: String,
        beforeAsking: suspend (hub: String) -> Unit,
    ): Triple<String, SpaceManifestInfo, SpaceMerkleProof> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val (hub, resp) = withHubFailover(hubs) { h ->
            val tok = sessionTokenFor(h, accountIdHex)
            beforeAsking(h)
            val body = buildJsonObject {
                put("invite_code", inviteCode)
                put("display_name", displayName)
            }.toString()
            val raw = requestJson("POST", "$h/v1/spaces/$safeSpaceId/join", body, tok)
            json.decodeFromString<JoinResponseWire>(raw)
        }
        return Triple(hub, resp.manifest, resp.proof)
    }

    suspend fun rotateInviteCode(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
    ): Pair<String, SpaceManifestInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        // If the answer gets lost, a second hub must not make another code: only one of the two would stay.
        val (answering, before) = withHubFailover(hubs) { hub ->
            spacesOn(hub, accountIdHex).firstOrNull { it.spaceId == safeSpaceId } ?: throw IOException("This hub doesn't have the Space")
        }
        return try {
            withHubFailover(listOf(answering)) { hub ->
                val tok = sessionTokenFor(hub, accountIdHex)
                val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/invite/rotate", "{}", tok)
                json.decodeFromString<SpaceManifestInfo>(raw)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val now = runCatching { manifest(answering, accountIdHex, safeSpaceId) }.getOrNull()
            if (now == null || now.inviteCode.isEmpty() || now.inviteCode == before.inviteCode) throw e
            answering to now
        }
    }

    suspend fun listSpaces(
        hubs: List<String>,
        accountIdHex: String,
    ): Pair<String, List<SpaceManifestInfo>> = withHubFailover(hubs) { hub -> spacesOn(hub, accountIdHex) }

    private fun spacesOn(hub: String, accountIdHex: String): List<SpaceManifestInfo> {
        val raw = requestJson("GET", "$hub/v1/spaces", null, sessionTokenFor(hub, accountIdHex))
        // One that this app can't read must not hide the others. Nothing takes it for removed: the hub still has it.
        return json.parseToJsonElement(raw).jsonArray.mapNotNull { runCatching { json.decodeFromJsonElement<SpaceManifestInfo>(it) }.getOrNull() }
    }

    /** True only if this hub still has the Space, which anyone may ask. */
    suspend fun hasSpace(hubUrl: String, accountIdHex: String, spaceId: String): Boolean =
        manifest(hubUrl, accountIdHex, spaceId).spaceId == spaceId

    suspend fun manifest(hubUrl: String, accountIdHex: String, spaceId: String): SpaceManifestInfo = withContext(Dispatchers.IO) {
        val hub = hubUrl.trim().trimEnd('/')
        val raw = requestJson("GET", "$hub/v1/spaces/${requireSafeId(spaceId, "spaceId")}/manifest", null, sessionTokenFor(hub, accountIdHex))
        json.decodeFromString<SpaceManifestInfo>(raw)
    }

    /** Signed itself, not only sent with a session: this can't be undone. */
    suspend fun deleteSpace(hub: String, accountIdHex: String, spaceId: String) =
        signedDelete(hub, accountIdHex, "/v1/spaces/${requireSafeId(spaceId, "spaceId")}/delete")

    /** The hub answers 409 if the account owns a Space that isn't in [agreed]. Older hubs don't look at it. */
    suspend fun deleteAccount(hub: String, accountIdHex: String, agreed: Set<String>?) = signedDelete(
        hub, accountIdHex, "/v1/accounts/${requireHexAccount(accountIdHex, "accountIdHex")}/delete",
        body = if (agreed == null) ByteArray(0) else json.encodeToString(mapOf("spaces" to agreed.sorted())).encodeToByteArray(),
    )

    private suspend fun signedDelete(hub: String, accountIdHex: String, route: String, body: ByteArray = ByteArray(0)) {
        withHubFailover(listOf(hub)) { origin ->
            val token = sessionTokenFor(origin, accountIdHex)
            requestJsonBytes("POST", "$origin$route", body, token, proofSigner("POST", originAuthority(origin), route, body))
        }
    }

    /** 200 if the account is there. Asks without signing in, because that would create it. Newer hubs then say 401. */
    suspend fun accountStatus(hub: String, accountIdHex: String): Int = try {
        withHubFailover(listOf(hub)) { requestJson("GET", "$it/v1/accounts/${requireHexAccount(accountIdHex, "accountIdHex")}/statement") }
        200
    } catch (e: SpaceHttpStatusException) {
        if (e.statusCode == 401) 200 else e.statusCode
    }

    /**
     * Gives a Space on [hub] a new list of hubs. A hub that isn't in it any more is told so with [leaving], the address it
     * had. It then takes no messages, and with [erase] it deletes those it has. Signed, because that can't be undone.
     */
    suspend fun changeHubs(
        hub: String, accountIdHex: String, spaceId: String, hubs: List<String>, leaving: String? = null, erase: Boolean = false,
    ): SpaceManifestInfo = withHubFailover(listOf(hub)) { origin ->
        val body = buildJsonObject {
            putJsonArray("active_hubs") { hubs.forEach { add(it) } }
            put("erase", erase)
            if (leaving != null) put("leaving", leaving)
        }
        val route = "/v1/spaces/${requireSafeId(spaceId, "spaceId")}/hubs"
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val token = sessionTokenFor(origin, accountIdHex)
        json.decodeFromString<SpaceManifestInfo>(
            requestJsonBytes("POST", "$origin$route", bytes, token, proofSigner("POST", originAuthority(origin), route, bytes)),
        )
    }.second

    suspend fun members(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        cursor: Int,
        /** Only those with a name that starts like this. An older hub answers with the first page instead. */
        typed: String = "",
    ): Pair<String, SpaceMembersPage> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val name = if (typed.isBlank()) "" else "&name=" + java.net.URLEncoder.encode(typed.trim(), "UTF-8")
            val raw = requestJson("GET", "$hub/v1/spaces/$safeSpaceId/members?cursor=$cursor&limit=25$name", null, tok)
            json.decodeFromString<SpaceMembersPage>(raw)
        }
    }

    suspend fun fetchEvents(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
        afterSeq: Long,
        changesAfter: Long,
        sinceMutatedMs: Long,
    ): Pair<String, SpaceEventsPage> = fetchPage(
        hubs, accountIdHex, spaceId, channelId,
        // A hub from before December 2026 only knows the last part.
        "after=$afterSeq&limit=${SpaceCatchUp.PAGE}&changes_after=$changesAfter&since_mutated_ms=$sinceMutatedMs",
    )

    suspend fun fetchEventsBefore(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
        beforeSeq: Long,
        limit: Int = SpaceCatchUp.PAGE,
    ): Pair<String, SpaceEventsPage> =
        fetchPage(hubs, accountIdHex, spaceId, channelId, "before=$beforeSeq&limit=$limit&changes_after=${Long.MAX_VALUE}")

    private suspend fun fetchPage(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
        query: String,
    ): Pair<String, SpaceEventsPage> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val raw = requestJson("GET", "$hub/v1/spaces/$safeSpaceId/channels/$safeChannelId/events?$query", null, tok)
            if (raw.trimStart().startsWith("[")) SpaceEventsPage(json.decodeFromString<List<SpaceMessageInfo>>(raw))
            else json.decodeFromString<SpaceEventsPage>(raw)
        }
    }

    suspend fun postMessage(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
        clientEventId: String,
        bodyText: String,
        privacyTier: SpaceChannelPrivacyTier = SpaceChannelPrivacyTier.PUBLIC_SIGNED,
        replyToEventId: String? = null,
        mentions: List<SpaceMention> = emptyList(),
        files: List<SpacePostFile> = emptyList(),
        /** What the hub gets of a file. Null if this phone doesn't have it any more. */
        contentOf: suspend (SpacePostFile) -> ByteArray? = { null },
    ): Pair<String, SpaceMessageInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val routeTarget = "/v1/spaces/$safeSpaceId/channels/$safeChannelId/events"
            val bodyBytes = postRequest(bodyText, clientEventId, replyToEventId?.ifBlank { null }?.let { requireSafeId(it, "replyToEventId") }, mentions, files)
            fun send(): String {
                val proof = if (privacyTier == SpaceChannelPrivacyTier.PUBLIC_SIGNED) proofSigner("POST", originAuthority(hub), routeTarget, bodyBytes) else null
                return requestJsonBytes("POST", "$hub$routeTarget", bodyBytes, tok, proof)
            }
            val raw = try {
                send()
            } catch (e: SpaceHttpStatusException) {
                // It doesn't have the files yet. After a lost answer it does, and then nothing is sent twice.
                if (e.statusCode != 424 || files.isEmpty()) throw e
                for (file in files) {
                    val content = contentOf(file) ?: throw NotDoneException(HaydnErrorCopy.FILE_LOST)
                    try {
                        putFile(hub, accountIdHex, safeSpaceId, safeChannelId, file.id, content)
                    } catch (full: SpaceHttpStatusException) {
                        throw if (full.statusCode == 507) NotDoneException(HaydnErrorCopy.NO_ROOM) else full
                    }
                }
                send()
            }
            // Anything else says nothing about this post, which goes on waiting.
            json.decodeFromString<SpaceMessageInfo>(raw).also {
                if (it.eventId != clientEventId || it.spaceId != safeSpaceId || it.channelId != safeChannelId) throw IOException("The hub answered with another post")
            }
        }
    }

    /** For a hub that has it already, nothing is sent. */
    internal fun putFile(hub: String, accountIdHex: String, spaceId: String, channelId: String, id: String, content: ByteArray) {
        val route = "$hub/v1/spaces/${requireSafeId(spaceId, "spaceId")}/channels/${requireSafeId(channelId, "channelId")}/files/${requireSafeId(id, "file")}"
        requestBytes("PUT", route, content, sessionTokenFor(hub, accountIdHex), isFile = true)
    }

    /** From the first of the [hubs] that has it. Null if they all answered and none does. */
    internal suspend fun file(hubs: List<String>, accountIdHex: String, spaceId: String, channelId: String, id: String): ByteArray? = withContext(Dispatchers.IO) {
        val route = "/v1/spaces/${requireSafeId(spaceId, "spaceId")}/channels/${requireSafeId(channelId, "channelId")}/files/${requireSafeId(id, "file")}"
        var failure: Exception? = null
        for (hub in hubs) {
            try {
                val content = withHubFailover(listOf(hub)) { requestBytes("GET", "$it$route", null, sessionTokenFor(it, accountIdHex), isFile = true) }.second
                if (PlatformCrypto.sha256(content).toHexLower() == id) return@withContext content
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if ((e as? SpaceHttpStatusException)?.statusCode != 404) failure = failure ?: e
            }
        }
        failure?.let { throw it }
        null
    }

    /** By hub, icons that are there. Asked once, because copies are made often. */
    internal val iconsThere: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    internal suspend fun putPicture(hub: String, accountIdHex: String, spaceId: String, content: ByteArray): String = withContext(Dispatchers.IO) {
        val id = PlatformCrypto.sha256(content).toHexLower()
        requestBytes("PUT", "$hub/v1/spaces/${requireSafeId(spaceId, "spaceId")}/pictures/$id", content, sessionTokenFor(hub, accountIdHex))
        id
    }

    /** From the first of the [hubs] that has it. Null if none does. */
    internal suspend fun picture(hubs: List<String>, accountIdHex: String, spaceId: String, id: String): ByteArray? = withContext(Dispatchers.IO) {
        val route = "/v1/spaces/${requireSafeId(spaceId, "spaceId")}/pictures/${requireSafeId(id, "picture")}"
        hubs.firstNotNullOfOrNull { hub ->
            try {
                withHubFailover(listOf(hub)) { requestBytes("GET", "$it$route", null, sessionTokenFor(it, accountIdHex), maxBytes = MAX_SPACE_ICON_BYTES) }.second
                    .takeIf { PlatformCrypto.sha256(it).toHexLower() == id }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    /** The picture of this account in a Space. An empty one takes it away. */
    internal suspend fun putFace(hub: String, accountIdHex: String, spaceId: String, picture: ByteArray) = withContext(Dispatchers.IO) {
        requestBytes("PUT", "$hub/v1/spaces/${requireSafeId(spaceId, "spaceId")}/faces", picture, sessionTokenFor(hub, accountIdHex))
    }

    /** By account, the pictures that differ from the [known] hashes, in base64. Empty for none any more. */
    internal suspend fun changedFaces(hubs: List<String>, accountIdHex: String, spaceId: String, known: Map<String, String>): Pair<String, Map<String, String>> =
        withHubFailover(hubs) { hub ->
            val raw = requestJson("POST", "$hub/v1/spaces/${requireSafeId(spaceId, "spaceId")}/faces", "{\"known\":${json.encodeToString(known)}}", sessionTokenFor(hub, accountIdHex))
            json.decodeFromString<Map<String, Map<String, String>>>(raw)["pictures"].orEmpty()
        }

    internal suspend fun updateSpace(
        hubs: List<String>, accountIdHex: String, spaceId: String, name: String?, description: String?, icon: ByteArray?,
    ): Pair<String, SpaceManifestInfo> = withHubFailover(hubs) { hub ->
        val req = JSONObject()
        if (name != null) req.put("name", name)
        if (description != null) req.put("description", description)
        if (icon != null) req.put("icon", if (icon.isEmpty()) "" else putPicture(hub, accountIdHex, spaceId, icon))
        val raw = requestJson("POST", "$hub/v1/spaces/${requireSafeId(spaceId, "spaceId")}/update", req.toString(), sessionTokenFor(hub, accountIdHex))
        json.decodeFromString<SpaceManifestInfo>(raw)
    }

    internal suspend fun sortChannels(
        hubs: List<String>, accountIdHex: String, spaceId: String, channels: List<PlacedChannel>,
    ): Pair<String, SpaceManifestInfo> = withHubFailover(hubs) { hub ->
        val req = "{\"channels\":${json.encodeToString(channels)}}"
        val raw = requestJson("POST", "$hub/v1/spaces/${requireSafeId(spaceId, "spaceId")}/channels/sort", req, sessionTokenFor(hub, accountIdHex))
        json.decodeFromString<SpaceManifestInfo>(raw)
    }

    internal suspend fun missingFiles(hub: String, accountIdHex: String, spaceId: String): List<MissingFile> =
        withHubFailover(listOf(hub)) {
            json.decodeFromString<List<MissingFile>>(requestJson("GET", "$it/v1/spaces/${requireSafeId(spaceId, "spaceId")}/files/missing", null, sessionTokenFor(it, accountIdHex)))
        }.second

    suspend fun editMessage(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
        eventId: String,
        newBody: String,
        privacyTier: SpaceChannelPrivacyTier,
        shown: SpaceMessageInfo?,
    ): Pair<String, SpaceMessageInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        val safeEventId = requireSafeId(eventId, "eventId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val req = buildJsonObject {
                put("body", newBody)
                // The first text goes, and its signature with it. So this one has to cover these too.
                if (shown != null) {
                    put("created_at_ms", shown.createdAtMs)
                    shown.replyToEventId?.let { put("reply_to_event_id", it) }
                    putFiles(shown.files)
                }
            }.toString().toByteArray(Charsets.UTF_8)
            val routeTarget = "/v1/spaces/$safeSpaceId/channels/$safeChannelId/events/$safeEventId/edit"
            val proof = if (privacyTier == SpaceChannelPrivacyTier.PUBLIC_SIGNED) proofSigner("POST", originAuthority(hub), routeTarget, req) else null
            val raw = requestJsonBytes("POST", "$hub$routeTarget", req, tok, proof)
            json.decodeFromString<SpaceMessageInfo>(raw)
        }
    }

    suspend fun deleteMessage(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
        eventId: String,
    ): Pair<String, SpaceMessageInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        val safeEventId = requireSafeId(eventId, "eventId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/channels/$safeChannelId/events/$safeEventId/delete", "{}", tok)
            json.decodeFromString<SpaceMessageInfo>(raw)
        }
    }

    suspend fun pinMessage(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
        eventId: String,
        pinned: Boolean,
    ): Pair<String, SpaceMessageInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        val safeEventId = requireSafeId(eventId, "eventId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val req = JSONObject().put("pinned", pinned).toString()
            val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/channels/$safeChannelId/events/$safeEventId/pin", req, tok)
            json.decodeFromString<SpaceMessageInfo>(raw)
        }
    }

    suspend fun fetchPinnedMessages(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
    ): Pair<String, List<SpaceMessageInfo>> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val raw = requestJson("GET", "$hub/v1/spaces/$safeSpaceId/channels/$safeChannelId/pins", null, tok)
            json.decodeFromString<List<SpaceMessageInfo>>(raw)
        }
    }

    suspend fun reactMessage(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
        eventId: String,
        emoji: String,
        /** Whether it should be there afterwards. Null, or a hub from before December 2026: the opposite of now. */
        on: Boolean?,
    ): Pair<String, SpaceMessageInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        val safeEventId = requireSafeId(eventId, "eventId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val req = JSONObject().put("emoji", emoji).apply { if (on != null) put("on", on) }.toString()
            val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/channels/$safeChannelId/events/$safeEventId/react", req, tok)
            json.decodeFromString<SpaceMessageInfo>(raw)
        }
    }

    suspend fun fetchVoiceSnapshot(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
    ): Pair<String, SpaceVoiceSnapshot> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val raw = requestJson("GET", "$hub/v1/spaces/$safeSpaceId/voice", null, tok)
            json.decodeFromString<SpaceVoiceSnapshot>(raw)
        }
    }

    suspend fun createChannel(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
        name: String,
        topic: String,
        kind: SpaceChannelKind,
        privacyTier: SpaceChannelPrivacyTier,
        onlyRoles: List<String>,
    ): Pair<String, SpaceManifestInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val kindStr = if (kind == SpaceChannelKind.AUDIO_STAGE) "audio_stage" else "text"
            val tierStr = when (privacyTier) {
                SpaceChannelPrivacyTier.PUBLIC_SIGNED -> "public_signed"
                SpaceChannelPrivacyTier.MEMBERS_ONLY -> "members_only"
                SpaceChannelPrivacyTier.PRIVATE_VAULT -> "private_vault"
                SpaceChannelPrivacyTier.UNKNOWN -> error("not a kind that people can choose")
            }
            val req = JSONObject()
                .put("channel_id", safeChannelId)
                .put("name", name)
                .put("topic", topic)
                .put("kind", kindStr)
                .put("privacy_tier", tierStr)
                .apply { if (onlyRoles.isNotEmpty()) put("only_roles", JSONArray(onlyRoles)) }
                .toString()
            val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/channels", req, tok)
            json.decodeFromString<SpaceManifestInfo>(raw)
        }
    }

    suspend fun search(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String?,
        query: String,
    ): Pair<String, SpaceSearchPage> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val inChannel = channelId?.let { "&channel_id=${requireSafeId(it, "channelId")}" }.orEmpty()
        val encoded = java.net.URLEncoder.encode(spaceSearchTerm(query), "UTF-8")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val raw = requestJson("GET", "$hub/v1/spaces/$safeSpaceId/search?q=$encoded&limit=50$inChannel", null, tok)
            json.decodeFromString<SpaceSearchPage>(raw)
        }
    }

    /** What to ask for news with. Null from a hub that is too old to know. */
    suspend fun newsName(hubUrl: String, accountIdHex: String): String? = withContext(Dispatchers.IO) {
        val hub = hubUrl.trim().trimEnd('/')
        try {
            json.parseToJsonElement(requestJson("GET", "$hub/v1/news/name", null, sessionTokenFor(hub, accountIdHex))).jsonObject.getValue("name").jsonPrimitive.content
        } catch (e: SpaceHttpStatusException) {
            if (e.statusCode == 404) null else throw e
        }
    }

    /** What is new in some Spaces, once there is something, or after [seconds]. */
    internal suspend fun awaitNews(hubUrl: String, question: SpaceNewsQuestion, seconds: Int): SpaceNewsAnswer = hold(seconds) { held ->
        val raw = requestJsonBytes("POST", hubUrl.trim().trimEnd('/') + "/v1/news", json.encodeToString(question).toByteArray(), held = held)
        json.decodeFromString<SpaceNewsAnswer>(raw)
    }

    suspend fun fetchDigests(
        hubUrl: String,
        accountIdHex: String,
        cursors: List<Triple<String, String, Long>>,
    ): List<SpaceDigestInfo> = withContext(Dispatchers.IO) {
        val hub = hubUrl.trim().trimEnd('/')
        val tok = sessionTokenFor(hub, accountIdHex)
        val asked = buildJsonObject {
            putJsonArray("cursors") {
                for ((sid, cid, seen) in cursors) addJsonObject {
                    put("space_id", sid)
                    put("channel_id", cid)
                    put("seen_seq", seen)
                }
            }
        }
        val raw = requestJson("POST", "$hub/v1/digests", asked.toString(), tok)
        json.decodeFromString<List<SpaceDigestInfo>>(raw)
    }

    suspend fun banMember(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        targetAccountIdHex: String,
    ): Pair<String, SpaceManifestInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeTarget = requireHexAccount(targetAccountIdHex, "targetAccountIdHex")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val req = JSONObject().put("account_id_hex", safeTarget).toString()
            val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/bans", req, tok)
            json.decodeFromString<SpaceManifestInfo>(raw)
        }
    }

    suspend fun unbanMember(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        targetAccountIdHex: String,
    ): Pair<String, SpaceManifestInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeTarget = requireHexAccount(targetAccountIdHex, "targetAccountIdHex")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val req = JSONObject().put("account_id_hex", safeTarget).toString()
            val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/unban", req, tok)
            json.decodeFromString<SpaceManifestInfo>(raw)
        }
    }

    suspend fun desk(hubs: List<String>, accountIdHex: String, spaceId: String): Pair<String, SpaceDesk> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        return withHubFailover(hubs) { hub ->
            json.decodeFromString<SpaceDesk>(requestJson("GET", "$hub/v1/spaces/$safeSpaceId/desk", null, sessionTokenFor(hub, accountIdHex)))
        }
    }

    /** Asks for a change whose answer nobody needs. The caller checks what is in [path]. */
    suspend fun postAt(hubs: List<String>, accountIdHex: String, spaceId: String, path: String, body: JSONObject) {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        withHubFailover(hubs) { hub ->
            requestJson("POST", "$hub/v1/spaces/$safeSpaceId/$path", body.toString(), sessionTokenFor(hub, accountIdHex))
        }
    }

    suspend fun kickMember(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        targetAccountIdHex: String,
    ): Pair<String, SpaceManifestInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeTarget = requireHexAccount(targetAccountIdHex, "targetAccountIdHex")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val req = JSONObject().put("account_id_hex", safeTarget).toString()
            val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/kick", req, tok)
            json.decodeFromString<SpaceManifestInfo>(raw)
        }
    }

    suspend fun leaveSpace(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
    ): Pair<String, Unit> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            requestJson("POST", "$hub/v1/spaces/$safeSpaceId/leave", "{}", tok)
            Unit
        }
    }

    suspend fun transferOwner(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        newOwnerAccountHex: String,
    ): Pair<String, SpaceManifestInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeOwner = requireHexAccount(newOwnerAccountHex, "newOwnerAccountHex")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val req = buildJsonObject { put("new_owner_account_hex", safeOwner) }.toString().toByteArray(Charsets.UTF_8)
            // Signed, so the Space's other hubs can check who the new owner is.
            val route = "/v1/spaces/$safeSpaceId/transfer-owner"
            try {
                val raw = requestJsonBytes("POST", "$hub$route", req, tok, proofSigner("POST", originAuthority(hub), route, req))
                json.decodeFromString<SpaceManifestInfo>(raw)
            } catch (e: SpaceHttpStatusException) {
                // An earlier try may have worked although its answer got lost. Then only the new owner could do it again.
                if (e.statusCode != 403) throw e
                val now = try { manifest(hub, accountIdHex, safeSpaceId) } catch (_: IOException) { throw e }
                now.takeIf { it.founderAccountHex == safeOwner } ?: throw e
            }
        }
    }

    suspend fun updateChannel(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
        name: String? = null,
        topic: String? = null,
        slowModeSecs: Int? = null,
        minSendPerm: Long? = null,
        onlyRoles: List<String>? = null,
    ): Pair<String, SpaceManifestInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val req = JSONObject().apply {
                if (name != null) put("name", name)
                if (topic != null) put("topic", topic)
                if (slowModeSecs != null) put("slow_mode_secs", slowModeSecs)
                if (minSendPerm != null) put("min_send_perm", minSendPerm)
                if (onlyRoles != null) put("only_roles", JSONArray(onlyRoles))
            }.toString()
            val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/channels/$safeChannelId/update", req, tok)
            json.decodeFromString<SpaceManifestInfo>(raw)
        }
    }

    suspend fun deleteChannel(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
    ): Pair<String, SpaceManifestInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/channels/$safeChannelId/delete", "{}", tok)
            json.decodeFromString<SpaceManifestInfo>(raw)
        }
    }

    suspend fun upsertRole(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        role: SpaceRoleInfo,
    ): Pair<String, SpaceManifestInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val req = JSONObject()
                .put("role_id", role.roleId)
                .put("name", role.name)
                .put("permissions", role.permissions)
                .put("position", role.position)
                .toString()
            val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/roles", req, tok)
            json.decodeFromString<SpaceManifestInfo>(raw)
        }
    }

    suspend fun deleteRole(hubs: List<String>, accountIdHex: String, spaceId: String, roleId: String): Pair<String, SpaceManifestInfo> {
        val path = "/v1/spaces/${requireSafeId(spaceId, "spaceId")}/roles/${requireSafeId(roleId, "roleId")}/delete"
        return withHubFailover(hubs) { hub ->
            json.decodeFromString<SpaceManifestInfo>(requestJson("POST", "$hub$path", "{}", sessionTokenFor(hub, accountIdHex)))
        }
    }

    suspend fun assignMemberRoles(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        targetAccountIdHex: String,
        roleIds: List<String>,
    ): Pair<String, SpaceManifestInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeTarget = requireHexAccount(targetAccountIdHex, "targetAccountIdHex")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val req = JSONObject().put("role_ids", JSONArray(roleIds)).toString()
            val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/members/$safeTarget/roles", req, tok)
            json.decodeFromString<SpaceManifestInfo>(raw)
        }
    }

    internal suspend fun exportReplicationSnapshot(
        hubUrl: String,
        accountIdHex: String,
        spaceId: String,
        sinceMs: Long,
        page: String,
    ): SpaceExport = withContext(Dispatchers.IO) {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val hub = hubUrl.trim().trimEnd('/')
        val tok = sessionTokenFor(hub, accountIdHex)
        val raw = requestJson("GET", "$hub/v1/spaces/$safeSpaceId/replicate?since_ms=$sinceMs&page=${URLEncoder.encode(page, "UTF-8")}", null, tok, maxBytes = 32 * 1024 * 1024)
        SpaceExport(raw, json.decodeFromString<SpaceExport.Head>(raw))
    }

    /** Returns the settings that the hub has afterwards, and how much of the copy it didn't take. */
    internal suspend fun applyReplicationSnapshot(
        hubUrl: String,
        accountIdHex: String,
        spaceId: String,
        snapshotJson: String,
        messagesOnly: Boolean = false,
    ): Pair<SpaceManifestInfo, Int> = withContext(Dispatchers.IO) {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val hub = hubUrl.trim().trimEnd('/')
        val tok = sessionTokenFor(hub, accountIdHex)
        val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/replicate?messages_only=$messagesOnly", snapshotJson, tok)
        json.decodeFromString<SpaceManifestInfo>(raw) to json.decodeFromString<LeftOut>(raw).leftOut
    }

    suspend fun fetchStageSfuGrant(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
    ): Pair<String, SpaceSfuGrantInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/voice/$safeChannelId/sfu-token", "{}", tok)
            json.decodeFromString<SpaceSfuGrantInfo>(raw)
        }
    }

    suspend fun setStageRole(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
        targetAccountIdHex: String,
        role: VoiceStageRole,
    ): Pair<String, SpaceVoiceSnapshot> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        val safeTarget = requireHexAccount(targetAccountIdHex, "targetAccountIdHex")
        val roleWire = if (role == VoiceStageRole.SPEAKER) "speaker" else "listener"
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val req = JSONObject()
                .put("target_account", safeTarget)
                .put("role", roleWire)
                .toString()
            val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/voice/$safeChannelId/role", req, tok)
            json.decodeFromString<SpaceVoiceSnapshot>(raw)
        }
    }

    suspend fun modMuteStage(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
        channelId: String,
        targetAccountIdHex: String,
        muted: Boolean,
    ): Pair<String, SpaceVoiceSnapshot> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        val safeTarget = requireHexAccount(targetAccountIdHex, "targetAccountIdHex")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val req = JSONObject()
                .put("target_account", safeTarget)
                .put("muted", muted)
                .toString()
            val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/voice/$safeChannelId/mod-mute", req, tok)
            json.decodeFromString<SpaceVoiceSnapshot>(raw)
        }
    }

    suspend fun fetchSpaceAnchor(
        hubs: List<String>,
        accountIdHex: String,
        spaceId: String,
    ): Pair<String, SpaceAnchorStatusInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val raw = requestJson("GET", "$hub/v1/spaces/$safeSpaceId/anchor", null, tok)
            json.decodeFromString<SpaceAnchorStatusInfo>(raw)
        }
    }

    suspend fun publishSpaceAnchor(
        hubs: List<String>,
        accountIdHex: String,
        manifest: SpaceManifestInfo,
    ): Pair<String, SpaceManifestAnchorInfo> {
        val safeSpaceId = requireSafeId(manifest.spaceId, "spaceId")
        val digest = SpaceManifestVerifier.anchorDigestHex(manifest)
        val routeTarget = "/v1/spaces/$safeSpaceId/anchor"
        val bodyBytes = JSONObject()
            .put("space_id", safeSpaceId)
            .put("manifest_revision", manifest.manifestRevision)
            .put("anchor_digest_hex", digest)
            .toString()
            .toByteArray(Charsets.UTF_8)
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub, accountIdHex)
            val proof = proofSigner("POST", originAuthority(hub), routeTarget, bodyBytes)
            val raw = requestJsonBytes("POST", "$hub$routeTarget", bodyBytes, tok, proof)
            json.decodeFromString<SpaceManifestAnchorInfo>(raw)
        }
    }

    companion object {
        /** By hub and account. Each call has a client of its own. */
        private val signingIn = ConcurrentHashMap<String, FutureTask<String>>()
        private val SAFE_ID_RE = Regex("^[a-zA-Z0-9_-]{1,64}$")
        private val watchdog = ScheduledThreadPoolExecutor(1) { Thread(it, "space-timeout").apply { isDaemon = true } }
            .apply { removeOnCancelPolicy = true }
        private val HEX_ACCOUNT_RE = Regex("^[0-9a-f]{16,128}$")
    }
}
