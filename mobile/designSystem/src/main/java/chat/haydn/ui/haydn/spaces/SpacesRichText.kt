package chat.haydn.ui.haydn.spaces

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.haydn.ui.haydn.ReplyQuote

@Composable
internal fun SpaceMessageBody(message: SpaceMessage, actions: ChannelActions?) {
    val type = MaterialTheme.typography
    val c = MaterialTheme.colorScheme
    if (message.deleted) {
        Text("Message deleted", style = type.bodyMedium, fontStyle = FontStyle.Italic, color = c.onSurfaceVariant)
        return
    }
    message.replyPreview?.let { ReplyQuote(it, compact = true) }
    Text(message.body, style = type.bodyLarge)
    if (message.pinned || message.edited) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (message.pinned) Icon(Icons.Rounded.PushPin, "Pinned", Modifier.size(16.dp), c.primary)
            if (message.edited) Text("(edited)", style = type.labelSmall, color = c.onSurfaceVariant)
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
