@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package chat.haydn.ui.haydn

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.TransferableContent
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DoneAll
import androidx.compose.material.icons.rounded.Gif
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LooksOne
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LastBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.draw.clip
import chat.haydn.ui.model.ChatMessage
import chat.haydn.ui.model.FileNote
import chat.haydn.ui.model.DeliveryState
import chat.haydn.ui.model.FixtureState
import chat.haydn.ui.model.HaydnFixture
import chat.haydn.ui.model.TrustState
import chat.haydn.ui.model.firstLetter
import chat.haydn.ui.model.label
import chat.haydn.ui.variants.codex.LocalShowcase
import chat.haydn.ui.variants.codex.MessageContent
import chat.haydn.ui.variants.codex.Monogram
import chat.haydn.ui.variants.codex.PixelFrame
import chat.haydn.ui.variants.codex.TransferStyle
import chat.haydn.ui.variants.codex.runShape
import java.time.LocalDate
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import androidx.compose.runtime.rememberCoroutineScope

/**
 * Locked Haydn Thread:
 * - Lumen grouped message layout + CircularWavyProgressIndicator on Sia transfers
 * - Phone Dynamic Color (Material You) via [HaydnTheme]
 * - Floating pill composer bar with tap-to-record Voice Note button (Codex plan)
 * - Subtle reaction pill and compact delivery receipts
 */
