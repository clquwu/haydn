package chat.haydn.shared

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.EncodeDefault.Mode.NEVER
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

const val WAITING_FOR_USERNAME = "Waiting for username to be set"
const val WAITING_TO_REMOVE_USERNAME = "Waiting to remove username"
const val CHECKING_USERNAME = "Checking whether you have a public username…"

/**
 * Complete reactive application state for Haydn Android Beta (pure KMP `commonMain`).
 * Maps cleanly onto the locked Material 3 Expressive `designSystem` screens AND
 * future iOS SwiftUI views.
 */
@Serializable
enum class StorageInitState {
    INITIALIZING,
    FRESH,
    READY,
    LOCKED_OR_CORRUPTED,
    /** The account is whole, and its keys open again once the phone is unlocked with its PIN or fingerprint. */
    WAITS_FOR_UNLOCK,
}

@Serializable
data class HaydnAppState(
    val storageInitState: StorageInitState = StorageInitState.INITIALIZING,
    val hasPendingRestore: Boolean = false,
    /** Nothing can open the saved account any more, so starting over may be offered. */
    @Transient val accountLost: Boolean = false,
    /** By message. */
    @Transient val largeFiles: Map<String, LargeFileView> = emptyMap(),
    val isOnboarded: Boolean = false,
    val meName: String = "",
    val meHandle: String = "",
    /** True ONLY after the user explicitly opts in to publish their exact-match handle. */
    val publicHandlePublished: Boolean = false,
    /** Audit Codex R11-H04 / R12-H04: exact operator origins where our public handle is published, pending publish, pending removal, or unknown (post-restore). */
    val publishedHandleOrigins: List<String> = emptyList(),
    val pendingHandlePublishOrigins: List<String> = emptyList(),
    val pendingHandleUnpublishOrigins: List<String> = emptyList(),
    val handleDiscoveryUnknown: Boolean = false,
    val meAccountIdHex: String = "",
    /** By account, also this one, the hash of its picture. The pictures are in files of their own. */
    val pictures: Map<String, String> = emptyMap(),
    val meDeviceIdHex: String = "",
    val wordsSaved: Boolean = false,
    val showProgressiveRecoveryNudge: Boolean = false,
    val relayUrls: List<String> = listOf("http://127.0.0.1:8787"),
    val relayConnected: Boolean = false,
    /** Only one server answers, and it would see the IP address and the account together. */
    val waitsForServers: Boolean = false,
    /** Somebody used the 24 words on another phone, and this one is off the account's list since then. */
    val replacedAtMs: Long = 0L,
    /** Chats whose servers are all gone. Nothing reaches the other person there. */
    val chatsCutOff: Set<String> = emptySet(),
    val relayOperatorLabel: String = "Not connected to a server yet",
    /** Optional SOCKS5 proxy (`host:port`, e.g. `127.0.0.1:9050` for Tor/Orbot). Fail-closed when set! */
    val socks5ProxyAddress: String = "",
    val hideIpFromContacts: Boolean = false,
    val keepChatsOnTwoServers: Boolean = true,
    /** See `Quilibrium.kt`. Only in chats where both people have it on, and only while the app knows nodes. */
    val messagesOverQuilibrium: Boolean = true,
    val genericLockscreenAlerts: Boolean = true,
    /** Keeps checking for calls and messages while the app is closed. */
    val stayConnected: Boolean = true,
    val showChatPrivacyBanner: Boolean = true,
    val messageBackupEnabled: Boolean = true,
    /** Set once the message backup is full: it only has messages that are newer than this. */
    val messageBackupKeepsSinceMs: Long = 0L,
    /** Every message up to then is in the message backup on a server. 0 before the first time. */
    val messagesSavedUpToMs: Long = 0L,
    /** Since when no server takes the message backup. 0 when it works. */
    val messageBackupFailsSinceMs: Long = 0L,
    /** Since when some older messages on this phone can't be read for the backup. */
    val olderMessagesUnreadSinceMs: Long = 0L,
    /** A restore still waits for some of the messages. */
    val restoringMessages: Boolean = false,
    /** Servers that still have the message backup after it was turned off. */
    val oldBackupsToDelete: Int = 0,
    /** No server has the contact list as it is now. */
    val contactListNotSaved: Boolean = false,
    /** When a server got it the last time. */
    val contactListSavedAtMs: Long = 0L,
    /** Chats that didn't fit into the contact backup. */
    val chatsNotInBackup: Int = 0,
    /** Chats that are in it, but without their name. */
    val namesNotInBackup: Int = 0,
    /** Chats and own groups that are in it, but without what they need to go on after a restore. */
    val chatsThatStopAfterRestore: Int = 0,
    /** The same for Spaces. */
    val spacesNotInBackup: Int = 0,
    /** The Spaces in the newest contact list that a server has. Without theirs, an owner who loses this phone loses the Space. */
    val spacesInBackup: Set<String> = emptySet(),
    @SerialName("readReceipts") val readReceiptsEnabled: Boolean = true,
    /** Both people have to have it on, like with [readReceiptsEnabled]. */
    val typingIndicatorEnabled: Boolean = true,
    /** On an unlocked phone, alerts show who wrote and what, and can be answered. */
    val messagesInAlerts: Boolean = true,
    /** Says so before it sends a photo whose place it took out. */
    val tellAboutPhotoPlaces: Boolean = true,
    /** Asks before it sends a file, which can say where it was made. */
    val askBeforeFiles: Boolean = true,
    val appLockEnabled: Boolean = false,
    val passkeyEnabled: Boolean = false,
    val passkeyLabel: String = "",
    val passkeyPublicKeyHex: String = "",
    val conversations: List<BetaConversation> = emptyList(),
    val activeConversationId: String? = null,
    val pendingRequests: List<PendingInviteRequest> = emptyList(),
    val pendingHandleRequests: List<PendingHandleRequest> = emptyList(),
    val activeInviteCode: String? = null,
    val activeInviteLink: String? = null,
    /** Invites that nobody used yet, the newest first. The one above is one of them, until somebody answers it. */
    val openInvites: List<OpenInvite> = emptyList(),
    val linkedDevices: List<LinkedDeviceInfo> = emptyList(),
    /** Servers that may still accept a removed device, because they haven't confirmed the account's new record. */
    val removalNotConfirmedBy: List<String> = emptyList(),
    val activeDeviceLinkSession: DeviceLinkSession? = null,
    val spaceHubUrls: List<String> = listOf("http://127.0.0.1:8788"),
    val spaces: List<BetaSpace> = emptyList(),
    val deletedSpaces: List<DeletedSpace> = emptyList(),
    /** From a restore, and not open again yet. */
    val waitingSpaces: List<RecoverySpaceEntry> = emptyList(),
    /** Those of them that this phone hasn't asked for yet, because their time comes later. */
    val spacesOpenLater: Set<String> = emptySet(),
    /** The Space chosen while setting up the account isn't joined yet. */
    val joinsChosenSpace: Boolean = false,
    val accountDeletion: AccountDeletion? = null,
    val activeSpaceId: String? = null,
    /** Up to when each Space hub told about news, by its own clock. */
    val spaceNewsUpToMs: Map<String, Long> = emptyMap(),
    val activeSpaceChannelId: String? = null,
    val favoriteGifs: List<GifSearchItem> = emptyList(),
    /** By the ID of the file. */
    val lostFiles: Map<String, LostFile> = emptyMap(),
    /** A request to chat that waited on this phone couldn't be sent. Stays until the user has seen it. */
    val requestNotSent: Boolean = false,
    val lastSyncLabel: String = "Ready",
    val lastError: String? = null,
) {
    // Audit H-09: never silently redirect sends to an arbitrary first conversation when activeConversationId is unset/stale!
    val activeConversation: BetaConversation?
        get() = activeConversationId?.let { id -> conversations.firstOrNull { it.id == id } }

    private val awaitingRemoval: Boolean
        get() = pendingHandleUnpublishOrigins.isNotEmpty() || (!publicHandlePublished && publishedHandleOrigins.isNotEmpty())

    // A partial confirmation must not hide an outstanding change or suggest the account is private.
    fun usernameStatus(inSettings: Boolean = false): String = when {
        pendingHandlePublishOrigins.isNotEmpty() -> WAITING_FOR_USERNAME
        awaitingRemoval -> WAITING_TO_REMOVE_USERNAME
        publicHandlePublished && meHandle.isNotBlank() ->
            if (inSettings) "Active: @$meHandle" else "@$meHandle · Public username"
        handleDiscoveryUnknown || publicHandlePublished -> CHECKING_USERNAME
        else -> if (inSettings) "No public username" else "Invite only · No public username"
    }

    /** Nobody else can use the invite [token] any more, so it isn't shown any more. A newer one stays. */
    fun withoutInvite(token: String): HaydnAppState = if (activeInviteCode == token) copy(activeInviteCode = null, activeInviteLink = null) else this

    /** With a proxy everything goes through it, so calls can't connect directly either. */
    val callsHideIp: Boolean get() = hideIpFromContacts || socks5ProxyAddress.isNotBlank()

    /** Plain-language "Who can see what?" rows reflecting actual active settings. */
    fun privacyTransparencyRows(list: ServerList? = null, canUseQuilibrium: Boolean = false, readsQuilibrium: Boolean = false): List<PrivacyObserverRow> = listOf(
        PrivacyObserverRow(
            observer = "Message content & voice notes",
            visibility = "Only the people in each chat can read your messages and listen to voice notes. To be sure who that is, compare security codes.",
        ),
        PrivacyObserverRow(
            observer = "Servers that deliver your messages",
            visibility = "These servers can’t read your messages, files, the names on invites, or requests to chat. They see two accounts that were made for this chat, when you write, and how much. They could work out who is behind them, and keep records. " + (when {
                socks5ProxyAddress.isNotBlank() ->
                    "They see the address of your proxy, not your own."
                OhttpRoutingPolicy.isAutoTwoHopActive(relayUrls) ->
                    "Your requests go through a second server, which sees your IP address but can’t read them. The server that reads them doesn’t see your IP address. If the same people run both, or the two share records, they could link your IP address to your account. " +
                        (if (list?.hasSeveralOperators != true) "Haydn runs all of its own servers today. " else "Settings shows who runs each server. ") +
                        (if (list != null && ServerChoice(list).run { passers.isNotEmpty() && relayUrls.all(::isListed) }) "The second server is run by somebody else and keeps none of your chats. While it doesn’t answer, one of the others does its work. " else "") +
                        "During a call, the call server sees both."
                else ->
                    "With only one server, it also sees your IP address. To hide it, add a second server from somebody else, or a proxy such as Tor."
            }) + if (linkedDevices.any { !it.isCurrentDevice }) {
                " Your linked browser contacts one server directly, so that server sees the computer’s IP address together with your account."
            } else {
                ""
            },
        ),
        PrivacyObserverRow(
            observer = "Your IP address with contacts",
            visibility = if (socks5ProxyAddress.isNotBlank()) {
                "Hidden from contacts, because you use a proxy. Calls go through it to a call server. If either doesn’t answer, calls stop instead of exposing your IP."
            } else if (hideIpFromContacts) {
                "Hidden from contacts. Files, voice notes and calls go through a server. If no call server is available, calls stop instead of exposing your IP."
            } else {
                "People in your calls and voice channels can see it, because calls connect directly when they can. So can the person in a chat, because files go straight from phone to phone when they can. To prevent that, turn on “Hide my IP address from contacts”. Messages never show it to them."
            },
        ),
        PrivacyObserverRow(
            observer = "Sia nodes that store files",
            visibility = "Sia is a network of computers that many people run. Your servers keep photos, voice notes and files there in encrypted pieces, and get them back for you. The nodes don’t see your IP address, aren’t told who you are, and can’t see what’s inside.",
        ),
        PrivacyObserverRow(
            observer = "When you read a message",
            visibility = if (readReceiptsEnabled) {
                "In chats with one person, they see when you’ve read their messages and you see when they’ve read yours. Read receipts are encrypted, but the servers see that your phone sent something and may guess what it was."
            } else {
                "Off. Others can’t see when you’ve read a message, and you can’t see when they have."
            },
        ),
        PrivacyObserverRow(
            observer = "Finding you by username",
            visibility = buildList {
                if (pendingHandlePublishOrigins.isNotEmpty()) {
                    add("$WAITING_FOR_USERNAME. People may already be able to find you.")
                }
                if (awaitingRemoval) {
                    add("$WAITING_TO_REMOVE_USERNAME. People may still be able to find you.")
                }
                if (publicHandlePublished && meHandle.isNotBlank()) {
                    add("Published (@$meHandle). People can request a chat if they type your exact username.")
                }
            }.joinToString(" ").ifEmpty {
                if (handleDiscoveryUnknown || publicHandlePublished) CHECKING_USERNAME
                else "Off. People need a private invite link to start a chat."
            },
        ),
        PrivacyObserverRow(
            observer = "Lock screen & Android backups",
            visibility = (if (genericLockscreenAlerts) "Notifications hide names and messages while locked."
                else "Notifications hide messages while locked, but a call shows who you’re talking to.") + " Android leaves your keys and chats out of cloud backups and transfers to other devices.",
        ),
        PrivacyObserverRow(
            observer = "Message history backup",
            visibility = if (messageBackupEnabled) {
                "On by default. Chat history is encrypted on this device into fixed-size chunks before it’s saved on your servers, so your 24 recovery words restore your chats."
            } else {
                "Off. Your 24 recovery words restore your account and contacts, not old messages."
            },
        ),
        PrivacyObserverRow(
            observer = "Hiding & disappearing messages",
            visibility = "“Hide on this phone” only hides the message here. Others can still see it. Haydn deletes disappearing messages on every phone in the chat when their time is up. A phone that is off, or has closed Haydn, deletes them the next time Haydn runs. Someone can still copy or photograph them first. The same goes for messages you edit or delete for everyone.",
        ),
        PrivacyObserverRow(
            observer = "Spaces",
            visibility = "The servers of a Space can read its channels and could listen to its voice channels. Only private vaults are encrypted like your chats. Everybody in a Space can see your name there." +
                " The servers also see " + (if (socks5ProxyAddress.isNotBlank()) "your proxy’s address." else "your IP address."),
        ),
        PrivacyObserverRow(
            observer = "Hidden details in files",
            visibility = "Photos and videos lose hidden details, such as where they were taken, before they’re sent. PDFs and other files arrive exactly as they are.",
        ),
    ) + listOfNotNull(
        PrivacyObserverRow(
            observer = "Quilibrium nodes",
            visibility = "In chats where both of you have Quilibrium on, its nodes see " +
                (if (socks5ProxyAddress.isNotBlank()) "your proxy’s address" else "your IP address") +
                ", the other person’s, and the time and size of encrypted messages. They don’t see your accounts, names, or what you write. Haydn’s servers still hear that something was sent, so they can wake the other phone." +
                (if (messagesOverQuilibrium) "" else " You turned this off. For up to 8 days, this phone still looks there for messages that were already on their way."),
        ).takeIf { (messagesOverQuilibrium && canUseQuilibrium) || readsQuilibrium },
    )
}

