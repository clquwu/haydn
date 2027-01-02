package chat.haydn.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class RelayServicesHealth(
    // Audit R7-L08: default missing capability flags to false (unavailable) instead of optimistically true!
    val edge: Boolean = false,
    /** Accounts and usernames. */
    @SerialName("accounts") val quilAnchor: Boolean = false,
    val sia: Boolean = false,
    val turn: Boolean = false,
)

@Serializable
data class RelayHealth(
    val ok: Boolean = false,
    val operator: String = "",
    val deployment: String = "",
    val version: String = "",
    val services: RelayServicesHealth = RelayServicesHealth(),
    val room: String = "",
)

/** What a server still takes. It passes requests on in any case. */
enum class Room {
    FREE,
    /** Smaller shares and harder computing, which the server says when it is asked. */
    TIGHT,
    /** No new files and accounts. Messages go on. */
    FULL,
    /** No messages either. */
    STOPPED;

    companion object {
        fun of(name: String): Room = entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: FREE
    }
}

@Serializable
data class GifSearchItem(
    val id: String,
    val title: String,
    @SerialName("preview_url") val previewUrl: String,
    @SerialName("media_url") val mediaUrl: String,
    val width: Int = 160,
    val height: Int = 160,
    val mime: String = "image/gif",
    /** A tiny JPEG in Base64, to show until the preview is there. */
    val blur: String = "",
)

/** The server refuses a longer search. In UTF-8, where a Chinese character has three. */
const val MAX_GIF_QUERY_BYTES = 128

@Serializable
data class GifSearchResponse(
    val items: List<GifSearchItem> = emptyList(),
    @SerialName("next_pos") val nextPos: String? = null,
    val provider: String = "local",
)

/** Audit R7-M20 / R8-M17: distinguish authoritative missing/expired media from transient unavailability & corruption! */
sealed class MediaDownloadResult {
    data class Ok(val bytes: ByteArray) : MediaDownloadResult()
    data object NotFoundOrExpired : MediaDownloadResult()
    data class Corrupted(val reason: String) : MediaDownloadResult()
    data class Unavailable(val reason: String) : MediaDownloadResult()
}

@Serializable
data class InvitePreview(
    val token: String,
    @SerialName("creator_account") val creatorAccount: String,
    @SerialName("creator_offer_json") val creatorOfferJson: String,
    val status: String,
    @SerialName("expires_at_ms") val expiresAtMs: Long,
    /** From the link. */
    val creatorDisplayName: String = "",
    val originOperatorUrl: String = "",
)

@Serializable
data class InviteDecisionResponse(
    val token: String,
    val status: String,
    @SerialName("decision_payload") val decisionPayload: String? = null,
)

@Serializable
data class HandleDecisionResponse(
    val handle: String,
    val status: String,
    @SerialName("decision_payload") val decisionPayload: String? = null,
)

/** An invite that the user made and that nobody has used yet. */
@Serializable
data class OpenInvite(val token: String, val madeAtMs: Long, val endsAtMs: Long)

@Serializable
data class PendingInviteRequest(
    val token: String,
    @SerialName("joiner_account") val joinerAccount: String,
    /** This and [introText] are from what was sealed, and never from the server. */
    val joinerDisplayName: String = "",
    val introText: String = "",
    @SerialName("sealed_intro_json") val sealedIntroJson: String = "",
    val status: String,
    @SerialName("updated_at_ms") val updatedAtMs: Long,
    val originOperatorUrl: String = "",
)

/**
 * Result of querying AccountStatements across configured operators (Audit H-01, H-02, H-06, R2-H05, R4-H02).
 */
sealed class StatementFetchResult {
    data class Found(val statementJson: String, val revision: Long, val verifiedDigestHex: String) :
        StatementFetchResult()

    data object NotFound : StatementFetchResult()
    data class Divergent(val reason: String) : StatementFetchResult()
    data class NetworkError(val reason: String) : StatementFetchResult()
}

@Serializable
data class MailboxMessage(
    val seq: Long,
    @SerialName("payload_b64") val payloadB64: String,
    @SerialName("created_at_ms") val createdAtMs: Long,
)

@Serializable
data class PendingOwnerRpcItem(
    val id: Long,
    @SerialName("request_b64") val requestB64: String,
)

/** Audit Codex R11-M05: per-origin inbox fetch result so partial operator failures never drop cached items/keys. */
data class InboxFetchResult<T>(
    val items: List<T>,
    val succeededOrigins: Set<String>,
    val failedOrigins: Set<String>,
)

/** Audit Codex R10-M05: typed handle-submission outcome distinguishing Accepted, NotFound (404), and RateLimited (429)! */
sealed class HandleSubmitResult {
    data class Accepted(val originOperatorUrl: String, val requestId: String) : HandleSubmitResult()
    data class NotFound(val originOperatorUrl: String) : HandleSubmitResult()
    data class RateLimited(val originOperatorUrl: String, val why: String? = null) : HandleSubmitResult()
}

@Serializable
data class ExactHandleLookup(
    val handle: String,
    @SerialName("account_id") val accountId: String,
    @SerialName("sealed_intro_pubkey_hex") val sealedIntroPubkeyHex: String = "",
    @SerialName("sealed_intro_proof_json") val sealedIntroProofJson: String = "",
    val originOperatorUrl: String = "",
)

@Serializable
data class PendingHandleRequest(
    val id: Long,
    val handle: String,
    @SerialName("sender_account") val senderAccount: String,
    /** This, [introText] and what follows [originOperatorUrl] are from what only this phone can read, and never from the server. */
    val senderDisplayName: String = "",
    val introText: String = "",
    @SerialName("sealed_request_json") val sealedRequestJson: String = "",
    @SerialName("intro_proof_json") val introProofJson: String = "",
    @SerialName("client_request_id") val clientRequestId: String = "",
    @SerialName("created_at_ms") val createdAtMs: Long,
    val originOperatorUrl: String = "",
    val setup: SetupOffer? = null,
    /** Who the server knows [senderAccount] as, and what the chat needs. */
    val askedBy: String = "",
    val peer: ChatPeer? = null,
) {
    /** The account that signed the request. */
    val asker: String get() = askedBy.ifEmpty { senderAccount }
}

/**
 * Per-origin Falcon `RequestProof` signer callback (Audit R3-H01 / H-05 / R4-M04):
 * binds every proof to `/origin/<clientKnownHost[:port]><routeTarget>` derived strictly from
 * the client's TLS-authenticated URL (NEVER from server-reported `/v1/health`), with a fresh
 * nonce on every HTTP attempt.
 */
typealias OperatorProofSigner = (originAuthority: String) -> String

/**
 * Cryptographic AccountStatement verifier callback returning canonical statement digest hex
 * (Audit Neon H-06 / Codex R2-H05). Throws if Falcon root signature is invalid.
 */
typealias StatementSignatureVerifier = (accountIdHex: String, statementJson: String) -> String