@Composable
fun HaydnThreadScreen(
    fixture: HaydnFixture = FixtureState.sample(),
    modifier: Modifier = Modifier,
    darkTheme: Boolean = isSystemInDarkTheme(),
    colorSchemeOverride: ColorScheme? = null,
    draftKey: String = fixture.activeConversationTitle,
    /** Where the draft is kept. Without it, it is gone with the screen. */
    draftState: TextFieldState? = null,
    sendEnabled: Boolean = true,
    /** Something above the text field goes with the message, so there may be no text. */
    hasAttachment: Boolean = false,
    showPrivacyBanner: Boolean = true,
    onBack: (() -> Unit)? = null,
    onOpenDevices: (() -> Unit)? = null,
    onSendMessage: ((String) -> Unit)? = null,
    onSendMessageConfirmed: ((String, () -> Unit) -> Unit)? = null,
    onAttachFile: (() -> Unit)? = null,
    onOpenGifPicker: (() -> Unit)? = null,
    onRecordVoiceNote: (() -> Unit)? = null,
    onMessageClick: ((String) -> Unit)? = null,
    onOpenChatInfo: (() -> Unit)? = null,
    onStartVoiceCall: (() -> Unit)? = null,
    onStartVideoCall: (() -> Unit)? = null,
    initialMessageId: String? = null,
    /** Called by itself near the oldest message or a gap. False if it didn't work. */
    onLoadOlder: (suspend () -> Boolean)? = null,
    playingVoiceMessageId: String? = null,
    voicePlaybackLoading: Boolean = false,
    voicePlaybackPaused: Boolean = false,
    voicePlaybackProgress: Float = 0f,
    voicePlaybackElapsedSecs: Int = 0,
    onToggleVoicePlayback: ((String) -> Unit)? = null,
    voicePlaybackSpeed: Float = 1f,
    onCycleVoiceSpeed: (() -> Unit)? = null,
    messageBar: MessageBarActions? = null,
    onReplyToMessage: ((String) -> Unit)? = null,
    imageContent: (@Composable (ChatMessage) -> Unit)? = null,
    onReceiveGifUri: (suspend (Uri) -> Unit)? = null,
    /** Shows a photo as large as the screen. */
    onOpenPhoto: ((String) -> Unit)? = null,
    /** Opens a photo that can be viewed once. */
    onOpenOnce: ((String) -> Unit)? = null,
    /** Where the large files are, by message. A tap on one that has a [FileNote.tapLabel] goes to [onTapFile]. */
    fileNotes: Map<String, FileNote> = emptyMap(),
    onTapFile: ((String) -> Unit)? = null,
    composerFooter: (@Composable () -> Unit)? = null,
) {
    HaydnTheme(darkTheme = darkTheme, colorSchemeOverride = colorSchemeOverride) {
        PixelFrame(modifier.fillMaxSize()) {
            val colors = MaterialTheme.colorScheme
            val type = MaterialTheme.typography
            val semantics = LocalHaydnSemantics.current
            val actions = LocalShowcase.current
            val trust = fixture.activeConversationTrust
            val initials = fixture.activeConversationInitials
            val openInfo = onOpenChatInfo ?: onOpenDevices ?: actions?.devices
            val largeText = LocalDensity.current.fontScale > 1.3f
            val paused = trust is TrustState.KeyChanged || fixture.isReadOnlyArchive
            val statusColor = if (trust is TrustState.KeyChanged) semantics.warning else colors.onSurfaceVariant
            val separateStatus = largeText || paused || fixture.isEnrolling
            TopAppBar(
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    IconButton(onClick = { (onBack ?: actions?.inbox)?.invoke() }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back to chats")
                    }
                },
                title = {
                    Row(
                        Modifier.clickable(enabled = openInfo != null, role = Role.Button, onClickLabel = "Chat info") {
                            openInfo?.invoke()
                        }.heightIn(min = 48.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (!largeText) {
                            Monogram(initials, modifier = Modifier.size(40.dp), account = fixture.activeAccount)
                            Spacer(Modifier.width(10.dp))
                        }
                        Column {
                            Text(
                                fixture.activeConversationTitle, style = type.titleMedium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            if (!separateStatus) {
                                Text(fixture.chatStatus, style = type.labelMedium, color = statusColor)
                            }
                        }
                    }
                },
                actions = {
                    if (!paused && onStartVoiceCall != null) {
                        IconButton(onClick = onStartVoiceCall, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Rounded.Call, "Audio call")
                        }
                    }
                    if (!paused && fixture.groupMemberNames == null && onStartVideoCall != null) {
                        IconButton(onClick = onStartVideoCall, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Rounded.Videocam, "Video call")
                        }
                    }
                    IconButton(onClick = { openInfo?.invoke() }, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Rounded.MoreVert, "Chat info")
                    }
                },
            )
            if (separateStatus) {
                Text(
                    fixture.chatStatus, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                    style = type.labelMedium, color = statusColor,
                )
            }

            // Scrolling is measured from the latest message, so 0 is the bottom. The keyboard, reactions and
            // older history can then change the height without moving the messages above the composer.
            val list = remember(draftKey, initialMessageId) { LazyListState() }
            val scope = rememberCoroutineScope()
            var highlight by remember(draftKey, initialMessageId) { mutableStateOf(initialMessageId) }
            // A list stops the app when two rows share an ID.
            val messages = remember(fixture.threadMessages) { fixture.threadMessages.distinctBy { it.id } }
            val tail = messages.lastOrNull()?.id
            var previous by remember(draftKey) { mutableStateOf(messages.size to tail) }
            var newBelow by remember(draftKey) { mutableStateOf(false) }
            val view = LocalView.current
            LaunchedEffect(draftKey, messages.size, tail) {
                val (oldSize, oldTail) = previous
                previous = messages.size to tail
                if (oldTail != tail && tail != null && (messages.size > oldSize || messages.any { it.id == oldTail })) {
                    val new = messages.takeLastWhile { it.id != oldTail }.filterNot { it.fromMe }
                    // A live region would be one more thing to swipe through, and rows that are new don't count as a change.
                    @Suppress("DEPRECATION")
                    if (oldTail != null && new.isNotEmpty()) {
                        view.announceForAccessibility(new.takeLast(3).joinToString(". ") { it.spoken(fixture.activeConversationTitle) })
                    }
                    // Someone reading further up stays where they are.
                    if (messages.last().fromMe || oldTail == null || list.layoutInfo.visibleItemsInfo.any { it.key == oldTail }) {
                        list.animateScrollToItem(0)
                    } else newBelow = true
                }
            }
            LaunchedEffect(list) {
                snapshotFlow { list.firstVisibleItemIndex }.collect { if (it == 0) newBelow = false }
            }
            val targetIndex = highlight?.let { id -> messages.lastIndex - messages.indexOfFirst { it.id == id } } ?: -1
            val targetFound = targetIndex in messages.indices
            LaunchedEffect(list, targetFound) {
                if (!targetFound) return@LaunchedEffect
                withFrameNanos { }
                list.scrollToItem(targetIndex, -list.layoutInfo.viewportSize.height / 3)
                delay(2_000)
                highlight = null
            }
            val today = rememberToday()
            val lastOutgoing = messages.lastOrNull { it.fromMe && !it.isNotice }
            val older = rememberOlderMessages(draftKey, onLoadOlder) { list.wantsOlder(fixture.messageAfterGap) }
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f),
                state = list,
                reverseLayout = true,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.Top,
            ) {
                itemsIndexed(messages.asReversed(), key = { _, message -> message.id }) { index, message ->
                    val day = message.day(today)
                    val newDay = day != messages.getOrNull(messages.lastIndex - index - 1)?.day(today)
                    Column {
                        if (onLoadOlder != null && message.id == fixture.messageAfterGap) OlderMessagesRow(older)
                        if (newDay) DayHeader(dayLabel(day, today))
                        if (message.isNotice) {
                            NoticeLine(message.text.orEmpty(), onOpenChatInfo.takeIf { message.opensMembers })
                        } else {
                            val isTarget = message.id == highlight
                            val voiceState = VoiceNoteState.forMessage(
                                message.id == playingVoiceMessageId && message.voiceDurationSecs != null,
                                voicePlaybackLoading, voicePlaybackPaused,
                            )
                            Spacer(Modifier.height(if (message.isFirstInRun) 14.dp else 4.dp))
                            Column(
                                Modifier.fillMaxWidth(),
                                horizontalAlignment = if (message.fromMe) Alignment.End else Alignment.Start,
                            ) {
                                val open = onMessageClick?.let { show -> { show(message.id) } }
                                val reply = onReplyToMessage?.takeUnless { paused || message.deleted }?.let { start -> { start(message.id) } }
                                val edge = if (message.fromMe) Alignment.End else Alignment.Start
                                SwipeReplyRow(
                                    message.id, reply, alignment = edge,
                                    rowModifier = Modifier.fillMaxWidth(0.88f).wrapContentWidth(edge),
                                    leading = if (message.fromMe) null else {
                                        {
                                            if (message.isLastInRun) {
                                                val sender = message.senderName?.trim()?.takeIf { fixture.groupMemberNames != null && it.isNotEmpty() }
                                                Monogram(sender?.let { firstLetter(it) } ?: initials, modifier = Modifier.size(36.dp), account = message.senderAccount)
                                            } else {
                                                Spacer(Modifier.width(36.dp))
                                            }
                                        }
                                    },
                                ) {
                                    val note = fileNotes[message.id]
                                    val inlineImage = imageContent != null && message.file?.let { it.isGif || it.isPhoto || it.videoSeconds != null } == true
                                    val openPhoto = onOpenPhoto?.takeIf { message.file?.isPhoto == true && !message.viewOnce && note?.tapLabel == null }
                                    ReactionCorner(message, open) {
                                        Box {
                                            Surface(
                                                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                                    .messageActions(
                                                        "Message options", open, reply, tapLabel = note?.tapLabel ?: openPhoto?.let { "Open photo" },
                                                        tap = { if (note?.tapLabel != null) onTapFile?.invoke(message.id) else openPhoto?.invoke(message.id) }, links = linkActions(message.text),
                                                    )
                                                    .semantics { stateDescription = message.sender(fixture.activeConversationTitle) },
                                                border = when {
                                                    isTarget -> BorderStroke(2.dp, colors.primary)
                                                    voiceState == VoiceNoteState.Playing -> BorderStroke(1.dp, colors.primary)
                                                    else -> null
                                                },
                                                shape = if (inlineImage) RoundedCornerShape(18.dp) else message.runShape(26),
                                                color = if (message.fromMe) colors.primaryContainer else colors.surfaceContainerLow,
                                            ) {
                                                Column(
                                                    if (inlineImage) Modifier.padding(4.dp).widthIn(max = 240.dp)
                                                    else if (message.voiceDurationSecs != null) {
                                                        Modifier.padding(start = 6.dp, end = 12.dp, top = 6.dp, bottom = 6.dp)
                                                            .then(if (largeText) Modifier else Modifier.width(208.dp))
                                                    } else if (message.replyPreview != null && message.file == null) {
                                                        Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
                                                    } else Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                                ) {
                                                    val quotedText = message.replyPreview != null && !inlineImage &&
                                                        message.voiceDurationSecs == null && message.file == null
                                                    if (!quotedText) message.replyPreview?.let {
                                                        ReplyQuote(it, Modifier.fillMaxWidth(), fromMe = message.fromMe)
                                                    }
                                                    val time = listOfNotNull(
                                                        "Edited".takeIf { message.edited },
                                                        message.timeLabel.takeIf { !message.fromMe && message.isLastInRun && it.isNotBlank() },
                                                    ).joinToString(" · ").ifEmpty { null }
                                                    if (inlineImage) {
                                                        imageContent(message)
                                                        message.text?.let { MessageText(it, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = type.bodyLarge) }
                                                        if (time != null) Text(
                                                            time, Modifier.align(Alignment.End).padding(end = 8.dp),
                                                            style = type.labelMedium, color = colors.onSurfaceVariant,
                                                        )
                                                    } else if (message.viewOnce) {
                                                        ViewOncePhoto(message.text.orEmpty(), onOpen = if (message.fromMe || onOpenOnce == null) null else ({ onOpenOnce(message.id) }), hold = open)
                                                        if (time != null) Text(time, Modifier.align(Alignment.End), style = type.labelMedium, color = colors.onSurfaceVariant)
                                                    } else if (message.voiceDurationSecs != null) {
                                                        message.text?.let { MessageText(it, style = type.bodyMedium) }
                                                        VoiceNote(
                                                            seconds = message.voiceDurationSecs,
                                                            state = voiceState,
                                                            progress = if (voiceState == VoiceNoteState.Idle) 0f else voicePlaybackProgress,
                                                            elapsed = if (voiceState == VoiceNoteState.Idle) 0 else voicePlaybackElapsedSecs,
                                                            enabled = onToggleVoicePlayback != null,
                                                            onToggle = { onToggleVoicePlayback?.invoke(message.id) },
                                                            time = time,
                                                            speed = voicePlaybackSpeed,
                                                            onSpeed = onCycleVoiceSpeed,
                                                        )
                                                        message.voiceCaption?.let { Text(it, style = type.bodyLarge) }
                                                    } else {
                                                        val content = @Composable {
                                                            MessageContent(fixture, message, TransferStyle.Ring, note) { text, normal ->
                                                                val style = if (!message.deleted) normal
                                                                    else normal.copy(color = colors.onSurfaceVariant, fontStyle = FontStyle.Italic)
                                                                if (time != null) TimestampedText(text, style, time)
                                                                else MessageText(text, style = style)
                                                            }
                                                        }
                                                        if (quotedText) QuotedText(message.replyPreview.orEmpty(), message.fromMe, content)
                                                        else content()
                                                    }
                                                    // A file and a video say it themselves.
                                                    if (inlineImage && message.file?.videoSeconds == null || message.viewOnce || message.voiceDurationSecs != null) note?.text?.let {
                                                        Text(
                                                            listOfNotNull(it, note.progress?.let { part -> "${(part * 100).roundToInt()}%" }).joinToString(" · "),
                                                            Modifier.padding(horizontal = 8.dp, vertical = 2.dp), style = type.labelMedium, color = colors.onSurfaceVariant,
                                                        )
                                                    }
                                                }
                                            }
                                            messageBar?.takeIf { it.messageId == message.id }?.let { MessageBar(it, message.fromMe) }
                                        }
                                    }
                                }

                                val delivery = message.delivery
                                val incomplete = delivery == DeliveryState.Failed
                                if (delivery != null && (message == lastOutgoing || incomplete)) {
                                    DeliveryReceipt(delivery, message.timeLabel, trust is TrustState.KeyChanged)
                                }
                            }
                        }
                    }
                }
                if (messages.isEmpty()) item { DayHeader("Today") }
                if (onLoadOlder != null) item { OlderMessagesRow(older) }
                item {
                    HaydnReveal(showPrivacyBanner && !paused) {
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                if (fixture.isEnrolling) Icons.Rounded.Info else Icons.Rounded.Lock,
                                null,
                                Modifier.size(14.dp),
                                tint = colors.onSurfaceVariant,
                            )
                            Text(
                                if (fixture.isEnrolling) "Your messages will wait on this phone until setup finishes"
                                else "Only people in this chat can read messages",
                                color = colors.onSurfaceVariant,
                                style = type.labelMedium,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }

            if (newBelow) NewMessagesButton { scope.launch { list.animateScrollToItem(0) } }

            if (paused) {
                if (openInfo != null && trust is TrustState.KeyChanged) {
                    TextButton(onClick = openInfo, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("View chat options")
                    }
                }
                return@PixelFrame
            }
            composerFooter?.invoke()
            HaydnFloatingComposer(
                placeholder = fixture.composerPlaceholder(fixture.activeConversationFirstName),
                draftKey = draftKey,
                draftState = draftState,
                sendEnabled = sendEnabled,
                hasAttachment = hasAttachment,
                onSendMessage = onSendMessage,
                onSendMessageConfirmed = onSendMessageConfirmed,
                onAttachFile = onAttachFile,
                onOpenGifPicker = onOpenGifPicker,
                onRecordVoiceNote = onRecordVoiceNote,
                onReceiveGifUri = onReceiveGifUri,
            )
        }
    }
}