/** The chat with nobody else. Nothing of it is sent to anyone, and it only leaves this phone in the message backup. */
const val NOTES_CHAT = "note-to-self"

val BetaConversation.isNotes: Boolean get() = id == NOTES_CHAT

@Serializable
data class BetaConversation(
    val id: String,
    val coppiceGroupIdHex: String,
    val title: String,
    val peerAccountIdHex: String,
    val isGroup: Boolean = false,
    val memberNames: List<String> = emptyList(),
    val trustStatus: BetaTrustStatus = BetaTrustStatus.UNVERIFIED,
    val verifiedDateLabel: String = "",
    /** The user checked the security code with another phone of this person, before this chat. */
    val isNewPhoneSinceCheck: Boolean = false,
    val safetyCode: String = "",
    val unreadCount: Int = 0,
    /** The messages behind [unreadCount]. */
    val unreadIds: List<String> = emptyList(),
    val isLocked: Boolean = false,
    val isReadOnlyArchive: Boolean = false,
    val archiveDividerNote: String? = null,
    val isLocalCoppiceBacked: Boolean = false,
    /** Audit Codex R11-L07: computed atomically inside publishUiState() under stateMutex. */
    val hasOlderMessages: Boolean = false,
    /** The newest time up to which messages can be missing in [messages] until they are loaded. */
    val olderUpToMs: Long? = null,
    val messages: List<BetaMessage> = emptyList(),
    /** Timer for messages sent from now on. 0 means off. */
    val disappearingSeconds: Int = 0,
    /** The time its sender gave the last change. Only for comparing: that clock can be wrong. */
    val disappearingSetAtMs: Long = 0L,
    /** The event that set it, which decides between two changes made at the same moment. */
    val disappearingSetBy: String = "",
    /** The other person also uses this server for the chat. Contacting it shows it this phone, so the user decides. */
    val offeredServer: String = "",
    /** The newest message from the other person that they were told is read. */
    val toldReadUpTo: String = "",
    /** My messages up to this time (by this phone's clock) were read, as the other person said at [readByPeerAtMs]. */
    val readByPeerUpToMs: Long = 0L,
    val readByPeerAtMs: Long = 0L,
    /** New messages here don't alert. Calls still ring. */
    val muted: Boolean = false,
    /** When it was pinned to the top of the list. 0 means it isn't. */
    val pinnedAtMs: Long = 0L,
    /** Until the chat is opened again. */
    val markedUnread: Boolean = false,
    /** Nothing from this person reaches this phone any more. */
    val blocked: Boolean = false,
    /** Of a group. Only for the screen. */
    val groupMembers: List<GroupMember> = emptyList(),
    /** Whether this account made that group, so it can change it. */
    val ownsGroup: Boolean = false,
    /** One of the two has a new phone since then, and the chat gets new keys. What is written now waits. Only for the screen. */
    val waitsSinceMs: Long = 0L,
    /** Restored without the key for late lists, so the 24 words are needed to go on. Only for the screen. */
    val needsWords: Boolean = false,
    /** The number that this chat had at first. It gets another one with new keys. Only for the screen. */
    val firstId: String = "",
)

