package chat.haydn.shared

import android.content.Context
import android.system.Os
import android.system.OsConstants
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.coppice.client.CoppiceKeyProvider
import org.coppice.client.CoppiceKeyStore
import org.coppice.client.CoppiceStorage
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * Persisted encrypted application projection + Coppice coordination metadata.
 * Stored as immutable per-generation AES-256-GCM ciphertext files (`state.g<gen>.enc`) strictly
 * under Android `noBackupFilesDir`, serialized under a cross-process `FileChannel.lock()` (`state.lock`),
 * with keys and monotonic witness sealed inside [CoppiceKeyStore] (`AndroidKeyStore` API 28+).
 *
 * Security hardening (Audits C-01..H-11, R2..R4-H06, H-07, H-08):
 * - NEVER stores 24-word BIP39 recovery phrases in `state.*.enc`.
 * - Immutable generation files (`state.g<gen>.enc`) are written & fsynced BEFORE advancing the
 *   Keystore witness CAS (`generation|sha256`), and older generation files are pruned ONLY AFTER
 *   the witness CAS commits — so a losing stale writer can NEVER overwrite committed ciphertext (H-06)!
 * - Rejects stale input generations explicitly (`bundle.generation == lastCommittedGeneration`)!
 * - Fresh [CoppiceKeyStore] instances are created after namespace erasure so cached unwrapped keys
 *   from an erased namespace are NEVER reused (H-07)!
 * - Recovery phrase storage is bound strictly to `accountIdHex` (H-08)!
 */
/** Audit Codex R11-H01 / R11-M06: thrown when a Keystore witness CAS threw or succeeded before readback verification failed. */
class UncertainWitnessCommitException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** Audit Codex R11-H04: durable per-operator public handle publication binding. */
@Serializable
data class PublishedHandleBinding(
    val handle: String,
    val originOperatorUrl: String,
    val publishedAtMs: Long = 0L,
)

/** Audit Codex R11-H04: durable per-operator handle removal obligation retried across relay changes & restores. */
@Serializable
data class PendingHandleRemoval(
    val handle: String,
    val originOperatorUrl: String,
    val requestedAtMs: Long = 0L,
)

@Serializable
data class PendingOutgoingInvite(
    val token: String,
    val creatorAccount: String,
    val creatorDisplayName: String,
    val creatorOfferSha256: String,
    val introReceiptHex: String,
    val originOperatorUrl: String = "",
    /** Audit R7-H05: persisted BEFORE network reservation so ambiguous HTTP failures retry idempotently! */
    val sealedIntroJson: String,
    val submitted: Boolean = false,
    /** Audit Codex R9-M03: persisted invite expiry so expired submitted invites stop polling indefinitely! */
    val expiresAtMs: Long,
    val setup: OfferedSetup? = null,
    /** The user's account in this chat, see [ChatAccount]. */
    val me: ChatAccount,
    /** Who made the invite. [creatorAccount] is their account for this chat. */
    val creatorReal: String,
    val replyKeyHex: String,
    /** The old chat that goes on with it, see [lookForNewPhones]. */
    val again: String = "",
    /** When the user asked. The invite itself can be days older. */
    val requestedAtMs: Long = 0L,
)

@Serializable
data class HeldInviteRequest(
    val token: String,
    val introText: String,
    val creatorAccount: String,
    val offerSha256: String,
    val strictOriginUrl: String?,
    val notBeforeSecs: Long,
    val expiresAtMs: Long,
    val creatorName: String = "",
    val creatorReal: String,
)

@Serializable
data class PendingOutgoingHandleRequest(
    val handle: String,
    val targetAccount: String,
    val targetDisplayName: String,
    val requestId: String,
    val originOperatorUrl: String = "",
    val createdAtMs: Long,
    /** Audit R8-M03: persist immutable intro text + signed DeviceDocument proof so unsubmitted requests auto-retry! */
    val introText: String = "",
    val sealedRequestJson: String = "",
    val introProofJson: String = "",
    val submitted: Boolean = false,
    /** Audit Neon R9-L03: bounded retry backoff timestamp for rate-limited (429) handle submissions. */
    val retryAfterMs: Long = 0L,
    val setup: OfferedSetup? = null,
    /** Only asks. The server sees who is asked, so the chat itself gets another account. */
    val askedBy: ChatAccount,
    /** The user's account in the chat. */
    val me: ChatAccount,
    val replyKeyHex: String,
)

/** Audit R5-H06 / Codex R12-H03: durable pending owner acceptance decision (with scope & owner key for anchor renewal on delayed replay!). */
@Serializable
data class PendingOwnerDecision(
    val key: String, // "invite:<token>" or "handle:<origin>:<reqId>"
    val groupIdHex: String,
    val ownerNamespace: String,
    val isHandleFlow: Boolean,
    val inviteToken: String = "",
    val handleReqId: Long = 0L,
    val originOperatorUrl: String = "",
    val decisionPayloadJson: String,
    val ownerPublicKeyHex: String = "",
    val decisionScopeHex: String = "",
    /** What an answer to a request by username is sealed with, see [sendHandleAnswer]. */
    val replyKeyHex: String = "",
)

/** Audit R7-H03 / Codex R13-H02 / Codex R15-H02: explicit durable restore lifecycle phases including restartable REVOKED_CLEANUP & SUPERSEDED_CLEANUP! */
@Serializable
enum class RestorePhase {
    PUBLISHING,
    CONFIRMED,
    OBSERVED,
    PROMOTED,
    REVOKED_CLEANUP,
    /** Audit Codex R15-H02: superseded unsubmitted proposal cleaned up while durably preserving the agreed remote checkpoint for replacement restore continuity! */
    SUPERSEDED_CLEANUP,
}

/** Audit R5-H07 / R7-H01 / R7-H03 / R8-H04 / R8-M01: durable onboarding/restore transaction stored as an encrypted immutable file with a tiny Keystore witness! */
@Serializable
data class PendingRestoreTransaction(
    val txId: String,
    val txGeneration: Long = 1L,
    val phase: RestorePhase,
    /** Audit R8-M01: true when journaling fresh account creation before rev-1 publication. */
    val isFreshCreate: Boolean = false,
    /** Audit Neon R9-H01 / Codex R9-H03: remote publication confirmation tracked INDEPENDENTLY of RestorePhase! */
    val publicationConfirmed: Boolean = false,
    val stagedNamespace: String,
    val accountIdHex: String,
    val deviceIdHex: String,
    val displayName: String,
    val statementJson: String,
    val expectedRevision: Long,
    val expectedDigestHex: String,
    val relayUrls: List<String>,
    /** Null in one from before this was saved. */
    val socks5ProxyAddress: String? = null,
    /** Audit Codex R9-M08: prior donor operator URLs preserved when restore relay URLs change mid-transaction. */
    val previousRelayUrls: List<String> = emptyList(),
    val revokeOtherDevices: Boolean,
    val wasLockedOrCorrupted: Boolean,
    /** Audit Neon/Codex R13-H01: durable ordered consecutive statement chain [rev_N..rev_M] awaiting native observe! */
    val pendingObserveStatements: List<String> = emptyList(),
    /** Audit Codex R15-H02: durably preserved agreed remote checkpoint across superseded-restore cleanup & replacement onboarding! */
    val agreedRemoteRevision: Long = 0L,
    val agreedRemoteDigestHex: String = "",
    val agreedRemoteStatementJson: String = "",
    val agreedOperatorUrls: List<String> = emptyList(),
    /** Explicit opt-in only for an interrupted fresh account creation. */
    val publicUsername: String? = null,
    /** The user also entered an invite. It isn't kept, so if this is interrupted they have to open it again. */
    val withInvite: Boolean = false,
    /** Both backup keys. Only the 24 words could bring them back, and a storage that is wiped loses the others. */
    val backupKeysHex: String,
    /** See [PersistedBetaBundle.accountLockHex]. */
    val accountLockHex: String,
)

/** Audit R7-M04 / R8-H06 / Codex R9-M02: durable pre-registration & native-endpoint intent so interrupted acceptance resumes cleanly! */
@Serializable
data class PendingGroupRegistration(
    val key: String, // "invite:<token>" or "handle:<origin>:<reqId>"
    val groupIdHex: String,
    val ownerNamespace: String,
    val ownerPublicKeyHex: String,
    val ownerContactHex: String,
    val bootstrapHex: String,
    val originOperatorUrl: String,
    val peerAccount: String,
    val registeredOnRelay: Boolean = false,
    val stage: String = "owner_created", // "owner_created" | "registered" | "endpoint_ready"
    val endpointAttempt: Int = 0,
    val myMemberIdHex: String = "",
    val myOfferHex: String = "",
    val myBindingJson: String = "",
    /** Audit Codex R11-M03: creation timestamp for safe abandoned never-activated registration cleanup. */
    val createdAtMs: Long,
    /** What was uploaded so far is on these nodes, so it has to go on there. */
    val route: QuilibriumRoute? = null,
    val me: ChatAccount,
)

@Serializable
data class VerifiedIntroductionRecord(
    val token: String,
    val senderAccount: String,
    val senderDisplayName: String,
    val introText: String,
    val receiptHex: String,
    val offerSha256: String,
    val offerIdHex: String? = null,
    val originOperatorUrl: String = "",
    val setup: SetupOffer? = null,
    /** Who [senderAccount] is in this chat. */
    val peer: ChatPeer,
)

@Serializable
data class PublishedInviteOfferMeta(
    val token: String,
    val offerSha256: String,
    val slot: Int,
    val offerIdHex: String,
    val originOperatorUrl: String = "",
    val expiresAtMs: Long = 0L,
    val me: ChatAccount,
    /** The old chat that it is for, see [offerAgain]. Empty for one that the user made. */
    val again: String = "",
)

