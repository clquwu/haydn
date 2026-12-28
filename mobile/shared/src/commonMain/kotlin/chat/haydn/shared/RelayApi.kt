package chat.haydn.shared

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class RelayServicesHealth(
    // Audit R7-L08: default missing capability flags to false (unavailable) instead of optimistically true!
    val edge: Boolean = false,
    /** Accounts and usernames. Servers from before December 2026 call it `quil_anchor`. */
    @SerialName("accounts") @JsonNames("quil_anchor") val quilAnchor: Boolean = false,
    val sia: Boolean = false,
    val turn: Boolean = false,
    val wake: Boolean = false,
)

@Serializable
data class RelayHealth(
    val ok: Boolean = false,
    val operator: String = "",
    val deployment: String = "",
    val version: String = "",
    @SerialName("maintenance_failures") val maintenanceFailures: Long = 0L,
    @SerialName("last_maintenance_ok_ms") val lastMaintenanceOkMs: Long = 0L,
    val services: RelayServicesHealth = RelayServicesHealth(),
)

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
    val proxied: Boolean = true,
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
    @SerialName("creator_display_name") val creatorDisplayName: String,
    @SerialName("creator_offer_json") val creatorOfferJson: String,
    val status: String,
    @SerialName("expires_at_ms") val expiresAtMs: Long,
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

@Serializable
data class PendingInviteRequest(
    val token: String,
    @SerialName("joiner_account") val joinerAccount: String,
    @SerialName("joiner_display_name") val joinerDisplayName: String,
    @SerialName("intro_text") val introText: String = "",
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
    data class RateLimited(val originOperatorUrl: String) : HandleSubmitResult()
}

@Serializable
data class ExactHandleLookup(
    val handle: String,
    @SerialName("account_id") val accountId: String,
    @SerialName("display_name") val displayName: String,
    @SerialName("sealed_intro_pubkey_hex") val sealedIntroPubkeyHex: String = "",
    @SerialName("sealed_intro_proof_json") val sealedIntroProofJson: String = "",
    val originOperatorUrl: String = "",
)

@Serializable
data class PendingHandleRequest(
    val id: Long,
    val handle: String,
    @SerialName("sender_account") val senderAccount: String,
    @SerialName("sender_display_name") val senderDisplayName: String,
    @SerialName("intro_text") val introText: String,
    @SerialName("sealed_request_json") val sealedRequestJson: String = "",
    @SerialName("intro_proof_json") val introProofJson: String = "",
    @SerialName("client_request_id") val clientRequestId: String = "",
    @SerialName("created_at_ms") val createdAtMs: Long,
    val originOperatorUrl: String = "",
    /** From what only this phone can read, and never from the server. */
    val setup: SetupOffer? = null,
)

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

/**
 * Multi-operator relay client contract (`commonMain`, zero cookies, zero redirects,
 * operator-scoped `X-Haydn-Proof` per attempt, strict origin pinning on stateful flows).
 */
interface HaydnRelayApi {
    val operatorUrls: List<String>

    suspend fun health(operatorUrl: String, expectedDeploymentHex: String? = null): RelayHealth
    suspend fun exchangeDelivery(requestBytes: ByteArray): ByteArray
    suspend fun registerDeliveryGroup(
        serviceConfigBytes: ByteArray,
        ownerBindingB64: String,
        ownerGroupSigForOrigin: (originAuthority: String) -> String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    )
    /** Audit Codex R11-M03: explicit owner cleanup for abandoned never-finalized delivery group. */
    suspend fun deleteUnfinalizedDeliveryGroup(
        groupIdHex: String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ): Boolean

    suspend fun publishAccountStatement(
        accountIdHex: String,
        statementJson: String,
        requireAllOperators: Boolean = false,
        /** With [requireAllOperators]: a server that can't be reached doesn't count while at least half of them accept it. */
        allowOutage: Boolean = false,
    )