@Serializable
data class GroupMember(val account: String, val name: String, val isOwner: Boolean, val isMe: Boolean)

@Serializable
enum class BetaTrustStatus {
    UNVERIFIED,
    VERIFIED,
    KEY_CHANGED,
}

/** Where an encrypted file is and how it opens, see `FilePieces.kt`. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class ChatFile(
    /** In a Space the same as [listHash]. */
    val id: String,
    val keyHex: String,
    /** The SHA-256 of the list that the file begins with. Whatever a server gives is checked against it before it is decrypted. */
    val listHash: String,
    val sizeBytes: Long,
    /** Which servers have it. Empty for one that came straight from the other phone, and in a Space. */
    @EncodeDefault(NEVER) val servers: List<String> = emptyList(),
    /** Of a photo, the way it is shown. 0 if unknown. */
    @EncodeDefault(NEVER) val width: Int = 0,
    @EncodeDefault(NEVER) val height: Int = 0,
)

/** Every change saves all recent messages again, so what is usually empty isn't written. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class BetaMessage(
    val eventIdHex: String,
    val coppiceMessageIdHex: String? = null,
    /** Audit Codex R10-M11: native Coppice SQLite message cursor for exact older-history paging. */
    val coppiceCursor: Long? = null,
    val outboxSequence: Long? = null,
    val fromMe: Boolean,
    val senderName: String?,
    /** In a group, the account it really came from, because names change. */
    val senderAccount: String? = null,
    val text: String? = null,
    val replyToEventIdHex: String? = null,
    val replyPreviewText: String? = null,
    /** When the quoted message disappears, and [replyPreviewText] with it. */
    val replyExpiresAtMs: Long? = null,
    @EncodeDefault(NEVER) val reactions: Map<String, String> = emptyMap(),
    val voiceDurationMs: Int? = null,
    val voiceCaption: String? = null,
    val fileName: String? = null,
    val fileMimeType: String? = null,
    val fileSizeLabel: String? = null,
    /** Only of a video from an app that says so. */
    @EncodeDefault(NEVER) val video: VideoLook? = null,
    /** What was sent, also of a voice note. Null for a [largeFileIdHex]. */
    @EncodeDefault(NEVER) val file: ChatFile? = null,
    /** A file that comes in pieces, see [HaydnAppState.largeFiles]. */
    @EncodeDefault(NEVER) val largeFileIdHex: String? = null,
    val createdAtMs: Long,
    val timeLabel: String,
    val delivery: BetaDeliveryStatus? = null,
    @EncodeDefault(NEVER) val hiddenLocally: Boolean = false,
    /** When this phone deletes the message. Null keeps it. */
    val expiresAtMs: Long? = null,
    /** A line about the chat itself, such as a timer change. Not something a person wrote. */
    @EncodeDefault(NEVER) val isNotice: Boolean = false,
    /** Such a line that asks the user to look at who is in the group. */
    @EncodeDefault(NEVER) val opensMembers: Boolean = false,
    /** When its sender changed the text last, by the sender's clock. */
    @EncodeDefault(NEVER) val editedAtMs: Long? = null,
    /** Its sender deleted it for everyone, so nothing but its place is left. */
    @EncodeDefault(NEVER) val isDeleted: Boolean = false,
    /** A photo that can be opened one time. Afterwards nothing is left of it, as if it was deleted. Its sender can't open it. */
    @EncodeDefault(NEVER) val viewOnce: Boolean = false,
)

