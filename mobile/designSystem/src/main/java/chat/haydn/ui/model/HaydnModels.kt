package chat.haydn.ui.model

import java.text.BreakIterator

import androidx.compose.runtime.Immutable

// Immutable UI models shared by every Haydn variant. All user-facing wording comes from
// ui-proposals.md §3 ("the wording is product, not styling"), so it lives here and not in the screens.

/** Trust in a contact's keys, always stated in words. */
@Immutable
sealed interface TrustState {
    /** Verified in person by scanning a QR code. [dateLabel] may be blank when the date is unknown. */
    data class Verified(val dateLabel: String) : TrustState

    data object Unverified : TrustState

    /** Sending is paused until the user starts a new chat. */
    data class KeyChanged(val detail: String) : TrustState
}

/** Thread-header / contact-page wording for a trust state. */
fun TrustState.label(): String = when (this) {
    is TrustState.Verified, TrustState.Unverified -> "Chat"
    is TrustState.KeyChanged -> "Device changed. Sending paused"
}

/** Delivery state of an outgoing message, shown once per conversation as the tail line. */
@Immutable
sealed interface DeliveryState {
    data object WaitingForConnection : DeliveryState
    data object Sending : DeliveryState
    data object Sent : DeliveryState

    /** Not everyone in the group has it. [text] says who doesn't. */
    data class SentToSome(val text: String) : DeliveryState
    data object Delivered : DeliveryState
    data class Read(val time: String) : DeliveryState

    /** Not picked up within 7 days and parked on the network. Nothing is wrong. */
    data class Held(val recipientFirstName: String, val explanation: String) : DeliveryState

    data object Failed : DeliveryState
}

/** Tail-line wording for a delivery state. */
fun DeliveryState.label(): String = when (this) {
    DeliveryState.WaitingForConnection -> "Waiting for connection"
    DeliveryState.Sending -> "Sending…"
    DeliveryState.Sent -> "Sent"
    is DeliveryState.SentToSome -> text
    DeliveryState.Delivered -> "Delivered"
    is DeliveryState.Read -> "Read $time"
    is DeliveryState.Held -> "Held for $recipientFirstName"
    DeliveryState.Failed -> "Not sent"
}

/** How a file travels. Drives the single meta line on a file card. */
@Immutable
sealed interface FileTransport {
    /** Both sides online: sent device to device. */
    data object Direct : FileTransport

    /** Sent through an operator relay. */
    data object Relay : FileTransport

    /**
     * Stored on Sia while the recipient is offline, kept 7 days.
     * [downloadingProgress] is 0..1 while transferring, null otherwise.
     */
    data class Sia(
        val expiryLabel: String,
        val downloadingProgress: Float? = null,
        val progressLabel: String? = null,
    ) : FileTransport

    /** Past the 7-day window. */
    data object Expired : FileTransport
}

@Immutable
data class FileAttachment(
    val name: String,
    val sizeLabel: String,
    val transport: FileTransport,
    val isGif: Boolean = false,
    val isPhoto: Boolean = false,
) {
    /** Short upper-case type label for the file tile ("PDF", "ZIP"); empty when there is no extension. */
    val typeLabel: String
        get() = name.substringAfterLast('.', missingDelimiterValue = "").take(4).uppercase()
}

@Immutable
data class ConversationItem(
    val id: String,
    val title: String,
    val isGroup: Boolean,
    val memberCount: Int?,
    val initials: String,
    /** Pairwise trust. Groups carry no pairwise trust; their value is never displayed. */
    val trust: TrustState,
    val previewText: String,
    /** "You", "Inès", … or null for a 1-to-1 message from the other person. */
    val previewSender: String?,
    val timeLabel: String,
    val unreadCount: Int,
    /** Delivery state of the conversation's last outgoing message, when it needs to be surfaced. */
    val tailState: DeliveryState?,
    val hasKeyChangeWarning: Boolean,
    val muted: Boolean = false,
    val pinned: Boolean = false,
    /** The user wants to come back to it, although everything in it was read. */
    val markedUnread: Boolean = false,
    /** The other person, not in a group. */
    val account: String? = null,
) {
    val unread get() = unreadCount > 0 || markedUnread

    /** Preview with the sender prefix, e.g. "Inès: I'll bring…". */
    val previewLine: String
        get() = previewSender?.let { "$it: $previewText" } ?: previewText
}

@Immutable
data class ChatMessage(
    val id: String,
    /** Display name of the sender; null for messages from me. */
    val senderName: String?,
    val fromMe: Boolean,
    val text: String?,
    val file: FileAttachment?,
    val timeLabel: String,
    /** Delivery state for outgoing messages; null for incoming ones. */
    val delivery: DeliveryState?,
    val isFirstInRun: Boolean,
    val isLastInRun: Boolean,
    val reactions: List<Pair<String, Int>> = emptyList(),
    val voiceDurationSecs: Int? = null,
    val voiceCaption: String? = null,
    val replyPreview: String? = null,
    /** A centered line about the chat, such as a timer change. */
    val isNotice: Boolean = false,
    /** 0 when unknown. */
    val sentAtMs: Long = 0,
    val edited: Boolean = false,
    /** The text only says so. */
    val deleted: Boolean = false,
    /** A photo that can be opened one time. */
    val viewOnce: Boolean = false,
    val senderAccount: String? = null,
)

/** A conversation a newly linked browser can't open yet, worded around a person. */
@Immutable
data class WaitingConversation(
    val title: String,
    val reason: String,
)

