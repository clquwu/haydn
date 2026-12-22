package chat.haydn.ui.haydn.spaces

import androidx.compose.foundation.background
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
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.haydn.ui.haydn.HaydnFloatingComposer
import chat.haydn.ui.haydn.SwipeReplyRow
import chat.haydn.ui.haydn.messageActions

@Composable
internal fun ColumnScope.ChannelChat(
    channel: SpaceChannel, messages: List<SpaceMessage>, voice: VoiceSession?, query: String,
    status: String?, sending: Boolean, actions: SpacesActions, back: () -> Unit,
) {
    val draft = remember { TextFieldState() }
    var searching by remember { mutableStateOf(false) }
    val replying = actions.channel?.replyingTo
    LaunchedEffect(replying) { if (replying != null) searching = false }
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
    if (!unlinkedVault || actions.canManageChannels) {
        Text(channel.notice.detail, Modifier.fillMaxWidth().background(c.surfaceContainerLow)
            .padding(horizontal = 14.dp, vertical = 10.dp), style = type.bodySmall, color = c.onSurfaceVariant)
    }
    if (searching) {
        OutlinedTextField(query, actions.search, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            singleLine = true, label = { Text("Search channel") }, shape = RoundedCornerShape(24.dp))
    }
    if (status != null) {
        Text(status, Modifier.padding(horizontal = 16.dp, vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
            style = type.bodyMedium, color = c.onSurfaceVariant)
    }
    if (messages.isEmpty()) {
        Box(Modifier.weight(1f).fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
            if (unlinkedVault) {
                if (actions.canManageChannels) {
                    Button({ actions.sheet(SpaceSheet.Vault) }, Modifier.heightIn(min = 48.dp)) {
                        Text("Activate encrypted vault")
                    }
                } else {
                    Text("Ask an admin to activate this private vault.", color = c.onSurfaceVariant)
                }
            } else if (channel.canBrowse && status == null) {
                Text(if (query.isBlank()) "No messages yet" else "No matches", color = c.onSurfaceVariant)
            }
        }
    } else key(query) {
        val list = rememberLazyListState()
        LaunchedEffect(messages.last().id) {
            if (list.firstVisibleItemIndex <= 1) list.scrollToItem(0)
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, reverseLayout = true,
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.Top) {
            itemsIndexed(messages.asReversed(), key = { _, m -> m.id }) { index, message ->
                val previous = messages.getOrNull(messages.lastIndex - index - 1)
                val grouped = query.isBlank() && previous?.authorId == message.authorId &&
                    previous.role == message.role && message.timestamp - previous.timestamp in 0L..300_000L
                MessageRow(message, grouped, actions.channel.takeIf { channel.canChat })
            }
            if (!searching) actions.channel?.loadOlder?.let { load ->
                item {
                    TextButton(load, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("Load older messages")
                    }
                }
            }
        }
    }
    if (voice != null) VoiceBar(voice, actions)
    if (channel.canChat && !searching) {
        actions.channel?.let { channelActions ->
            channelActions.replyingTo?.let { ReplyBanner(it, channelActions.cancelReply, sending) }
        }
        HaydnFloatingComposer(
            placeholder = "Message #${channel.name}", draftKey = channel.id, textOnly = true, draftState = draft,
            sendEnabled = !sending, onSendMessageConfirmed = actions.send,
        )
    }
}

@Composable
private fun MessageRow(message: SpaceMessage, grouped: Boolean, actions: ChannelActions?) {
    val c = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val available = actions?.takeUnless { message.deleted }
    val reply = available?.reply?.let { start -> { start(message) } }
    val interaction = if (available == null) Modifier else Modifier.heightIn(min = 48.dp)
        .messageActions("Message actions", { available.openMessage(message) }, reply)
    SwipeReplyRow(message.id, reply, left = true) {
        Row(Modifier.fillMaxWidth().then(interaction).padding(top = if (grouped) 4.dp else 16.dp)
            .semantics(mergeDescendants = true) { if (grouped) contentDescription = message.author },
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!largeText) {
                if (grouped) Spacer(Modifier.width(40.dp)) else MemberAvatar(message.author)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                if (!grouped) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
                    itemVerticalAlignment = Alignment.CenterVertically) {
                    Text(message.author, style = type.titleMedium, fontWeight = FontWeight.Bold)
                    message.role?.let { role ->
                        val accent = role == "Owner"
                        Text(role, Modifier.background(if (accent) c.tertiaryContainer else c.primaryContainer,
                            RoundedCornerShape(8.dp)).padding(horizontal = 7.dp, vertical = 2.dp),
                            style = type.labelSmall, color = if (accent) c.onTertiaryContainer else c.onPrimaryContainer)
                    }
                    if (message.signatureVerified) SignedTime(message.time)
                    else Text(message.time, style = type.labelMedium, color = c.onSurfaceVariant)
                } else if (message.signatureVerified) {
                    SignedTime(message.time)
                }
                SpaceMessageBody(message, actions)
            }
        }
    }
}

@Composable
private fun SignedTime(time: String) {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(time, style = MaterialTheme.typography.labelMedium, color = tint)
        Icon(Icons.Rounded.Verified, contentDescription = "Signed by author", modifier = Modifier.size(14.dp), tint = tint)
    }
}
