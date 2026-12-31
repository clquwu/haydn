package chat.haydn.ui.haydn.spaces

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.haydn.ui.haydn.MessageText
import chat.haydn.ui.haydn.ReplyQuote
import chat.haydn.ui.haydn.VoiceNote
import chat.haydn.ui.haydn.VoiceNoteState
import chat.haydn.ui.haydn.receiptIcon
import chat.haydn.ui.haydn.shortTap
import chat.haydn.ui.model.DeliveryState
import chat.haydn.ui.model.label
import chat.haydn.ui.variants.codex.BadgeText
import kotlinx.coroutines.delay

@Composable
internal fun SpaceMessageBody(message: SpaceMessage, actions: ChannelActions?, files: ChannelFiles? = null, openPhoto: (() -> Unit)? = null) {
    val type = MaterialTheme.typography
    val c = MaterialTheme.colorScheme
    if (message.deleted) {
        Text("Message deleted", style = type.bodyMedium, fontStyle = FontStyle.Italic, color = c.onSurfaceVariant)
        return
    }
    message.replyPreview?.let { ReplyQuote(it, compact = true) }
    if (message.body.isNotBlank()) MessageText(message.body, style = type.bodyLarge, mentions = message.mentions)
    Attached(message, files, openPhoto)
    message.delivery?.takeIf { it.receiptIcon == null }?.let { delivery ->
        val late by produceState(delivery != DeliveryState.Sending, message.id, delivery) { delay(1_000); value = true }
        if (late) Text(delivery.label(), style = type.labelMedium, color = if (delivery == DeliveryState.Failed) c.error else c.onSurfaceVariant)
    }
    if (message.waiting) {
        val problem = message.problem
        // Most are there before anybody could read this.
        val late by produceState(false, message.id) { delay(1_000); value = true }
        if (problem != null || late) Text(problem ?: "Sending…", Modifier.semantics { if (problem != null) liveRegion = LiveRegionMode.Polite },
            style = type.labelMedium, color = if (problem == null) c.onSurfaceVariant else c.error)
        if (problem != null && actions != null) FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton({ actions.sendAgain(message) }, Modifier.heightIn(min = 48.dp)) { Text("Try again") }
            TextButton({ actions.discard(message) }, Modifier.heightIn(min = 48.dp)) { Text("Delete") }
        }
    }
    if (message.pinned || message.edited || message.unsigned) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (message.pinned) Icon(Icons.Rounded.PushPin, "Pinned", Modifier.size(16.dp), c.primary)
            if (message.edited) Text("(edited)", style = type.labelSmall, color = c.onSurfaceVariant)
            if (message.unsigned) Text("Not signed by the author", style = type.labelSmall, color = c.error)
        }
    }
    if (message.reactions.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            message.reactions.forEach { (emoji, count) ->
                Box(
                    Modifier.clickable(enabled = actions != null, role = Role.Button, onClickLabel = "Toggle reaction") {
                        actions?.react(message, emoji)
                    }.sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = CircleShape, color = c.surfaceContainerHigh,
                        border = BorderStroke(1.dp, c.outlineVariant),
                    ) {
                        Box(Modifier.heightIn(min = 32.dp).padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                            Text("$emoji $count", style = type.labelLarge, color = c.onSurface)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Attached(message: SpaceMessage, files: ChannelFiles?, openPhoto: (() -> Unit)?) {
    val c = MaterialTheme.colorScheme
    val file = message.file
    when {
        message.voiceSecs != null -> Surface(shape = RoundedCornerShape(20.dp), color = c.surfaceContainerLow) {
            val playback = files?.playback ?: VoicePlayback()
            val state = VoiceNoteState.forMessage(playback.messageId == message.id, playback.loading, playback.paused)
            val idle = state == VoiceNoteState.Idle
            Box(Modifier.padding(start = 6.dp, end = 12.dp, top = 6.dp, bottom = 6.dp).then(if (largeText) Modifier else Modifier.width(208.dp))) {
                VoiceNote(
                    message.voiceSecs, state, if (idle) 0f else playback.progress, if (idle) 0 else playback.elapsedSecs,
                    enabled = files != null, onToggle = { files?.play?.invoke(message) }, time = null, speed = playback.speed, onSpeed = playback.changeSpeed,
                )
            }
        }
        file == null -> Unit
        (file.isGif || file.isPhoto) && files != null -> Box(Modifier.shortTap(openPhoto)) { files.image(message) }
        else -> Surface(shape = RoundedCornerShape(20.dp), color = c.surfaceContainerLow) {
            Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(40.dp).background(c.tertiaryContainer, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
                    BadgeText(file.typeLabel, color = c.onTertiaryContainer, style = MaterialTheme.typography.labelMedium)
                }
                Column(Modifier.weight(1f, fill = false)) {
                    Text(file.name, style = MaterialTheme.typography.titleSmall)
                    Text(file.sizeLabel, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
internal fun ReplyBanner(author: String, cancel: () -> Unit, sending: Boolean) {
    Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainerLow)
        .padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("Replying to $author", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        IconButton(cancel, Modifier.size(48.dp), enabled = !sending) {
            Icon(Icons.Rounded.Close, "Cancel reply")
        }
    }
}
