package chat.haydn.shared

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Multi-operator Android HTTP client for `services/haydn-relay` with:
 * - Independent per-component partial failover across `[op1, op2]` (`haydn-nodes: docs/QUILIBRIUM-BETA-INFRA.md`).
 * - Origin-bound Falcon `RequestProof` signing derived strictly from TLS-authenticated URLs (Audit R3-H01 / R4-M04).
 * - Strict multi-operator AccountStatement agreement & lagging-operator repair (Audit R4-H02).
 * - Strict origin pinning on ALL stateful flows (invites, handles, enrollment mailboxes, owner RPC, delivery — Audit R4-H12 / H-13).
 * - Multi-operator discovery fan-in for `previewInvite`, `lookupExactHandle`, `listInviteRequests`, `listHandleRequests` (Audit Neon L-02).
 * - Zero cookies, zero redirects, bounded reads, redacted errors.
 */
class HttpRelayClient(
    override val operatorUrls: List<String>,
    val failoverPool: OperatorFailoverPool = OperatorFailoverPool(operatorUrls),
    val socks5ProxyAddress: String = "",
    val ohttpGatewayUrl: String = "",
    val autoTwoHopOhttp: Boolean = true,
    /** Servers that may pass requests on to each other. Can be more than the ones this client talks to. */
    private val routingUrls: List<String> = operatorUrls,
) : HaydnRelayApi {

    private val json = Json { ignoreUnknownKeys = true }
    private val cachedOhttpKeys = ConcurrentHashMap<String, OhttpKeyConfig>()
    private val cachedTurn = ConcurrentHashMap<String, Pair<TurnCredentials, Long>>()

    private fun resolveProxy(): Proxy? {
        val trimmed = socks5ProxyAddress.trim()
        if (trimmed.isEmpty()) return null
        val (host, port) = RelayAttestationVerifier.parseSocks5Address(trimmed)
            ?: throw IOException("Invalid SOCKS5 proxy address: $trimmed")
        return Proxy(Proxy.Type.SOCKS, InetSocketAddress.createUnresolved(host, port))
    }

    private fun openDirectConnection(url: String): HttpURLConnection {
        val proxy = resolveProxy()
        val u = URL(url)
        return (if (proxy != null) u.openConnection(proxy) else u.openConnection()) as HttpURLConnection
    }

    suspend fun fetchAttestation(operatorUrl: String): RelayAttestationReport =
        withContext(Dispatchers.IO) {
            val base = operatorUrl.trim().trimEnd('/')
            val body = getBytes("$base/v1/attestation", maxResp = MAX_JSON_BYTES)
            json.decodeFromString<RelayAttestationReport>(body.toString(Charsets.UTF_8))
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

    suspend fun postPairingReply(sessionIdHex: String, ciphertext: ByteArray, strictOperatorUrl: String) =
        withContext(Dispatchers.IO) {
            requireHex32(sessionIdHex, "sessionIdHex")
            val base = strictOperatorUrl.trim().trimEnd('/')
            postBytes("$base/v1/pairing/$sessionIdHex/reply", ciphertext, "application/octet-stream")
            Unit
        }

    /** Tells the relay that something was sent on a wake [channel], without saying what. */
    suspend fun postWake(channel: String, kind: WakeKind, relayUrl: String) = withContext(Dispatchers.IO) {
        val body = org.json.JSONObject().put("channel", channel).put("kind", kind.wire)
        postBytes("${relayUrl.trimEnd('/')}/v1/wake", body.toString().toByteArray(), "application/json")
        Unit
    }

    /** When something last happened on each of [channels]. */
    suspend fun checkWake(channels: List<String>, relayUrl: String): WakeReport = withContext(Dispatchers.IO) {
        val body = org.json.JSONObject().put("channels", org.json.JSONArray(channels))
        val reply = postBytes("${relayUrl.trimEnd('/')}/v1/wake/check", body.toString().toByteArray(), "application/json")
        json.decodeFromString<WakeReport>(reply.toString(Charsets.UTF_8))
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
            val items = org.json.JSONArray(body.toString(Charsets.UTF_8))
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
    suspend fun searchGifs(query: String, limit: Int = 20): GifSearchResponse =
        withContext(Dispatchers.IO) {
            val safeLimit = limit.coerceIn(1, 50)
            val trimmed = query.trim().take(128)
            val path = if (trimmed.isEmpty()) {
                "/v1/gifs/trending?limit=$safeLimit"
            } else {
                val enc = java.net.URLEncoder.encode(trimmed, "UTF-8")
                "/v1/gifs/search?q=$enc&limit=$safeLimit"
            }
            var lastError: Throwable? = null
            for (op in failoverPool.orderedFor(OperatorCapability.EDGE, System.currentTimeMillis())) {
                val base = op.trim().trimEnd('/')
                try {
                    val (code, body) = getRaw("$base$path", MAX_JSON_BYTES)
                    if (code in 200..299) {
                        return@withContext json.decodeFromString<GifSearchResponse>(body.toString(Charsets.UTF_8))
                    }
                    lastError = IOException("GIF search failed (HTTP $code)")
                } catch (t: Throwable) {
                    lastError = t
                }
            }
            throw lastError ?: IOException("No relay available for GIF search")
        }

    /**
     * Download a relay-proxied GIF strictly from `/v1/gifs/...` on the configured relay origin(s).
     * Refuses any external host, path traversal, or non-GIF path so the phone never contacts a third party directly.
     */
    suspend fun downloadRelayGif(pathOrUrl: String): ByteArray =
        withContext(Dispatchers.IO) {
            val relPath = normalizeRelayGifPath(pathOrUrl)
                ?: throw SecurityException("Refusing non-relay GIF URL")
            var lastError: Throwable? = null
            for (op in failoverPool.orderedFor(OperatorCapability.EDGE, System.currentTimeMillis())) {
                val base = op.trim().trimEnd('/')
                try {
                    val (code, body) = getRaw("$base$relPath", MAX_GIF_BYTES)
                    if (code in 200..299) {
                        if (body.isEmpty()) throw IOException("Empty GIF response")
                        return@withContext body
                    }
                    lastError = IOException("GIF download failed (HTTP $code)")
                } catch (t: Throwable) {
                    lastError = t
                }
            }
            throw lastError ?: IOException("No relay available for GIF download")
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
        private const val MAX_JSON_BYTES = 1 * 1024 * 1024
        private const val MAX_RPC_BYTES = 8 * 1024 * 1024
        private const val MAX_OWNER_RPC_BYTES = 2 * 1024 * 1024
        private const val MAX_BLOB_BYTES = 8 * 1024 * 1024
        private const val MAX_GIF_BYTES = 7 * 1024 * 1024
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

    private fun orderedWithPreferred(
        capability: OperatorCapability,
        preferredOperatorUrl: String?,
    ): List<String> {
        val ordered = failoverPool.orderedFor(capability, System.currentTimeMillis())
        val pref = preferredOperatorUrl?.trim()?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: return ordered
        return if (pref in ordered) listOf(pref) + ordered.filterNot { it == pref } else ordered
    }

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
            val configured = failoverPool.operators
            require(clean in configured) { "Origin operator is not in configured operators. Failing closed." }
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
        return failoverCapabilityBlocking(capability, null, block)
    }

    /**
     * Audit R4-H12: bind Coppice delivery RPC strictly to the conversation's recorded origin replica
     * when present so replica-local arrival cursors never drift silently across un-replicated relays!
     */
    fun exchangeDeliveryBlocking(requestBytes: ByteArray, strictOperatorUrl: String? = null): ByteArray =
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            postBytes("$base/v1/delivery", requestBytes, "application/octet-stream", maxResp = MAX_RPC_BYTES)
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

    override suspend fun health(operatorUrl: String, expectedDeploymentHex: String?): RelayHealth =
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

    override suspend fun exchangeDelivery(requestBytes: ByteArray): ByteArray =
        withContext(Dispatchers.IO) { exchangeDeliveryBlocking(requestBytes) }

    override suspend fun registerDeliveryGroup(
        serviceConfigBytes: ByteArray,
        ownerBindingB64: String,
        ownerGroupSigForOrigin: (originAuthority: String) -> String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String?,
    ) = withContext(Dispatchers.IO) {
        val targets = if (!strictOperatorUrl.isNullOrBlank()) {
            val clean = strictOperatorUrl.trim().trimEnd('/')
            require(clean in failoverPool.operators) { "Pinned delivery operator not configured" }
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

    override suspend fun deleteUnfinalizedDeliveryGroup(
        groupIdHex: String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String?,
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

    /**
     * Audit R4-H02: when `requireAllOperators = true` (revocation / restore / multi-op confirmation),
     * EVERY configured anchor operator MUST accept (`200`/`201`) the exact statement!
     */
    override suspend fun publishAccountStatement(
        accountIdHex: String,
        statementJson: String,
        requireAllOperators: Boolean,
    ) = withContext(Dispatchers.IO) {
        requireHex64(accountIdHex, "accountIdHex")
        val operators = failoverPool.orderedFor(OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
        require(operators.isNotEmpty()) { "No anchor operators configured" }
        var okCount = 0
        var failCount = 0
        var lastErr: Throwable? = null
        val bytes = statementJson.toByteArray(Charsets.UTF_8)
        for (base in operators) {
            try {
                postBytes("$base/v1/accounts/$accountIdHex/statements", bytes, "application/json")
                failoverPool.recordSuccess(base, OperatorCapability.QUIL_ANCHOR)
                okCount++
            } catch (t: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
                failCount++
                lastErr = t
            }
        }
        if (okCount == 0 || (requireAllOperators && failCount > 0)) {
            throw (lastErr ?: IOException("Statement publication failed on $failCount/${operators.size} operators"))
        }
    }

    /**
     * Signature-verified latest AccountStatement lookup across all configured anchor operators
     * (Audit Neon H-06 / Codex R2-H05 / R4-H02):
     * - Verifies Falcon signature via [verifier] BEFORE trusting revision or checking divergence!
     * - When `requireAllOperators == true`: requires EVERY operator to respond cleanly AND either
     *   agree on the exact highest `(revision, digest)` or catch up when single-step lagging!
     */
    override suspend fun fetchLatestAccountStatementChecked(
        accountIdHex: String,
        verifier: StatementSignatureVerifier,
        requireAllOperators: Boolean,
    ): StatementFetchResult = withContext(Dispatchers.IO) {
        requireHex64(accountIdHex, "accountIdHex")
        val operators = failoverPool.orderedFor(OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
        if (operators.isEmpty()) return@withContext StatementFetchResult.NetworkError("No anchor operators configured")

        val verifiedDigestByRev = mutableMapOf<Long, String>()
        val perOperatorRev = mutableMapOf<String, Long>() // -1L for 404
        var bestJson: String? = null
        var bestRev = -1L
        var bestDigest = ""
        var notFoundCount = 0
        var failureCount = 0
        var lastErr: String? = null

        for (base in operators) {
            try {
                val (code, body) = getRaw("$base/v1/accounts/$accountIdHex/statements/latest", MAX_JSON_BYTES)
                when (code) {
                    200 -> {
                        val txt = body.toString(Charsets.UTF_8)
                        val obj = JSONObject(txt)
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

        if (requireAllOperators && failureCount > 0) {
            return@withContext StatementFetchResult.NetworkError(
                "Anchor quorum incomplete ($failureCount/${operators.size} failed: ${lastErr ?: "error"})",
            )
        }
        // Audit R4-H02 / R5-H08: when requireAllOperators && bestJson != null, repair ANY lagging operator
        // (even multi-revision lag!) consecutively from its verified head AND verify exact (rev, digest) readback on ALL operators!
        if (requireAllOperators && bestJson != null && bestRev > 0L) {
            val donorBase = operators.firstOrNull { (perOperatorRev[it] ?: 0L) == bestRev }
            for (base in operators) {
                val opRev = perOperatorRev[base] ?: 0L
                if (opRev < bestRev) {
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
                                val arr = JSONArray(cBody.toString(Charsets.UTF_8))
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
                        val rbRev = JSONObject(rbTxt).getLong("revision")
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
    override suspend fun fetchAccountStatementsFromChecked(
        accountIdHex: String,
        fromRevision: Long,
        verifier: StatementSignatureVerifier,
        requireAllOperators: Boolean,
        expectedMinRevision: Long,
        expectedDigestAtMinRev: String?,
    ): Result<List<String>> = withContext(Dispatchers.IO) {
        runCatching {
            requireHex64(accountIdHex, "accountIdHex")
            val operators = failoverPool.orderedFor(OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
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
            val mustCheckHeads = requireAllOperators || expectedMinRevision > 0L
            val allowLaggingForRepair = requireAllOperators && operators.size >= 2
            if (mustCheckHeads) {
                var headOkCount = 0
                var headFailErr: Throwable? = null
                for (base in operators) {
                    try {
                        val (code, body) = getRaw("$base/v1/accounts/$accountIdHex/statements/latest", MAX_JSON_BYTES)
                        when (code) {
                            200 -> {
                                val txt = body.toString(Charsets.UTF_8)
                                val rev = JSONObject(txt).getLong("revision")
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
                            else -> throw IOException("Head verification failed on ${safeHostLabel(base)} (HTTP $code)")
                        }
                    } catch (t: Throwable) {
                        if (t is IllegalStateException) throw t // Propagate verified fork immediately!
                        headFailErr = t
                        if (requireAllOperators) throw t
                    }
                }
                if (headOkCount == 0) {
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

            val byRevision = sortedMapOf<Long, String>()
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
                        if (code != 200) {
                            throw if (code == 503) SubsystemUnavailableException(503)
                            else IOException("Statement list failed (HTTP $code)")
                        }
                        val arr = JSONArray(body.toString(Charsets.UTF_8))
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
                                    val reRev = JSONObject(reTxt).getLong("revision")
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
            if (healthyOperators == 0 || (requireAllOperators && failedOperators > 0)) {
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
                    for (base in operators) {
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
                                    val arr = JSONArray(dBody.toString(Charsets.UTF_8))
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
                            val rbRev = JSONObject(rbTxt).getLong("revision")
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

    override suspend fun createInvite(bodyBytes: ByteArray, proofForOp: OperatorProofSigner): String =
        withContext(Dispatchers.IO) {
            failoverCapabilityBlocking(OperatorCapability.EDGE) { base ->
                postBytes("$base/v1/invites", bodyBytes, "application/json", extraHeaders = proofHeaderFor(base, proofForOp))
                base
            }
        }

    override suspend fun previewInvite(
        token: String,
        preferredOperatorUrl: String?,
        strictOperatorUrl: String?,
    ): InvitePreview? =
        withContext(Dispatchers.IO) {
            requireHex32(token, "invite token")
            // Audit R5-M03: when an invitation link specifies an explicit origin (`strictOperatorUrl`),
            // query ONLY that configured operator (never silently hopping to another operator!).
            val candidates = if (!strictOperatorUrl.isNullOrBlank()) {
                val clean = strictOperatorUrl.trim().trimEnd('/')
                require(clean in failoverPool.operators) {
                    "Invitation link origin is not in your configured operators. Failing closed."
                }
                listOf(clean)
            } else {
                orderedWithPreferred(OperatorCapability.EDGE, preferredOperatorUrl)
            }
            require(candidates.isNotEmpty()) { "No relay operators configured" }
            var lastErr: Throwable? = null
            var sawNotFound = false
            for (base in candidates) {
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

    override suspend fun reserveInvite(
        token: String,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String?,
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

    override suspend fun listInviteRequests(
        creatorAccount: String,
        proofForOp: OperatorProofSigner,
    ): List<PendingInviteRequest> = listInviteRequestsChecked(creatorAccount, proofForOp).items

    override suspend fun listInviteRequestsChecked(
        creatorAccount: String,
        proofForOp: OperatorProofSigner,
    ): InboxFetchResult<PendingInviteRequest> = withContext(Dispatchers.IO) {
        requireHex64(creatorAccount, "creatorAccount")
        // Audit Neon L-02 / R4-H13 / Codex R11-M05: aggregate invite inbox across ALL healthy operators
        // AND report exact succeeded vs failed origins so partial outages never drop cached items/keys!
        val operators = failoverPool.orderedFor(OperatorCapability.EDGE, System.currentTimeMillis())
        require(operators.isNotEmpty()) { "No relay operators configured" }
        val merged = linkedMapOf<String, PendingInviteRequest>()
        val succeeded = linkedSetOf<String>()
        val failed = linkedSetOf<String>()
        var lastErr: Throwable? = null
        for (base in operators) {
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

    override suspend fun decideInvite(
        token: String,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String?,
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

    override suspend fun fetchInviteDecision(
        token: String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String?,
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

    override suspend fun registerExactHandle(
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
                if (code !in 200..299) throw IOException("Register handle failed (HTTP $code)")
                failoverPool.recordSuccess(base, OperatorCapability.QUIL_ANCHOR)
                succeededOrigins.add(base)
            } catch (t: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
                lastErr = t
            }
        }
        if (succeededOrigins.isEmpty()) throw (lastErr ?: IOException("Register handle failed across all operators"))
        succeededOrigins
    }

    override suspend fun lookupExactHandleOnOperator(handle: String, originUrl: String): ExactHandleLookup? =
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

    override suspend fun fetchOwnHandleOnOperator(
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
            404 -> null
            503 -> throw SubsystemUnavailableException(code)
            else -> throw IOException("Own handle self-discovery on $base failed (HTTP $code)")
        }
    }

    override suspend fun lookupExactHandle(handle: String): ExactHandleLookup? =
        withContext(Dispatchers.IO) {
            val clean = HandlePolicy.normalizeExact(handle) ?: return@withContext null
            val operators = failoverPool.orderedFor(OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
            require(operators.isNotEmpty()) { "No anchor operators configured" }
            var sawNotFound = false
            var lastErr: Throwable? = null
            // Audit Neon L-02: search across configured operators on 404 and record issuing origin!
            for (base in operators) {
                try {
                    val (code, body) = getRaw("$base/v1/handles/$clean", MAX_JSON_BYTES)
                    when (code) {
                        200 -> {
                            failoverPool.recordSuccess(base, OperatorCapability.QUIL_ANCHOR)
                            return@withContext json
                                .decodeFromString<ExactHandleLookup>(body.toString(Charsets.UTF_8))
                                .copy(originOperatorUrl = base)
                        }
                        404 -> {
                            failoverPool.recordSuccess(base, OperatorCapability.QUIL_ANCHOR)
                            sawNotFound = true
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
            if (sawNotFound) null else throw (lastErr ?: IOException("Handle lookup failed across all operators"))
        }

    override suspend fun deleteExactHandle(handle: String, proofForOp: OperatorProofSigner) =
        withContext(Dispatchers.IO) {
            val operators = failoverPool.orderedFor(OperatorCapability.QUIL_ANCHOR, System.currentTimeMillis())
            require(operators.isNotEmpty()) { "No anchor operators configured" }
            val (_, failed) = deleteExactHandleOnOperators(handle, operators, proofForOp)
            if (failed.isNotEmpty()) throw IOException("Could not delete handle on ${failed.size}/${operators.size} operators")
        }

    override suspend fun deleteExactHandleOnOperators(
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

    override suspend fun submitHandleRequest(
        handle: String,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String?,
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
                        JSONObject(respBody.toString(Charsets.UTF_8)).optString("request_id", "")
                    }.getOrDefault("")
                    HandleSubmitResult.Accepted(originOperatorUrl = base, requestId = authReqId)
                }
                404 -> HandleSubmitResult.NotFound(originOperatorUrl = base)
                429 -> HandleSubmitResult.RateLimited(originOperatorUrl = base)
                503 -> throw SubsystemUnavailableException(code)
                else -> throw IOException("Handle request failed (HTTP $code)")
            }
        }
    }

    override suspend fun listHandleRequests(
        accountIdHex: String,
        proofForOp: OperatorProofSigner,
    ): List<PendingHandleRequest> = listHandleRequestsChecked(accountIdHex, proofForOp).items

    override suspend fun listHandleRequestsChecked(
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
            try {
                val (code, body) = getRaw(
                    "$base/v1/handles/inbox/$accountIdHex",
                    MAX_JSON_BYTES,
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

    override suspend fun decideHandleRequest(
        reqId: Long,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String?,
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

    override suspend fun fetchHandleDecision(
        handle: String,
        proofForOp: OperatorProofSigner,
        requestId: String?,
        strictOperatorUrl: String?,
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

    override suspend fun fetchAllTurnCredentials(proofForOp: OperatorProofSigner): List<TurnCredentials> =
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val results = mutableListOf<TurnCredentials>()
            for (base in failoverPool.orderedFor(OperatorCapability.TURN, now)) {
                // The relay issues only a few credentials per account in each lifetime, so reuse one
                // across calls while at least half of its lifetime is left.
                val held = cachedTurn[base]?.takeIf { (_, reuseUntil) -> now < reuseUntil }?.first
                if (held != null) {
                    results += held
                    continue
                }
                runCatching {
                    val (code, body) = getRaw(
                        "$base/v1/turn/credentials",
                        MAX_JSON_BYTES,
                        extraHeaders = proofHeaderFor(base, proofForOp),
                    )
                    when (code) {
                        200 -> {
                            val creds = json.decodeFromString<TurnCredentials>(body.toString(Charsets.UTF_8))
                            if (creds.urls.isNotEmpty()) {
                                failoverPool.recordSuccess(base, OperatorCapability.TURN)
                                cachedTurn[base] = creds to now + creds.ttlSeconds * 1000 / 2
                                results += creds
                            }
                        }
                        503 -> failoverPool.recordFailure(base, OperatorCapability.TURN, now)
                    }
                }.onFailure {
                    failoverPool.recordFailure(base, OperatorCapability.TURN, now)
                }
            }
            results
        }

    // --- Enrollment Mailboxes & Owner RPC Bridge (Strict Origin Pinning — Audit M-05, M-10, R4-H13) ---

    override suspend fun registerMailboxCaps(
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String?,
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

    override suspend fun postMailbox(
        channelId: String,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String?,
        mailboxCapTokenHex: String?,
    ): Long = withContext(Dispatchers.IO) {
        require(CHANNEL_SAFE.matches(channelId)) { "Invalid channelId" }
        val capTok = mailboxCapTokenHex?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (capTok != null) requireHex64(capTok, "mailboxCapTokenHex")
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            val headers = if (capTok != null) {
                mapOf("X-Haydn-Mailbox-Cap" to capTok)
            } else {
                proofHeaderFor(base, proofForOp)
            }
            val resp = postBytes(
                "$base/v1/mailbox/$channelId",
                bodyBytes,
                "application/json",
                extraHeaders = headers,
            )
            JSONObject(resp.toString(Charsets.UTF_8)).getLong("seq")
        }
    }

    override suspend fun pollMailbox(
        channelId: String,
        afterSeq: Long,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String?,
        mailboxCapTokenHex: String?,
    ): List<MailboxMessage> = withContext(Dispatchers.IO) {
        require(CHANNEL_SAFE.matches(channelId)) { "Invalid channelId" }
        val capTok = mailboxCapTokenHex?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (capTok != null) requireHex64(capTok, "mailboxCapTokenHex")
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            val headers = if (capTok != null) {
                mapOf("X-Haydn-Mailbox-Cap" to capTok)
            } else {
                proofHeaderFor(base, proofForOp)
            }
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

    override suspend fun createOwnerRpcSession(
        groupIdHex: String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String?,
    ): Pair<String, String> = withContext(Dispatchers.IO) {
        requireHex64(groupIdHex, "groupIdHex")
        executePinnedOrFailoverBlocking(OperatorCapability.EDGE, strictOperatorUrl) { base ->
            val resp = postBytes(
                "$base/v1/owner/$groupIdHex/session",
                ByteArray(0),
                "application/octet-stream",
                extraHeaders = proofHeaderFor(base, proofForOp),
            )
            val tok = JSONObject(resp.toString(Charsets.UTF_8)).getString("session_token")
            requireHex64(tok, "session_token")
            tok to base
        }
    }

    override suspend fun forwardOwnerRpc(
        groupIdHex: String,
        sealedFrame: ByteArray,
        sessionToken: String,
        strictOperatorUrl: String?,
    ): ByteArray = withContext(Dispatchers.IO) {
        forwardOwnerRpcBlocking(groupIdHex, sealedFrame, sessionToken, strictOperatorUrl)
    }

    override suspend fun pollPendingOwnerRpcs(
        groupIdHex: String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String?,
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

    override suspend fun replyOwnerRpc(
        groupIdHex: String,
        reqId: Long,
        sealedReply: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String?,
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

    override suspend fun putEncryptedBlob(
        objectIdHex: String,
        ciphertext: ByteArray,
        proofForOp: OperatorProofSigner,
        mirrorAllHealthy: Boolean,
    ): List<String> = withContext(Dispatchers.IO) {
        requireHex64(objectIdHex, "objectIdHex")
        val now = System.currentTimeMillis()
        val candidates = failoverPool.orderedFor(OperatorCapability.SIA, now)
        require(candidates.isNotEmpty()) { "No Sia media operators configured" }

        val accepted = mutableListOf<String>()
        var lastError: Throwable? = null
        val targetMirrors = if (mirrorAllHealthy) 2 else 1

        for (base in candidates) {
            try {
                val (code, _) = sendRaw(
                    method = "PUT",
                    url = "$base/v1/blobs/$objectIdHex",
                    body = ciphertext,
                    contentType = "application/octet-stream",
                    extraHeaders = proofHeaderFor(base, proofForOp),
                )
                if (code == 503) throw SubsystemUnavailableException(code)
                if (code !in 200..299) throw IOException("Blob PUT failed (HTTP $code)")
                failoverPool.recordSuccess(base, OperatorCapability.SIA)
                accepted += base
                if (accepted.size >= targetMirrors) break
            } catch (t: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.SIA, now)
                lastError = t
            }
        }
        if (accepted.isEmpty()) throw (lastError ?: IOException("All Sia media operators failed"))
        accepted
    }

    override suspend fun getEncryptedBlob(
        objectIdHex: String,
        mirrorOperators: List<String>,
    ): ByteArray? = when (val res = getEncryptedBlobChecked(objectIdHex, mirrorOperators)) {
        is MediaDownloadResult.Ok -> res.bytes
        MediaDownloadResult.NotFoundOrExpired -> null
        is MediaDownloadResult.Corrupted -> throw IOException(res.reason)
        is MediaDownloadResult.Unavailable -> throw IOException(res.reason)
    }

    /**
     * Audit R7-M20 / R8-M17: verify ciphertext SHA-256 INSIDE the mirror iteration so a corrupted mirror
     * falls through to healthy mirrors; distinguish authoritative 404/410 from unconfigured mirrors,
     * corruption, and transient operator unavailability!
     */
    override suspend fun getEncryptedBlobChecked(
        objectIdHex: String,
        mirrorOperators: List<String>,
        expectedSha256Hex: String?,
    ): MediaDownloadResult = withContext(Dispatchers.IO) {
        requireHex64(objectIdHex, "objectIdHex")
        val normalizedExpectedSha = expectedSha256Hex?.lowercase()?.also { requireHex64(it, "expectedSha256Hex") }
        val now = System.currentTimeMillis()
        // Audit Neon M-07 / R8-M17: NEVER dial arbitrary peer-supplied mirror URLs — strictly intersect with user's configured operators,
        // and track unconfigured mirrors so unrelated operators returning 404 do not falsely claim expiration!
        val configuredSet = failoverPool.operators.map { canonicalizeOperatorOriginUrl(it, allowLanHttp = true) ?: it.trim().trimEnd('/') }.toSet()
        val normalizedMirrors = mirrorOperators.mapNotNull { canonicalizeOperatorOriginUrl(it, allowLanHttp = true) }
        val safeMirrors = normalizedMirrors.filter { it in configuredSet }
        val unconfiguredMirrors = normalizedMirrors.filterNot { it in configuredSet }
        val candidates = (safeMirrors + failoverPool.orderedFor(OperatorCapability.SIA, now)).distinct()
        var lastError: Throwable? = null
        var sawNotFound = false
        var hadUnavailable = false
        var hadCorrupted = false

        for (base in candidates) {
            try {
                val (code, body) = getRaw("$base/v1/blobs/$objectIdHex", MAX_BLOB_BYTES)
                when (code) {
                    200 -> {
                        if (normalizedExpectedSha != null) {
                            val actualSha = PlatformCrypto.sha256(body).toHexLower()
                            if (actualSha != normalizedExpectedSha) {
                                failoverPool.recordFailure(base, OperatorCapability.SIA, now)
                                hadCorrupted = true
                                continue
                            }
                        }
                        failoverPool.recordSuccess(base, OperatorCapability.SIA)
                        return@withContext MediaDownloadResult.Ok(body)
                    }
                    404, 410 -> sawNotFound = true
                    503 -> {
                        failoverPool.recordFailure(base, OperatorCapability.SIA, now)
                        hadUnavailable = true
                        lastError = SubsystemUnavailableException(code)
                    }
                    else -> {
                        failoverPool.recordFailure(base, OperatorCapability.SIA, now)
                        hadUnavailable = true
                        lastError = IOException("Blob GET failed (HTTP $code)")
                    }
                }
            } catch (t: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.SIA, now)
                hadUnavailable = true
                lastError = t
            }
        }
        when {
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

    override suspend fun putBackupSlot(
        slotIdHex: String,
        revision: Long,
        ciphertext: ByteArray,
        proofForOp: OperatorProofSigner,
    ): List<String> = withContext(Dispatchers.IO) {
        requireHex64(slotIdHex, "slotIdHex")
        require(revision >= 1L) { "Backup slot revision must be >= 1" }
        val operators = failoverPool.orderedFor(OperatorCapability.SIA, System.currentTimeMillis())
        require(operators.isNotEmpty()) { "No backup operators configured" }
        val succeeded = mutableListOf<String>()
        var lastErr: Throwable? = null
        val now = System.currentTimeMillis()
        for (base in operators) {
            try {
                val proof = proofForOp(originAuthority(base))
                val (code, _) = sendRaw(
                    method = "PUT",
                    url = "$base/v1/backup/slots/$slotIdHex",
                    body = ciphertext,
                    contentType = "application/octet-stream",
                    readTimeoutMs = 15_000,
                    maxResp = MAX_JSON_BYTES,
                    extraHeaders = mapOf(
                        "X-Haydn-Proof" to proof,
                        "X-Haydn-Backup-Revision" to revision.toString(),
                    ),
                )
                if (code in 200..299) {
                    failoverPool.recordSuccess(base, OperatorCapability.SIA)
                    succeeded += base
                } else if (code == 409) {
                    throw IllegalStateException("Backup slot revision conflict on ${safeHostLabel(base)}")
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
            throw (lastErr ?: IOException("Failed to store encrypted backup slot on any operator"))
        }
        succeeded
    }

    override suspend fun getBackupSlotCandidates(
        slotIdHex: String,
        proofForOp: OperatorProofSigner,
    ): List<Pair<Long, ByteArray>> = withContext(Dispatchers.IO) {
        requireHex64(slotIdHex, "slotIdHex")
        val operators = failoverPool.orderedFor(OperatorCapability.SIA, System.currentTimeMillis())
        val candidates = mutableListOf<Pair<Long, ByteArray>>()
        val now = System.currentTimeMillis()
        for (base in operators) {
            try {
                val proof = proofForOp(originAuthority(base))
                var revision = 0L
                val (code, body) = getRaw(
                    "$base/v1/backup/slots/$slotIdHex", 64 * 1024, mapOf("X-Haydn-Proof" to proof),
                    onBackupRevision = { revision = it },
                )
                when (code) {
                    200 -> {
                        failoverPool.recordSuccess(base, OperatorCapability.SIA)
                        if (revision >= 1L && body.isNotEmpty()) {
                            candidates += revision to body
                        }
                    }
                    404 -> failoverPool.recordSuccess(base, OperatorCapability.SIA)
                    else -> failoverPool.recordFailure(base, OperatorCapability.SIA, now)
                }
            } catch (_: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.SIA, now)
            }
        }
        candidates.sortedByDescending { it.first }
    }

    override suspend fun deleteBackupSlot(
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
            }
        }
        anyOk
    }

    override suspend fun putBackupChunk(
        objectIdHex: String,
        ciphertext: ByteArray,
        proofForOp: OperatorProofSigner,
    ): List<String> = withContext(Dispatchers.IO) {
        requireHex64(objectIdHex, "objectIdHex")
        val operators = failoverPool.orderedFor(OperatorCapability.SIA, System.currentTimeMillis())
        require(operators.isNotEmpty()) { "No backup operators configured" }
        val succeeded = mutableListOf<String>()
        var lastErr: Throwable? = null
        val now = System.currentTimeMillis()
        for (base in operators) {
            try {
                val proof = proofForOp(originAuthority(base))
                val (code, _) = sendRaw(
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
                } else {
                    throw IOException("PUT backup chunk -> HTTP $code")
                }
            } catch (t: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.SIA, now)
                lastErr = t
            }
        }
        if (succeeded.isEmpty()) {
            throw (lastErr ?: IOException("Failed to upload encrypted archive chunk"))
        }
        succeeded
    }

    override suspend fun getBackupChunk(
        objectIdHex: String,
        proofForOp: OperatorProofSigner,
    ): ByteArray? = withContext(Dispatchers.IO) {
        requireHex64(objectIdHex, "objectIdHex")
        val operators = failoverPool.orderedFor(OperatorCapability.SIA, System.currentTimeMillis())
        val now = System.currentTimeMillis()
        for (base in operators) {
            try {
                val proof = proofForOp(originAuthority(base))
                val (code, body) = getRaw(
                    url = "$base/v1/backup/chunks/$objectIdHex",
                    maxResp = 256 * 1024,
                    extraHeaders = mapOf("X-Haydn-Proof" to proof),
                )
                when (code) {
                    200 -> {
                        failoverPool.recordSuccess(base, OperatorCapability.SIA)
                        return@withContext body
                    }
                    404 -> failoverPool.recordSuccess(base, OperatorCapability.SIA)
                    else -> failoverPool.recordFailure(base, OperatorCapability.SIA, now)
                }
            } catch (_: Throwable) {
                failoverPool.recordFailure(base, OperatorCapability.SIA, now)
            }
        }
        null
    }

    override suspend fun deleteBackupChunk(
        objectIdHex: String,
        proofForOp: OperatorProofSigner,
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
                    extraHeaders = mapOf("X-Haydn-Proof" to proof),
                )
                if (code == 204 || code == 200 || code == 404) {
                    anyOk = true
                }
            }
        }
        anyOk
    }

    private fun <T> failoverCapabilityBlocking(
        capability: OperatorCapability,
        preferredOperatorUrl: String? = null,
        block: (String) -> T,
    ): T {
        val now = System.currentTimeMillis()
        val urls = orderedWithPreferred(capability, preferredOperatorUrl)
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

    private fun getRaw(
        url: String,
        maxResp: Int,
        extraHeaders: Map<String, String> = emptyMap(),
        onBackupRevision: (Long) -> Unit = {},
    ): Pair<Int, ByteArray> {
        val gateways = OhttpRoutingPolicy.resolveGatewaysForTarget(
            targetUrl = url,
            configuredRelayUrls = routingUrls,
            explicitGatewayUrl = ohttpGatewayUrl,
            autoTwoHopEnabled = autoTwoHopOhttp,
        )
        if (gateways.isNotEmpty()) {
            return sendViaOhttpPool(gateways, "GET", url, null, null, 10_000, maxResp, extraHeaders, onBackupRevision)
        }
        return getRawDirect(url, maxResp, extraHeaders, onBackupRevision)
    }

    private fun getRawDirect(
        url: String,
        maxResp: Int,
        extraHeaders: Map<String, String> = emptyMap(),
        onBackupRevision: (Long) -> Unit = {},
    ): Pair<Int, ByteArray> {
        val conn = openDirectConnection(url).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutFor(url)
            readTimeout = 10_000
            useCaches = false
            instanceFollowRedirects = false
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        return try {
            val code = conn.responseCode
            conn.getHeaderField("X-Haydn-Backup-Revision")?.trim()?.toLongOrNull()?.let(onBackupRevision)
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { readBounded(it, maxResp) } ?: ByteArray(0)
            code to body
        } catch (t: Throwable) {
            runCatching { conn.disconnect() }
            throw t
        }
    }

    private fun postBytes(
        url: String,
        body: ByteArray,
        contentType: String,
        readTimeoutMs: Int = 12_000,
        maxResp: Int = MAX_JSON_BYTES,
        extraHeaders: Map<String, String> = emptyMap(),
    ): ByteArray {
        val (code, resp) = sendRaw("POST", url, body, contentType, readTimeoutMs, maxResp, extraHeaders)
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
    ): Pair<Int, ByteArray> {
        val gateways = OhttpRoutingPolicy.resolveGatewaysForTarget(
            targetUrl = url,
            configuredRelayUrls = routingUrls,
            explicitGatewayUrl = ohttpGatewayUrl,
            autoTwoHopEnabled = autoTwoHopOhttp,
        )
        if (gateways.isNotEmpty()) {
            return sendViaOhttpPool(gateways, method, url, body, contentType, readTimeoutMs, maxResp, extraHeaders)
        }
        return sendRawDirect(method, url, body, contentType, readTimeoutMs, maxResp, extraHeaders)
    }

    private fun sendRawDirect(
        method: String,
        url: String,
        body: ByteArray?,
        contentType: String?,
        readTimeoutMs: Int = 10_000,
        maxResp: Int = MAX_JSON_BYTES,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Pair<Int, ByteArray> {
        val conn = openDirectConnection(url).apply {
            requestMethod = method
            connectTimeout = connectTimeoutFor(url)
            readTimeout = readTimeoutMs
            useCaches = false
            instanceFollowRedirects = false
            if (contentType != null) setRequestProperty("Content-Type", contentType)
            extraHeaders.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                setFixedLengthStreamingMode(body.size)
            }
        }
        return try {
            if (body != null) {
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.use { readBounded(it, maxResp) } ?: ByteArray(0)
            code to resp
        } catch (t: Throwable) {
            runCatching { conn.disconnect() }
            throw t
        }
    }

    private fun sendViaOhttpPool(
        gateways: List<String>,
        method: String,
        targetUrl: String,
        body: ByteArray?,
        contentType: String?,
        readTimeoutMs: Int,
        maxResp: Int,
        extraHeaders: Map<String, String>,
        onBackupRevision: (Long) -> Unit = {},
    ): Pair<Int, ByteArray> {
        var lastErr: IOException? = null
        for (gw in gateways) {
            try {
                return sendViaOhttp(gw, method, targetUrl, body, contentType, readTimeoutMs, maxResp, extraHeaders, onBackupRevision)
            } catch (err: IOException) {
                lastErr = err
            }
        }
        // Fail closed: never silently downgrade active 2-hop OHTTP routing to direct IP.
        throw lastErr ?: IOException("2-hop OHTTP gateway unavailable")
    }

    /**
     * 2-hop Oblivious HTTP (OHTTP) encapsulation (fail closed; never falls back to direct IP).
     * Encrypts target origin, path, headers & body with ephemeral X25519 + HKDF-SHA256 + ChaCha20-Poly1305.
     */
    private fun sendViaOhttp(
        gatewayOrigin: String,
        method: String,
        targetUrl: String,
        body: ByteArray?,
        contentType: String?,
        readTimeoutMs: Int,
        maxResp: Int,
        extraHeaders: Map<String, String>,
        onBackupRevision: (Long) -> Unit = {},
    ): Pair<Int, ByteArray> {
        val gw = gatewayOrigin.trim().trimEnd('/')
        val keyCfg = cachedOhttpKeys[gw] ?: run {
            val (kCode, kBody) = getRawDirect("$gw/v1/ohttp/key", MAX_JSON_BYTES)
            if (kCode != 200) throw IOException("OHTTP gateway key fetch failed (HTTP $kCode)")
            val parsed = json.decodeFromString<OhttpKeyConfig>(kBody.toString(Charsets.UTF_8))
            if (!parsed.gatewayEnabled || !HEX_64.matches(parsed.publicKeyHex.lowercase())) {
                throw IOException("OHTTP gateway is not enabled or returned an invalid public key")
            }
            cachedOhttpKeys[gw] = parsed
            parsed
        }
        val u = URL(targetUrl)
        val defaultPort = if (u.protocol.equals("https", ignoreCase = true)) 443 else 80
        val portPart = if (u.port > 0 && u.port != defaultPort) ":${u.port}" else ""
        val targetOrigin = "${u.protocol.lowercase()}://${u.host.lowercase()}$portPart"
        val pathWithQuery = buildString {
            append(u.path.ifEmpty { "/" })
            if (!u.query.isNullOrEmpty()) {
                append('?')
                append(u.query)
            }
        }
        val hdrs = JSONObject()
        if (contentType != null) hdrs.put("content-type", contentType)
        extraHeaders.forEach { (k, v) -> hdrs.put(k.lowercase(), v) }
        val innerJson = JSONObject()
            .put("target_origin", targetOrigin)
            .put("method", method)
            .put("path", pathWithQuery)
            .put("headers", hdrs)
            .put(
                "body_b64",
                if (body != null && body.isNotEmpty()) {
                    android.util.Base64.encodeToString(body, android.util.Base64.NO_WRAP)
                } else "",
            )
            .toString()
            .toByteArray(Charsets.UTF_8)

        val gwPub = keyCfg.publicKeyHex.lowercase().hexToBytes()
        val ephPriv = X25519.generatePrivateKey()
        val ephPub = X25519.publicFromPrivate(ephPriv)
        val shared = X25519.scalarMult(ephPriv, gwPub)
        try {
            if (X25519.isAllZero(shared)) throw IOException("OHTTP rejected low-order gateway key")
            val salt = ephPub + gwPub
            val reqKey = RecoveryBackupCrypto.hkdfSha256(shared, salt, "haydn.ohttp.req.v1".encodeToByteArray(), 32)
            val respKey = RecoveryBackupCrypto.hkdfSha256(shared, salt, "haydn.ohttp.resp.v1".encodeToByteArray(), 32)
            try {
                val reqNonce = PlatformCrypto.randomBytes(12)
                val aad = keyCfg.keyId.toByteArray(Charsets.UTF_8)
                val reqCt = chacha20Poly1305Encrypt(reqKey, reqNonce, innerJson, aad)
                val envBody = JSONObject()
                    .put("v", 1)
                    .put("key_id", keyCfg.keyId)
                    .put("epk", ephPub.toHexLower())
                    .put("ct", (reqNonce + reqCt).toHexLower())
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                val (gwCode, gwResp) = sendRawDirect(
                    method = "POST",
                    url = "$gw/v1/ohttp",
                    body = envBody,
                    contentType = "application/json",
                    readTimeoutMs = readTimeoutMs + 5_000,
                    maxResp = maxResp / 3 * 8 + 64 * 1024, // The reply is base64 inside hex.
                )
                if (gwCode != 200) {
                    if (gwCode == 400) cachedOhttpKeys.remove(gw) // Key may have rotated
                    throw IOException("OHTTP gateway forward failed (HTTP $gwCode)")
                }
                val respEnv = JSONObject(gwResp.toString(Charsets.UTF_8))
                val respCombined = respEnv.getString("ct").hexToBytes()
                if (respCombined.size <= 28) throw IOException("Malformed OHTTP response")
                val respNonce = respCombined.copyOfRange(0, 12)
                val respCiphertext = respCombined.copyOfRange(12, respCombined.size)
                val respPlain = chacha20Poly1305Decrypt(respKey, respNonce, respCiphertext, aad)
                val innerResp = JSONObject(respPlain.toString(Charsets.UTF_8))
                val status = innerResp.getInt("status")
                innerResp.optLong("backup_revision").takeIf { it > 0L }?.let(onBackupRevision)
                val bodyB64 = innerResp.optString("body_b64", "")
                val decodedBody = if (bodyB64.isNotEmpty()) {
                    android.util.Base64.decode(bodyB64, android.util.Base64.DEFAULT)
                } else ByteArray(0)
                if (decodedBody.size > maxResp) throw IOException("OHTTP inner response exceeded ceiling")
                return status to decodedBody
            } finally {
                reqKey.fill(0)
                respKey.fill(0)
            }
        } finally {
            ephPriv.fill(0)
            shared.fill(0)
        }
    }

    private fun chacha20Poly1305Encrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        plaintext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance("ChaCha20-Poly1305")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "ChaCha20"), IvParameterSpec(nonce12))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    private fun chacha20Poly1305Decrypt(
        key32: ByteArray,
        nonce12: ByteArray,
        ciphertextAndTag: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        val cipher = Cipher.getInstance("ChaCha20-Poly1305")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32, "ChaCha20"), IvParameterSpec(nonce12))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(ciphertextAndTag)
    }

    private fun readBounded(stream: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) throw IOException("Relay response exceeded $maxBytes byte ceiling")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
