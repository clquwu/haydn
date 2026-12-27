package chat.haydn.ui.haydn.spaces

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.haydn.ui.variants.codex.Mono

@Composable
internal fun SpaceStrip(spaces: List<Space>, current: Space, actions: SpacesActions) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().background(c.surfaceContainerLow).horizontalScroll(rememberScrollState())
            .selectableGroup().padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        spaces.forEach { space ->
            val active = current.id == space.id
            Column(
                Modifier.widthIn(min = 72.dp, max = if (largeText) 168.dp else 92.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .selectable(active, role = Role.Tab) { actions.selectSpace(space.id) }
                    .semantics { contentDescription = space.name }.padding(horizontal = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box {
                    SpaceAvatar(space, active, Modifier.size(48.dp))
                    if (!active && space.mentions > 0) {
                        Box(Modifier.align(Alignment.TopEnd)) { Unread(space.unread, space.mentions) }
                    } else if (!active && space.unread > 0) {
                        Spacer(Modifier.size(12.dp).align(Alignment.TopEnd).background(c.primary, CircleShape)
                            .semantics { contentDescription = "${space.unread} unread" })
                    }
                }
                Text(space.shortName, style = MaterialTheme.typography.labelMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (active) c.primary else c.onSurfaceVariant)
            }
        }
        Column(
            Modifier.widthIn(min = 60.dp).clip(RoundedCornerShape(16.dp))
                .clickable(role = Role.Button, onClickLabel = "Create or join a Space") { actions.sheet(SpaceSheet.Add) },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(Icons.Rounded.Add, null, Modifier.size(48.dp).background(c.surfaceContainerHighest, CircleShape)
                .padding(10.dp), tint = c.primary)
            Text("Add", style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant)
        }
    }
}

@Composable
private fun SpaceHeader(space: Space, actions: SpacesActions) {
    val c = MaterialTheme.colorScheme
    FlowRow(
        Modifier.fillMaxWidth().padding(start = 10.dp, top = 14.dp, bottom = 12.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Column(if (largeText) Modifier.fillMaxWidth() else Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
            Text(space.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
                modifier = Modifier.semantics { heading() })
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                Text(space.members, style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant)
                Text(space.hubs, Modifier.background(c.primaryContainer, RoundedCornerShape(12.dp))
                    .padding(horizontal = 8.dp, vertical = 3.dp),
                    style = MaterialTheme.typography.labelMedium, color = c.onPrimaryContainer)
            }
        }
        Row {
            if (actions.canManageChannels) {
                IconButton({ actions.sheet(SpaceSheet.Invite) }) { Icon(Icons.Rounded.PersonAdd, "Invite") }
                IconButton({ actions.sheet(SpaceSheet.Channel) }) { Icon(Icons.Rounded.Add, "Create channel") }
            }
            IconButton({ actions.sheet(SpaceSheet.Info) }) { Icon(Icons.Rounded.Info, "Space info and members") }
        }
    }
    HorizontalDivider(color = c.outlineVariant)
}

@Composable
internal fun ColumnScope.ChannelList(
    space: Space, current: SpaceChannel?, voice: VoiceSession?, actions: SpacesActions,
    open: (SpaceChannel) -> Unit,
) {
    var collapsed by remember { mutableStateOf(emptySet<ChannelSection>()) }
    val sections = remember(space.channels) { space.channels.groupBy { it.section } }
    val c = MaterialTheme.colorScheme
    LazyColumn(
        Modifier.weight(1f).fillMaxWidth(),
        contentPadding = PaddingValues(start = 10.dp, end = 10.dp, bottom = 12.dp),
    ) {
        item { SpaceHeader(space, actions) }
        ChannelSection.entries.forEach { section ->
            val expanded = section !in collapsed
            val channels = sections[section].orEmpty()
            item(key = "section:$section") {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button) {
                        collapsed = if (expanded) collapsed + section else collapsed - section
                    }.semantics { stateDescription = if (expanded) "Expanded" else "Collapsed" }.padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(if (expanded) Icons.Rounded.ExpandMore else Icons.Rounded.ChevronRight,
                        null, Modifier.size(20.dp), tint = c.onSurfaceVariant)
                    Text(section.title, Modifier.weight(1f).semantics { heading() },
                        style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant,
                        fontWeight = FontWeight.Bold)
                    if (!expanded) Unread(channels.sumOf { it.unread }, channels.sumOf { it.mentions })
                }
            }
            if (expanded) {
                if (channels.isEmpty()) item {
                    Text("No channels yet", Modifier.padding(start = 32.dp, bottom = 8.dp),
                        style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
                }
                items(channels, key = { "channel:${it.id}" }) { channel ->
                    val joined = voice?.spaceId == space.id && voice.channelId == channel.id
                    ChannelRow(channel, current?.id == channel.id, joined) {
                        if (channel.kind != ChannelKind.Stage) open(channel)
                        else if (!joined) actions.joinVoice(VoiceSession(space.id, channel.id, channel.name))
                    }
                    channel.listeners.forEach { listener ->
                        Row(Modifier.padding(start = 48.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            MemberAvatar(listener.name, small = true)
                            Text(listener.name, Modifier.weight(1f, fill = false),
                                style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
                            if (listener.muted) Icon(Icons.Rounded.MicOff, "Muted", Modifier.size(16.dp), c.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChannelRow(channel: SpaceChannel, active: Boolean, joined: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val audio = channel.kind == ChannelKind.Stage
    val highlighted = active || channel.unread > 0 || joined
    val ink = if (highlighted) c.onSurface else c.onSurfaceVariant
    val glyph = when (channel.kind) {
        ChannelKind.Stage -> Icons.AutoMirrored.Rounded.VolumeUp
        ChannelKind.Vault -> Icons.Rounded.Lock
        else -> Icons.Rounded.Tag
    }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(16.dp))
            .background(if (active) c.surfaceContainerHigh else Color.Transparent)
            .clickable(enabled = !joined, role = Role.Button,
                onClickLabel = if (audio) "Join audio" else "Open channel", onClick = onClick)
            .semantics { selected = active || joined }
            .padding(start = 14.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(glyph, if (audio) "Audio only" else null, Modifier.size(22.dp),
            tint = if (highlighted) c.primary else c.onSurfaceVariant)
        FlowRow(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp),
            itemVerticalAlignment = Alignment.CenterVertically) {
            Text(channel.name, if (largeText) Modifier.fillMaxWidth() else Modifier.weight(1f).padding(end = 6.dp),
                style = MaterialTheme.typography.titleMedium, color = ink,
                fontWeight = if (highlighted) FontWeight.Bold else FontWeight.Medium)
            if (audio) {
                val count = channel.listeners.size
                Row(Modifier.semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Icon(Icons.Rounded.Headphones, "Listeners", Modifier.size(16.dp), tint = c.onSurfaceVariant)
                    Text(count.toString(), style = MaterialTheme.typography.labelMedium,
                        fontFamily = Mono, color = c.onSurfaceVariant)
                }
            } else {
                Text(channel.notice.badge, style = MaterialTheme.typography.labelMedium, color = c.onSurfaceVariant)
            }
        }
        Unread(channel.unread, channel.mentions)
    }
}
