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
    /** The devices of this account that a hub knows, if it didn't let this phone in because of them. */
    val deviceList: String? = null,
    /** If it takes a new Space only with a code. */
    val spaceCode: SpaceCode? = null,
) : IOException(message)

/**
 * Has a hub make a Space that it may already have made, although its answer got lost. Asking another hub, or asking again,
 * would make a second one. The account is only for this Space, so what the hub has of it is that one. [unsure]: whether an
 * earlier try got no answer. [note] saves that before the hub is asked, and takes it back once it is certain that the hub
 * made none.
 */
internal suspend fun makeOnce(
    unsure: Boolean, note: suspend (unsure: Boolean) -> Unit, made: () -> SpaceManifestInfo?, make: () -> SpaceManifestInfo,
): SpaceManifestInfo {
    fun unclear() = NotDoneException("The server didn’t say whether it made the Space. Check your connection and try again.")
    try {
        made()?.let { return it }
    } catch (e: IOException) {
        // Without an answer about the last try, another hub must not make a second one.
        if (!unsure || e is SpaceHttpStatusException && e.statusCode in 400..499) throw e
        throw unclear()
    }
    // Also when the app is closed before the answer comes.
    note(true)
    return try {
        make()
    } catch (e: Exception) {
        val refused = e is SpaceHttpStatusException && e.statusCode in 400..499
        if (!refused) try { made() } catch (_: Exception) { throw unclear() }?.let { return it }
        note(false)
        throw e
    }
}