@Serializable
data class PersistedOutboxDraft(
    val sequence: Long,
    val eventIdHex: String,
    val eventBytesB64: String,
    val status: String, // "queued" | "prepared" | "uploaded" | "quarantined" | "abandoned"
    val coppiceMessageIdHex: String? = null,
    val quarantineReason: String? = null,
    /** From then on the event isn't kept here any longer than it has to be. */
    val expiresAtMs: Long? = null,
    /** Its number in the chat. 0 for what nobody would miss, and for one that is sent again. See [MessageCounts]. */
    val number: Long = 0,
    /** First to the other server of the chat, because the usual one may have lost something. */
    val otherWay: Boolean = false,
)

@Serializable
data class VerifiedContactRecord(
    val meAccountIdHex: String,
    val peerAccountIdHex: String,
    val safetyCode: String,
    /** The phone that the chat was with. The code only stands for the account, so a new phone has to be checked again. */
    val device: String = "",
)

internal enum class CheckedBefore { NEVER, SAME_PHONE, OTHER_PHONE }

/** Whether the user checked the security code of [account], and if the phone was [device] then. */
internal fun PersistedBetaBundle.checkedBefore(account: String, device: String): CheckedBefore {
    val record = verifiedContacts[account]?.takeIf { it.meAccountIdHex == appState.meAccountIdHex && it.safetyCode == SafetyCode.compute(it.meAccountIdHex, account) }
    return when {
        record == null -> CheckedBefore.NEVER
        record.device.isNotEmpty() && record.device.equals(device, ignoreCase = true) -> CheckedBefore.SAME_PHONE
        else -> CheckedBefore.OTHER_PHONE
    }
}

/** See [RecoveryContactEntry.maker], [RecoveryContactEntry.makerPhone], [RecoveryContactEntry.letterbox] and [RecoveryContactEntry.goesOn]. */
@Serializable
data class RestoredChat(
    val maker: String = "", val makerPhone: String = "", val letterbox: String = "",
    /** Until the chat goes on. Null if it ended before. */
    val goesOn: GoesOn? = null,
    /** The secret of the chat's account in base64, until there are [keys]. */
    val opened: String = "",
    /** The same account with keys of this phone, once its servers gave the last device list. */
    val keys: ChatAccount? = null,
    /** When it was restored, or 0 if it doesn't go on here, and when this phone looks for a new phone of the other person. */
    val sinceMs: Long = 0,
    val askAtMs: Long = 0,
)

/** Every record of the user's own account from the first on. A new server takes nothing less, and the old ones may be gone. */
@Serializable
data class OwnHistory(val accountIdHex: String = "", val statements: List<String> = emptyList()) {
    /** With [latest], which has number [revision]. Null when some in between are missing. */
    fun with(accountIdHex: String, latest: String, revision: Long): OwnHistory? {
        val known = if (accountIdHex == this.accountIdHex) statements else emptyList()
        return when {
            known.getOrNull((revision - 1).toInt()) == latest -> this
            known.size + 1L == revision -> OwnHistory(accountIdHex, known + latest)
            else -> null
        }
    }
}

