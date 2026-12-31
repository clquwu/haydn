package chat.haydn.shared

import org.json.JSONObject
import java.io.IOException

/** Audit R8-M24 / Codex R9-M05: structured SDK introduction slot state including exact receipt & retired status! */
internal data class NativeIntroSlotState(
    val slot: Int,
    val offerIdHex: String,
    val stateKind: String, // "offered" | "received" | "retired"
    val receiptHex: String?,
    val acknowledged: Boolean,
)

internal fun AndroidHaydnBetaController.queryNativeIntroductionSlotStates(me: ChatAccount): Map<Int, NativeIntroSlotState> {
    return withAccount(me) { acct ->
        val reply = decodeOk(
            acct.call(
                JSONObject()
                    .put("op", "introductions")
                    .put("statement", JSONObject(me.statementJson))
                    .put("command", JSONObject().put("action", "slots"))
                    .toString()
                    .toByteArray(Charsets.UTF_8),
            ),
        )
        val arr = reply.optJSONArray("slots") ?: return@withAccount emptyMap()
        buildMap {
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val slot = obj.optInt("slot", -1)
                val id = obj.optString("id", "")
                val stateObj = obj.optJSONObject("state")
                val stateKind = stateObj?.optString("state", "offered") ?: "offered"
                val receiptHex = if (stateObj != null && !stateObj.isNull("receipt")) {
                    stateObj.optString("receipt", "").ifEmpty { null }
                } else null
                val acked = obj.optBoolean("acknowledged", false)
                if (slot >= 0 && id.isNotEmpty()) {
                    put(
                        slot,
                        NativeIntroSlotState(
                            slot = slot,
                            offerIdHex = id,
                            stateKind = stateKind,
                            receiptHex = receiptHex,
                            acknowledged = acked,
                        ),
                    )
                }
            }
        }
    }
}

/**
 * Audit H-01 & M-06: verify conversation is active, unfenced, not key-changed, AND strictly
 * refresh BOTH local and peer AccountStatements before allowing any new encryption or upload.
 */
internal suspend fun AndroidHaydnBetaController.ensureConversationAuthorizedForSend(conversationId: String): ConversationCryptoMeta {
    val meta = ensureConversationLocallySendable(conversationId)
    // Fail closed on network/divergence error during statement refresh!
    refreshStatementsStrict(meta.peerAccountIdHex)
    // Re-check after refresh in case a revocation just tripped the egress fence!
    return ensureConversationLocallySendable(conversationId)
}

/** The same for calls and files in a private chat, which go on without servers where messages do. */
internal suspend fun AndroidHaydnBetaController.ensureAuthorizedForCall(conversationId: String): ConversationCryptoMeta {
    val meta = ensureConversationLocallySendable(conversationId)
    if (!areAccountsChecked(meta)) throw IOException("Can't check the accounts of this chat now")
    // It may have found out just now that a device was removed.
    return ensureConversationLocallySendable(conversationId)
}

internal data class PreparedIntroOffer(
    val offerJson: String,
    val offerSha256: String,
    val slot: Int,
    val offerIdHex: String,
)

/**
 * Audit R2-M01, R3-H04, R5-M10 + Perf optimization:
 * Request introduction offers incrementally (`count = 1..16`) so creating an invite generates
 * ONLY ONE post-quantum NTRU+Falcon offer (~16x faster than generating all 16 slots upfront!)
 * while still utilizing all 16 `INTRODUCTION_SLOTS` as prior slots become published/occupied.
 */
internal fun AndroidHaydnBetaController.prepareIntroductionOffer(me: ChatAccount): PreparedIntroOffer {
    val stmtObj = JSONObject(me.statementJson)
    return withAccount(me) { acct ->
        var selected: JSONObject? = null
        for (count in 1..16) {
            val cmd = JSONObject()
                .put("op", "introductions")
                .put("statement", stmtObj)
                .put(
                    "command",
                    JSONObject().put("action", "offers_to_publish").put("count", count),
                )
                .toString()
                .toByteArray(Charsets.UTF_8)
            val reply = decodeOk(acct.call(cmd))
            val offers = reply.getJSONArray("offers")
            if (offers.length() > 0) {
                selected = offers.getJSONObject(0)
                break
            }
        }
        val first = requireNotNull(selected) { "No introduction offer slot available" }
        val offerObj = first.getJSONObject("offer")
        val offerStr = offerObj.toString()
        val offerId = first.getString("id")
        val slot = first.getInt("slot")
        val sha = PlatformCrypto.sha256(offerStr.toByteArray(Charsets.UTF_8)).toHexLower()
        PreparedIntroOffer(
            offerJson = offerStr,
            offerSha256 = sha,
            slot = slot,
            offerIdHex = offerId,
        )
    }
}