enum class LargeFileState {
    /** The other person sent it, and nobody asked for it yet. */
    OFFERED,
    /** Until both phones are there. */
    WAITS,
    /** The servers pass on no more of it today, see `PassedOn.kt`. */
    WAITS_FOR_TOMORROW,
    ON_SERVERS,
    /** The other phone has it. */
    ARRIVED,
    /** It is on this phone. */
    HERE,
    /** The servers of a group no longer have it. */
    GONE,
}

/** Where a large file is. How much of one that moves is through says [HaydnBetaController.largeFileProgress]. */
data class LargeFileView(val state: LargeFileState, val mine: Boolean)

@Serializable
enum class BetaDeliveryStatus {
    QUEUED_OFFLINE,
    SENDING,
    SENT_TO_RELAY,
    DELIVERED_TO_DEVICE,
    QUARANTINED_REVOKED,
    FAILED,
}

data class LocalSearchHit(
    val conversationId: String,
    val conversationTitle: String,
    val messageId: String,
    val snippet: String,
    val timeLabel: String,
    val expiresAtMs: Long? = null,
)

/** Where the search of a chat begins: before all of its loaded messages. */
internal const val LOADED_PART = -1L

/**
 * The matches among the loaded messages, one chat after the other until there are [enough]. Also returns where to go on the
 * next time in the chats that are left, which is what [from] takes. That is always below zero.
 */