@Serializable
data class PersistedBetaBundle(
    val generation: Long = 1L,
    val activeAccountNamespace: String = "haydn.beta.account.v1",
    val appState: HaydnAppState = HaydnAppState(),
    val myLatestStatementJson: String? = null,
    val myHistory: OwnHistory = OwnHistory(),
    /** Pending consecutive own AccountStatements persisted BEFORE local CoppiceAccount observation (Audit R4-H03). */
    val pendingOwnAccountStatements: List<String> = emptyList(),
    /** Statement JSONs still needing publication confirmation across all configured operators (Audit R4-H02). */
    val pendingStatementPublicationJson: String? = null,
    val peerStatementsJson: Map<String, String> = emptyMap(),
    /** By chat over Quilibrium, when both accounts were last found unchanged, see `goesOnWithoutServers`. */
    val accountsCheckedAtMs: Map<String, Long> = emptyMap(),
    /** By contact, when nodes last showed no change of the account while no server answered, see [WithoutServers]. */
    val newsReadAtMs: Map<String, Long> = emptyMap(),
    /** By contact, the last change of this account that is left for them on Quilibrium, see `AccountNews.kt`. */
    val accountNews: Map<String, ToldNews> = emptyMap(),
    val conversationMeta: Map<String, ConversationCryptoMeta> = emptyMap(),
    /** By server of a chat that isn't the user's own, see `RecordsLater.kt`. */
    val recordOnServers: Map<String, RecordOnServer> = emptyMap(),
    /** For the next chats, see [ChatAccount]. */
    val spareAccounts: List<ChatAccount> = emptyList(),
    /** By account, what servers made this phone compute for it, see [AccountWorks]. */
    val accountWork: Map<String, FoundWork> = emptyMap(),
    /** By server, see [VoucherPurse]. */
    val vouchers: Map<String, VoucherPurse> = emptyMap(),
    /** The same for pieces that a server passes on, see `PassedOn.kt`. */
    val passing: Map<String, VoucherPurse> = emptyMap(),
    val largeFiles: Map<String, LargeFile> = emptyMap(),
    /** By the ID of the file. */
    val givenAgain: Map<String, GivenAgain> = emptyMap(),
    /** By chat. */
    val cameToday: Map<String, CameToday> = emptyMap(),
    /** Chats where the other person hasn't got this account's new display name yet. */
    val chatsWithOldName: Set<String> = emptySet(),
    /** By chat, when the other person hears of a new name, picture or other nodes, see `SpreadSends.kt`. The others at once. */
    val tellLaterAtMs: Map<String, Long> = emptyMap(),
    /** When the next of what goes to many people one by one may go out. */
    val nextSpreadAtMs: Long = 0,
    /** Which nodes this phone knew when it last planned what to say about them. */
    val nodesInUse: String = "",
    /** By chat, the hash of the picture of this account that the other person got. Without one, they got none. */
    val pictureSentTo: Map<String, String> = emptyMap(),
    /** Something was read there, and the other person hasn't been told yet. */
    val chatsToTellRead: Set<String> = emptySet(),
    /** Chats where so many messages are missing that later ones wait, see [readMailboxPage]. */
    val chatsWithGap: Set<String> = emptySet(),
    /** By chat, how messages that got lost are noticed. */
    val messageCounts: Map<String, MessageCounts> = emptyMap(),
    /** When everything was last read, noted about twice a day. */
    val onlineAtMs: Long = 0L,
    /** The end of the last time that this phone was away for longer than servers keep messages. */
    val awayUntilMs: Long = 0L,
    /** The user's accounts in Spaces, by Space. Also of those that were left, because their hubs still have the posts. */
    val spaceAccounts: Map<String, SpaceAccount> = emptyMap(),
    /** The public half of [AccountLock]. Empty on a linked phone, which never had the 24 words. */
    val accountLockHex: String = "",
    /** Those that no hub has confirmed yet, by name. */
    val newSpaces: Map<String, NewSpace> = emptyMap(),
    /** Servers that haven't answered since then, while others did. */
    val serversDownSinceMs: Map<String, Long> = emptyMap(),
    /** Every server that was on a signed list, and those of them that the user entered themselves, see `LeavingServers.kt`. */
    val wereListed: Set<String> = emptySet(),
    val enteredServers: Set<String> = emptySet(),
    /** Servers that this account used before they only passed requests on. They are told when it is deleted. */
    val leftOwnRecordOn: Set<String> = emptySet(),
    /** Servers of the user that the app chose by itself, and that may not know the account yet. See [MissingRecords]. */
    val ownRecordMissingOn: Set<String> = emptySet(),
    val serverDelays: ServerDelays = ServerDelays(),
    val pendingOutgoingInvites: Map<String, PendingOutgoingInvite> = emptyMap(),
    /** The incoming call that rings, see [withRingingSettled]. */
    val ringing: RingingCall? = null,
    /** The key that identifies each server, by address. See [ServerKeyring]. */
    val serverIdentities: Map<String, String> = emptyMap(),
    /** Requests that go out once this phone's clock has caught up with the invite's, by invite token. */
    val heldInviteRequests: Map<String, HeldInviteRequest> = emptyMap(),
    val pendingOutgoingHandles: Map<String, PendingOutgoingHandleRequest> = emptyMap(),
    val publishedInviteOffers: Map<String, PublishedInviteOfferMeta> = emptyMap(),
    val verifiedIntroductions: Map<String, VerifiedIntroductionRecord> = emptyMap(),
    val outboxDrafts: Map<String, List<PersistedOutboxDraft>> = emptyMap(),
    val verifiedContacts: Map<String, VerifiedContactRecord> = emptyMap(),
    /** Audit R5-M09: expiry-tracked scoped replay nonces (`"<account>|<scope>|<nonce>" -> expiresSecs`), pruned ONLY after expiry! */
    val usedScopedReplayNonces: Map<String, Long> = emptyMap(),
    /** Audit R5-H06: durable pending owner acceptance decisions awaiting confirmed relay publication. */
    val pendingOwnerDecisions: Map<String, PendingOwnerDecision> = emptyMap(),
    /** Audit R7-M04: durable pending group registration intents preventing orphaned relay quota consumption. */
    val pendingGroupRegistrations: Map<String, PendingGroupRegistration> = emptyMap(),
    /** Audit R5-M11: true while recovery cache erasure is still awaiting verified absence. */
    val recoveryCleanupPending: Boolean = false,
    /**
     * Audit Codex R10-M10: exact currently-unnotified incoming event & request keys persisted AT INGESTION
     * and removed ONLY on read, local hide, or confirmed notification delivery (never reconstructed from unreadCount!).
     */
    val unnotifiedIncomingKeys: List<String> = emptyList(),
    /** Audit Codex R11-H04 / R12-H04: exact per-operator public handle publication, pre-PUT ambiguous intents, pending removals & post-restore reconciliation flag. */
    val publishedHandleBindings: List<PublishedHandleBinding> = emptyList(),
    val pendingHandlePublications: List<PendingHandlePublication> = emptyList(),
    val pendingHandleRemovals: List<PendingHandleRemoval> = emptyList(),
    /** All usernames that the user ever gave up on this phone, by their [usernameHash], and when. See [isGivenUp]. */
    val givenUpUsernameHashesAtMs: Map<String, Long> = emptyMap(),
    /** When the user last asked for something that is done with their real account and may have to wait. See [hasUrgentOwnWork]. */
    val askedOwnAccountAtMs: Long = 0L,
    /** Usernames on servers that the user left while they didn't answer. See [removeUsernamesLeftBehind]. */
    val usernamesLeftBehind: List<PendingHandleRemoval> = emptyList(),
    val handleDiscoveryReconciled: Boolean = true,
    /** Audit Neon R13-H02 / Codex R13-H04: exact operator origins authoritatively checked via GET /v1/handles/account/{id}. */
    val reconciledHandleDiscoveryOrigins: List<String> = emptyList(),
    /**
     * Audit Codex R11-M08: durable reaction index independent of the 500-message projection cap
     * (`conversationId -> targetEventIdHex -> senderKey -> emoji`) so reactions on hydrated older
     * messages are never lost!
     */
    val reactionIndex: Map<String, Map<String, Map<String, String>>> = emptyMap(),
    /** The contact list for a restore: the highest revision this phone used, and what each server has, by address. */
    val directoryRevision: Long = 0L,
    val directoryOn: Map<String, String> = emptyMap(),
    val directoryRevisionOn: Map<String, Long> = emptyMap(),
    /** By server, the [urgentPart] of the list that it has. What else is new waits for the next save. */
    val directoryUrgentOn: Map<String, String> = emptyMap(),
    /** When the contact list and the message backup are saved again, and when that last worked, see [SavePace]. */
    val nextSaveAtMs: Long = 0L,
    val savedAtMs: Long = 0L,
    /** By [OwnWork], since when it is due, see [ShortUses]. */
    val ownWorkDueAtMs: Map<String, Long> = emptyMap(),
    /** When [ShortUses] looks for requests by username again, if no server speaks of news. */
    val requestsDueAtMs: Long = 0L,
    /** Servers that a restore couldn't ask, with the revision it used instead. Theirs may be newer. */
    val directoryUnchecked: Map<String, Long> = emptyMap(),
    /** What this install calls itself in the lists it writes, and the newest list from each install that is part of its own. */
    val directoryWriter: String = "",
    val directorySeen: Map<String, Long> = emptyMap(),
    /** Since when a page of the stored contact list is missing on every server. */
    val directoryLostSinceMs: Long = 0L,
    /** By server in [directoryUnchecked], since when its contact list can't be opened. */
    val directoryDamagedSinceMs: Map<String, Long> = emptyMap(),
    /**
     * When the contact list or backup was written that says whether the message backup is on. 0 if a restore found none,
     * [CHOSEN_HERE] once the user chose on this phone.
     */
    val backupSettingAtMs: Long = 0L,
    /** What the contact list says about restored chats besides their names, by chat. */
    val restoredChats: Map<String, RestoredChat> = emptyMap(),
    /** The user restored the account and still uses the phone before. Their chats stay there. */
    val oldPhoneStays: Boolean = false,
    /** By chat, what the user wrote while it had no keys, see `ChatAgain.kt`. */
    val waitingSends: Map<String, List<WaitingSend>> = emptyMap(),
    /**
     * By chat, the number that it had at first, see [nameOf]. When one of the two gets a new phone, the chat gets new keys and with
     * them a new number, but it stays the same chat.
     */
    val firstIds: Map<String, String> = emptyMap(),
    /** When the contact list was written that the names of restored chats are from. 0 if none was restored. */
    val restoredNamesAtMs: Long = 0L,
    /** Layer 3: Encrypted message archive state (on unless the user turned it off). */
    val archiveManifestSlotIdHex: String = "",
    val archiveManifestRevision: Long = 0L,
    val archivedChunkRefs: List<ArchiveChunkRef> = emptyList(),
    /** Messages in the backup, or once in it, that are still in the state or in a page that wasn't backed up yet. See [backupId]. */
    val archivedMessageEventIds: List<String> = emptyList(),
    /** Up to which SDK message each chat's history was backed up. The newest ones come from the state. */
    val historyInBackup: Map<String, Long> = emptyMap(),
    /** Messages whose text in the backup is out of date. The next backup replaces them. */
    val partlySentInBackup: Set<String> = emptySet(),
    /** Messages the user hid that may still be in the backup, or quoted there, and from when on. The next backup leaves them out. */
    val hiddenInBackup: Map<String, Long> = emptyMap(),
    /** By chat, up to when messages had to leave the full backup. [EVERY_CHAT] counts for all of them. */
    val backupKeepsSince: Map<String, Long> = emptyMap(),
    /** How much text of which chat is in a chunk, by chunk. Not known for chunks that this phone never read. */
    val backupChunkText: Map<String, Map<String, Int>> = emptyMap(),
    /** How full each chunk is, by [RecoveryBackupCrypto.messageBytes]. Not known for chunks that this phone never read. */
    val backupChunkBytes: Map<String, Int> = emptyMap(),
    /** Up to which list the restored one had everything. An older one on another server may still have what was hidden since. */
    val restoredBackupRevision: Long = 0L,
    /** Which server has what of the message backup, by address. */
    val backupCopies: Map<String, BackupCopy> = emptyMap(),
    val pendingBackup: PendingBackup? = null,
    /** The save that waits for its time, and the newest chunks of those that this phone gave up on. */
    val draftBackup: DraftBackup? = null,
    val draftChunks: List<String> = emptyList(),
    /** Chunks a restore couldn't get yet, and since when. */
    val missingBackupChunks: Map<String, Long> = emptyMap(),
    /** Chunks from another server's list that found no room on this one yet. No server may lose them before that. */
    val chunksOverLimit: List<ArchiveChunkRef> = emptyList(),
    /** Servers that couldn't be asked for a message backup during the restore. */
    val backupUnchecked: List<String> = emptyList(),
    /** Messages that were taken out of the backup, by [backupId]. A list from another phone can still have them, under chunks this phone doesn't know. */
    @SerialName("hiddenWhileUnchecked") val hiddenFromBackup: Set<String> = emptySet(),
    /** The same as [directorySeen] for the message backup, without this phone's own lists. */
    val archiveSeen: Map<String, Long> = emptyMap(),
    /** The last chunks whose messages went into newer ones, here or on another phone. */
    val replacedChunks: List<String> = emptyList(),
    /** Those of [missingBackupChunks] that another phone in use has on its list. It can have replaced them since. */
    val chunksFromOthers: Set<String> = emptySet(),
    /** Hardware-Keystore-encrypted X25519 sealed-intro keypair for E2E encrypted username requests. */
    val sealedIntroPrivHex: String = "",
    val sealedIntroPubHex: String = "",
    /** The key above was made on this phone, and no server has it in the contact list yet. */
    val usernameKeyNotInBackup: Boolean = false,
    val smallGroups: Map<String, SmallGroupMeta> = emptyMap(),
    /** New groups from contacts who already have [MAX_UNANSWERED_GROUPS] here. They appear once there is room. */
    val heldGroups: List<SmallGroupMeta> = emptyList(),
    /** Servers of groups that see this phone's IP address, which the user agreed to. */
    val allowedBoxServers: Set<String> = emptySet(),
    /** Keys of groups and questions for them that go to a member through the private chat, by account. */
    val waitingGroupEvents: Map<String, List<WaitingGroupEvent>> = emptyMap(),
    /** User-friendly labels for authorized linked companion devices / browsers (keyed by deviceIdHex). */
    val linkedDeviceLabels: Map<String, String> = emptyMap(),
    /** Spaces from the recovery directory that this phone has not rejoined yet. */
    val pendingSpaceRestores: List<RecoverySpaceEntry> = emptyList(),
    /** Link to a Space that a new account wants to be in, until it is or can't be. */
    val spaceToJoin: String = "",
    /** When a Space's account does something by itself, see `SpaceTurns.kt`. */
    val spaceTurnsAtMs: Map<String, Long> = emptyMap(),
    /** Spaces that were taken off this phone. The contact list of another phone doesn't bring them back. */
    val removedSpaces: Set<String> = emptySet(),
    /** Private channels to linked browsers, by device ID. */
    val browserLinks: Map<String, BrowserLink> = emptyMap(),
    /** SDK message rows to delete, per Coppice chat: row ID to deadline. */
    val expiringRows: Map<String, Map<String, Long>> = emptyMap(),
    /** A server only blocks on itself, so requests from these are also turned away on the others. */
    val blockedAccounts: Set<String> = emptySet(),
    /** People unblocked after a restore, so a late contact list doesn't block them again. */
    val unblockedHere: Set<String> = emptySet(),
    /** Names of blocked people that this phone has no chat with. */
    val blockedNames: Map<String, String> = emptyMap(),
    /** By person, the accounts that their declined requests came from. Servers only know these, see [withUnblockedAccount]. */
    val declinedAskers: Map<String, List<String>> = emptyMap(),
    /** By account that asked for somebody who was unblocked, the servers that still have to hear of it. */
    val unblocksToTell: Map<String, Set<String>> = emptyMap(),
    /** Older messages of chats the SDK has no history of, by chat. */
    val localHistory: Map<String, LocalHistory> = emptyMap(),
    /** Edits and deletions by chat whose message isn't in the state. */
    val waitingChanges: Map<String, List<MessageChange>> = emptyMap(),
    /** By private chat, deleted messages that are still in the SDK's database. */
    val rowsToDelete: Map<String, List<RowsToDelete>> = emptyMap(),
    /** Chats that the user deleted, as [backupChat] names them, each with the number of the last key this phone had if it was a group. */
    val deletedChats: Map<String, Long> = emptyMap(),
    /** What is left to do for them, see `ChatDeletion.kt`. */
    val accountsToDelete: List<AccountToDelete> = emptyList(),
    val restoredToDelete: List<RestoredToDelete> = emptyList(),
    val lastLetters: List<LastLetter> = emptyList(),
    /** Those whose keys are still in the SDK's folders, with the files that this phone may still have copies of. */
    val chatsToErase: Map<String, List<ChatFile>> = emptyMap(),
) {
    /** Every request needs them, and finding them takes a look at every chat. */
    internal val allChatServers: Set<String> by lazy { findChatServers(includeArchived = true) }
}

