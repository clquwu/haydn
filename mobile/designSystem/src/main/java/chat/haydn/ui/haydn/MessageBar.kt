package chat.haydn.ui.haydn

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties

/** What the bar on a held message can do. A null action is left out. */
class MessageBarActions(
    val messageId: String,
    val onDismiss: () -> Unit,
    val onReact: ((String) -> Unit)?,
    val onReply: (() -> Unit)?,
    val onSaveFile: (() -> Unit)? = null,
    val onHide: (() -> Unit)? = null,
    val onEdit: (() -> Unit)? = null,
    val pinned: Boolean = false,
    val onPin: (() -> Unit)? = null,
    val onDelete: (() -> Unit)? = null,
)

val quickReactions = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

/** Sits just above the bubble, or just below it when there is no room, and lines up with its outer edge. */
internal fun messageBarPosition(anchor: IntRect, window: IntSize, bar: IntSize, atRight: Boolean, top: Int, gap: Int): IntOffset {
    val x = if (atRight) anchor.right - bar.width else anchor.left
    val above = anchor.top - bar.height - gap
    val y = if (above >= top) above else anchor.bottom + gap
    return IntOffset(
        x.coerceIn(gap, (window.width - bar.width - gap).coerceAtLeast(gap)),
        y.coerceIn(top, (window.height - bar.height - gap).coerceAtLeast(top)),
    )
}

@Composable
internal fun MessageBar(actions: MessageBarActions, fromMe: Boolean) {
    val density = LocalDensity.current
    val position = remember(density, fromMe) {
        object : PopupPositionProvider {
            override fun calculatePosition(
                anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize,
            ) = with(density) {
                messageBarPosition(
                    anchorBounds, windowSize, popupContentSize,
                    atRight = fromMe == (layoutDirection == LayoutDirection.Ltr),
                    top = 88.dp.roundToPx(), // Clear of the chat's title.
                    gap = 6.dp.roundToPx(),
                )
            }
        }
    }
    fun run(action: () -> Unit): () -> Unit = { action(); actions.onDismiss() }
    Popup(position, onDismissRequest = actions.onDismiss, properties = PopupProperties(focusable = true)) {
        val colors = MaterialTheme.colorScheme
        val widest = with(density) { LocalWindowInfo.current.containerSize.width.toDp() } - 16.dp
        Surface(Modifier.widthIn(max = widest), CircleShape, color = colors.surfaceContainerHighest, contentColor = colors.onSurface, shadowElevation = 3.dp) {
            Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                actions.onReact?.let { react ->
                    // On a narrow phone the emoji scroll, so the buttons after them always stay in view.
                    Row(Modifier.weight(1f, fill = false).horizontalScroll(rememberScrollState())) {
                        quickReactions.forEach { emoji ->
                            Box(
                                Modifier.size(48.dp).clip(CircleShape)
                                    .clickable(role = Role.Button, onClickLabel = "React", onClick = run { react(emoji) }),
                                contentAlignment = Alignment.Center,
                            ) { Text(emoji, style = MaterialTheme.typography.titleLarge) }
                        }
                    }
                }
                actions.onReply?.let { BarButton(Icons.AutoMirrored.Rounded.Reply, "Reply to message", run(it)) }
                actions.onSaveFile?.let { BarButton(Icons.Rounded.Download, "Save file", run(it)) }
                actions.onHide?.let { BarButton(Icons.Rounded.VisibilityOff, "Hide on this phone", run(it)) }
                actions.onEdit?.let { BarButton(Icons.Rounded.Edit, "Edit message", run(it)) }
                actions.onPin?.let {
                    BarButton(if (actions.pinned) Icons.Outlined.PushPin else Icons.Rounded.PushPin,
                        if (actions.pinned) "Unpin message" else "Pin message", run(it))
                }
                actions.onDelete?.let { BarButton(Icons.Rounded.Delete, "Delete message", run(it)) }
            }
        }
    }
}

@Composable
private fun BarButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    IconButton(onClick, Modifier.size(48.dp)) { Icon(icon, label) }
}
