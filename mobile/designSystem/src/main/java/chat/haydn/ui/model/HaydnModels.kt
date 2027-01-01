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

    /** The user checked the security code when this person had another phone. */
    data object NewPhone : TrustState

    /** Sending is paused until the user starts a new chat. */
    data class KeyChanged(val detail: String) : TrustState
}

/** Thread-header / contact-page wording for a trust state. */
fun TrustState.label(): String = when (this) {
    is TrustState.Verified, TrustState.Unverified -> "Chat"
    TrustState.NewPhone -> "New phone, not checked yet"
    is TrustState.KeyChanged -> "Device changed. Sending paused"
}

/** Delivery state of an outgoing message, shown once per conversation as the tail line. */
@Immutable
sealed interface DeliveryState {
    data object WaitingForConnection : DeliveryState

    /** The chat gets new keys first, since one of the two has a new phone. */
    data object WaitingForPhone : DeliveryState
    data object Sending : DeliveryState
    data object Sent : DeliveryState
    data object Delivered : DeliveryState
    data class Read(val time: String) : DeliveryState

    /** Not picked up within 7 days and parked on the network. Nothing is wrong. */
    data class Held(val recipientFirstName: String, val explanation: String) : DeliveryState

    data object Failed : DeliveryState
}

/** Tail-line wording for a delivery state. */
fun DeliveryState.label(): String = when (this) {
    DeliveryState.WaitingForConnection -> "Waiting for connection"
    DeliveryState.WaitingForPhone -> "Waiting"
    DeliveryState.Sending -> "Sending…"
    DeliveryState.Sent -> "Sent"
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
data class FileNote(
    /** Next to its size, such as "Tap to get it". */
    val text: String?,
    /** 0..1 while it moves. */
    val progress: Float? = null,
    /** What a tap does, and how a screen reader says it. Null if it does nothing. */
    val tapLabel: String? = null,
)

/** One file in a chat. [FileNote] says where a large one is right now. */
@Immutable
data class FileAttachment(
    val name: String,
    val sizeLabel: String,
    val transport: FileTransport,
    val isGif: Boolean = false,
    val isPhoto: Boolean = false,
    /** It can be played in the chat. */
    val videoSeconds: Int? = null,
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
    /** Such a line that asks to look at who is in the group. */
    val opensMembers: Boolean = false,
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
    val threadMessages: List<ChatMessage>,
    /** Right above it, messages are missing until they are loaded. Null if that is only above all of them. */
    val messageAfterGap: String? = null,
    val parkedNote: String,
    val recoveryWords: List<String>,
    val devices: List<LinkedDevice>,
    val isReadOnlyArchive: Boolean = false,
    /** Why it is read-only, if there is more to say than that. */
    val archiveNote: String? = null,
    /** None of this chat's servers can be used any more, and nothing else reaches the other person. */
    val isCutOff: Boolean = false,
    /** The chat is still being set up. What is written waits on this phone. */
    val isEnrolling: Boolean = false,
    /** One of the two has a new phone since a week, and the other phone didn't answer. */
    val isUnanswered: Boolean = false,
    /** Restored chats need the 24 recovery words before they can go on. */
    val needsWords: Boolean = false,
    /** The account was set up on another phone, and this one can only be read. */
    val isReplaced: Boolean = false,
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
            isReplaced -> "Your account is on another phone now"
            isReadOnlyArchive -> archiveNote ?: "Archived · Read only"
            activeConversationTrust is TrustState.KeyChanged -> activeConversationTrust.label()
            isCutOff -> "This chat’s servers are gone. Send a new invite to go on."
            needsWords -> "Enter your 24 recovery words to go on with this chat."
            isUnanswered -> "Their phone hasn’t answered yet. You can also send a new invite."
            isEnrolling -> "Setting up private chat…"
            isTyping -> "Writing…"
            isNotes -> "Only for you"
            groupMemberNames != null -> "${groupMemberNames.size} members"
            activeConversationTrust is TrustState.NewPhone -> activeConversationTrust.label()
            else -> "Private chat"
        }

    /** First name of the open conversation ("Jonas"), used in wording such as "Jonas's phone". */
    val activeConversationFirstName: String
        get() = activeConversationTitle.substringBefore(' ')

    /** Note shown once at the top of a conversation's history (Audit R8-M20). */
    fun openingNote(): String =
        if (isNotes) "Nobody else gets what you write here. With message backup on, text is backed up. Photos and files stay on this phone only."
        else "Only the people in this chat can read your messages."

    fun composerPlaceholder(name: String): String {
        if (isNotes) return "Write a note"
        val recipient = if (groupMemberNames != null) "group" else name
        return if (isEnrolling) "Message $recipient" else "Message $recipient privately"
    }

    /** The single meta line of a file card: size (or progress) and how the file travels. */
    fun fileMetaLabel(file: FileAttachment): String = when (val transport = file.transport) {
        FileTransport.Direct -> "${file.sizeLabel} · Sent directly"
        FileTransport.Relay -> "${file.sizeLabel} · Sent through a server"
        is FileTransport.Sia ->
            "${transport.progressLabel ?: file.sizeLabel} · Stored encrypted until ${transport.expiryLabel}"
        FileTransport.Expired -> "No longer available (files are kept 7 days)"
    }
}

/** An emoji is one letter here, however long it is. */
fun firstLetter(name: String): String {
    val text = name.trim()
    val end = BreakIterator.getCharacterInstance().apply { setText(text) }.next()
    return if (end == BreakIterator.DONE) "" else text.substring(0, end).uppercase()
}