/** An incoming call, with the message that says it was missed. */
@Serializable
data class RingingCall(val callIdHex: String, val conversationId: String, val notice: BetaMessage)

@Serializable
data class WaitingGroupEvent(
    val groupIdHex: String,
    val eventIdHex: String,
    val payloadHex: String,
    /** [GROUP_KEYS] or [GROUP_ASK]. The key has no payload: what is sent is the newest one at that time. */
    val action: String,
)

@Serializable
data class SmallGroupMeta(
    val groupIdHex: String,
    val title: String,
    val ownerAccountIdHex: String,
    val memberAccountIds: List<String>,
    val memberDisplayNames: Map<String, String> = emptyMap(),
    val createdAtMs: Long = 0L,
    val ownerLostReadOnly: Boolean = false,
    /** Whether the user ever wrote in it. */
    val answered: Boolean = false,
    /** The vault this group is for, see [SpaceVaultBindingPolicy.vaultId]. Empty for other groups. */
    val vault: String = "",
    /** The account of the group's owner in the vault's Space, once that account's signature was checked. */
    val vaultAdmin: String = "",
    /** On the phone of a vault's maker. */
    val leavers: VaultLeavers = VaultLeavers(),
    /** Messages whose sender used the ID of somebody else's message again, as [GroupMessages] names them. The newest ones. */
    val reusedIds: List<String> = emptyList(),
    val shared: GroupSecrets,
    /** On the owner's phone: who the servers of the group's boxes know it as. */
    val me: ChatAccount? = null,
    /** Who sends this phone's files to the group, see [AccountUse]. */
    val sendsAs: ChatAccount? = null,
    /** Who asks for a server when this phone calls in the group. */
    val callsAs: ChatAccount? = null,
    /** Timestamp of each member's last reaction per target message so older/replayed reactions are ignored. */
    val reactionTimes: Map<String, Map<String, Long>> = emptyMap(),
)

@Serializable
data class ConversationCryptoMeta(
    val groupIdHex: String,
    val isOwner: Boolean,
    val ownerContactHex: String,
    val ownerPublicKeyHex: String,
    val peerAccountIdHex: String,
    val myMemberIdHex: String = "",
    val peerMemberIdHex: String = "",
    val myOfferHex: String = "",
    val myBindingJson: String = "",
    val peerOfferHex: String = "",
    val peerBindingJson: String = "",
    /** Audit R5-H05 / Neon R5-H01: refreshed single-use JoinRequest offers after initial inventory acceptance! */
    val freshOwnerOfferHex: String = "",
    val freshJoinerOfferHex: String = "",
    val nextOutboxSequence: Long = 1L,
    val retiredThroughSequence: Long = 0L,
    val messageCursor: Long = 0L,
    val mailboxCursor: Long = 0L,
    val enrollmentComplete: Boolean = false,
    /**
     * Strictly monotonic enrollment stages:
     * Owner: "init" -> "bootstrap_sent" -> "offer_received" -> "inventory_pending_send" -> "inventory_sent" -> "finalized_pending_notify" -> "complete"
     * Joiner: "bootstrap_pending" -> "bootstrap_sent" -> "offer_pending_send" -> "offer_sent" -> "inventory_provisioning" -> "ready_pending_send" -> "inventory_sent" -> "complete"
     */
    val enrollmentStage: String = "init",
    val egressFenced: Boolean = false,
    /** The other person has a new phone, and this chat waits for it. */
    val newPhone: NewPhone? = null,
    val serverIdHex: String = "",
    val originOperatorUrl: String = "",
    /** Keeps this chat too, see `TwoServers.kt`. Empty when there is only one. */
    val secondOperatorUrl: String = "",
    /** Only the owner has these: what the two servers recognise each other by, and whether all is done. */
    val mirrorKeyHex: String = "",
    val secondServerReady: Boolean = false,
    /** Asks the servers for calls, see [AccountUse]. Null until the first call, and again once it is old. */
    val callsAs: ChatAccount? = null,
    /** Servers that closed this chat, after its owner archived it. */
    val closedOn: List<String> = emptyList(),
    /** Servers that still have to stop passing this chat on to another one. */
    val mirrorsToStop: List<String> = emptyList(),
    /** Servers that this chat was on before, until everything there was read. */
    val leftServers: Map<String, LeftServer> = emptyMap(),
    /** On the owner's phone: when to move to a better pair of servers. */
    val returnAtMs: Long = 0L,
    /** The old server that is kept beside a new one since then, only to tell the other person. */
    val bridge: String = "",
    val bridgedAtMs: Long = 0L,
    /** Counts the changes of this chat's servers. */
    val serversRevision: Long = 0L,
    /** Where the chat's owner moved it, while this phone still has to be allowed to contact one of them. */
    val offeredServers: List<String> = emptyList(),
    val quilibrium: QuilibriumUse = QuilibriumUse(),
    /** Unlinkable capability-token enrollment mailbox channels & caps (zero account IDs on wire). */
    val toOwnerMailboxChannel: String = "",
    val toOwnerMailboxCap: String = "",
    val toJoinerMailboxChannel: String = "",
    val toJoinerMailboxCap: String = "",
    /** Persisted immutable InventoryPlan private bytes so retries never regenerate a new plan (Audit R4-H09). */
    val inventoryPlanHex: String = "",
    /** Audit R5-H05: separate expected vs actually completed publisher sets! */
    val expectedInventoryPublishers: List<String> = emptyList(),
    val completedInventoryPublishers: List<String> = emptyList(),
    /** Audit R5-H05: stable 64-hex per-publisher Coppice inventory operation IDs for `provision_inventory_once`. */
    val ownerInventoryOpId: String = "",
    val joinerInventoryOpId: String = "",
    /** Audit R5-H06 / Neon M-03: persisted outbound mailbox frames so failed POSTs retry idempotently! */
    val pendingInventoryDeliveryJson: String = "",
    val pendingJoinerReadyJson: String = "",
    val bootstrapSentAtSecs: Long = 0L,
    /** Audit R7-H02: explicit durable marker that CoppiceBootstrap was created (replaces nonexistent bootstrap.lease file check!). */
    val bootstrapCreated: Boolean = false,
    /** Audit R8-M05: durable marker persisted BEFORE native change_members/resume_change so interrupted finalization resumes cleanly! */
    val membershipFinalizing: Boolean = false,
    /** Audit R7-H04 / R7-M02: exact publisher-specific required offers & expected recipient sets persisted per operation. */
    val expectedOwnerOffers: List<String> = emptyList(),
    val expectedJoinerOffers: List<String> = emptyList(),
    val expectedOwnerDeliveryRecipients: List<String> = emptyList(),
    val expectedJoinerDeliveryRecipients: List<String> = emptyList(),
    val expectedInventoryDigest: String = "",
    /** Audit R5-M09: expiry-tracked enrollment proof nonces (`nonce -> expiresSecs`). */
    val usedEnrollmentNonces: Map<String, Long> = emptyMap(),
    /** Audit Codex R9-M02: isolated attempt suffix for native endpoint/bootstrap namespaces after interrupted creation. */
    val endpointAttempt: Int = 0,
    val bootstrapAttempt: Int = 0,
    /** Audit Codex R9-M12: durable locally-hidden event IDs preserved across older-history paging & search hydration. */
    val hiddenEventIds: List<String> = emptyList(),
    /**
     * Audit Codex R11-H03: durable enrollment retransmission & peer-progression acknowledgement state
     * so devices offline > 7 days (beyond relay mailbox retention) converge cleanly at every boundary!
     */
    val lastOfferSentAtSecs: Long = 0L,
    val lastInventorySentAtSecs: Long = 0L,
    val lastReadySentAtSecs: Long = 0L,
    val lastFinalizedSentAtSecs: Long = 0L,
    val joinerFinalizedAcked: Boolean = false,
    val pendingFinalizedAckJson: String = "",
    /** Audit Codex R12-H02: durable owner bootstrap_invite intent committed BEFORE posting to mailbox! */
    val pendingBootstrapInviteJson: String = "",
    val pendingBootstrapInviteExpiresSecs: Long = 0L,
    /** Audit Codex R12-H03: durable owner acceptance decision retained for anchor/TTL refresh until joiner bootstrap observed! */
    val acceptanceDecisionScopeHex: String = "",
    val acceptanceDecisionPayloadJson: String = "",
    val acceptanceDecisionIsHandle: Boolean = false,
    val acceptanceDecisionInviteToken: String = "",
    val acceptanceDecisionHandleReqId: Long = 0L,
    val lastDecisionRefreshSecs: Long = 0L,
    /** Audit Codex R13-M02: absolute creation timestamp bounding owner anchor renewal to 30 days. */
    val acceptanceDecisionCreatedSecs: Long = 0L,
    val joinerBootstrapObserved: Boolean = false,
    val acceptanceDecisionReplyKeyHex: String = "",
    /** The user's account in this chat. */
    val me: ChatAccount,
    /** The other person's account in this chat, which is all that servers and the chat's keys know, and which of their phones said so. [peerAccountIdHex] is who they are. */
    val peerSide: String,
    val peerDeviceIdHex: String,
    val startedAtMs: Long = 0L,
    /** When servers may be asked about the other person's record, until one of them had it. Zero after that, see `RecordsLater.kt`. */
    val checkTheirRecordAtMs: Long = 0L,
)

/** Audit Codex R9-H01: explicit distinction between absent vs present vs unreadable protected state! */
sealed class BundleLoadResult {
    data object Absent : BundleLoadResult()
    data class Present(val bundle: PersistedBetaBundle) : BundleLoadResult()
    data class Unreadable(val cause: Throwable) : BundleLoadResult()
}