internal fun List<BetaConversation>.searchVisible(
    query: String,
    enough: Int,
    from: Map<String, Long> = emptyMap(),
    timeOf: (BetaMessage) -> String = { it.timeLabel },
): Pair<List<LocalSearchHit>, Map<String, Long>> {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return emptyList<LocalSearchHit>() to emptyMap()
    val hits = mutableListOf<LocalSearchHit>()
    val left = mutableMapOf<String, Long>()
    for (chat in this) {
        if (chat.isLocked) continue
        val start = from[chat.id] ?: LOADED_PART
        if (hits.size >= enough) {
            left[chat.id] = start
            continue
        }
        // By time, because places in the list change when messages come and go.
        val after = LOADED_PART - 1 - start
        var readTo = after
        for (msg in chat.messages.sortedBy { it.createdAtMs }) {
            if (msg.hiddenLocally || msg.createdAtMs <= after) continue
            if (msg.viewOnce) continue
            val text = msg.text ?: msg.voiceCaption ?: msg.fileName ?: continue
            if (text.lowercase().contains(needle)) {
                if (hits.size >= enough && msg.createdAtMs > readTo) {
                    left[chat.id] = LOADED_PART - 1 - readTo
                    break
                }
                readTo = msg.createdAtMs
                hits += LocalSearchHit(
                    conversationId = chat.id,
                    conversationTitle = chat.title,
                    messageId = msg.eventIdHex,
                    snippet = text.take(120),
                    timeLabel = timeOf(msg),
                    expiresAtMs = msg.expiresAtMs,
                )
            }
        }
    }
    return hits to left
}

/** Audit Codex R11-M10: explicit resumable search result distinguishing exhaustive vs partial scan. */
data class LocalSearchResult(
    val hits: List<LocalSearchHit>,
    val truncated: Boolean = false,
    val nextResumeCursors: Map<String, Long> = emptyMap(),
    /** Some older messages are damaged, so there may be more matches. */
    val incomplete: Boolean = false,
)

/** Audit Codex R11-M06: distinguishes uncertain durable outbox commit from ordinary pre-commit rejection. */
class UncertainAdmissionException(
    val eventIdHex: String,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

data class PrivacyObserverRow(
    val observer: String,
    val visibility: String,
)
