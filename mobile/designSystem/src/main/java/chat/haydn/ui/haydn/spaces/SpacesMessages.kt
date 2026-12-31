package chat.haydn.ui.haydn.spaces

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import chat.haydn.ui.haydn.linkActions
import chat.haydn.ui.haydn.DayHeader
import chat.haydn.ui.haydn.NoticeLine
import chat.haydn.ui.haydn.HaydnFloatingComposer
import chat.haydn.ui.haydn.MessageBar
import chat.haydn.ui.haydn.OlderMessagesRow
import chat.haydn.ui.haydn.SwipeReplyRow
import chat.haydn.ui.haydn.dayLabel
import chat.haydn.ui.haydn.rememberToday
import chat.haydn.ui.haydn.dayOf
import chat.haydn.ui.haydn.messageActions
import chat.haydn.ui.haydn.spokenTap
import chat.haydn.ui.haydn.rememberOlderMessages
import chat.haydn.ui.haydn.wantsOlder
import kotlinx.coroutines.launch

@Composable
internal fun ColumnScope.ChannelChat(
    channel: SpaceChannel, messages: List<SpaceMessage>, voice: VoiceSession?, query: String,
    status: String?, sending: Boolean, actions: SpacesActions, back: () -> Unit,
) {
    val draft = actions.draft?.invoke(channel.id) ?: remember { TextFieldState() }
    var searching by remember { mutableStateOf(false) }
    LaunchedEffect(actions.channel?.replyNumber) { if (actions.channel?.replyingTo != null) searching = false }
    val c = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val controls = @Composable {
        if (actions.channel != null && channel.canReadHosted) {
            IconButton({ actions.sheet(SpaceSheet.Pinned) }, Modifier.size(48.dp)) {
                Icon(Icons.Rounded.PushPin, "Pinned messages")
            }
        }
        if (channel.canBrowse) IconButton({
            searching = !searching
            if (!searching) actions.search("")
        }) {
            Icon(if (searching) Icons.Rounded.Close else Icons.Rounded.Search,
                if (searching) "Close search" else "Search channel")
        }
        IconButton({ actions.sheet(SpaceSheet.Info) }) { Icon(Icons.Rounded.Group, "Space info and members") }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(back) { Icon(Icons.Rounded.Menu, "Show channels or swipe right") }
        Column(Modifier.weight(1f)) {
            FlowRow(
                maxItemsInEachRow = if (largeText || channel.kind == ChannelKind.Vault) 1 else 2,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (channel.kind == ChannelKind.Vault) Icons.Rounded.Lock else Icons.Rounded.Tag,
                        null, Modifier.size(22.dp), tint = c.onSurfaceVariant)
                    Text(channel.name, Modifier.padding(start = 4.dp).semantics { heading() },
                        style = type.titleLarge, fontWeight = FontWeight.Bold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(channel.notice.badge, Modifier.background(c.surfaceContainerHigh, RoundedCornerShape(12.dp))
                    .padding(horizontal = 10.dp, vertical = 4.dp), style = type.labelMedium, color = c.onSurfaceVariant)
            }
        }
        controls()
    }
    val unlinkedVault = channel.kind == ChannelKind.Vault && !channel.privacyClaims && !channel.readOnly
    val notice = channel.notice.detail.takeIf { !unlinkedVault || actions.canActivateVaults }
    if (notice != null || channel.topic.isNotBlank()) {
        Column(Modifier.fillMaxWidth().background(c.surfaceContainerLow)) {
            if (channel.topic.isNotBlank()) ChannelTopic(channel.topic)
            if (notice != null) Text(notice, Modifier.padding(horizontal = 14.dp)
                .padding(top = if (channel.topic.isBlank()) 10.dp else 0.dp, bottom = 10.dp), style = type.bodySmall, color = c.onSurfaceVariant)
        }
    }
    if (searching) {
        OutlinedTextField(query, actions.search, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            singleLine = true, label = { Text("Search messages or people") }, shape = RoundedCornerShape(24.dp))
        actions.searchEverywhere?.let { everywhere ->
            FlowRow(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!everywhere, { actions.setSearchEverywhere(false) }, { Text("#${channel.name}") })
                FilterChip(everywhere, { actions.setSearchEverywhere(true) }, { Text("Whole Space") })
            }
        }
    }
    if (status != null) {
        Text(status, Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = type.bodyMedium, color = c.onSurfaceVariant)
    }
    val loadOlder = actions.channel?.loadOlder.takeUnless { searching && query.isBlank() }
    if (messages.isEmpty()) {
        Box(Modifier.weight(1f).fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
            if (unlinkedVault) {
                val offer = channel.offeredGroup
                if (offer != null) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text(offer, color = c.onSurfaceVariant)
                        Button(actions.useOfferedGroup, Modifier.heightIn(min = 48.dp)) { Text("Use this group") }
                    }
                } else if (actions.canActivateVaults) {
                    Button({ actions.sheet(SpaceSheet.Vault) }, Modifier.heightIn(min = 48.dp)) {
                        Text("Activate encrypted vault")
                    }
                } else {
                    Text("Ask the owner to activate this private vault.", color = c.onSurfaceVariant)
                }
            } else if (loadOlder != null) {
                // What is loaded can all be hidden.
                if (searching) SearchOlderButton(loadOlder)
                else OlderMessagesRow(rememberOlderMessages(channel.id, loadOlder) { true })
            } else if (channel.canBrowse && status == null) {
                Text(if (query.isBlank()) "No messages yet" else "No matches", color = c.onSurfaceVariant)
            }
        }
    } else key(query) {
        val list = rememberLazyListState()
        val view = LocalView.current
        val newest = messages.last().id
        var followed by remember { mutableStateOf(newest) }
        LaunchedEffect(newest) {
            // The list stays on the post it showed, so with several new ones the old bottom has moved up.
            withFrameNanos { }
            val follow = followsNewest(messages, followed, list.firstVisibleItemIndex)
            val new = if (query.isBlank()) postsAfter(messages, followed) else emptyList()
            // Nothing else tells a screen reader that somebody wrote.
            @Suppress("DEPRECATION")
            if (new.isNotEmpty()) view.announceForAccessibility(new.takeLast(3).joinToString(". ") { if (it.isNotice) it.body else "${it.author}: ${it.summary}" })
            followed = newest
            if (follow) list.scrollToItem(0)
        }
        val target = actions.goTo?.let { id -> messages.lastIndex - messages.indexOfFirst { it.id == id } } ?: -1
        val targetFound = target in messages.indices
        LaunchedEffect(actions.goTo, targetFound) {
            if (!targetFound) return@LaunchedEffect
            withFrameNanos { }
            list.scrollToItem(target, -list.layoutInfo.viewportSize.height / 3)
            actions.wentTo()
        }
        val today = rememberToday()
        val older = rememberOlderMessages(channel.id, loadOlder.takeUnless { searching }) { list.wantsOlder(actions.channel?.messageAfterGap) }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, reverseLayout = true,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.Top) {
            itemsIndexed(messages.asReversed(), key = { _, m -> listOfNotNull(m.foundIn?.id, m.id).joinToString(":") }) { index, message ->
                val previous = messages.getOrNull(messages.lastIndex - index - 1)
                val day = message.timestamp.takeIf { it > 0 }?.let(::dayOf)
                val newDay = query.isBlank() && day != null && day != previous?.let { dayOf(it.timestamp) }
                val grouped = query.isBlank() && !newDay && previous?.authorId == message.authorId &&
                    previous.role == message.role && message.timestamp - previous.timestamp in 0L..300_000L
                Column {
                    if (loadOlder != null && !searching && message.id == actions.channel?.messageAfterGap) OlderMessagesRow(older)
                    if (newDay && day != null) DayHeader(dayLabel(day, today), Modifier.padding(top = 12.dp))
                    if (message.isNotice) {
                        NoticeLine(message.body, actions.vaultMembers.takeIf { message.opensMembers })
                        return@Column
                    }
                    val found = message.foundIn
                    MessageRow(
                        message, grouped, actions.files, actions.channel.takeIf { (channel.canReact || message.waiting) && found == null },
                        time = if (day == null || day == today) message.time else "${dayLabel(day, today)}, ${message.time}",
                        openLabel = if (found == null) "Go to message" else "Open channel",
                        openFound = if (query.isBlank()) null else {
                            {
                                searching = false
                                actions.openFound(found?.id ?: channel.id, message.id)
                            }
                        },
                    )
                }
            }
            if (loadOlder != null) item { if (searching) SearchOlderButton(loadOlder) else OlderMessagesRow(older) }
        }
    }
    if (voice != null) VoiceBar(voice, actions)
    if (channel.canChat && !searching) {
        actions.channel?.let { channelActions ->
            channelActions.replyingTo?.let { ReplyBanner(it, channelActions.cancelReply, sending) }
        }
        actions.channel?.mentioning?.let { MentionList(draft, it) }
        val files = actions.files
        files?.footer?.invoke()
        HaydnFloatingComposer(
            placeholder = "Message #${channel.name}", draftKey = channel.id, textOnly = files == null, draftState = draft,
            sendEnabled = !sending, hasAttachment = files?.waiting == true, onSendMessageConfirmed = actions.send,
            onAttachFile = files?.attach, onOpenGifPicker = files?.gifs, onRecordVoiceNote = files?.record, onReceiveGifUri = files?.receiveGif,
        )
    } else if (channel.canReadHosted && channel.readOnly && !searching) {
        Text("You can’t post in this channel", Modifier.fillMaxWidth().padding(16.dp), style = type.bodyMedium,
            color = c.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

/** One line of it, until somebody taps it to read the rest. */
@Composable
private fun ChannelTopic(topic: String) {
    var open by remember(topic) { mutableStateOf(false) }
    var cut by remember(topic) { mutableStateOf(false) }
    val tap = if (cut || open) Modifier.clickable(onClickLabel = if (open) "Show less" else "Show the whole topic") { open = !open }
        .heightIn(min = 48.dp) else Modifier
    Box(Modifier.fillMaxWidth().then(tap), contentAlignment = Alignment.CenterStart) {
        Text(topic, Modifier.padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 4.dp), style = MaterialTheme.typography.bodyMedium,
            maxLines = if (open) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis,
            onTextLayout = { if (!open) cut = it.hasVisualOverflow })
    }
}

/** Whether the reader was at the bottom, where [followed] was the newest message. It can be gone, and then nothing has moved. */
internal fun followsNewest(messages: List<SpaceMessage>, followed: String, firstVisible: Int): Boolean {
    val at = messages.indexOfFirst { it.id == followed }
    return firstVisible <= (if (at < 0) 0 else messages.lastIndex - at) + 1
}

/** What others wrote after [followed]. Nothing if that one is gone, because then it is not known what is new. */
internal fun postsAfter(messages: List<SpaceMessage>, followed: String): List<SpaceMessage> {
    val at = messages.indexOfFirst { it.id == followed }
    return if (at < 0) emptyList() else messages.drop(at + 1).filterNot { it.fromMe || it.deleted }
}

@Composable
private fun SearchOlderButton(load: suspend () -> Boolean) {
    val scope = rememberCoroutineScope()
    TextButton({ scope.launch { load() } }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Search older messages") }
}

@Composable
private fun MessageRow(
    message: SpaceMessage, grouped: Boolean, files: ChannelFiles?, actions: ChannelActions?, time: String,
    openLabel: String, openFound: (() -> Unit)?,
) {
    val c = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val available = actions?.takeUnless { message.deleted || message.waiting }
    val reply = available?.reply?.let { start -> { start(message) } }
    // While searching, a tap goes to the message.
    val openPhoto = files?.openPhoto?.takeIf { message.file?.isPhoto == true && available != null && openFound == null }?.let { open -> { open(message) } }
    val interaction = when {
        available != null -> Modifier.spokenTap("Open photo", openPhoto).heightIn(min = 48.dp).messageActions("Message actions", { available.openMessage(message) }, reply,
            openLabel.takeIf { openFound != null }, openFound ?: {}, linkActions(message.body))
        openFound != null -> Modifier.heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = openLabel, onClick = openFound)
        else -> Modifier
    }
    SwipeReplyRow(message.id, reply, left = true) {
        available?.messageBar?.takeIf { it.messageId == message.id }?.let { MessageBar(it, fromMe = false) }
        val forMe = if (!message.forMe) Modifier else Modifier.background(c.primaryContainer.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
            .semantics { stateDescription = "For you" }
        Row(Modifier.fillMaxWidth().then(interaction).padding(top = if (grouped) 4.dp else 16.dp).then(forMe)
            .semantics(mergeDescendants = true) {},
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!largeText) {
                if (grouped) SpokenAuthor(message, Modifier.width(40.dp)) else MemberAvatar(message.author, account = message.authorId)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                if (grouped && largeText) SpokenAuthor(message, Modifier.width(1.dp))
                if (!grouped) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically) {
                    Text(message.author, style = type.titleMedium, fontWeight = FontWeight.Bold)
                    message.role?.let { role ->
                        val accent = role == "Owner"
                        Text(role, Modifier.background(if (accent) c.tertiaryContainer else c.primaryContainer,
                            RoundedCornerShape(8.dp)).padding(horizontal = 7.dp, vertical = 2.dp),
                            style = type.labelSmall, color = if (accent) c.onTertiaryContainer else c.onPrimaryContainer)
                    }
                    Text(time, style = type.labelMedium, color = c.onSurfaceVariant)
                    message.foundIn?.let { Text("#${it.name}", style = type.labelMedium, color = c.primary) }
                }
                SpaceMessageBody(message, actions, files, openPhoto)
            }
        }
    }
}

/** A screen reader still says who wrote it. On the whole row, this would take the place of the message. */
@Composable
private fun SpokenAuthor(message: SpaceMessage, modifier: Modifier) =
    Spacer(modifier.height(1.dp).semantics { contentDescription = message.author })
