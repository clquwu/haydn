package chat.haydn.app

import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaDeliveryStatus
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.BetaTrustStatus
import chat.haydn.shared.HaydnAppState
import chat.haydn.ui.model.ChatMessage
import chat.haydn.ui.model.ConversationItem
import chat.haydn.ui.model.DeliveryState
import chat.haydn.ui.model.FileAttachment
import chat.haydn.ui.model.FileTransport
import chat.haydn.ui.model.HaydnFixture
import chat.haydn.ui.model.LinkedDevice
import chat.haydn.ui.model.TrustState

internal fun BetaMessage.isGif() =
    fileMimeType.equals("image/gif", ignoreCase = true) || fileName?.endsWith(".gif", ignoreCase = true) == true

private fun BetaMessage.imageLabel(): String? = when {
    isGif() -> "GIF"
    fileMimeType?.startsWith("image/", ignoreCase = true) == true -> "Photo"
    else -> null
}

internal fun BetaMessage.replyTargetText(): String =
    text?.takeIf { it.isNotBlank() } ?: imageLabel() ?: when {
        voiceDurationMs != null -> "Voice note"
        else -> fileName?.takeIf { it.isNotBlank() } ?: "Message"
    }

/**
 * Pure mapper from live KMP [HaydnAppState] to the locked Material 3 Expressive [HaydnFixture].
 * Preserves the strict honesty flag: `privacyClaims` is true ONLY when backed by real Coppice keys.
 */
object HaydnFixtureMapper {

    fun toFixture(
        state: HaydnAppState,
        pendingRecoveryWords: List<String> = emptyList(),
    ): HaydnFixture {
        val meName = state.meName.ifBlank { "You" }
        val meInitials = initialsFor(meName)
        val convos = state.conversations.newestFirst().map { it.toConversationItem() }
        val active = state.activeConversation
        val visibleMsgs = active?.messages?.filterNot { it.hiddenLocally }.orEmpty()
        val visibleIds = visibleMsgs.map { it.eventIdHex }.toSet()
        val mappedMsgs = mapMessagesWithRuns(visibleMsgs, visibleIds)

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
            syncStatus = if (state.relayConnected) "Connected" else "Offline",
            contactRequestsCount = state.pendingRequests.size + state.pendingHandleRequests.size,
            wordsSaved = state.wordsSaved,
            conversations = convos,
            activeConversationTitle = active?.title ?: "No chats yet",
            activeConversationTrust = active?.toTrustState() ?: TrustState.Unverified,
            activeConversationDevicesLabel = if (state.realCoppiceEncryptionActive && active?.isLocalCoppiceBacked == true) {
                "Private chat · Active"
            } else {
                "Setting up chat"
            },
            threadMessages = mappedMsgs,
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
            privacyClaims = state.realCoppiceEncryptionActive && active?.isLocalCoppiceBacked == true,
            isReadOnlyArchive = active?.isReadOnlyArchive == true,
            isEnrolling = active?.isLocalCoppiceBacked == false,
            hasPreEnrollmentPlaintextIntro = visibleMsgs.any { it.isPreEnrollmentPlaintextIntro },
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
            last == null -> "Say hello"
            lastVoiceDur != null -> "Voice note (${lastVoiceDur / 1000}s)"
            last.fileName != null -> last.imageLabel() ?: "File: ${last.fileName}"
            else -> last.text.orEmpty()
        }
        return ConversationItem(
            id = id,
            title = title,
            isGroup = isGroup,
            memberCount = if (isGroup) memberNames.size else null,
            initials = initialsFor(title),
            trust = toTrustState(),
            previewText = preview,
            previewSender = if (isReadOnlyArchive || last?.isNotice == true) null else if (last?.fromMe == true) "You" else if (isGroup) last?.senderName else null,
            timeLabel = last?.timeLabel ?: "",
            unreadCount = unreadCount,
            tailState = last?.takeUnless { isReadOnlyArchive || it.isNotice }?.delivery?.toDeliveryState(),
            hasKeyChangeWarning = trustStatus == BetaTrustStatus.KEY_CHANGED,
        )
    }

    private fun BetaConversation.toTrustState(): TrustState = when (trustStatus) {
        BetaTrustStatus.VERIFIED -> TrustState.Verified(verifiedDateLabel)
        BetaTrustStatus.UNVERIFIED -> TrustState.Unverified
        BetaTrustStatus.KEY_CHANGED -> TrustState.KeyChanged(
            "$title’s device changed. Sending is paused until you start a new chat.",
        )
    }

    private fun BetaDeliveryStatus.toDeliveryState(): DeliveryState = when (this) {
        BetaDeliveryStatus.QUEUED_OFFLINE -> DeliveryState.WaitingForConnection
        BetaDeliveryStatus.SENDING -> DeliveryState.Sending
        BetaDeliveryStatus.SENT_TO_RELAY -> DeliveryState.Sent
        BetaDeliveryStatus.DELIVERED_TO_DEVICE -> DeliveryState.Delivered
        BetaDeliveryStatus.QUARANTINED_REVOKED -> DeliveryState.Failed
        BetaDeliveryStatus.FAILED -> DeliveryState.Failed
    }

    private fun mapMessagesWithRuns(messages: List<BetaMessage>, visibleIds: Set<String>): List<ChatMessage> =
        messages.mapIndexed { idx, msg ->
            val prev = messages.getOrNull(idx - 1)
            val next = messages.getOrNull(idx + 1)
            val isFirst = prev == null || prev.isNotice || prev.fromMe != msg.fromMe || prev.senderName != msg.senderName
            val isLast = next == null || next.isNotice || next.fromMe != msg.fromMe || next.senderName != msg.senderName

            val renderedText = buildString {
                if (msg.voiceDurationMs == null && !msg.text.isNullOrBlank()) {
                    // Keep the pre-enrollment disclosure alongside the original hello.
                    if (msg.isPreEnrollmentPlaintextIntro) {
                        append("[The username service could read this first hello]\n")
                    }
                    append(msg.text)
                }
            }.ifBlank { null }

            val file = msg.fileName?.let { name ->
                FileAttachment(
                    name = name,
                    sizeLabel = msg.fileSizeLabel ?: "Size unknown",
                    transport = FileTransport.Relay,
                    isGif = msg.isGif(),
                    isPhoto = !msg.isGif() && isInlinePhotoType(msg.fileMimeType),
                )
            }

            ChatMessage(
                id = msg.eventIdHex,
                isNotice = msg.isNotice,
                sentAtMs = msg.createdAtMs,
                senderName = if (msg.fromMe) null else msg.senderName,
                fromMe = msg.fromMe,
                text = renderedText,
                // Audit L-02: never surface a locally hidden parent through a quote.
                replyPreview = msg.replyPreviewText?.takeIf {
                    it.isNotBlank() && (msg.replyToEventIdHex == null || msg.replyToEventIdHex in visibleIds)
                },
                file = file,
                timeLabel = msg.timeLabel,
                delivery = msg.delivery?.toDeliveryState(),
                isFirstInRun = isFirst,
                isLastInRun = isLast,
                reactions = msg.reactions.values.groupingBy { it }.eachCount().toList(),
                voiceDurationSecs = msg.voiceDurationMs?.let { (it / 1000).coerceAtLeast(1) },
                voiceCaption = msg.voiceCaption?.takeIf { it.isNotBlank() },
            )
        }

    private fun initialsFor(name: String): String =
        name.trim().split(Regex("\\s+")).take(2)
            .mapNotNull { it.firstOrNull()?.uppercaseChar() }
            .joinToString("")
            .ifBlank { "H" }
}