/** What a server says about the code for new Spaces, if that is why it refused. */
internal fun spaceCodeIn(answer: ByteArray): SpaceCode? {
    val said = runCatching { Json.readAnswer(answer.decodeToString()).jsonObject["space_code"]?.jsonPrimitive?.content }.getOrNull() ?: return null
    return SpaceCode.entries.firstOrNull { it.name.equals(said, ignoreCase = true) } ?: SpaceCode.NEEDED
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

/** [noRoom]: how many more are missing that the hub wouldn't take. */
@Serializable
internal data class MissingFiles(val files: List<MissingFile>, @SerialName("no_room") val noRoom: Int)

/** What a hub still needs of a file. */
@Serializable
private data class PartsLeft(val missing: List<Int>)

/** Open HTTP calls of one background job. [cut] ends them all at once, and refuses any new one after that. */
internal class RunningCalls {
    private val open = mutableSetOf<java.net.HttpURLConnection>()
    private var cut = false

    val isCut: Boolean get() = synchronized(this) { cut }

    fun add(conn: java.net.HttpURLConnection): Boolean = synchronized(this) {
        if (cut) false else { open += conn; true }
    }

    fun remove(conn: java.net.HttpURLConnection) {
        synchronized(this) { open -= conn }
    }

    fun cut() {
        val toClose = synchronized(this) { cut = true; open.toList().also { open.clear() } }
        toClose.forEach { runCatching { it.disconnect() } }
    }
}

/** One part of a Space from one hub for another. What the phone doesn't look at goes on as it came. */
internal class SpaceExport(val raw: String, val head: Head) {
    @Serializable
    data class Origin(val changes: JsonArray = JsonArray(emptyList()))

    @Serializable
    data class Head(
        val manifest: SpaceManifestInfo,
        @SerialName("channel_events") val messages: Map<String, JsonArray> = emptyMap(),
        /** Damaged channels, whose messages are missing here. */
        val unreadable: List<String> = emptyList(),
        @SerialName("next_page") val nextPage: String = "",
        val origin: Origin? = null,
    )
}

class HttpSpaceClient internal constructor(
    /** Who signs in: the user's account in one Space. For another Space there is another client, so that two never mix. */
    internal val me: String,
    /** As it is now. Each request looks again, because clients are kept for long tasks. */
    private val proxy: () -> String = { "" },
    private val statementJsonProvider: () -> String? = { null },
    private val proofSigner: (method: String, originAuthority: String, routeTarget: String, body: ByteArray) -> String = { _, _, _, _ ->
        throw IOException("Missing Falcon proof signer")
    },
    private val tokensByHub: ConcurrentHashMap<String, Pair<String, Long>> = ConcurrentHashMap(),
    private val outages: ServerOutages = ServerOutages(),
    /** See [AccountWorks]. */
    private val compute: suspend (accountIdHex: String, bits: Int) -> String? = AccountWork::compute,
    /** Open calls of a background job that the user may cut off. */
    private val runningCalls: RunningCalls? = null,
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
        tokensByHub.remove("${hubUrl.trim().trimEnd('/')}|$me")
    }

    @Serializable
    private data class JoinResponseWire(val manifest: SpaceManifestInfo, val proof: Joined) {
        @Serializable
        data class Joined(val member: SpaceMemberInfo)
    }

    @Serializable
    private data class LeftOut(@SerialName("left_out") val leftOut: Int = 0)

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
        code: String = "",
    ): WayOut.Request {
        val request = WayOut.request(URL(url), proxy()) { true }
        request.connection.apply {
            requestMethod = method
            connectTimeout = 4_000
            readTimeout = 8_000
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("Accept", "application/json")
            if (token != null) setRequestProperty("X-Haydn-Session", token)
            if (proofHeader != null) setRequestProperty("X-Haydn-Proof", proofHeader)
            if (code.isNotEmpty()) setRequestProperty("X-Haydn-Space-Code", code)
        }
        return request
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
        code: String = "",
    ): String = requestBytes(method, url, bodyBytes, token, proofHeader, maxBytes, held, code = code).toString(Charsets.UTF_8)

    private fun requestBytes(
        method: String,
        url: String,
        bodyBytes: ByteArray? = null,
        token: String? = null,
        proofHeader: String? = null,
        maxBytes: Int = MAX_ANSWER_BYTES,
        held: HeldQuestion? = null,
        isFile: Boolean = false,
        code: String = "",
    ): ByteArray {
        val request = openConn(url, method, token, proofHeader, code)
        val conn = request.connection
        if (runningCalls != null && !runningCalls.add(conn)) {
            runCatching { conn.disconnect() }
            request.over()
            throw IOException("The background call was stopped")
        }
        val hub = url.substringBefore("/v1/")
        val sentAtMs = System.currentTimeMillis()
        // After a failure the next question gets less time, so that the other hub gets its turn.
        val quick = method == "GET" && maxBytes <= MAX_ANSWER_BYTES && !isFile
        if (quick) conn.readTimeout = outages.timeoutMs(hub, conn.readTimeout)
        if (held != null) conn.readTimeout = held.readTimeoutMs
        // The read timeout restarts with every byte, so a hub could keep a request open for good.
        val large = maxBytes > MAX_ANSWER_BYTES || (bodyBytes?.size ?: 0) > 256 * 1024
        val tooLong = watchdog.schedule({ runCatching { conn.disconnect() } }, (if (isFile) 900L else if (large) 90L else 20L) + (held?.readTimeoutMs ?: 0) / 1000, TimeUnit.SECONDS)
        try {
            held?.started(conn)
            if (bodyBytes != null) {
                conn.setRequestProperty("Content-Type", if (isFile) "application/octet-stream" else "application/json")
                conn.doOutput = true
                conn.setFixedLengthStreamingMode(bodyBytes.size)
                conn.outputStream.use { it.write(bodyBytes) }
            }
            held?.sent()
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.use { readBounded(it, maxBytes) } ?: ByteArray(0)
            outages.answered(hub, System.currentTimeMillis())
            held?.answered()
            if (status == 401 && token != null) {
                // Evict stale session token so the next attempt re-authenticates via Falcon-512.
                evictSessionToken(hub)
            }
            if (status !in 200..299) {
                if (status == 429 && manyNewAccounts(resp)) throw NotDoneException(HaydnErrorCopy.MANY_NEW_ACCOUNTS)
                val work = if (status == 428) workAsked(resp) else null
                val devices = if (token == null && (status == 401 || status == 409)) devicesIn(resp) else null
                throw SpaceHttpStatusException(status, "Space node HTTP $status", work, devices, if (status == 403) spaceCodeIn(resp) else null)
            }
            return resp
        } catch (e: IOException) {
            if (request.isOld) throw OldWayException()
            if (held?.arrived == true && e is java.net.SocketTimeoutException) throw NoAnswerException()
            if (quick && e !is SpaceHttpStatusException && runningCalls?.isCut != true) outages.failed(hub, sentAtMs, System.currentTimeMillis())
            throw e
        } finally {
            runningCalls?.remove(conn)
            tooLong.cancel(false)
            runCatching { conn.disconnect() }
            request.over()
        }
    }

    private fun requestJson(
        method: String,
        url: String,
        body: String? = null,
        token: String? = null,
        proofHeader: String? = null,
        maxBytes: Int = MAX_ANSWER_BYTES,
        code: String = "",
    ): String = requestJsonBytes(
        method = method,
        url = url,
        bodyBytes = body?.toByteArray(Charsets.UTF_8),
        token = token,
        proofHeader = proofHeader,
        maxBytes = maxBytes,
        code = code,
    ).also {
        try { requireShallowJson(it) } catch (e: IllegalArgumentException) { throw IOException("The answer can't be read", e) }
    }

    private fun sessionTokenFor(hubUrl: String): String {
        val hub = hubUrl.trim().trimEnd('/')
        val cacheKey = "$hub|$me"
        fun cached() = tokensByHub[cacheKey]?.takeIf { System.currentTimeMillis() + 60_000L < it.second }?.first
        cached()?.let { return it }
        // Several requests start together when a Space opens. The first one signs in for all of them.
        val own = FutureTask { cached() ?: signInTo(hub).also { tokensByHub[cacheKey] = it }.first }
        val first = signingIn.putIfAbsent(cacheKey, own)
        if (first == null) try { own.run() } finally { signingIn.remove(cacheKey, own) }
        return try { (first ?: own).get() } catch (e: ExecutionException) { throw e.cause ?: e }
    }

    /** Returns the token, and until when it is good. */
    private fun signInTo(hub: String): Pair<String, Long> {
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
            val work = runBlocking { compute(me, bits) } ?: throw IOException("This hub asks for too much computing")
            signInWorking("?work=$work", rounds - 1)
        }
        val raw = signInWorking("", AccountWork.MOST_ROUNDS)
        val answer = json.readAnswer(raw).jsonObject
        return answer.getValue("token").jsonPrimitive.content to answer.getValue("expires_at_ms").jsonPrimitive.long
    }

    suspend fun obtainSessionToken(hubUrl: String): String =
        withContext(Dispatchers.IO) {
            sessionTokenFor(hubUrl)
        }

    private suspend fun <T> withHubFailover(
        hubs: List<String>,
        block: suspend (hub: String) -> T,
    ): Pair<String, T> = withContext(Dispatchers.IO) {
        var lastErr: Throwable? = null
        /** "Full" is an answer, so a later server that is down doesn't hide it. */
        fun note(e: Throwable) { if ((lastErr as? SpaceHttpStatusException)?.statusCode != 507) lastErr = e }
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
                        note(retryErr)
                        continue
                    } catch (retryErr: NotDoneException) {
                        throw retryErr
                    } catch (retryErr: CancellationException) {
                        throw retryErr
                    } catch (retryErr: Throwable) {
                        note(retryErr)
                        continue
                    }
                }
                // Audit H12: NEVER fail over deterministic 4xx client/permission/rate-limit errors to another hub!
                if (e.statusCode in 400..499) throw e
                note(e)
            } catch (e: NotDoneException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                note(t)
            }
        }
        throw lastErr ?: IOException("No reachable Space hub configured")
    }

    /** Asks one hub after the other, signed in. */
    private suspend inline fun <reified T> ask(hubs: List<String>, path: String): Pair<String, T> =
        withHubFailover(hubs) { json.decodeFromString<T>(requestJson("GET", "$it$path", null, sessionTokenFor(it))) }

    private class WrongSpaceException : IOException("The hub answered about another Space")

    private fun SpaceManifestInfo.about(spaceId: String): SpaceManifestInfo =
        also { if (it.spaceId != spaceId) throw WrongSpaceException() }

    private suspend fun changeSettings(hubs: List<String>, spaceId: String, path: String, body: String = "{}"): Pair<String, SpaceManifestInfo> =
        withHubFailover(hubs) { json.decodeFromString<SpaceManifestInfo>(requestJson("POST", "$it$path", body, sessionTokenFor(it))).about(spaceId) }

    private suspend inline fun <reified T> change(hubs: List<String>, path: String, body: String = "{}"): Pair<String, T> =
        withHubFailover(hubs) { json.decodeFromString<T>(requestJson("POST", "$it$path", body, sessionTokenFor(it))) }

    private fun inSpace(spaceId: String) = "/v1/spaces/${requireSafeId(spaceId, "spaceId")}"

    private fun inChannel(spaceId: String, channelId: String) = "${inSpace(spaceId)}/channels/${requireSafeId(channelId, "channelId")}"

    private fun inChannel(spaceId: String, channelId: String, eventId: String) =
        "${inChannel(spaceId, channelId)}/events/${requireSafeId(eventId, "eventId")}"

    /** Signed itself, not only sent with a session. */
    private suspend fun signed(hub: String, route: String, body: ByteArray): String {
        val token = sessionTokenFor(hub)
        return requestJsonBytes("POST", "$hub$route", body, token, proofSigner("POST", originAuthority(hub), route, body))
    }

    /** Null if [hub] doesn't say it. It learns nothing about who asks but the address. */
    internal suspend fun whoCreates(hub: String): SpaceCreators? = withContext(Dispatchers.IO) {
        val said = Json.readAnswer(requestJsonBytes("GET", "$hub/v1/health", maxBytes = 64 * 1024)).jsonObject["spaces_created_by"]?.jsonPrimitive?.content
        SpaceCreators.entries.firstOrNull { it.name.equals(said, ignoreCase = true) }
    }

    /**
     * [unsure]: the hubs that may have made it in an earlier try. [beforeAsking] gets each hub before it hears of the account.
     * [code] is for the first of [hubs], and no other gets it.
     */
    internal suspend fun createSpace(
        hubs: List<String>, name: String, description: String, founderDisplayName: String, unsure: Set<String>, code: String = "",
        beforeAsking: suspend (hub: String) -> Unit, note: suspend (hub: String, unsure: Boolean) -> Unit,
    ): Pair<String, SpaceManifestInfo> = withHubFailover(
        // One that may have made it is asked first, so that no other makes a second one.
        hubs.partition { it in unsure }.let { (tried, others) -> tried + others },
    ) { hub ->
        beforeAsking(hub)
        // The one that has it comes first, because the others get their copy from there.
        val body = buildJsonObject {
            put("name", name)
            put("description", description)
            put("founder_display_name", founderDisplayName)
            putJsonArray("active_hubs") { (listOf(hub) + (hubs - hub)).forEach { add(it) } }
        }.toString()
        makeOnce(
            unsure = hub in unsure, note = { note(hub, it) },
            made = { spacesOn(hub).firstOrNull { it.founderAccountHex == me } },
            make = { json.decodeFromString<SpaceManifestInfo>(requestJson("POST", "$hub/v1/spaces", body, sessionTokenFor(hub), code = if (hub == hubs.first()) code else "")) },
        )
    }

    suspend fun joinSpace(
        hubs: List<String>,
        spaceId: String,
        inviteCode: String,
        displayName: String,
        beforeAsking: suspend (hub: String) -> Unit,
    ): Triple<String, SpaceManifestInfo, SpaceMemberInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val (hub, resp) = withHubFailover(hubs) { h ->
            val tok = sessionTokenFor(h)
            beforeAsking(h)
            val body = buildJsonObject {
                put("invite_code", inviteCode)
                put("display_name", displayName)
            }.toString()
            val raw = try {
                requestJson("POST", "$h/v1/spaces/$safeSpaceId/join", body, tok)
            } catch (e: SpaceHttpStatusException) {
                // It may have lost the Space. The others in the invite say more.
                throw if (e.statusCode in listOf(404, 410) && h != hubs.last().trim().trimEnd('/')) IOException("This server doesn't have the Space", e) else e
            }
            json.decodeFromString<JoinResponseWire>(raw)
        }
        return Triple(hub, resp.manifest.about(safeSpaceId), resp.proof.member)
    }

    suspend fun rotateInviteCode(
        hubs: List<String>,
        spaceId: String,
    ): Pair<String, SpaceManifestInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        // If the answer gets lost, a second hub must not make another code: only one of the two would stay.
        val (answering, before) = withHubFailover(hubs) { hub ->
            spacesOn(hub).firstOrNull { it.spaceId == safeSpaceId } ?: throw IOException("This hub doesn't have the Space")
        }
        return try {
            withHubFailover(listOf(answering)) { hub ->
                val tok = sessionTokenFor(hub)
                val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/invite/rotate", "{}", tok)
                json.decodeFromString<SpaceManifestInfo>(raw).about(safeSpaceId)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val now = runCatching { manifest(answering, safeSpaceId) }.getOrNull()
            if (now == null || now.inviteCode.isEmpty() || now.inviteCode == before.inviteCode) throw e
            answering to now
        }
    }

    suspend fun listSpaces(
        hubs: List<String>,
    ): Pair<String, List<SpaceManifestInfo>> = withHubFailover(hubs) { hub -> spacesOn(hub) }

    private fun spacesOn(hub: String): List<SpaceManifestInfo> {
        val raw = requestJson("GET", "$hub/v1/spaces", null, sessionTokenFor(hub))
        // One that this app can't read must not hide the others. Nothing takes it for removed: the hub still has it.
        return json.readAnswer(raw).jsonArray.mapNotNull { runCatching { json.decodeFromJsonElement<SpaceManifestInfo>(it) }.getOrNull() }
    }

    /** True only if this hub still has the Space, which anyone may ask. */
    suspend fun hasSpace(hubUrl: String, spaceId: String): Boolean = try {
        manifest(hubUrl, spaceId).spaceId == spaceId
    } catch (_: WrongSpaceException) {
        false
    }

    suspend fun manifest(hubUrl: String, spaceId: String): SpaceManifestInfo = withContext(Dispatchers.IO) {
        val hub = hubUrl.trim().trimEnd('/')
        val raw = requestJson("GET", "$hub${inSpace(spaceId)}/manifest", null, sessionTokenFor(hub))
        json.decodeFromString<SpaceManifestInfo>(raw).about(spaceId)
    }

    /** Signed itself, not only sent with a session: this can't be undone. */
    suspend fun deleteSpace(hub: String, spaceId: String) =
        signedDelete(hub, "${inSpace(spaceId)}/delete")

    /** The hub answers 409 if the account owns a Space that isn't in [agreed]. */
    /** With the Space it is for, if the user [agreed] that it goes too. */
    suspend fun deleteAccount(hub: String, spaceId: String?, agreed: Set<String>) = signedDelete(
        hub, "/v1/accounts/${requireHexAccount(me, "account")}/delete",
        body = json.encodeToString(mapOf("spaces" to listOfNotNull(spaceId).filter { it in agreed })).encodeToByteArray(),
    )

    private suspend fun signedDelete(hub: String, route: String, body: ByteArray = ByteArray(0)) {
        withHubFailover(listOf(hub)) { origin ->
            signed(origin, route, body)
        }
    }

    /** 200 if the account is there. Asks without signing in, because that would create it. Newer hubs then say 401. */
    suspend fun accountStatus(hub: String): Int = try {
        withHubFailover(listOf(hub)) { requestJson("GET", "$it/v1/accounts/${requireHexAccount(me, "account")}/statement") }
        200
    } catch (e: SpaceHttpStatusException) {
        if (e.statusCode == 401) 200 else e.statusCode
    }

    /**
     * Gives a Space on [hub] a new list of hubs. A hub that isn't in it any more is told so with [leaving], the address it
     * had. It then takes no messages, and with [erase] it deletes those it has. Signed, because that can't be undone.
     */
    suspend fun changeHubs(
        hub: String, spaceId: String, hubs: List<String>, leaving: String? = null, erase: Boolean = false,
    ): SpaceManifestInfo = withHubFailover(listOf(hub)) { origin ->
        val body = buildJsonObject {
            putJsonArray("active_hubs") { hubs.forEach { add(it) } }
            put("erase", erase)
            if (leaving != null) put("leaving", leaving)
        }
        val route = "${inSpace(spaceId)}/hubs"
        json.decodeFromString<SpaceManifestInfo>(signed(origin, route, body.toString().toByteArray(Charsets.UTF_8))).about(spaceId)
    }.second

    suspend fun members(
        hubs: List<String>,
        spaceId: String,
        cursor: Int,
        /** Only those with a name that starts like this. */
        typed: String = "",
    ): Pair<String, SpaceMembersPage> {
        val name = if (typed.isBlank()) "" else "&name=" + URLEncoder.encode(typed.trim(), "UTF-8")
        return ask(hubs, "${inSpace(spaceId)}/members?cursor=$cursor&limit=25$name")
    }

    suspend fun fetchEvents(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
        afterSeq: Long,
        changesAfter: Long,
    ): Pair<String, SpaceEventsPage> = fetchPage(
        hubs, spaceId, channelId,
        "after=$afterSeq&limit=${SpaceCatchUp.PAGE}&changes_after=$changesAfter",
    )

    suspend fun fetchEventsBefore(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
        beforeSeq: Long,
        limit: Int = SpaceCatchUp.PAGE,
    ): Pair<String, SpaceEventsPage> =
        fetchPage(hubs, spaceId, channelId, "before=$beforeSeq&limit=$limit&changes_after=${Long.MAX_VALUE}")

    private suspend fun fetchPage(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
        query: String,
    ): Pair<String, SpaceEventsPage> = ask(hubs, "${inChannel(spaceId, channelId)}/events?$query")

    suspend fun postMessage(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
        clientEventId: String,
        bodyText: String,
        privacyTier: SpaceChannelPrivacyTier = SpaceChannelPrivacyTier.PUBLIC_SIGNED,
        replyToEventId: String? = null,
        mentions: List<SpaceMention> = emptyList(),
        files: List<SpacePostFile> = emptyList(),
        /** What the hub gets of a file. Null if this phone doesn't have it any more. */
        partOf: suspend (SpacePostFile, Int) -> ByteArray? = { _, _ -> null },
    ): Pair<String, SpaceMessageInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub)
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
                    try {
                        if (!putFile(hub, safeSpaceId, safeChannelId, file.id, file.size) { partOf(file, it) }) throw NotDoneException(HaydnErrorCopy.FILE_LOST)
                    } catch (full: SpaceHttpStatusException) {
                        throw refusedFile(full.statusCode)?.let(::NotDoneException) ?: full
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

    /** Why a hub doesn't take a file. The same for each hub of the Space. */
    private fun refusedFile(code: Int) = when (code) {
        409 -> HaydnErrorCopy.MANY_FILES_TODAY
        423 -> HaydnErrorCopy.MOST_FOREVER
        425 -> HaydnErrorCopy.NEW_HERE
        507 -> HaydnErrorCopy.NO_ROOM
        else -> null
    }

    private fun partRoute(spaceId: String, channelId: String, id: String, part: Int) =
        "${inChannel(spaceId, channelId)}/files/${requireSafeId(id, "file")}/$part"

    /**
     * Sends a file of [size] bytes. Its first part is always sent, and then the hub says what else it needs, so this goes on
     * after a break. False if [partOf] doesn't have a part any more.
     */
    internal suspend fun putFile(hub: String, spaceId: String, channelId: String, id: String, size: Long, partOf: suspend (Int) -> ByteArray?): Boolean {
        suspend fun put(part: Int): List<Int>? {
            val content = partOf(part) ?: return null
            val url = "$hub${partRoute(spaceId, channelId, id, part)}?size=$size"
            val answer = withContext(Dispatchers.IO) { requestBytes("PUT", url, content, sessionTokenFor(hub), isFile = true) }
            return json.decodeFromString<PartsLeft>(answer.toString(Charsets.UTF_8)).missing
                .distinct()
                .also { if (it.any { part -> part !in 0 until FilePieces.partsIn(size) }) throw IOException("The hub asks for a part that doesn’t exist") }
        }
        var missing = put(0) ?: return false
        while (missing.isNotEmpty()) {
            val left = put(missing.first()) ?: return false
            if (left.size >= missing.size) throw IOException("The hub didn't keep a part of a file")
            missing = left
        }
        return true
    }

    /**
     * From the first of the [hubs] that has it. Null if they all answered and none does. That can change, unless one says that
     * the file is gone (410), which this throws.
     */
    internal suspend fun filePart(hubs: List<String>, spaceId: String, channelId: String, id: String, part: Int, isRight: (ByteArray) -> Boolean): ByteArray? = withContext(Dispatchers.IO) {
        val route = partRoute(spaceId, channelId, id, part)
        var gone: Exception? = null
        var failure: Exception? = null
        for (hub in hubs) {
            try {
                val content = withHubFailover(listOf(hub)) { requestBytes("GET", "$it$route", null, sessionTokenFor(it), maxBytes = FilePieces.PART, isFile = true) }.second
                if (isRight(content)) return@withContext content
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val status = (e as? SpaceHttpStatusException)?.statusCode
                if (status == 410) gone = e else if (status != 404) failure = failure ?: e
            }
        }
        (gone ?: failure)?.let { throw it }
        null
    }

    /** By hub, icons that are there. Asked once, because copies are made often. */
    internal val iconsThere: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    internal suspend fun putPicture(hub: String, spaceId: String, content: ByteArray): String = withContext(Dispatchers.IO) {
        val id = PlatformCrypto.sha256(content).toHexLower()
        requestBytes("PUT", "$hub${inSpace(spaceId)}/pictures/$id", content, sessionTokenFor(hub))
        id
    }

    /** From the first of the [hubs] that has it. Null if none does. */
    internal suspend fun picture(hubs: List<String>, spaceId: String, id: String): ByteArray? = withContext(Dispatchers.IO) {
        val route = "${inSpace(spaceId)}/pictures/${requireSafeId(id, "picture")}"
        hubs.firstNotNullOfOrNull { hub ->
            try {
                withHubFailover(listOf(hub)) { requestBytes("GET", "$it$route", null, sessionTokenFor(it), maxBytes = MAX_SPACE_ICON_BYTES) }.second
                    .takeIf { PlatformCrypto.sha256(it).toHexLower() == id }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    /** The picture of this account in a Space. An empty one takes it away. */
    internal suspend fun putFace(hub: String, spaceId: String, picture: ByteArray) = withContext(Dispatchers.IO) {
        requestBytes("PUT", "$hub${inSpace(spaceId)}/faces", picture, sessionTokenFor(hub))
    }

    /** By account, the pictures that differ from the [known] hashes, in base64. Empty for none any more. */
    internal suspend fun changedFaces(hubs: List<String>, spaceId: String, known: Map<String, String>): Pair<String, Map<String, String>> =
        withHubFailover(hubs) { hub ->
            val raw = requestJson("POST", "$hub${inSpace(spaceId)}/faces", "{\"known\":${json.encodeToString(known)}}", sessionTokenFor(hub))
            json.decodeFromString<Map<String, Map<String, String>>>(raw)["pictures"].orEmpty()
        }

    internal suspend fun updateSpace(
        hubs: List<String>, spaceId: String, name: String?, description: String?, icon: ByteArray?, newMembersWaitHours: Int?,
    ): Pair<String, SpaceManifestInfo> = withHubFailover(hubs) { hub ->
        val req = buildJsonObject {
            if (name != null) put("name", name)
            if (description != null) put("description", description)
            if (newMembersWaitHours != null) put("new_members_wait_hours", newMembersWaitHours)
            if (icon != null) put("icon", if (icon.isEmpty()) "" else putPicture(hub, spaceId, icon))
        }
        val raw = requestJson("POST", "$hub${inSpace(spaceId)}/update", req.toString(), sessionTokenFor(hub))
        json.decodeFromString<SpaceManifestInfo>(raw).about(spaceId)
    }

    internal suspend fun sortChannels(
        hubs: List<String>, spaceId: String, channels: List<PlacedChannel>,
    ): Pair<String, SpaceManifestInfo> = changeSettings(hubs, spaceId, "${inSpace(spaceId)}/channels/sort", "{\"channels\":${json.encodeToString(channels)}}")

    internal suspend fun missingFiles(hub: String, spaceId: String): MissingFiles =
        ask<MissingFiles>(listOf(hub), "${inSpace(spaceId)}/files/missing").second

    suspend fun editMessage(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
        eventId: String,
        newBody: String,
        privacyTier: SpaceChannelPrivacyTier,
        shown: SpaceMessageInfo,
    ): Pair<String, SpaceMessageInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeChannelId = requireSafeId(channelId, "channelId")
        val safeEventId = requireSafeId(eventId, "eventId")
        return withHubFailover(hubs) { hub ->
            val tok = sessionTokenFor(hub)
            val req = buildJsonObject {
                put("body", newBody)
                // The first text goes, and its signature with it. So this one has to cover these too.
                put("created_at_ms", shown.createdAtMs)
                shown.replyToEventId?.let { put("reply_to_event_id", it) }
                putFiles(shown.files)
            }.toString().toByteArray(Charsets.UTF_8)
            val routeTarget = "/v1/spaces/$safeSpaceId/channels/$safeChannelId/events/$safeEventId/edit"
            val proof = if (privacyTier == SpaceChannelPrivacyTier.PUBLIC_SIGNED) proofSigner("POST", originAuthority(hub), routeTarget, req) else null
            val raw = requestJsonBytes("POST", "$hub$routeTarget", req, tok, proof)
            json.decodeFromString<SpaceMessageInfo>(raw)
        }
    }

    suspend fun deleteMessage(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
        eventId: String,
    ): Pair<String, SpaceMessageInfo> = change(hubs, "${inChannel(spaceId, channelId, eventId)}/delete")

    suspend fun pinMessage(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
        eventId: String,
        pinned: Boolean,
    ): Pair<String, SpaceMessageInfo> = change(hubs, "${inChannel(spaceId, channelId, eventId)}/pin", JSONObject().put("pinned", pinned).toString())

    suspend fun fetchPinnedMessages(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
    ): Pair<String, List<SpaceMessageInfo>> = ask(hubs, "${inChannel(spaceId, channelId)}/pins")

    suspend fun reactMessage(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
        eventId: String,
        emoji: String,
        /** Whether it should be there afterwards. */
        on: Boolean,
    ): Pair<String, SpaceMessageInfo> = change(hubs, "${inChannel(spaceId, channelId, eventId)}/react", JSONObject().put("emoji", emoji).put("on", on).toString())

    suspend fun fetchVoiceSnapshot(
        hubs: List<String>,
        spaceId: String,
    ): Pair<String, SpaceVoiceSnapshot> = ask(hubs, "${inSpace(spaceId)}/voice")

    suspend fun createChannel(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
        name: String,
        topic: String,
        kind: SpaceChannelKind,
        privacyTier: SpaceChannelPrivacyTier,
        onlyRoles: List<String>,
    ): Pair<String, SpaceManifestInfo> {
        val kindStr = if (kind == SpaceChannelKind.AUDIO_STAGE) "audio_stage" else "text"
        val tierStr = when (privacyTier) {
            SpaceChannelPrivacyTier.PUBLIC_SIGNED -> "public_signed"
            SpaceChannelPrivacyTier.MEMBERS_ONLY -> "members_only"
            SpaceChannelPrivacyTier.PRIVATE_VAULT -> "private_vault"
            SpaceChannelPrivacyTier.UNKNOWN -> error("not a kind that people can choose")
        }
        val req = JSONObject()
            .put("channel_id", requireSafeId(channelId, "channelId"))
            .put("name", name)
            .put("topic", topic)
            .put("kind", kindStr)
            .put("privacy_tier", tierStr)
            .apply { if (onlyRoles.isNotEmpty()) put("only_roles", JSONArray(onlyRoles)) }
        return changeSettings(hubs, spaceId, "${inSpace(spaceId)}/channels", req.toString())
    }

    suspend fun search(
        hubs: List<String>,
        spaceId: String,
        channelId: String?,
        query: String,
    ): Pair<String, SpaceSearchPage> {
        val inChannel = channelId?.let { "&channel_id=${requireSafeId(it, "channelId")}" }.orEmpty()
        val encoded = URLEncoder.encode(spaceSearchTerm(query), "UTF-8")
        return ask(hubs, "${inSpace(spaceId)}/search?q=$encoded&limit=50$inChannel")
    }

    /** What to ask for news with. */
    suspend fun newsName(hubUrl: String): String = withContext(Dispatchers.IO) {
        val hub = hubUrl.trim().trimEnd('/')
        json.readAnswer(requestJson("GET", "$hub/v1/news/name", null, sessionTokenFor(hub))).jsonObject.getValue("name").jsonPrimitive.content
    }

    /** What is new in some Spaces, once there is something, or after [seconds]. */
    internal suspend fun awaitNews(hubUrl: String, question: SpaceNewsQuestion, seconds: Int): SpaceNewsAnswer = hold(seconds) { held ->
        val raw = requestJsonBytes("POST", hubUrl.trim().trimEnd('/') + "/v1/news", json.encodeToString(question).toByteArray(), held = held)
        json.decodeFromString<SpaceNewsAnswer>(raw)
    }

    suspend fun fetchDigests(
        hubUrl: String,
        cursors: List<Triple<String, String, Long>>,
    ): List<SpaceDigestInfo> = withContext(Dispatchers.IO) {
        val hub = hubUrl.trim().trimEnd('/')
        val tok = sessionTokenFor(hub)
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
        spaceId: String,
        targetAccountIdHex: String,
        deleteFiles: Boolean,
    ): Pair<String, SpaceManifestInfo> {
        val req = JSONObject().put("account_id_hex", requireHexAccount(targetAccountIdHex, "targetAccountIdHex")).put("delete_files", deleteFiles)
        return changeSettings(hubs, spaceId, "${inSpace(spaceId)}/bans", req.toString())
    }

    suspend fun unbanMember(
        hubs: List<String>,
        spaceId: String,
        targetAccountIdHex: String,
    ): Pair<String, SpaceManifestInfo> =
        changeSettings(hubs, spaceId, "${inSpace(spaceId)}/unban", JSONObject().put("account_id_hex", requireHexAccount(targetAccountIdHex, "targetAccountIdHex")).toString())

    suspend fun desk(hubs: List<String>, spaceId: String): Pair<String, SpaceDesk> = ask(hubs, "${inSpace(spaceId)}/desk")

    /** Asks for a change whose answer nobody needs. The caller checks what is in [path]. */
    suspend fun postAt(hubs: List<String>, spaceId: String, path: String, body: String = "{}") {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        withHubFailover(hubs) { hub ->
            requestJson("POST", "$hub/v1/spaces/$safeSpaceId/$path", body, sessionTokenFor(hub))
        }
    }

    suspend fun kickMember(
        hubs: List<String>,
        spaceId: String,
        targetAccountIdHex: String,
    ): Pair<String, SpaceManifestInfo> =
        changeSettings(hubs, spaceId, "${inSpace(spaceId)}/kick", JSONObject().put("account_id_hex", requireHexAccount(targetAccountIdHex, "targetAccountIdHex")).toString())

    /** How many handovers the Space had, from the first hub where this account owns it. Null if it owns it on none that answers. */
    internal suspend fun handoverStep(hubs: List<String>, spaceId: String): Int? {
        var failed: Exception? = null
        var answered = false
        for (hub in hubs) {
            try {
                val head = withHubFailover(listOf(hub)) {
                    try {
                        exportReplicationSnapshot(it, spaceId, Long.MAX_VALUE, "").head
                    } catch (e: SpaceHttpStatusException) {
                        // A single server restored from a backup answers since_ms>0 with 404 until it gets a full copy.
                        if (e.statusCode != 404) throw e
                        exportReplicationSnapshot(it, spaceId, 0L, "").head
                    }
                }.second
                if (head.manifest.founderAccountHex == me) return head.origin?.changes?.size ?: 0
                answered = true
            } catch (e: IOException) {
                if ((e as? SpaceHttpStatusException)?.statusCode == 403) answered = true else failed = e
            } catch (e: kotlinx.serialization.SerializationException) {
                failed = e
            }
        }
        if (answered) return null
        when (val err = failed) {
            null -> throw IOException("No reachable Space hub configured")
            is IOException -> throw err
            else -> throw IOException("Unreadable Space export", err)
        }
    }

    suspend fun transferOwner(
        hubs: List<String>,
        spaceId: String,
        newOwnerAccountHex: String,
        step: Int?,
    ): Pair<String, SpaceManifestInfo> {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val safeOwner = requireHexAccount(newOwnerAccountHex, "newOwnerAccountHex")
        return withHubFailover(hubs) { hub ->
            val req = buildJsonObject { put("new_owner_account_hex", safeOwner); put("step", step ?: 0) }.toString().toByteArray(Charsets.UTF_8)
            // Signed, so the Space's other hubs can check who the new owner is.
            val route = "/v1/spaces/$safeSpaceId/transfer-owner"
            try {
                // Not the owner any more, so nothing is signed. An earlier try may have worked, see below.
                if (step == null) throw SpaceHttpStatusException(403, "Not the owner of this Space")
                json.decodeFromString<SpaceManifestInfo>(signed(hub, route, req)).about(safeSpaceId)
            } catch (e: SpaceHttpStatusException) {
                // An earlier try may have worked although its answer got lost. Then only the new owner could do it again.
                if (e.statusCode != 403) throw e
                val now = try { manifest(hub, safeSpaceId) } catch (_: IOException) { throw e }
                now.takeIf { it.founderAccountHex == safeOwner } ?: throw e
            }
        }
    }

    suspend fun updateChannel(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
        name: String? = null,
        topic: String? = null,
        slowModeSecs: Int? = null,
        minSendPerm: Long? = null,
        onlyRoles: List<String>? = null,
        keepFilesDays: Int? = null,
    ): Pair<String, SpaceManifestInfo> {
        val req = JSONObject().apply {
            if (name != null) put("name", name)
            if (topic != null) put("topic", topic)
            if (slowModeSecs != null) put("slow_mode_secs", slowModeSecs)
            if (keepFilesDays != null) put("keep_files_days", keepFilesDays)
            if (minSendPerm != null) put("min_send_perm", minSendPerm)
            if (onlyRoles != null) put("only_roles", JSONArray(onlyRoles))
        }
        return changeSettings(hubs, spaceId, "${inChannel(spaceId, channelId)}/update", req.toString())
    }

    suspend fun deleteChannel(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
    ): Pair<String, SpaceManifestInfo> = changeSettings(hubs, spaceId, "${inChannel(spaceId, channelId)}/delete")

    suspend fun upsertRole(
        hubs: List<String>,
        spaceId: String,
        role: SpaceRoleInfo,
    ): Pair<String, SpaceManifestInfo> {
        val req = JSONObject()
            .put("role_id", role.roleId)
            .put("name", role.name)
            .put("permissions", role.permissions)
            .put("position", role.position)
        return changeSettings(hubs, spaceId, "${inSpace(spaceId)}/roles", req.toString())
    }

    suspend fun deleteRole(hubs: List<String>, spaceId: String, roleId: String): Pair<String, SpaceManifestInfo> =
        changeSettings(hubs, spaceId, "${inSpace(spaceId)}/roles/${requireSafeId(roleId, "roleId")}/delete")

    suspend fun assignMemberRoles(
        hubs: List<String>,
        spaceId: String,
        targetAccountIdHex: String,
        roleIds: List<String>,
    ): Pair<String, SpaceManifestInfo> {
        val target = requireHexAccount(targetAccountIdHex, "targetAccountIdHex")
        return changeSettings(hubs, spaceId, "${inSpace(spaceId)}/members/$target/roles", JSONObject().put("role_ids", JSONArray(roleIds)).toString())
    }

    internal suspend fun exportReplicationSnapshot(
        hubUrl: String,
        spaceId: String,
        sinceMs: Long,
        page: String,
    ): SpaceExport = withContext(Dispatchers.IO) {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val hub = hubUrl.trim().trimEnd('/')
        val tok = sessionTokenFor(hub)
        val raw = requestJson("GET", "$hub/v1/spaces/$safeSpaceId/replicate?since_ms=$sinceMs&page=${URLEncoder.encode(page, "UTF-8")}", null, tok, maxBytes = 32 * 1024 * 1024)
        SpaceExport(raw, json.decodeFromString<SpaceExport.Head>(raw).also { it.manifest.about(safeSpaceId) })
    }

    /** Returns the settings that the hub has afterwards, and how much of the copy it didn't take. */
    internal suspend fun applyReplicationSnapshot(
        hubUrl: String,
        spaceId: String,
        snapshotJson: String,
        messagesOnly: Boolean = false,
        noNewRights: Boolean = false,
        code: String = "",
    ): Pair<SpaceManifestInfo, Int> = withContext(Dispatchers.IO) {
        val safeSpaceId = requireSafeId(spaceId, "spaceId")
        val hub = hubUrl.trim().trimEnd('/')
        val tok = sessionTokenFor(hub)
        val raw = requestJson("POST", "$hub/v1/spaces/$safeSpaceId/replicate?messages_only=$messagesOnly&no_new_rights=$noNewRights", snapshotJson, tok, code = code)
        json.decodeFromString<SpaceManifestInfo>(raw).about(safeSpaceId) to json.decodeFromString<LeftOut>(raw).leftOut
    }

    suspend fun fetchStageSfuGrant(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
    ): Pair<String, SpaceSfuGrantInfo> = change(hubs, "${inSpace(spaceId)}/voice/${requireSafeId(channelId, "channelId")}/sfu-token")

    suspend fun setStageRole(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
        targetAccountIdHex: String,
        role: VoiceStageRole,
    ): Pair<String, SpaceVoiceSnapshot> {
        val req = JSONObject()
            .put("target_account", requireHexAccount(targetAccountIdHex, "targetAccountIdHex"))
            .put("role", if (role == VoiceStageRole.SPEAKER) "speaker" else "listener")
        return change(hubs, "${inSpace(spaceId)}/voice/${requireSafeId(channelId, "channelId")}/role", req.toString())
    }

    suspend fun modMuteStage(
        hubs: List<String>,
        spaceId: String,
        channelId: String,
        targetAccountIdHex: String,
        muted: Boolean,
    ): Pair<String, SpaceVoiceSnapshot> {
        val req = JSONObject().put("target_account", requireHexAccount(targetAccountIdHex, "targetAccountIdHex")).put("muted", muted)
        return change(hubs, "${inSpace(spaceId)}/voice/${requireSafeId(channelId, "channelId")}/mod-mute", req.toString())
    }

    suspend fun fetchSpaceAnchor(
        hubs: List<String>,
        spaceId: String,
    ): Pair<String, SpaceAnchorStatusInfo> = ask(hubs, "${inSpace(spaceId)}/anchor")

    suspend fun publishSpaceAnchor(
        hubs: List<String>,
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
            json.decodeFromString<SpaceManifestAnchorInfo>(signed(hub, routeTarget, bodyBytes))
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