/** Deletes the files that the saved state no longer needs. Only call it once the witness names that state. */
internal class StateFolder(private val dir: File, private val pages: HistoryPageFiles) {
    /** The state and its pages, if nothing else is in the folder. */
    private var only: Pair<String, Set<String>>? = null

    /** Before anything is written that a later state may not list, and after a save that failed. */
    fun mayHoldOthers() {
        only = null
    }

    fun keepOnly(state: String, usedPages: Set<String>) {
        val before = only
        only = null
        val old = if (before != null && before.second == usedPages) {
            listOf(before.first).filter { it != state }
        } else {
            dir.list()?.filter { name ->
                val oldState = name.startsWith("state.g") && name.endsWith(".enc") && name != state
                oldState || CUT_OFF_SAVE.matches(name) || pages.isLeftOver(name, usedPages)
            } ?: return
        }
        for (name in old) File(dir, name).delete()
        // What can't be deleted now is looked for again with the next save.
        if (old.none { File(dir, it).exists() }) only = state to usedPages
    }

    private companion object {
        val CUT_OFF_SAVE = Regex("state\\.g[0-9]+\\.tmp\\.[0-9a-f]+")
    }
}

private val STATE_FILE = Regex("state\\.g([0-9]+)\\.[0-9a-f]+\\.enc")

/**
 * True if there is a saved state among [files] whose witness is gone. A first save that was cut off also leaves a file
 * without one. That one always has the number 2, and there was nothing before it. Erasing everything begins with the key.
 */
internal fun hasLostItsWitness(files: List<String>, hasKey: Boolean): Boolean =
    hasKey && files.any { name -> (STATE_FILE.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull() ?: 0L) > 2L }

private val OLD_STATE_FILE = Regex("state(\\.g[0-9]+)?\\.enc")

/** What is saved is whole, but not in the form of this version. It stays until the user restores with the words or starts over. */
class OldAccountException : NotDoneException(HaydnErrorCopy.OLD_ACCOUNT)

/** A saved state among [files] that this version can't open, so nobody may take the phone for empty. */
internal fun requireNothingUnread(files: List<String>, hasKey: Boolean) {
    if (files.any(OLD_STATE_FILE::matches)) throw OldAccountException()
    check(!hasLostItsWitness(files, hasKey)) { "The saved state is there, but not its witness" }
}

/** [read] gets what was decrypted and checked already, so nothing in it is damaged. */
internal inline fun <T> savedInThisForm(read: () -> T): T = try {
    read()
} catch (_: IllegalArgumentException) {
    throw OldAccountException()
}

internal val savedStateJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    // Everything is written again on each change, and most fields of a message are empty.
    explicitNulls = false
}

/** The random key that is kept under [slot]. Null if there is none, or nothing that could be one. */
internal fun CoppiceKeyProvider.keyIn(slot: String, create: Boolean): ByteArray? {
    val found = read(slot) ?: return if (create) PlatformCrypto.randomBytes(32).takeIf { compareExchange(slot, null, it) } else null
    // Its version comes first.
    return try { found.takeIf { it.size == 32 + 32 }?.copyOfRange(32, 64) } finally { found.fill(0) }
}

class AndroidEncryptedStateStore(context: Context) {
    private val appContext = context.applicationContext
    private val namespace = "haydn.beta.appstate.v1"
    private val keySlot = "appstate.aes256.key"
    private val mediaKeySlot = "media.cache.key"
    /** For the files of [HistoryPageFiles] only, so that how it is kept can change without writing all of them again. */
    private val historyKeySlot = "history.aes256.key"
    private val witnessNamespace = "haydn.state.witness.v1"
    private val witnessSlot = "appstate.generation.witness"
    private val recoveryNamespace = "haydn.recovery.pending.v1"
    private val backupKeysNamespace = "haydn.backup.subkeys.v1"
    private val restoreTxNamespace = "haydn.restore.tx.v1"
    /** What [wipeAll] takes care of. */
    internal val namespaces = listOf(namespace, witnessNamespace, recoveryNamespace, backupKeysNamespace, restoreTxNamespace)
    private val restoreTxKeySlot = "restore.tx.aes256.key"
    private val restoreTxWitnessSlot = "restore.pending.witness"
    // Audit R8-M07: initialize ALL protected directories & CoppiceKeyStores lazily inside serialized I/O
    // (never during Activity/Controller constructor on UI thread, so Keystore lock errors stay inside initialize()!).
    private val restoreTxDir: File by lazy { CoppiceStorage.directory(appContext, restoreTxNamespace) }
    private val dir: File by lazy { CoppiceStorage.directory(appContext, namespace) }
    private val historyPages by lazy { HistoryPageFiles(dir, namespace) }
    private val folder by lazy { StateFolder(dir, historyPages) }
    private val lockFile: File by lazy { File(dir, "state.lock") }
    private val json = savedStateJson

    // Audit R4-H07 / R8-M07: lazy initialization + rebuild after namespace erasure so stale cached keys are NEVER reused!
    private var _keyStore: CoppiceKeyStore? = null
    private var _witnessKeyStore: CoppiceKeyStore? = null
    private var _recoveryKeyStore: CoppiceKeyStore? = null
    private var _backupKeysStore: CoppiceKeyStore? = null
    private var _restoreTxKeyStore: CoppiceKeyStore? = null

    private val keyStore: CoppiceKeyStore
        get() = _keyStore ?: CoppiceKeyStore(appContext, namespace).also { _keyStore = it }
    private val witnessKeyStore: CoppiceKeyStore
        get() = _witnessKeyStore ?: CoppiceKeyStore(appContext, witnessNamespace).also { _witnessKeyStore = it }
    private val recoveryKeyStore: CoppiceKeyStore
        get() = _recoveryKeyStore ?: CoppiceKeyStore(appContext, recoveryNamespace).also { _recoveryKeyStore = it }
    private val backupKeysStore: CoppiceKeyStore
        get() = _backupKeysStore ?: CoppiceKeyStore(appContext, backupKeysNamespace).also { _backupKeysStore = it }
    private val restoreTxKeyStore: CoppiceKeyStore
        get() = _restoreTxKeyStore ?: CoppiceKeyStore(appContext, restoreTxNamespace).also { _restoreTxKeyStore = it }

    private fun refreshKeyStores(
        includeRestoreTx: Boolean = true,
        includeRecovery: Boolean = true,
    ) {
        _keyStore = CoppiceKeyStore(appContext, namespace)
        _witnessKeyStore = CoppiceKeyStore(appContext, witnessNamespace)
        _backupKeysStore = CoppiceKeyStore(appContext, backupKeysNamespace)
        if (includeRecovery) {
            _recoveryKeyStore = CoppiceKeyStore(appContext, recoveryNamespace)
        }
        if (includeRestoreTx) {
            _restoreTxKeyStore = CoppiceKeyStore(appContext, restoreTxNamespace)
        }
    }

    /** Audit R5-H01 / Neon H-02: unique immutable content-addressed generation filename (`state.g<gen>.<sha16>.enc`)! */
    private fun uniqueGenerationFile(gen: Long, sha256Hex: String): File =
        File(dir, "state.g$gen.${sha256Hex.take(16)}.enc")

    private fun <T> withFileLock(block: () -> T): T {
        dir.mkdirs()
        return RandomAccessFile(lockFile, "rw").use { raf ->
            raf.channel.lock().use {
                block()
            }
        }
    }

    private fun fsyncDir() {
        val dirFd = Os.open(dir.absolutePath, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(dirFd)
        } finally {
            Os.close(dirFd)
        }
    }

    /** True if an encrypted state file, sealed key, or witness already exists on disk (Audit H-07 / R5-L01 zeroized probes!). */
    fun hasExistingEncryptedState(): Boolean = withFileLock {
        if (hasStateFile()) return@withFileLock true
        val hasKey = runCatching {
            val probe = keyStore.read(keySlot)
            try { probe != null } finally { probe?.fill(0) }
        }.getOrDefault(false)
        if (hasKey) return@withFileLock true
        runCatching {
            val probe = witnessKeyStore.read(witnessSlot)
            try { probe != null } finally { probe?.fill(0) }
        }.getOrDefault(false)
    }

    private fun hasStateFile(): Boolean = dir.list().orEmpty().any { it.startsWith("state.") && it.endsWith(".enc") }

    private fun getOrCreateKey(): ByteArray {
        val existing = keyStore.read(keySlot)
        if (existing != null && existing.size == 32 + 32) {
            return try {
                existing.copyOfRange(32, 64)
            } finally {
                existing.fill(0)
            }
        }
        existing?.fill(0)
        check(!hasStateFile()) { "Encrypted state exists but Keystore key is missing; failing closed." }
        val fresh = PlatformCrypto.randomBytes(32)
        check(keyStore.compareExchange(keySlot, null, fresh)) { "Failed to seal app-state key" }
        return fresh
    }

    /**
     * See [saysKeysWait]. Asks the chip itself, because the stores that are open already may still know their key, and an error that
     * came through the SDK doesn't say why.
     */
    internal fun keysWait(): Boolean = listOf(namespace to keySlot, restoreTxNamespace to restoreTxKeySlot).any { (store, slot) ->
        runCatching { CoppiceKeyStore(appContext, store).read(slot)?.fill(0) }.exceptionOrNull()?.saysKeysWait() == true
    }

    /** Kept in the sealed store and erased with it. */
    internal val mediaCache = MediaCache(File(appContext.cacheDir, "media")) { mediaKey() }

    /** Of contacts and this account. Not in the cache folder, because nobody sends them again when Android cleans it. */
    internal val pictures = MediaCache(File(appContext.noBackupFilesDir, "haydn-pictures")) { mediaKey() }

    /** Those that came straight from another phone, or went to it. No server has them. */
    internal val directFiles = MediaCache(File(appContext.noBackupFilesDir, "haydn-direct"), maxBytes = 300L * 1024 * 1024, lasts = true) { mediaKey() }

    /** Nobody else has them, so they stay until the note is deleted. */
    internal val noteFiles = MediaCache(File(appContext.noBackupFilesDir, "haydn-notes"), maxBytes = Long.MAX_VALUE, lasts = true) { mediaKey() }