internal fun AndroidHaydnBetaController.markIntroductionOfferPublished(slot: Int, offerIdHex: String, me: ChatAccount) {
    val stmtJson = me.statementJson
    withAccount(me) { acct ->
        decodeOk(
            acct.call(
                JSONObject()
                    .put("op", "introductions")
                    .put("statement", JSONObject(stmtJson))
                    .put(
                        "command",
                        JSONObject().put("action", "published").put("slot", slot).put("offer", offerIdHex),
                    )
                    .toString()
                    .toByteArray(Charsets.UTF_8),
            ),
        )
    }
}

/** Returns `(envelopeJson, receiptHex)` with expiry strictly bounded by `offer.expires` (Audit R2-M01). */
internal fun AndroidHaydnBetaController.sealIntroductionEnvelopeJson(
    recipientStatementJson: String,
    offerJson: String,
    introPlaintext: String,
    expiresSecs: Long,
    me: ChatAccount,
): Pair<String, String> {
    val opId = PlatformCrypto.randomBytes(32).toHexLower()
    return withAccount(me) { acct ->
        val cmd = JSONObject()
            .put("op", "introductions")
            .put("statement", JSONObject(me.statementJson))
            .put(
                "command",
                JSONObject()
                    .put("action", "send")
                    .put("recipient", JSONObject(recipientStatementJson))
                    .put("offer", JSONObject(offerJson))
                    .put("operation", opId)
                    .put("expires", expiresSecs)
                    .put("body", introPlaintext.toByteArray(Charsets.UTF_8).toHexLower()),
            )
            .toString()
            .toByteArray(Charsets.UTF_8)
        val res = decodeOk(acct.call(cmd))
        res.getJSONObject("envelope").toString() to res.getString("receipt")
    }
}

internal data class OpenedIntro(
    val bodyText: String,
    val senderAccount: String,
    val receiptHex: String,
)

internal fun AndroidHaydnBetaController.openIntroductionEnvelopeJson(
    senderStatementJson: String,
    envelopeJson: String,
    me: ChatAccount,
): OpenedIntro {
    return withAccount(me) { acct ->
        val cmd = JSONObject()
            .put("op", "introductions")
            .put("statement", JSONObject(me.statementJson))
            .put(
                "command",
                JSONObject()
                    .put("action", "receive")
                    .put("sender", JSONObject(senderStatementJson))
                    .put("envelope", JSONObject(envelopeJson))
                    .put("receipt", JSONObject.NULL),
            )
            .toString()
            .toByteArray(Charsets.UTF_8)
        val opened = decodeOk(acct.call(cmd))
        val stateObj = opened.getJSONObject("state")
        require(stateObj.optString("state") == "received") { "Unexpected introduction state" }
        val senderAcct = stateObj.getString("sender")
        val receipt = stateObj.getString("receipt")
        val bodyText = opened.getString("body").hexToBytes().toString(Charsets.UTF_8)
        OpenedIntro(bodyText = bodyText, senderAccount = senderAcct, receiptHex = receipt)
    }
}

/** Audit Codex R9-M05: reopen an already-received introduction from native SDK storage after an interrupted commit! */
internal fun AndroidHaydnBetaController.reopenPendingIntroductionJson(slot: Int, receiptHex: String, me: ChatAccount): OpenedIntro {
    return withAccount(me) { acct ->
        val cmd = JSONObject()
            .put("op", "introductions")
            .put("statement", JSONObject(me.statementJson))
            .put(
                "command",
                JSONObject()
                    .put("action", "pending")
                    .put("slot", slot)
                    .put("receipt", receiptHex),
            )
            .toString()
            .toByteArray(Charsets.UTF_8)
        val opened = decodeOk(acct.call(cmd))
        val stateObj = opened.getJSONObject("state")
        require(stateObj.optString("state") == "received") { "Unexpected pending introduction state" }
        val senderAcct = stateObj.getString("sender")
        val receipt = stateObj.getString("receipt")
        val bodyText = opened.getString("body").hexToBytes().toString(Charsets.UTF_8)
        OpenedIntro(bodyText = bodyText, senderAccount = senderAcct, receiptHex = receipt)
    }
}


internal data class ParsedInviteLink(
    val token: String,
    val accountPin: String?,
    val offerSha256Pin: String?,
    val strictOriginUrl: String?,
    val creatorDisplayName: String? = null,
    /** Who made the invite. [accountPin] is only their account for this chat. */
    val realAccount: String = "",
)

/** Names the account behind the one in the link. An app that doesn't know this must not go on without it. */
internal const val REAL_ACCOUNT_PART = "!w"

/** Newer apps may add parts to a link. One that starts with "!" changes what the link means, so it can't be skipped. */
private fun skipUnknownPart(name: String) =
    require(!name.startsWith("!")) { "This link needs a newer version of Haydn." }

