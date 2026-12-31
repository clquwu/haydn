@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.ui.variants.codex

import chat.haydn.ui.haydn.LocalPictures
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp
import chat.haydn.ui.model.ConversationItem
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