@Immutable
data class LinkedDevice(
    val id: String,
    val name: String,
    val subtitle: String,
    val isCurrent: Boolean,
    val isRemoved: Boolean,
    val readyCount: Int?,
    val totalCount: Int?,
    val waiting: List<WaitingConversation>,
) {
    /** 0..1 link progress, or null when the device is not joining conversations. */
    val linkProgress: Float?
        get() = if (readyCount != null && totalCount != null && totalCount > 0) {
            (readyCount.toFloat() / totalCount).coerceIn(0f, 1f)
        } else {
            null
        }
}

/**
 * Everything one render of the Haydn screens needs.
 *
 * [privacyClaims] is the honesty flag from ui-proposals.md §1: every privacy or encryption claim goes
 * through the helpers below, so the prototype (which has no encryption yet) never states one.
 */
@Immutable
data class HaydnFixture(
    val meName: String,
    val meHandle: String,
    val meInitials: String,
    /** Null while everything works. */
    val syncStatus: String?,
    val contactRequestsCount: Int,
    val wordsSaved: Boolean,
    val conversations: List<ConversationItem>,
    val activeConversationTitle: String,
    val activeConversationTrust: TrustState,
    val activeConversationDevicesLabel: String,
    val threadMessages: List<ChatMessage>,
    /** Right above it, messages are missing until they are loaded. Null if that is only above all of them. */
    val messageAfterGap: String? = null,
    val parkedNote: String,
    val recoveryWords: List<String>,
    val devices: List<LinkedDevice>,
    val privacyClaims: Boolean,
    val hasPreEnrollmentPlaintextIntro: Boolean = false,
    val isReadOnlyArchive: Boolean = false,
    /** Why it is read-only, if there is more to say than that. */
    val archiveNote: String? = null,
    val isEnrolling: Boolean = false,
    /** The other person, right now. */
    val isTyping: Boolean = false,
    /** The chat with nobody else. */
    val isNotes: Boolean = false,
    /** Null for one-to-one chats. The group roster includes the local user. */
    val groupMemberNames: List<String>? = null,
    val meAccount: String? = null,
    /** The other person in the open chat, not in a group. */
    val activeAccount: String? = null,
) {
    val activeConversationInitials: String
        get() = activeConversationTitle.split(" ").take(2).joinToString("") { firstLetter(it) }

    val chatStatus: String
        get() = when {
            isReadOnlyArchive -> archiveNote ?: "Archived · Read only"
            activeConversationTrust is TrustState.KeyChanged -> activeConversationTrust.label()
            isEnrolling -> "Setting up private chat…"
            isTyping -> "Writing…"
            isNotes -> "Only for you"
            groupMemberNames != null -> "${groupMemberNames.size} members"
            privacyClaims -> "Private chat"
            else -> "Chat preview"
        }

    /** First name of the open conversation ("Jonas"), used in wording such as "Jonas's phone". */
    val activeConversationFirstName: String
        get() = activeConversationTitle.substringBefore(' ')

    /** Note shown once at the top of a conversation's history (Audit R8-M20). */
    fun openingNote(): String = when {
        isNotes -> "Nobody else gets what you write here. With message backup on, text is backed up. Photos and files stay on this phone only."
        privacyClaims && hasPreEnrollmentPlaintextIntro -> OPENING_NOTE_WITH_HANDLE_INTRO_CLAIM
        privacyClaims -> OPENING_NOTE_CLAIM
        else -> TEST_BUILD_NOTE
    }

    fun composerPlaceholder(name: String): String {
        if (isNotes) return "Write a note"
        val recipient = if (groupMemberNames != null) "group" else name
        return if (privacyClaims) "Message $recipient privately" else "Message $recipient"
    }

    fun fileSiaLabel(expiry: String): String =
        if (privacyClaims) "Stored encrypted until $expiry" else "Stored until $expiry"

    fun qrCaption(): String = if (privacyClaims) "Scan to add me privately" else "Scan to add me"

    fun welcomeHeadline(): String =
        if (privacyClaims) "Private messages.\nNo phone number." else "Messages.\nNo phone number."

    /** Extra line on the welcome screen while the flag is off; null when claims are on. */
    fun welcomeNote(): String? = if (privacyClaims) null else TEST_BUILD_NOTE

    /** The single meta line of a file card: size (or progress) and how the file travels. */
    fun fileMetaLabel(file: FileAttachment): String = when (val transport = file.transport) {
        FileTransport.Direct -> "${file.sizeLabel} · Sent directly"
        FileTransport.Relay -> "${file.sizeLabel} · Sent through a server"
        is FileTransport.Sia ->
            "${transport.progressLabel ?: file.sizeLabel} · ${fileSiaLabel(transport.expiryLabel)}"
        FileTransport.Expired -> "No longer available (files are kept 7 days)"
    }

    companion object {
        const val OPENING_NOTE_CLAIM: String =
            "Only the people in this chat can read your messages."
        const val OPENING_NOTE_WITH_HANDLE_INTRO_CLAIM: String =
            "Only people in this chat can read new messages. The username service could read the first hello."
        const val TEST_BUILD_NOTE: String = "Preview only. Messages aren’t encrypted."
    }
}

/** An emoji is one letter here, however long it is. */
fun firstLetter(name: String): String {
    val text = name.trim()
    val end = BreakIterator.getCharacterInstance().apply { setText(text) }.next()
    return if (end == BreakIterator.DONE) "" else text.substring(0, end).uppercase()
}