    suspend fun fetchLatestAccountStatementChecked(
        accountIdHex: String,
        verifier: StatementSignatureVerifier,
        requireAllOperators: Boolean = false,
        /** With [requireAllOperators]: a server that can't be reached doesn't count while at least half of them answer. */
        allowOutage: Boolean = false,
    ): StatementFetchResult

    suspend fun fetchAccountStatementsFromChecked(
        accountIdHex: String,
        fromRevision: Long,
        verifier: StatementSignatureVerifier,
        requireAllOperators: Boolean = false,
        expectedMinRevision: Long = 0L,
        expectedDigestAtMinRev: String? = null,
        /** With [requireAllOperators]: a server that can't be reached doesn't count while at least half of them answer. */
        allowOutage: Boolean = false,
    ): Result<List<String>>

    // Single-use NTRU-sealed private invitations (returns origin operator URL on createInvite — Audit M-10 / R4-H13 / R5-M03)
    suspend fun createInvite(bodyBytes: ByteArray, proofForOp: OperatorProofSigner, strictOperatorUrl: String? = null): String
    suspend fun previewInvite(
        token: String,
        preferredOperatorUrl: String? = null,
        strictOperatorUrl: String? = null,
    ): InvitePreview?
    suspend fun reserveInvite(
        token: String,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ): Pair<Boolean, String>
    suspend fun listInviteRequests(creatorAccount: String, proofForOp: OperatorProofSigner): List<PendingInviteRequest>
    suspend fun listInviteRequestsChecked(
        creatorAccount: String,
        proofForOp: OperatorProofSigner,
        /** Servers outside the user's own list that also hold invites of this account. */
        chatServerUrls: Set<String> = emptySet(),
    ): InboxFetchResult<PendingInviteRequest>
    suspend fun decideInvite(
        token: String,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    )
    suspend fun fetchInviteDecision(
        token: String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ): InviteDecisionResponse?

    // Optional exact-match public handles
    /** Audit Codex R11-H04: returns exact operator origins that confirmed handle registration. */
    suspend fun registerExactHandle(
        handle: String,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
    ): List<String>
    suspend fun lookupExactHandle(handle: String): ExactHandleLookup?
    /** Audit Codex R12-H04: origin-specific handle lookup for reconciling ambiguous PUT outcomes. */
    suspend fun lookupExactHandleOnOperator(handle: String, originUrl: String): ExactHandleLookup?
    /** Audit Neon R13-H02 / Codex R13-H04: authenticated self-discovery of our own published handle by account ID on a specific operator. */
    suspend fun fetchOwnHandleOnOperator(
        accountIdHex: String,
        originUrl: String,
        proofForOp: OperatorProofSigner,
    ): ExactHandleLookup?
    suspend fun deleteExactHandle(handle: String, proofForOp: OperatorProofSigner)
    /** Audit Codex R11-H04: delete handle on explicit target origins (even if removed from active relays), returning (confirmed, failed). */
    suspend fun deleteExactHandleOnOperators(
        handle: String,
        targetOrigins: List<String>,
        proofForOp: OperatorProofSigner,
    ): Pair<Set<String>, Set<String>>
    suspend fun submitHandleRequest(
        handle: String,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ): HandleSubmitResult
    suspend fun listHandleRequests(accountIdHex: String, proofForOp: OperatorProofSigner): List<PendingHandleRequest>
    suspend fun listHandleRequestsChecked(
        accountIdHex: String,
        proofForOp: OperatorProofSigner,
    ): InboxFetchResult<PendingHandleRequest>
    suspend fun decideHandleRequest(
        reqId: Long,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    )
    suspend fun fetchHandleDecision(
        handle: String,
        proofForOp: OperatorProofSigner,
        requestId: String? = null,
        strictOperatorUrl: String? = null,
    ): HandleDecisionResponse?

    // Ephemeral TURN REST credentials from ALL healthy operators
    suspend fun fetchAllTurnCredentials(accountIdHex: String, proofForOp: OperatorProofSigner): List<TurnCredentials>