internal fun AndroidHaydnBetaController.parseInviteLinkPins(
    input: String,
    requirePins: Boolean = true,
    allowServer: String? = null,
): ParsedInviteLink {
    val raw = input.trim()
    var accountPin: String? = null
    var offerSha256Pin: String? = null
    var creatorDisplayName: String? = null
    var realAccount = ""
    val beforeFrag = if (raw.contains('#')) {
        val frag = raw.substringAfter('#')
        require(frag.isNotBlank()) { "Invite link fragment is empty. Refusing unpinned invite." }
        for (part in frag.split('&')) {
            val kv = part.split('=', limit = 2)
            require(kv.size == 2) { "Malformed invite link pin parameter." }
            val k = kv[0].lowercase()
            val rawVal = kv[1]
            val v = rawVal.lowercase()
            when (k) {
                "a" -> {
                    require(Regex("^[0-9a-f]{64}$").matches(v)) { "Invalid account pin in invite link." }
                    require(accountPin == null) { "Duplicate account pin in invite link." }
                    accountPin = v
                }
                REAL_ACCOUNT_PART -> {
                    require(Regex("^[0-9a-f]{64}$").matches(v)) { "Invalid account in invite link." }
                    require(realAccount.isEmpty()) { "Duplicate account in invite link." }
                    realAccount = v
                }
                "o" -> {
                    require(Regex("^[0-9a-f]{64}$").matches(v)) { "Invalid offer commitment pin in invite link." }
                    require(offerSha256Pin == null) { "Duplicate offer commitment pin in invite link." }
                    offerSha256Pin = v
                }
                "n" -> {
                    require(creatorDisplayName == null) { "Duplicate creator display name in invite link." }
                    creatorDisplayName = SealedIntroCrypto.decodeFragmentName(rawVal)
                }
                else -> skipUnknownPart(k)
            }
        }
        raw.substringBefore('#')
    } else {
        raw
    }
    // Audit R4-H13 / R5-M03: extract explicit origin from either `haydn://invite/<token>?r=<origin>`
    // or `http(s)://<origin>/i/<token>`, and REQUIRE it matches a configured operator URL (fail closed)!
    val beforeQuery = beforeFrag.substringBefore('?')
    val queryPart = if (beforeFrag.contains('?')) beforeFrag.substringAfter('?') else null
    val isWebLink = beforeQuery.startsWith("https://", ignoreCase = true) || beforeQuery.startsWith("http://", ignoreCase = true)
    val explicitOriginRaw: String? = when {
        isWebLink || beforeQuery.startsWith("haydn://", ignoreCase = true) -> {
            var relayParam: String? = null
            if (!queryPart.isNullOrBlank()) {
                for (part in queryPart.split('&')) {
                    val kv = part.split('=', limit = 2)
                    require(kv.size == 2) { "Malformed invite link query parameter." }
                    when (kv[0].lowercase()) {
                        "r" -> {
                            require(relayParam == null) { "Duplicate relay origin in invite link." }
                            relayParam = try {
                                java.net.URLDecoder.decode(kv[1], "UTF-8")
                            } catch (_: Throwable) {
                                throw IllegalArgumentException("Malformed relay origin in invite link.")
                            }
                        }
                        else -> skipUnknownPart(kv[0])
                    }
                }
            }
            // A page on another server can show the invite too.
            relayParam ?: beforeQuery.takeIf { isWebLink }
        }
        else -> null
    }
    val strictOriginUrl = if (explicitOriginRaw != null) {
        val u = try {
            java.net.URL(explicitOriginRaw)
        } catch (_: Throwable) {
            throw IllegalArgumentException("Malformed invite link URL.")
        }
        val scheme = u.protocol.lowercase()
        require(scheme == "https" || scheme == "http") { "Unsupported invite link relay scheme." }
        val host = u.host.lowercase()
        val port = u.port
        val defaultPort = if (scheme == "https") 443 else 80
        val candidate = if (port > 0 && port != defaultPort) "$scheme://$host:$port" else "$scheme://$host"
        (bundle.appState.relayUrls + bundle.chatServers())
            .firstOrNull { it.trim().trimEnd('/').equals(candidate, ignoreCase = true) }
            ?.trim()
            ?.trimEnd('/')
            ?: run {
                val server = requireNotNull(canonicalizeOperatorOriginUrl(candidate, allowLanHttp = testBuild)) {
                    "The server in this invite link can't be used."
                }
                // Contacting it shows it an IP address, so the user decides first.
                if (server != allowServer) throw OtherServerException(server)
                server
            }
    } else null
    val token = beforeQuery.substringAfterLast('/').lowercase()
    require(Regex("^[0-9a-f]{32}$").matches(token)) {
        "Invite code must be a valid 32-character hexadecimal code."
    }
    if (requirePins) {
        require(accountPin != null && offerSha256Pin != null && realAccount.isNotEmpty()) {
            "Full invite link with identity & offer pins (#a=...&o=...&$REAL_ACCOUNT_PART=...) is required for private invitations."
        }
    }
    require(realAccount.isEmpty() || realAccount != accountPin) { "Invalid account in invite link." }
    return ParsedInviteLink(token, accountPin, offerSha256Pin, strictOriginUrl, creatorDisplayName, realAccount)
}