    /** The pieces of large files, until their message is gone. */
    internal val largeFiles = MediaCache(File(appContext.noBackupFilesDir, "haydn-large"), maxBytes = Long.MAX_VALUE, lasts = true) { mediaKey() }

    /** Files of posts that no hub has yet. */
    internal val postFiles = MediaCache(File(appContext.noBackupFilesDir, "haydn-posts"), maxBytes = Long.MAX_VALUE, lasts = true) { mediaKey() }

    internal fun freeBytes(): Long = appContext.noBackupFilesDir.usableSpace

    /** An encrypted part of a file, if it is on this phone. */
    internal fun keptPart(fileId: String, part: Int): ByteArray? = partName(fileId, part).let { mediaCache.get(it) ?: postFiles.get(it) ?: directFiles.get(it) ?: noteFiles.get(it) } ?: largeFiles.get(pieceName(fileId, part))
    internal fun hasPart(fileId: String, part: Int): Boolean = partName(fileId, part).let { mediaCache.has(it) || postFiles.has(it) || directFiles.has(it) || noteFiles.has(it) } || largeFiles.has(pieceName(fileId, part))

    private fun mediaKey(): ByteArray? = keyStore.keyIn(mediaKeySlot, create = true)

    private var expectedWitnessVersion: ByteArray? = null
    private var lastCommittedGeneration: Long = 0L
    /** Audit R5-H01: set whenever witness CAS outcome is ambiguous; blocks further writes until cold load() recovers! */
    private var commitUncertain: Boolean = false
    internal val needsReload: Boolean get() = commitUncertain

    private data class WitnessRecord(
        val version: ByteArray,
        val generation: Long,
        val digestHex: String,
    )

    private fun readWitnessStrict(): WitnessRecord? {
        val raw = witnessKeyStore.read(witnessSlot) ?: return null
        return try {
            check(raw.size > 32) { "Corrupted state witness payload" }
            val ver = raw.copyOfRange(0, 32)
            val parts = raw.copyOfRange(32, raw.size).toString(Charsets.UTF_8).split('|')
            check(parts.size == 2) { "Malformed state witness format" }
            val gen = parts[0].toLongOrNull() ?: error("Malformed state witness generation")
            val hash = parts[1]
            check(Regex("^[0-9a-f]{64}$").matches(hash)) { "Malformed state witness digest" }
            WitnessRecord(ver, gen, hash)
        } finally {
            raw.fill(0)
        }
    }

    private fun writeWitnessBound(generation: Long, ciphertextSha256Hex: String) {
        val payload = "$generation|$ciphertextSha256Hex".toByteArray(Charsets.UTF_8)
        try {
            val exchanged = try {
                witnessKeyStore.compareExchange(witnessSlot, expectedWitnessVersion, payload)
            } catch (t: Throwable) {
                // Audit R5-H01 / Codex R11-M06: ambiguous CAS exception -> preserve candidate file & signal uncertain commit!
                commitUncertain = true
                expectedWitnessVersion = null
                throw UncertainWitnessCommitException("State witness compare-exchange outcome uncertain", t)
            }
            check(exchanged) {
                expectedWitnessVersion = null
                "State witness compare-exchange conflict. Stale writer or concurrent modification detected."
            }
            // CAS succeeded — any subsequent readback failure is uncertain and MUST NOT delete the committed file!
            val updated = try {
                readWitnessStrict()
            } catch (t: Throwable) {
                commitUncertain = true
                expectedWitnessVersion = null
                throw UncertainWitnessCommitException("State witness readback failed after commit", t)
            }
            if (updated == null || updated.generation != generation || updated.digestHex != ciphertextSha256Hex) {
                commitUncertain = true
                expectedWitnessVersion = null
                throw UncertainWitnessCommitException("State witness readback verification failed after commit")
            }
            expectedWitnessVersion = updated.version
            lastCommittedGeneration = generation
        } finally {
            payload.fill(0)
        }
    }

    /**
     * Audit Codex R9-H01: distinguish absent protected state from unreadable/locked protected state
     * so recovery logic NEVER treats a transient storage read failure as "not promoted"!
     */
    fun loadResult(): BundleLoadResult = try {
        val loaded = load()
        if (loaded.appState.isOnboarded || hasExistingEncryptedState()) {
            BundleLoadResult.Present(loaded)
        } else {
            BundleLoadResult.Absent
        }
    } catch (t: Throwable) {
        BundleLoadResult.Unreadable(t)
    }

    fun load(): PersistedBetaBundle = withFileLock {
        folder.mayHoldOthers()
        val witness = readWitnessStrict()
        if (witness == null) {
            val hasKey = keyStore.read(keySlot)?.also { it.fill(0) } != null
            requireNothingUnread(dir.list().orEmpty().toList(), hasKey)
            expectedWitnessVersion = null
            lastCommittedGeneration = 0L
            commitUncertain = false
            return@withFileLock PersistedBetaBundle()
        }
        val targetFile = uniqueGenerationFile(witness.generation, witness.digestHex)
        if (!targetFile.exists()) requireNothingUnread(dir.list().orEmpty().toList(), hasKey = false)
        check(targetFile.exists()) { "State witness (gen ${witness.generation}) exists without matching encrypted state file. Failing closed." }
        val key = getOrCreateKey()
        var plain: ByteArray? = null
        try {
            val sealed = targetFile.readBytes()
            val actualHash = PlatformCrypto.sha256(sealed).toHexLower()
            plain = PlatformCrypto.aes256GcmDecrypt(key, sealed, namespace.toByteArray(Charsets.UTF_8))
            val decoded = savedInThisForm { json.decodeFromString<PersistedBetaBundle>(plain.toString(Charsets.UTF_8)) }
            check(decoded.generation == witness.generation) {
                "Encrypted state generation mismatch (file gen ${decoded.generation} != witness ${witness.generation}); failing closed."
            }
            check(actualHash == witness.digestHex) {
                "Encrypted state ciphertext digest mismatch at gen ${decoded.generation}; failing closed."
            }
            expectedWitnessVersion = witness.version
            lastCommittedGeneration = witness.generation
            commitUncertain = false
            // Clean up any abandoned uncommitted generation files from interrupted saves
            folder.keepOnly(targetFile.name, decoded.historyFiles)
            firstIds = decoded.firstIds
            decoded.withoutStoppedText()
        } finally {
            key.fill(0)
            plain?.fill(0)
        }
    }

    /**
     * Audit R4-H06 / R5-H01 / Neon R5-H02:
     * 1. Fails closed if `commitUncertain` is set (requires fresh cold `load()`).
     * 2. Re-reads authoritative Keystore witness UNDER `withFileLock` BEFORE writing any file,
     *    rejecting stale writers before touching disk!
     * 3. Writes uniquely named immutable `state.g<nextGen>.<sha16>.enc` (`check(!target.exists())`) & fsyncs
     *    BEFORE advancing witness CAS so a concurrent/stale writer can NEVER overwrite or delete a committed file!
     * 4. Preserves candidate file if witness commitment is uncertain; prunes old files ONLY AFTER verified CAS!
     */
    fun save(bundle: PersistedBetaBundle): PersistedBetaBundle = withFileLock {
        check(!commitUncertain) {
            "Encrypted state writer invalidated after uncertain commit; reopen via load() required."
        }
        val liveWitness = readWitnessStrict()
        val liveGen = liveWitness?.generation ?: 0L
        val liveVersionMatches = if (liveWitness == null) {
            expectedWitnessVersion == null && lastCommittedGeneration == 0L
        } else {
            liveGen == lastCommittedGeneration &&
                expectedWitnessVersion != null &&
                liveWitness.version.contentEquals(expectedWitnessVersion)
        }
        check(liveVersionMatches) {
            "Stale state writer detected under lock (liveGen=$liveGen, cachedGen=$lastCommittedGeneration); failing closed."
        }
        if (lastCommittedGeneration > 0L) {
            check(bundle.generation == lastCommittedGeneration) {
                "Refusing save from stale bundle generation ${bundle.generation} (committed=$lastCommittedGeneration)"
            }
        }
        val nextGen = if (lastCommittedGeneration == 0L) {
            maxOf(bundle.generation, 1L) + 1L
        } else {
            lastCommittedGeneration + 1L
        }
        var pageKey: ByteArray? = null
        val nextBundle = try {
            bundle.copy(generation = nextGen).withoutStoppedText().withOlderMessagesInPages { chat, messages ->
                folder.mayHoldOthers()
                historyPages.write(pageKey ?: checkNotNull(keyStore.keyIn(historyKeySlot, create = true)).also { pageKey = it }, nameOf(chat), messages)
            }
        } finally {
            pageKey?.fill(0)
        }
        if (pageKey != null) fsyncDir()
        val key = getOrCreateKey()
        var plain: ByteArray? = null
        val suffix = PlatformCrypto.randomBytes(8).toHexLower()
        val tmp = File(dir, "state.g$nextGen.tmp.$suffix")
        var target: File? = null
        var renamed = false
        try {
            plain = json.encodeToString(nextBundle).toByteArray(Charsets.UTF_8)
            val sealed = PlatformCrypto.aes256GcmEncrypt(key, plain, namespace.toByteArray(Charsets.UTF_8))
            val sealedSha = PlatformCrypto.sha256(sealed).toHexLower()
            val candidateTarget = uniqueGenerationFile(nextGen, sealedSha)
            check(!candidateTarget.exists()) {
                "Refusing to overwrite existing immutable generation file ${candidateTarget.name}"
            }
            target = candidateTarget
            FileOutputStream(tmp).use {
                it.write(sealed)
                it.fd.sync()
            }
            Os.rename(tmp.absolutePath, candidateTarget.absolutePath)
            renamed = true
            fsyncDir()
            // Advance witness CAS ONLY AFTER unique immutable generation file is durable on disk!
            writeWitnessBound(nextBundle.generation, sealedSha)
            // Safe to prune superseded generation files now that witness points to nextGen
            folder.keepOnly(candidateTarget.name, nextBundle.historyFiles)
            nextBundle
        } catch (t: Throwable) {
            folder.mayHoldOthers()
            tmp.delete()
            // Audit R5-H01: ONLY delete candidateTarget if witness commit is definitively NOT uncertain AND did not advance!
            if (renamed && !commitUncertain && lastCommittedGeneration != nextGen) {
                val postWitness = runCatching { readWitnessStrict() }.getOrNull()
                val committedByWitness = postWitness != null &&
                    target != null &&
                    uniqueGenerationFile(postWitness.generation, postWitness.digestHex).name == target.name
                if (!committedByWitness) {
                    target?.delete()
                }
            }
            throw t
        } finally {
            key.fill(0)
            plain?.fill(0)
        }
    }