    // Participant-ACLed & unlinkable capability-token directional enrollment mailboxes + owner RPC bridge
    suspend fun registerMailboxCaps(
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    )
    suspend fun postMailbox(
        channelId: String,
        bodyBytes: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
        mailboxCapTokenHex: String? = null,
    ): Long
    suspend fun pollMailbox(
        channelId: String,
        afterSeq: Long,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
        mailboxCapTokenHex: String? = null,
    ): List<MailboxMessage>

    suspend fun createOwnerRpcSession(
        groupIdHex: String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ): Pair<String, String>
    suspend fun forwardOwnerRpc(
        groupIdHex: String,
        sealedFrame: ByteArray,
        sessionToken: String,
        strictOperatorUrl: String? = null,
    ): ByteArray
    suspend fun pollPendingOwnerRpcs(
        groupIdHex: String,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    ): List<PendingOwnerRpcItem>
    suspend fun replyOwnerRpc(
        groupIdHex: String,
        reqId: Long,
        sealedReply: ByteArray,
        proofForOp: OperatorProofSigner,
        strictOperatorUrl: String? = null,
    )

    // 7-day Sia encrypted media blobs
    suspend fun putEncryptedBlob(
        objectIdHex: String,
        ciphertext: ByteArray,
        proofForOp: OperatorProofSigner,
        mirrorAllHealthy: Boolean = false,
        /** The servers each account in the chat uses for it. Fails only when none of them could fetch the file. */
        recipients: Map<String, Set<String>> = emptyMap(),
    ): StoredFile

    suspend fun getEncryptedBlob(
        objectIdHex: String,
        mirrorOperators: List<String> = emptyList(),
    ): ByteArray?

    suspend fun getEncryptedBlobChecked(
        objectIdHex: String,
        mirrorOperators: List<String> = emptyList(),
        expectedSha256Hex: String? = null,
    ): MediaDownloadResult

    /**
     * The answer of a server that gives out a ticket for reading this file from the Sia nodes, with its address. A server
     * that just failed is only asked [afterFailure]: it may be unable to send the file itself, but still have a ticket.
     */
    suspend fun siaTicket(
        objectIdHex: String,
        mirrorOperators: List<String> = emptyList(),
        afterFailure: Boolean = false,
    ): Pair<String, ByteArray>? = null

    // Layer 2 & 3 zero-knowledge backup slots & owner-only encrypted archive chunks
    suspend fun putBackupSlot(
        slotIdHex: String,
        revision: Long,
        ciphertext: ByteArray,
        proofForOp: OperatorProofSigner,
    ): List<String>

    /** Returns `(revision, opaqueCiphertext)` candidates from reachable operators sorted highest-revision first. */
    suspend fun getBackupSlotCandidates(
        slotIdHex: String,
        proofForOp: OperatorProofSigner,
        /** Called with each server that didn't say whether it has one. */
        onUnreachable: (String) -> Unit = {},
    ): List<Pair<Long, ByteArray>>

    suspend fun deleteBackupSlot(
        slotIdHex: String,
        proofForOp: OperatorProofSigner,
    ): Boolean

    suspend fun putBackupChunk(
        objectIdHex: String,
        ciphertext: ByteArray,
        proofForOp: OperatorProofSigner,
    ): List<String>

    suspend fun getBackupChunk(
        objectIdHex: String,
        proofForOp: OperatorProofSigner,
        onUnreachable: (String) -> Unit = {},
        /** Called with the server that had it. */
        onFound: (String) -> Unit = {},
        /** With this, a server whose copy is damaged counts as unreachable, and the next one is asked. */
        expectedSha256Hex: String? = null,
    ): ByteArray?

    suspend fun deleteBackupChunk(
        objectIdHex: String,
        proofForOp: OperatorProofSigner,
    ): Boolean
}
