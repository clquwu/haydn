package chat.haydn.app

import chat.haydn.shared.isNotes
import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaDeliveryStatus
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.BetaTrustStatus
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnErrorCopy
import chat.haydn.shared.clockTimeOf
import chat.haydn.shared.imageLabel
import chat.haydn.shared.isGif
import chat.haydn.shared.summary
import chat.haydn.ui.haydn.dayOf
import chat.haydn.ui.model.ChatMessage
import chat.haydn.ui.model.ConversationItem
import chat.haydn.ui.model.DeliveryState
import chat.haydn.ui.model.FileAttachment
import chat.haydn.ui.model.FileTransport
import chat.haydn.ui.model.HaydnFixture
import chat.haydn.ui.model.LinkedDevice
import chat.haydn.ui.model.TrustState
import chat.haydn.ui.model.firstLetter
import java.time.ZoneId

internal fun BetaMessage.replyTargetText(): String = summary() ?: "Message"

/**
 * Pure mapper from live KMP [HaydnAppState] to the locked Material 3 Expressive [HaydnFixture].
 */
/** Messages up to [olderUpToMs] can be missing right above it. Null if that is only above all of them. */
internal fun <T> List<T>.firstAfterGap(olderUpToMs: Long?, timeOf: (T) -> Long): T? =
    olderUpToMs?.let { upTo -> indexOfFirst { timeOf(it) > upTo } }?.takeIf { it > 0 }?.let(::get)

/** How long this voice message may still be played: 0 once it is hidden, expired or gone. */
internal fun List<BetaMessage>.playableForMs(eventIdHex: String, nowMs: Long): Long {
    val message = firstOrNull { it.eventIdHex == eventIdHex && !it.hiddenLocally } ?: return 0L
    return message.expiresAtMs?.let { (it - nowMs).coerceAtLeast(0L) } ?: Long.MAX_VALUE
}

internal fun BetaMessage.toAttachment(): FileAttachment? = fileName?.let { name ->
    FileAttachment(
        name = name,
        sizeLabel = fileSizeLabel ?: "Size unknown",
        transport = FileTransport.Relay,
        // One that came in pieces from a Space is too large for the list. It is saved like any other file.
        isGif = isGif() && largeFileIdHex == null,
        isPhoto = !isGif() && isInlinePhotoType(fileMimeType) && largeFileIdHex == null,
        videoSeconds = video?.seconds,
    )
}

object HaydnFixtureMapper {
    /** The open chat, ready to show. */
    class Thread(val messages: List<ChatMessage>, val messageAfterGap: String?)

    /** With a long chat this takes a while, so the screen keeps it until the messages change. */
    fun thread(chat: BetaConversation?): Thread {
        val (hidden, visible) = chat?.messages.orEmpty().partition { it.hiddenLocally }
        return Thread(
            messages = mapMessagesWithRuns(visible, hidden.map { it.eventIdHex }.toSet(), chat),
            messageAfterGap = visible.firstAfterGap(chat?.olderUpToMs) { it.createdAtMs }?.eventIdHex,
        )
    }

    fun chats(conversations: List<BetaConversation>): List<ConversationItem> =
        conversations.distinctBy { it.id }.newestFirst().map { it.toConversationItem() }