    /** [PersistedBetaBundle.firstIds] of the state that is saved, or is just being saved. */
    @Volatile internal var firstIds: Map<String, String> = emptyMap()

    private fun nameOf(chat: String) = firstIds[chat] ?: chat

    fun readHistoryPage(conversationId: String, file: String): List<BetaMessage>? = withFileLock {
        // Without it, all pages are as good as damaged. What is in the state stays readable.
        val key = keyStore.keyIn(historyKeySlot, create = false) ?: return@withFileLock null
        try {
            historyPages.read(key, nameOf(conversationId), file)
        } finally {
            key.fill(0)
        }
    }

    /** The next save deletes the page again unless it is listed there. */
    fun writeHistoryPage(conversationId: String, messages: List<BetaMessage>): String = withFileLock {
        val key = checkNotNull(keyStore.keyIn(historyKeySlot, create = true))
        try {
            folder.mayHoldOthers()
            historyPages.write(key, nameOf(conversationId), messages).also { fsyncDir() }
        } finally {
            key.fill(0)
        }
    }

    // --- Durable Pending Restore Transaction (Audit R5-H07 / R7-H01 / R7-H03 / R7-M01) ---
    // Stores full transaction JSON (including >4 KiB Falcon AccountStatement) in an AES-256-GCM encrypted
    // immutable file (`restore_tx.g<gen>.<sha16>.enc`), keeping ONLY a tiny (<140 B) witness pointer
    // inside CoppiceKeyStore (strictly below the 4,096-byte SealedKeyStore ceiling!).

    private fun getOrCreateRestoreTxKey(): ByteArray {
        val existing = restoreTxKeyStore.read(restoreTxKeySlot)
        if (existing != null) {
            return try {
                require(existing.size == 64) { "Corrupted restore-tx key slot" }
                existing.copyOfRange(32, 64)
            } finally {
                existing.fill(0)
            }
        }
        val key = PlatformCrypto.randomBytes(32)
        check(restoreTxKeyStore.compareExchange(restoreTxKeySlot, null, key)) {
            key.fill(0)
            "Failed to seal restore-tx encryption key"
        }
        return key
    }

    private fun restoreTxFile(gen: Long, digestHex: String): File =
        File(restoreTxDir, "restore_tx.g$gen.${digestHex.take(16)}.enc")

    private fun fsyncDirectory(targetDir: File) {
        val dfd = Os.open(targetDir.absolutePath, OsConstants.O_RDONLY, 0)
        try {
            Os.fsync(dfd)
        } finally {
            Os.close(dfd)
        }
    }

    /**
     * Audit Codex R11-H01 / R11-M01:
     * - Requires non-blank `tx.txId`.
     * - Enforces exact transaction ownership BEFORE overwriting any existing durable witness:
     *   if a witness already exists, `expectedExistingTxId` MUST match `current.txId` (zero silent takeover!).
     * - Throws [UncertainWitnessCommitException] whenever the Keystore CAS outcome is uncertain or
     *   post-CAS cold readback fails, so callers ALWAYS preserve `stagedNamespace`!
     */
    fun savePendingRestoreTransaction(
        tx: PendingRestoreTransaction,
        expectedExistingTxId: String? = null,
    ): PendingRestoreTransaction = withFileLock {
        require(tx.txId.isNotBlank()) { "Refusing to save restore transaction with blank txId" }
        savePendingRestoreTransactionUnlocked(tx, expectedExistingTxId)
    }

    /**
     * Android 12 to 14 erase Haydn's keys when the phone's screen lock is removed. What they sealed can never be opened
     * again, and a new restore can't be written over it. Only for a restore with the words, and never while the phone is
     * merely locked. The same goes for one that an early version began.
     */
    fun forgetUnreadableRestore() = withFileLock {
        val problem = runCatching { restoreTxKeyStore.read(restoreTxKeySlot)?.fill(0) }.exceptionOrNull()
        val isOld = problem == null && runCatching { readPendingRestoreTransactionUnlocked() }.exceptionOrNull() is OldAccountException
        if (!isOld && problem?.message != "Independent key is missing") return@withFileLock
        CoppiceKeyStore.eraseNamespace(appContext, restoreTxNamespace)
        _restoreTxKeyStore = CoppiceKeyStore(appContext, restoreTxNamespace)
        restoreTxDir.deleteInside { it.startsWith("restore_tx.") }
    }