/** Floats over the end of the list and takes no room itself, so the messages don't move. */
@Composable
private fun NewMessagesButton(onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().height(0.dp).wrapContentHeight(Alignment.Bottom, unbounded = true),
        contentAlignment = Alignment.Center,
    ) {
        FilledTonalButton(onClick, Modifier.padding(bottom = 8.dp).heightIn(min = 48.dp)) {
            Icon(Icons.Rounded.ArrowDownward, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("New messages")
        }
    }
}

private fun ChatMessage.day(today: LocalDate) = if (sentAtMs > 0) dayOf(sentAtMs) else today

internal val DeliveryState.receiptIcon
    get() = when (this) {
        DeliveryState.Sent -> Icons.Rounded.Check
        DeliveryState.Delivered, is DeliveryState.Read -> Icons.Rounded.DoneAll
        else -> null
    }

@Composable
private fun DeliveryReceipt(delivery: DeliveryState, time: String, keyChanged: Boolean) {
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelMedium
    if (delivery == DeliveryState.Failed) {
        Text(
            if (keyChanged) "Not sent · Contact’s device changed" else "Not sent",
            Modifier.padding(top = 6.dp, end = 6.dp),
            color = colors.error,
            style = style,
        )
        return
    }
    val check = delivery.receiptIcon
    val statusText = when (delivery) {
        is DeliveryState.Read -> delivery.label()
        is DeliveryState.Held -> "Held · $time"
        else -> time
    }
    val a11yLabel = when (delivery) {
        is DeliveryState.Read -> delivery.label()
        DeliveryState.Sending -> "Sending · $time"
        else -> "${delivery.label()} · $time"
    }
    Row(
        Modifier.padding(top = 4.dp, end = 6.dp)
            .semantics(mergeDescendants = true) { contentDescription = a11yLabel },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            check ?: Icons.Rounded.Schedule,
            contentDescription = null,
            modifier = Modifier.size(if (check == null) 14.dp else 16.dp),
            tint = if (delivery is DeliveryState.Read) LocalHaydnSemantics.current.readReceipt else colors.onSurfaceVariant,
        )
        Text(statusText, Modifier.clearAndSetSemantics {}, color = colors.onSurfaceVariant, style = style)
    }
}