    fun toFixture(
        state: HaydnAppState,
        pendingRecoveryWords: List<String> = emptyList(),
        chats: List<ConversationItem> = chats(state.conversations),
        thread: Thread = thread(state.activeConversation),
        clockWrong: Boolean = false,
        online: Boolean = true,
    ): HaydnFixture {
        val meName = state.meName.ifBlank { "You" }
        val meInitials = initialsFor(meName)
        val active = state.activeConversation

        val currentDevice = LinkedDevice(
            id = state.meDeviceIdHex.ifBlank { "this-phone" },
            name = "Android phone",
            subtitle = if (state.relayConnected) {
                "Connected"
            } else {
                "Offline"
            },
            isCurrent = true,
            isRemoved = false,
            readyCount = null,
            totalCount = null,
            waiting = emptyList(),
        )

        return HaydnFixture(
            meName = meName,
            meHandle = state.usernameStatus(),
            meInitials = meInitials,
            meAccount = state.meAccountIdHex,
            activeAccount = active?.takeUnless { it.isGroup }?.peerAccountIdHex,
            syncStatus = when {
                state.replacedAtMs > 0L -> "Your account was set up on another phone, and this one can only be read now. If that wasn’t you, somebody has your 24 words. Tell your contacts, and make a new account."
                clockWrong -> HaydnErrorCopy.CLOCK_WRONG
                state.conversations.any { it.needsWords } -> "Enter your 24 recovery words to go on with restored chats."
                state.relayConnected -> null
                state.waitsForServers -> "Some servers don’t answer. What you write goes out by itself once they do."
                else -> if (state.socks5ProxyAddress.isNotBlank() && online) HaydnErrorCopy.PROXY_SILENT else "Offline"
            },
            contactRequestsCount = state.pendingRequests.size + state.pendingHandleRequests.size,
            wordsSaved = state.wordsSaved,
            conversations = chats,
            activeConversationTitle = active?.title ?: "No chats yet",
            activeConversationTrust = active?.toTrustState() ?: TrustState.Unverified,
            threadMessages = thread.messages,
            messageAfterGap = thread.messageAfterGap,
            parkedNote = "Waiting for the other person to come online.",
            // Audit M-15: NEVER substitute fake "Saved" words when pending recovery words are absent!
            recoveryWords = pendingRecoveryWords,
            devices = state.linkedDevices.map { device ->
                if (device.isCurrentDevice) currentDevice.copy(id = device.deviceIdHex)
                else currentDevice.copy(
                    id = device.deviceIdHex,
                    name = device.label,
                    subtitle = "Device ID · ${device.deviceIdHex.take(12)}",
                    isCurrent = false,
                )
            }.ifEmpty { listOf(currentDevice) },
            groupMemberNames = active?.takeIf { it.isGroup }?.memberNames,
            isReadOnlyArchive = active?.isReadOnlyArchive == true,
            isCutOff = active != null && active.id in state.chatsCutOff,
            archiveNote = active?.archiveDividerNote?.takeIf { it == HaydnErrorCopy.CONTACT_DELETED || it == HaydnErrorCopy.GROUP_OWNER_LOST },
            isEnrolling = active?.isLocalCoppiceBacked == false,
            isReplaced = state.replacedAtMs > 0L,
            needsWords = active?.needsWords == true,
            isUnanswered = active != null && !active.needsWords && active.waitsSinceMs > 0 && System.currentTimeMillis() - active.waitsSinceMs > 7 * 24 * 3_600_000L,
            isNotes = active?.isNotes == true,
        )
    }

    /** New chats are stored on top, so a chat without messages keeps its place above the chat below it. */
    private fun List<BetaConversation>.newestFirst(): List<BetaConversation> {
        var below = 0L
        val times = asReversed().map { chat ->
            val time = chat.messages.lastOrNull { !it.hiddenLocally }?.createdAtMs ?: below
            below = maxOf(below, time)
            time
        }.asReversed()
        return indices.sortedByDescending { times[it] }.map { this[it] }
    }

    private fun BetaConversation.toConversationItem(): ConversationItem {
        val last = messages.lastOrNull { !it.hiddenLocally }
        val lastVoiceDur = last?.voiceDurationMs
        val preview = when {
            isReadOnlyArchive -> archiveDividerNote ?: "Archived · Read only"
            last == null -> if (isNotes) "Write something to keep" else "Say hello"
            last.isDeleted || last.viewOnce -> last.summary().orEmpty()
            lastVoiceDur != null -> "Voice note (${voiceSeconds(lastVoiceDur)}s)"
            last.fileName != null -> last.imageLabel() ?: "File: ${last.fileName}"
            else -> last.text.orEmpty()
        }
        return ConversationItem(
            id = id,
            title = title,
            isGroup = isGroup,
            memberCount = if (isGroup) memberNames.size else null,
            initials = initialsFor(title),
            account = peerAccountIdHex.takeUnless { isGroup },
            trust = toTrustState(),
            previewText = preview,
            previewSender = if (isReadOnlyArchive || last?.isNotice == true || isNotes) null else if (last?.fromMe == true) "You" else if (isGroup) last?.senderName else null,
            timeLabel = last?.let { clockTimeOf(it.createdAtMs) }.orEmpty(),
            unreadCount = unreadCount,
            tailState = last?.takeUnless { isReadOnlyArchive || it.isNotice }?.toDeliveryState(this),
            hasKeyChangeWarning = trustStatus == BetaTrustStatus.KEY_CHANGED,
            muted = muted,
            pinned = pinnedAtMs > 0L,
            markedUnread = markedUnread,
        )
    }