    private fun savePendingRestoreTransactionUnlocked(
        tx: PendingRestoreTransaction,
        expectedExistingTxId: String?,
    ): PendingRestoreTransaction {
        restoreTxDir.mkdirs()
        val key = getOrCreateRestoreTxKey()
        var plain: ByteArray? = null
        var tmp: File? = null
        try {
            val prevRaw = restoreTxKeyStore.read(restoreTxWitnessSlot)
            val prevVer = prevRaw?.copyOfRange(0, 32)
            val prevGen = if (prevRaw != null && prevRaw.size > 32) {
                prevRaw.copyOfRange(32, prevRaw.size).toString(Charsets.UTF_8).split('|').firstOrNull()?.toLongOrNull() ?: 0L
            } else 0L
            prevRaw?.fill(0)

            if (prevVer != null) {
                val current = readPendingRestoreTransactionUnlocked()
                    ?: error("Restore transaction witness present but unreadable before save")
                // Audit Codex R12-L03: enforce BOTH current.txId == expectedExistingTxId AND tx.txId == expectedExistingTxId!
                check(expectedExistingTxId != null && current.txId == expectedExistingTxId && tx.txId == expectedExistingTxId) {
                    "Restore transaction ownership mismatch on save (expected=$expectedExistingTxId, new=${tx.txId}, active=${current.txId})"
                }
            } else {
                check(expectedExistingTxId == null) {
                    "Restore transaction expected existing txId=$expectedExistingTxId but none exists"
                }
            }

            val nextGen = maxOf(prevGen + 1L, tx.txGeneration)
            val stamped = tx.copy(txGeneration = nextGen)
            plain = json.encodeToString(stamped).toByteArray(Charsets.UTF_8)
            val aad = "$restoreTxNamespace|g=$nextGen".toByteArray(Charsets.UTF_8)
            val sealed = PlatformCrypto.aes256GcmEncrypt(key, plain, aad)
            val digestHex = PlatformCrypto.sha256(sealed).toHexLower()

            val target = restoreTxFile(nextGen, digestHex)
            check(!target.exists()) { "Restore transaction file collision: ${target.name}" }
            tmp = File(restoreTxDir, "restore_tx.tmp.${PlatformCrypto.randomBytes(8).toHexLower()}")
            FileOutputStream(tmp).use { fos ->
                fos.write(sealed)
                fos.fd.sync()
            }
            Os.rename(tmp.absolutePath, target.absolutePath)
            tmp = null
            fsyncDirectory(restoreTxDir)

            // Tiny (<140 B) witness pointer strictly under CoppiceKeyStore's 4,096-byte ceiling!
            val witnessBytes = "$nextGen|$digestHex|${stamped.phase.name}".toByteArray(Charsets.UTF_8)
            val casOk = try {
                restoreTxKeyStore.compareExchange(restoreTxWitnessSlot, prevVer, witnessBytes)
            } catch (t: Throwable) {
                throw UncertainWitnessCommitException("Restore transaction witness CAS outcome uncertain", t)
            }
            check(casOk) {
                "Restore transaction witness CAS conflict"
            }

            // Cold readback verification BEFORE returning — any failure AFTER CAS succeeded MUST be treated
            // as UncertainWitnessCommitException so the caller NEVER deletes the committed staged namespace!
            val readback = try {
                readPendingRestoreTransactionUnlocked()
            } catch (t: Throwable) {
                throw UncertainWitnessCommitException("Restore transaction cold readback failed after witness CAS", t)
            }
            if (readback == null || readback.txGeneration != nextGen || readback.accountIdHex != stamped.accountIdHex || readback.txId != stamped.txId) {
                throw UncertainWitnessCommitException("Restore transaction cold readback mismatch after witness CAS")
            }
            restoreTxDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("restore_tx.g") && f.name.endsWith(".enc") && f.name != target.name) {
                    f.delete()
                }
            }
            return stamped
        } finally {
            tmp?.delete()
            key.fill(0)
            plain?.fill(0)
        }
    }

    /**
     * Audit R7-M01: returns `null` ONLY when no pending restore witness exists.
     * Propagates Keystore-locked or ciphertext-integrity exceptions so `initialize()` fails closed!
     */
    fun readPendingRestoreTransaction(): PendingRestoreTransaction? = withFileLock {
        readPendingRestoreTransactionUnlocked()
    }

    private fun readPendingRestoreTransactionUnlocked(): PendingRestoreTransaction? {
        val raw = restoreTxKeyStore.read(restoreTxWitnessSlot) ?: return null
        val witnessText = try {
            require(raw.size > 32) { "Corrupted restore-tx witness slot" }
            raw.copyOfRange(32, raw.size).toString(Charsets.UTF_8)
        } finally {
            raw.fill(0)
        }
        val parts = witnessText.split('|')
        require(parts.size >= 2) { "Malformed restore-tx witness" }
        val gen = parts[0].toLongOrNull() ?: error("Malformed restore-tx generation")
        val digestHex = parts[1].lowercase()
        require(Regex("^[0-9a-f]{64}$").matches(digestHex)) { "Malformed restore-tx digest" }
        val file = restoreTxFile(gen, digestHex)
        require(file.exists()) { "Missing encrypted restore transaction file (${file.name})" }
        val sealed = file.readBytes()
        val actualDigest = PlatformCrypto.sha256(sealed).toHexLower()
        require(actualDigest == digestHex) { "Restore transaction ciphertext digest mismatch" }
        val keyRaw = restoreTxKeyStore.read(restoreTxKeySlot) ?: error("Missing restore-tx encryption key")
        val key = try {
            require(keyRaw.size == 64) { "Corrupted restore-tx key slot" }
            keyRaw.copyOfRange(32, 64)
        } finally {
            keyRaw.fill(0)
        }
        var plain: ByteArray? = null
        return try {
            val aad = "$restoreTxNamespace|g=$gen".toByteArray(Charsets.UTF_8)
            plain = PlatformCrypto.aes256GcmDecrypt(key, sealed, aad)
            savedInThisForm { json.decodeFromString<PendingRestoreTransaction>(plain.toString(Charsets.UTF_8)) }
        } finally {
            key.fill(0)
            plain?.fill(0)
        }
    }

    /**
     * Audit R8-H03 / R8-H04 / Codex R9-H02 / Codex R10-H02:
     * 1. Requires a non-empty `expectedTxId` proving ownership (zero nullable bypass!).
     * 2. Reads the current witness & transaction WITHOUT swallowing read failures (fails closed if unreadable!).
     * 3. Requires exact `current.txId == expectedTxId` match — throws `IllegalStateException` on mismatch!
     * 4. Uses SDK version-checked `CoppiceKeyStore.delete(slot, expectedVersion)` on ONLY the witness slot
     *    (keeping the namespace master key intact and functional), verifies `read(witnessSlot) == null`,
     *    and ONLY THEN deletes ciphertext files!
     */
    fun clearPendingRestoreTransaction(expectedTxId: String) = withFileLock {
        require(expectedTxId.isNotBlank()) { "Refusing to clear restore transaction without owned txId" }
        val rawWitness = restoreTxKeyStore.read(restoreTxWitnessSlot)
        if (rawWitness == null) {
            restoreTxDir.listFiles()?.forEach { f ->
                if (f.name.startsWith("restore_tx.")) f.delete()
            }
            return@withFileLock
        }
        val expectedVer = try {
            require(rawWitness.size >= 32) { "Corrupted restore-tx witness slot" }
            rawWitness.copyOfRange(0, 32)
        } finally {
            rawWitness.fill(0)
        }
        // Propagate any read/decryption failure instead of treating unreadable state as null!
        val current = readPendingRestoreTransactionUnlocked()
            ?: error("Restore transaction witness present but unreadable during clear")
        // Audit Codex R11-M01: require exact non-blank txId match.
        check(current.txId.isNotBlank() && current.txId == expectedTxId) {
            "Restore transaction ownership mismatch (expected=$expectedTxId, active=${current.txId})"
        }
        check(restoreTxKeyStore.delete(restoreTxWitnessSlot, expectedVer)) {
            "Restore transaction witness version-checked delete conflict"
        }
        val postRead = restoreTxKeyStore.read(restoreTxWitnessSlot)
        if (postRead != null) {
            postRead.fill(0)
            error("Restore transaction witness still present after delete")
        }
        restoreTxDir.listFiles()?.forEach { f ->
            if (f.name.startsWith("restore_tx.")) f.delete()
        }
    }

    private fun recoverySlotFor(accountIdHex: String): String {
        val clean = accountIdHex.trim().lowercase()
        require(Regex("^[0-9a-f]{64}$").matches(clean)) { "Invalid account ID for recovery phrase binding" }
        return "mnemonic.24words.$clean"
    }

    /** Audit R4-H08: bind pending recovery phrase strictly to `accountIdHex` and verify readback! */
    fun savePendingRecoveryWords(accountIdHex: String, words: List<String>) {
        require(words.size == 24 && Bip39.validate24Words(words)) { "Refusing to seal invalid 24-word mnemonic" }
        val slot = recoverySlotFor(accountIdHex)
        val bytes = words.joinToString(" ").toByteArray(Charsets.UTF_8)
        try {
            val existing = recoveryKeyStore.read(slot)
            val expectedVer = existing?.copyOfRange(0, 32)
            existing?.fill(0)
            check(recoveryKeyStore.compareExchange(slot, expectedVer, bytes)) {
                "Failed to seal account-bound pending recovery words"
            }
            // Verify immediate cold readback matches before returning
            val checkWords = readPendingRecoveryWords(accountIdHex)
            check(checkWords == words) { "Pending recovery words readback verification failed" }
        } finally {
            bytes.fill(0)
        }
    }

    fun readPendingRecoveryWords(accountIdHex: String): List<String>? {
        if (!Regex("^[0-9a-f]{64}$").matches(accountIdHex.trim().lowercase())) return null
        val slot = recoverySlotFor(accountIdHex)
        val raw = recoveryKeyStore.read(slot) ?: return null
        return try {
            if (raw.size <= 32) return null
            val text = raw.copyOfRange(32, raw.size).toString(Charsets.UTF_8)
            val words = text.split(' ').filter { it.isNotBlank() }
            if (words.size == 24 && Bip39.validate24Words(words)) words else null
        } finally {
            raw.fill(0)
        }
    }

    fun erasePendingRecoveryWords(): Boolean {
        CoppiceKeyStore.eraseNamespace(appContext, recoveryNamespace)
        _recoveryKeyStore = CoppiceKeyStore(appContext, recoveryNamespace)
        return true
    }

    fun hasPendingRecoveryWords(accountIdHex: String): Boolean {
        if (!Regex("^[0-9a-f]{64}$").matches(accountIdHex.trim().lowercase())) return false
        val probe = recoveryKeyStore.read(recoverySlotFor(accountIdHex))
        return try {
            probe != null
        } finally {
            probe?.fill(0)
        }
    }

    private fun backupSubkeysSlotFor(accountIdHex: String): String {
        val clean = accountIdHex.trim().lowercase()
        require(Regex("^[0-9a-f]{64}$").matches(clean)) { "Invalid account ID for backup subkey binding" }
        return "backup.subkeys.$clean"
    }

    /**
     * Hardware-sealed storage for derived 32-byte `dirKey` + 32-byte `archiveKey` (64 bytes total),
     * bound strictly to `accountIdHex`. NEVER stores the 24-word BIP39 root seed.
     */
    fun saveBackupSubkeys(accountIdHex: String, dirKey: ByteArray, archiveKey: ByteArray) {
        require(dirKey.size == 32 && archiveKey.size == 32) { "Backup subkeys must be 32 bytes each" }
        val slot = backupSubkeysSlotFor(accountIdHex)
        val combined = ByteArray(64)
        dirKey.copyInto(combined, 0)
        archiveKey.copyInto(combined, 32)
        try {
            val existing = backupKeysStore.read(slot)
            val expectedVer = existing?.copyOfRange(0, 32)
            existing?.fill(0)
            check(backupKeysStore.compareExchange(slot, expectedVer, combined)) {
                "Failed to seal account-bound backup subkeys"
            }
        } finally {
            combined.fill(0)
        }
    }

    /** Returns `(dirKey32, archiveKey32)` owned by caller (caller MUST zeroize after use!). */
    fun readBackupSubkeys(accountIdHex: String): Pair<ByteArray, ByteArray>? {
        if (!Regex("^[0-9a-f]{64}$").matches(accountIdHex.trim().lowercase())) return null
        val raw = backupKeysStore.read(backupSubkeysSlotFor(accountIdHex)) ?: return null
        return try {
            if (raw.size != 32 + 64) return null
            raw.copyOfRange(32, 64) to raw.copyOfRange(64, 96)
        } finally {
            raw.fill(0)
        }
    }

    /**
     * Audit R4-H07 / R5-H01 / R8-H03 / Neon R9-H01: erase app-state namespaces AND rebuild fresh [CoppiceKeyStore] handles.
     * - When `preserveRestoreTransaction == true`, keeps `restoreTxNamespace` + `restore_tx.*` intact so a crash
     *   between wiping locked/corrupted app state and committing the promoted bundle still resumes cleanly!
     * - When `preserveRecoveryWords == true`, keeps `recoveryNamespace` intact so newly generated 24-word recovery
     *   phrases on fresh-account reset survive crash recovery!
     * Returns false if a file is still there.
     */
    fun wipeAll(
        preserveRestoreTransaction: Boolean = false,
        preserveRecoveryWords: Boolean = false,
    ): Boolean = withFileLock {
        expectedWitnessVersion = null
        lastCommittedGeneration = 0L
        commitUncertain = false
        mediaCache.clear()
        pictures.clear()
        directFiles.clear()
        noteFiles.clear()
        postFiles.clear()
        largeFiles.clear()
        CoppiceKeyStore.eraseNamespace(appContext, namespace)
        CoppiceKeyStore.eraseNamespace(appContext, witnessNamespace)
        CoppiceKeyStore.eraseNamespace(appContext, backupKeysNamespace)
        if (!preserveRecoveryWords) {
            CoppiceKeyStore.eraseNamespace(appContext, recoveryNamespace)
        }
        if (!preserveRestoreTransaction) {
            CoppiceKeyStore.eraseNamespace(appContext, restoreTxNamespace)
        }
        refreshKeyStores(
            includeRestoreTx = !preserveRestoreTransaction,
            includeRecovery = !preserveRecoveryWords,
        )
        folder.mayHoldOthers()
        val stateGone = dir.deleteInside { it.startsWith("state.g") || OLD_STATE_FILE.matches(it) || historyPages.isLeftOver(it, used = emptySet()) }
        val restoreGone = preserveRestoreTransaction || restoreTxDir.deleteInside { it.startsWith("restore_tx.") }
        stateGone && restoreGone
    }
}