/** Only colors and sides show who wrote a message, so a screen reader says it. */
/** Nothing of the photo shows before it is opened. */
@Composable
private fun ViewOncePhoto(label: String, onOpen: (() -> Unit)?, hold: (() -> Unit)?) {
    Row(
        // Holding it must never open it, because it only opens once.
        if (onOpen == null) Modifier else Modifier.clip(RoundedCornerShape(12.dp))
            .messageActions("Message options", hold ?: {}, reply = null, tapLabel = "Open the photo once", tap = onOpen)
            .semantics { role = Role.Button }.heightIn(min = 48.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Rounded.LooksOne, null, tint = MaterialTheme.colorScheme.primary)
        Column {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            if (onOpen != null) Text("Tap to open", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

internal fun ChatMessage.sender(chat: String): String =
    if (fromMe) "You" else senderName?.trim()?.takeIf { it.isNotEmpty() } ?: chat

/** A message that just came, for a screen reader. */
internal fun ChatMessage.spoken(chat: String): String {
    val kind = when {
        voiceDurationSecs != null -> "Voice note, $voiceDurationSecs seconds"
        file == null -> null
        file.isGif -> "GIF"
        file.isPhoto -> "Photo"
        file.videoSeconds != null -> "Video"
        else -> "File ${file.name}"
    }
    val what = listOfNotNull(kind, text ?: voiceCaption).joinToString(", ")
    return if (isNotice) what else "${sender(chat)}: $what"
}

internal val ColorScheme.outgoingQuoteColor
    get() = surface.copy(alpha = 0.24f).compositeOver(primaryContainer)

@Composable
internal fun ReplyQuote(
    preview: String,
    modifier: Modifier = Modifier,
    fromMe: Boolean = false,
    compact: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val background = if (fromMe) colors.outgoingQuoteColor else colors.surfaceContainerHigh
    Row(
        modifier.background(background, RoundedCornerShape(if (compact) 10.dp else 12.dp))
            .padding(start = 6.dp, end = 8.dp, top = 4.dp, bottom = 4.dp)
            .height(IntrinsicSize.Min).semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Spacer(
            Modifier.width(3.dp).fillMaxHeight().background(colors.primary, CircleShape)
                .semantics { contentDescription = "Replying to" },
        )
        Text(
            preview, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = MaterialTheme.typography.bodySmall,
            color = if (fromMe) colors.onPrimaryContainer else colors.onSurfaceVariant,
        )
    }
}

/** A reply is only as wide as its own text needs. A longer quote is cut short instead of stretching the bubble. */
@Composable
private fun QuotedText(preview: String, fromMe: Boolean, content: @Composable () -> Unit) {
    Layout(
        content = {
            ReplyQuote(preview, fromMe = fromMe)
            Box(Modifier.padding(horizontal = 8.dp), propagateMinConstraints = true) { content() }
        },
    ) { (quote, text), constraints ->
        val quoteWidth = minOf(quote.maxIntrinsicWidth(Constraints.Infinity), 200.dp.roundToPx(), constraints.maxWidth)
        val body = text.measure(constraints.copy(minWidth = quoteWidth, minHeight = 0))
        val top = quote.measure(Constraints.fixedWidth(body.width))
        val gap = 4.dp.roundToPx()
        layout(body.width, top.height + gap + body.height) {
            top.placeRelative(0, 0)
            body.placeRelative(0, top.height + gap)
        }
    }
}

internal fun reactionSummary(reactions: List<Pair<String, Int>>): String {
    val total = reactions.sumOf { it.second }
    val emoji = reactions.map { it.first }.distinct().take(3).joinToString("")
    return if (total > 1) "$emoji $total" else emoji
}

@Composable
private fun ReactionCorner(message: ChatMessage, open: (() -> Unit)?, bubble: @Composable () -> Unit) {
    if (message.reactions.isEmpty()) {
        bubble()
        return
    }
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelLarge
    // Reserve a full scaled line, leaving only the pill's padding over the bubble.
    val reserve = with(LocalDensity.current) { style.lineHeight.toDp() }
    val corner = if (message.fromMe) Alignment.BottomEnd else Alignment.BottomStart
    Box(contentAlignment = corner) {
        Box(Modifier.padding(bottom = reserve)) { bubble() }
        Box(
            Modifier.padding(horizontal = 6.dp)
                .clickable(enabled = open != null, role = Role.Button, onClickLabel = "Message options") { open?.invoke() }
                .sizeIn(minWidth = 48.dp, minHeight = 48.dp),
            contentAlignment = corner,
        ) {
            Surface(
                shape = CircleShape, color = colors.surfaceContainerHigh,
                border = BorderStroke(2.dp, colors.surface), shadowElevation = 1.dp,
            ) {
                Text(
                    reactionSummary(message.reactions), Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    style = style, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

enum class VoiceNoteState(val actionLabel: String) {
    Idle("Play voice note"),
    Loading("Loading…"),
    Playing("Pause voice note"),
    Paused("Resume voice note");

    companion object {
        fun forMessage(active: Boolean, loading: Boolean, paused: Boolean) = when {
            !active -> Idle
            loading -> Loading
            paused -> Paused
            else -> Playing
        }
    }
}

internal fun voiceTime(seconds: Int) = "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"

internal fun speedLabel(speed: Float) = if (speed % 1f == 0f) "${speed.toInt()}x" else "${speed}x"

/** 1x, then 1.5x, then 2x, then back. */
fun nextVoiceSpeed(speed: Float): Float = when {
    speed < 1.5f -> 1.5f
    speed < 2f -> 2f
    else -> 1f
}

@Composable
internal fun VoiceNote(
    seconds: Int,
    state: VoiceNoteState,
    progress: Float,
    elapsed: Int,
    enabled: Boolean,
    onToggle: () -> Unit,
    time: String?,
    speed: Float,
    onSpeed: (() -> Unit)?,
) {
    val colors = MaterialTheme.colorScheme
    val playing = state == VoiceNoteState.Playing
    val loading = state == VoiceNoteState.Loading
    val active = playing || state == VoiceNoteState.Paused
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilledTonalIconButton(
            onClick = onToggle,
            enabled = enabled && !loading,
            // The visible circle is smaller. The touch area stays 48 dp.
            modifier = Modifier.minimumInteractiveComponentSize().size(40.dp),
            shape = CircleShape,
            colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = if (playing) colors.primary else colors.secondaryContainer,
                contentColor = if (playing) colors.onPrimary else colors.onSecondaryContainer,
                disabledContainerColor = colors.secondaryContainer,
                disabledContentColor = colors.onSecondaryContainer,
            ),
        ) {
            if (loading) {
                CircularProgressIndicator(Modifier.size(18.dp).semantics { contentDescription = "Loading voice note" },
                    color = colors.onSecondaryContainer, strokeWidth = 2.dp)
            } else {
                Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, state.actionLabel)
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            VoiceWaveform(state, progress)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                val style = MaterialTheme.typography.labelMedium
                Text(
                    voiceTime(if (active) elapsed else seconds),
                    Modifier.semantics {
                        contentDescription = if (active) "${voiceTime(elapsed)} of ${voiceTime(seconds)}" else "Voice note, $seconds seconds"
                    },
                    style = style,
                )
                if (time != null) Text(time, style = style, color = colors.onSurfaceVariant)
            }
        }
        if (active && onSpeed != null) {
            Box(
                Modifier.size(48.dp).clip(CircleShape)
                    .clickable(role = Role.Button, onClickLabel = "Change speed", onClick = onSpeed),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    speedLabel(speed),
                    Modifier.background(colors.secondaryContainer, CircleShape).padding(horizontal = 8.dp, vertical = 4.dp)
                        .semantics { contentDescription = "Speed ${speedLabel(speed)}" },
                    style = MaterialTheme.typography.labelMedium, color = colors.onSecondaryContainer, maxLines = 1,
                )
            }
        }
    }
}

private val voiceBarHeights = intArrayOf(6, 12, 8, 18, 14, 6, 10, 16, 8, 12, 18, 10, 6, 12, 6, 14, 18, 8, 12, 6)

@Composable
private fun VoiceWaveform(state: VoiceNoteState, progress: Float) {
    val playing = state == VoiceNoteState.Playing
    val pulse = if (playing) {
        rememberInfiniteTransition(label = "Voice note").animateFloat(
            initialValue = 1f, targetValue = 1.25f,
            animationSpec = infiniteRepeatable(tween(500), RepeatMode.Reverse),
            label = "Current bar height",
        )
    } else null
    val current = (progress.coerceIn(0f, 1f) * voiceBarHeights.size).toInt().coerceAtMost(voiceBarHeights.lastIndex)
    val ink = LocalContentColor.current
    Row(Modifier.fillMaxWidth().height(22.dp), horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically) {
        voiceBarHeights.forEachIndexed { index, height ->
            val muted = (playing || state == VoiceNoteState.Paused) && index > current
            Spacer(
                Modifier.size(2.5.dp, height.dp)
                    .then(
                        if (pulse != null && index == current) Modifier.graphicsLayer { scaleY = pulse.value }
                        else Modifier,
                    )
                    .background(if (muted) ink.copy(alpha = 0.32f) else ink, CircleShape),
            )
        }
    }
}

// Text reports its real line bounds during measure. Keep them across skipped text measurements
// without writing snapshot state or requiring a second layout pass.
private class BubbleLines {
    var result: TextLayoutResult? = null
}

@Composable
private fun TimestampedText(text: String, style: TextStyle, time: String) {
    val lines = remember { BubbleLines() }
    Layout(
        content = {
            MessageText(text, style = style, onTextLayout = { lines.result = it })
            Text(time, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        },
    ) { children, constraints ->
        val loose = constraints.copy(minWidth = 0)
        val body = children[0].measure(loose)
        val stamp = children[1].measure(loose)
        val lastLineWidth = lines.result?.let { result ->
            val last = result.lineCount - 1
            if (layoutDirection == LayoutDirection.Ltr) result.getLineRight(last)
            else body.width - result.getLineLeft(last)
        } ?: body.width.toFloat()
        val required = kotlin.math.ceil(lastLineWidth).toInt() + 8.dp.roundToPx() + stamp.width
        val inline = required <= constraints.maxWidth && stamp.height <= body.height
        val width = maxOf(constraints.minWidth, body.width, if (inline) required else stamp.width)
        val y = if (inline) (body[LastBaseline] - stamp[LastBaseline]).coerceAtLeast(0) else body.height
        layout(width, maxOf(body.height, y + stamp.height)) {
            body.placeRelative(0, 0)
            stamp.placeRelative(width - stamp.width, y)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun HaydnFloatingComposer(
    placeholder: String,
    draftKey: String,
    textOnly: Boolean = false,
    draftState: TextFieldState? = null,
    sendEnabled: Boolean = true,
    hasAttachment: Boolean = false,
    onSendMessage: ((String) -> Unit)? = null,
    onSendMessageConfirmed: ((String, () -> Unit) -> Unit)? = null,
    onAttachFile: (() -> Unit)? = null,
    onOpenGifPicker: (() -> Unit)? = null,
    onRecordVoiceNote: (() -> Unit)? = null,
    onReceiveGifUri: (suspend (Uri) -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    // Audit R4-M17: key composer draft by active conversation and clear ONLY after durable enqueue confirms!
    // A draft can contain an invite or other private text. Keep it out of saved instance state.
    val state = draftState ?: remember(draftKey) { TextFieldState() }
    val hint = if (hasAttachment) "Add a message" else if (LocalDensity.current.fontScale > 1.3f) "Message" else placeholder
    val hasDraft = state.text.isNotEmpty()
    val hasMessage = hasAttachment || state.text.isNotBlank()
    val showSend = textOnly || hasMessage
    val canSend = sendEnabled && hasMessage
    val motion = MaterialTheme.motionScheme
    fun submit() {
        val submittedRaw = state.text.toString()
        val draft = submittedRaw.trim()
        if (!sendEnabled || !hasMessage) return
        if (onSendMessageConfirmed != null) {
            // Audit R8-M15: do not clear edits made while this send was in flight.
            onSendMessageConfirmed(draft) {
                if (state.text.toString() == submittedRaw) state.clearText()
            }
        } else if (onSendMessage != null) {
            onSendMessage(draft)
            state.clearText()
        }
    }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        shape = RoundedCornerShape(28.dp),
        color = colors.surfaceContainerHigh,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            if (!textOnly) {
                IconButton(onClick = { onAttachFile?.invoke() }, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Rounded.Add, "Attach photo or file", Modifier.size(22.dp), tint = colors.onSurfaceVariant)
                }
            }
            val inputScope = rememberCoroutineScope()
            val activeGrants = remember(draftKey) { mutableSetOf<TransferableContent>() }
            val receiver = if (onReceiveGifUri == null || !sendEnabled) Modifier else Modifier.contentReceiver { content ->
                val clip = content.clipEntry.clipData
                val uri = if (clip.itemCount == 1) clip.getItemAt(0).uri else null
                if (content.source == TransferableContent.Source.Keyboard &&
                    content.hasMediaType(MediaType("image/gif")) && uri?.scheme == "content"
                ) {
                    // Compose retains the keyboard's temporary URI permission in the content extras.
                    inputScope.launch {
                        activeGrants.add(content)
                        try {
                            onReceiveGifUri(uri)
                        } finally {
                            activeGrants.remove(content)
                        }
                    }
                    null
                } else content
            }
            BasicTextField(
                state = state,
                modifier = Modifier.weight(1f).then(receiver).heightIn(min = 48.dp)
                    .padding(start = if (textOnly) 16.dp else 0.dp, end = 4.dp)
                    .semantics { contentDescription = "Message" },
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 4),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                onKeyboardAction = { submit() },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                decorator = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (!hasDraft) {
                            Text(
                                hint,
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                },
            )
            if (!textOnly && onOpenGifPicker != null) {
                AnimatedVisibility(
                    visible = !showSend,
                    enter = expandHorizontally(motion.fastEffectsSpec(), expandFrom = Alignment.End) +
                        fadeIn(motion.fastEffectsSpec()),
                    exit = shrinkHorizontally(motion.fastEffectsSpec(), shrinkTowards = Alignment.End) +
                        fadeOut(motion.fastEffectsSpec()),
                ) {
                    IconButton(onClick = onOpenGifPicker, enabled = !showSend, modifier = Modifier.size(48.dp)) {
                        Icon(Icons.Rounded.Gif, "GIFs", Modifier.size(28.dp), tint = colors.onSurfaceVariant)
                    }
                }
            }
            // Keep a single click target and TalkBack action while both icons are animating.
            IconButton(
                modifier = Modifier.size(48.dp).semantics {
                    contentDescription = if (showSend) "Send message" else "Record a voice note"
                },
                enabled = !showSend || canSend,
                onClick = { if (showSend) submit() else onRecordVoiceNote?.invoke() },
            ) {
                val fill = when {
                    !showSend -> colors.secondaryContainer
                    canSend -> colors.primary
                    else -> colors.surfaceContainerHighest
                }
                AnimatedContent(
                    targetState = showSend,
                    modifier = Modifier.size(38.dp).background(fill, CircleShape).wrapContentSize(),
                    contentAlignment = Alignment.Center,
                    transitionSpec = {
                        (fadeIn(motion.fastEffectsSpec()) + scaleIn(motion.fastSpatialSpec(), initialScale = 0.7f)) togetherWith
                            (fadeOut(motion.fastEffectsSpec()) + scaleOut(motion.fastSpatialSpec(), targetScale = 0.7f))
                    },
                    label = "Composer action",
                ) { send ->
                    Icon(
                        if (send) Icons.AutoMirrored.Rounded.Send else Icons.Rounded.Mic,
                        contentDescription = null,
                        modifier = Modifier.size(20.dp),
                        tint = when {
                            !showSend -> colors.onSecondaryContainer
                            canSend -> colors.onPrimary
                            else -> colors.onSurfaceVariant
                        },
                    )
                }
            }
        }
    }
}
