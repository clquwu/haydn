@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.ui.variants.codex

import chat.haydn.ui.haydn.LocalPictures
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.haydn.ui.model.ConversationItem
import chat.haydn.ui.model.DeliveryState
import chat.haydn.ui.model.TrustState
import chat.haydn.ui.model.label

internal enum class ChatFilter {
    All, Unread, Groups;

    fun label(unread: Int) = if (this == Unread) "Unread $unread" else name

    fun matches(chat: ConversationItem) = when (this) {
        All -> true
        Unread -> chat.unread
        Groups -> chat.isGroup
    }
}

@Composable
internal fun VerificationMark(shape: Shape, color: Color) {
    Box(Modifier.size(20.dp).background(color, shape), contentAlignment = Alignment.Center) {
        Icon(Icons.Rounded.Check, "Verified contact", Modifier.size(16.dp), tint = Color.Black)
    }
}

@Composable
fun Monogram(
    initials: String,
    shape: Shape = CircleShape,
    group: Boolean = false,
    modifier: Modifier = Modifier,
    account: String? = null,
) {
    val picture = account?.let { LocalPictures.current(it) }
    if (picture != null) {
        Image(picture, null, modifier.size(48.dp).clip(shape), contentScale = ContentScale.Crop)
        return
    }
    val colors = MaterialTheme.colorScheme
    val (fill, ink) = when {
        group -> colors.tertiaryContainer to colors.onTertiaryContainer
        initials.firstOrNull()?.code?.rem(2) == 1 -> colors.secondaryContainer to colors.onSecondaryContainer
        else -> colors.primaryContainer to colors.onPrimaryContainer
    }
    // The name is always next to it, so a screen reader would only add a letter.
    Box(modifier.size(48.dp).background(fill, shape).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        BadgeText(initials, color = ink, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
internal fun ConversationLine(
    chat: ConversationItem,
    avatarShape: Shape,
    modifier: Modifier = Modifier,
    badge: Shape = MaterialShapes.Cookie9Sided.toShape(),
    accent: Color = Emerald,
    previewLines: Int = 1,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val actions = LocalShowcase.current
    val unread = chat.unreadCount > 0
    val warning = chat.trust as? TrustState.KeyChanged
    val status = when {
        warning != null -> warning.label()
        chat.tailState != null -> chat.tailState.label()
        else -> null
    }
    val statusColor = when {
        warning != null -> Warning
        chat.tailState == DeliveryState.Failed -> colors.error
        else -> colors.onSurfaceVariant
    }
    Row(
        modifier.fillMaxWidth().clickable { actions?.thread?.invoke() }
            .heightIn(min = 76.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Monogram(chat.initials, avatarShape, chat.isGroup)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    chat.title, Modifier.weight(1f, fill = false), color = colors.onSurface,
                    style = type.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (!chat.isGroup && chat.trust is TrustState.Verified) {
                    Spacer(Modifier.width(4.dp))
                    VerificationMark(badge, accent)
                }
            }
            Text(
                chat.previewLine, style = type.bodyMedium, maxLines = previewLines,
                color = if (unread) colors.onSurface else colors.onSurfaceVariant,
                overflow = TextOverflow.Ellipsis,
            )
            if (status != null) Text(status, style = type.labelMedium, color = statusColor)
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                chat.timeLabel, style = type.labelMedium,
                color = if (unread) colors.primary else colors.onSurfaceVariant,
            )
            if (unread) {
                Box(
                    Modifier.defaultMinSize(24.dp, 24.dp).background(colors.primary, CircleShape)
                        .padding(horizontal = 4.dp)
                        .semantics { contentDescription = if (chat.unreadCount == 1) "1 unread message" else "${chat.unreadCount} unread messages" },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("${chat.unreadCount}", color = colors.onPrimary, style = type.labelMedium)
                }
            } else {
                Spacer(Modifier.height(20.dp))
            }
        }
    }
}

@Composable
internal fun ChatToolbar(vibrant: Boolean, onSearch: () -> Unit = {}) {
    val actions = LocalShowcase.current
    val colors = MaterialTheme.colorScheme
    val items = listOf(
        "Chats" to Icons.Rounded.ChatBubble,
        if (vibrant) "Contacts" to Icons.Rounded.People else "Search" to Icons.Rounded.Search,
        "You" to Icons.Rounded.Person,
    )
    Row(
        Modifier.fillMaxWidth().padding(12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HorizontalFloatingToolbar(
            expanded = true,
            modifier = Modifier.weight(1f, fill = false),
            colors = if (vibrant) FloatingToolbarDefaults.vibrantFloatingToolbarColors()
            else FloatingToolbarDefaults.standardFloatingToolbarColors(),
            contentPadding = PaddingValues(8.dp),
        ) {
            items.forEachIndexed { index, (label, icon) ->
                val active = index == 0
                val fill = when {
                    !active -> Color.Transparent
                    vibrant -> colors.surface
                    else -> colors.primaryContainer
                }
                val ink = when {
                    !active -> LocalContentColor.current
                    vibrant -> colors.primary
                    else -> colors.onPrimaryContainer
                }
                Column(
                    Modifier.width(80.dp).heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(24.dp)).background(fill)
                        .semantics { selected = active }
                        .clickable {
                            when {
                                active -> actions?.inbox?.invoke()
                                !vibrant && index == 1 -> onSearch()
                                else -> actions?.devices?.invoke()
                            }
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(icon, null, Modifier.size(20.dp), tint = ink)
                    Text(label, color = ink, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        FloatingActionButton(
            onClick = { actions?.thread?.invoke() },
            containerColor = if (vibrant) colors.primaryContainer else colors.primary,
        ) {
            Icon(Icons.Rounded.Edit, "New chat")
        }
    }
}