    private fun BetaConversation.toTrustState(): TrustState = when (trustStatus) {
        BetaTrustStatus.VERIFIED -> TrustState.Verified(verifiedDateLabel)
        BetaTrustStatus.UNVERIFIED -> if (isNewPhoneSinceCheck) TrustState.NewPhone else TrustState.Unverified
        BetaTrustStatus.KEY_CHANGED -> TrustState.KeyChanged(
            "$title’s device changed. Sending is paused until you start a new chat.",
        )
    }

    private val sent = setOf(BetaDeliveryStatus.SENT_TO_RELAY, BetaDeliveryStatus.DELIVERED_TO_DEVICE)

    /** [chat] knows up to where the other person has read. */
    internal fun BetaMessage.toDeliveryState(chat: BetaConversation? = null): DeliveryState? = when (delivery) {
        null -> null
        in sent if chat != null && createdAtMs <= chat.readByPeerUpToMs -> DeliveryState.Read(clockTimeOf(chat.readByPeerAtMs))
        BetaDeliveryStatus.QUEUED_OFFLINE -> if (chat != null && chat.waitsSinceMs > 0) DeliveryState.WaitingForPhone else DeliveryState.WaitingForConnection
        BetaDeliveryStatus.SENDING -> DeliveryState.Sending
        BetaDeliveryStatus.SENT_TO_RELAY -> DeliveryState.Sent
        BetaDeliveryStatus.DELIVERED_TO_DEVICE -> DeliveryState.Delivered
        BetaDeliveryStatus.QUARANTINED_REVOKED -> DeliveryState.Failed
        BetaDeliveryStatus.FAILED -> DeliveryState.Failed
    }

    private fun BetaMessage.isBySameAs(other: BetaMessage) =
        fromMe == other.fromMe && senderName == other.senderName && senderAccount == other.senderAccount

    private fun mapMessagesWithRuns(messages: List<BetaMessage>, hiddenIds: Set<String>, chat: BetaConversation?): List<ChatMessage> {
        val zone = ZoneId.systemDefault()
        val days = messages.map { dayOf(it.createdAtMs, zone) }
        return messages.mapIndexed { idx, msg ->
            val prev = messages.getOrNull(idx - 1)
            val next = messages.getOrNull(idx + 1)
            val isFirst = prev == null || prev.isNotice || !prev.isBySameAs(msg) || days[idx - 1] != days[idx]
            val isLast = next == null || next.isNotice || !next.isBySameAs(msg) || days[idx + 1] != days[idx]

            val renderedText = if (msg.isDeleted || msg.viewOnce) msg.summary() else msg.text?.takeIf { msg.voiceDurationMs == null && it.isNotBlank() }

            val file = msg.toAttachment()

            ChatMessage(
                id = msg.eventIdHex,
                isNotice = msg.isNotice,
                opensMembers = msg.opensMembers,
                sentAtMs = msg.createdAtMs,
                senderName = if (msg.fromMe) null else msg.senderName,
                fromMe = msg.fromMe,
                text = renderedText,
                // Audit L-02: never surface a locally hidden parent through a quote. One that isn't loaded was checked before.
                replyPreview = msg.replyPreviewText?.takeIf { it.isNotBlank() && msg.replyToEventIdHex !in hiddenIds },
                file = file,
                timeLabel = clockTimeOf(msg.createdAtMs),
                delivery = msg.toDeliveryState(chat),
                isFirstInRun = isFirst,
                isLastInRun = isLast,
                reactions = msg.reactions.values.groupingBy { it }.eachCount().toList(),
                voiceDurationSecs = msg.voiceDurationMs?.let(::voiceSeconds),
                voiceCaption = msg.voiceCaption?.takeIf { it.isNotBlank() },
                edited = msg.editedAtMs != null,
                deleted = msg.isDeleted,
                viewOnce = msg.viewOnce && !msg.isDeleted,
                senderAccount = if (msg.fromMe) null else msg.senderAccount ?: chat?.peerAccountIdHex?.takeUnless { chat.isGroup },
            )
        }
    }

    private fun initialsFor(name: String): String =
        name.trim().split(Regex("\\s+")).take(2)
            .joinToString("") { firstLetter(it) }
            .ifBlank { "H" }
}
