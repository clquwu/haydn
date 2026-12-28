@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package chat.haydn.ui.haydn

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.rounded.MarkChatRead
import androidx.compose.material.icons.rounded.MarkChatUnread
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.NotificationsOff
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.People
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Workspaces
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import chat.haydn.ui.model.ConversationItem
import chat.haydn.ui.model.DeliveryState
import chat.haydn.ui.model.FixtureState
import chat.haydn.ui.model.HaydnFixture
import chat.haydn.ui.model.TrustState
import chat.haydn.ui.model.label
import chat.haydn.ui.variants.codex.ChatFilter
import chat.haydn.ui.variants.codex.LocalShowcase
import chat.haydn.ui.variants.codex.Monogram
import chat.haydn.ui.variants.codex.PixelFrame

/**
 * Locked Haydn Inbox:
 * - Lumen's docked search bar, sync status, requests pill, and filter chips
 * - Phone Dynamic Color (Material You) via [HaydnTheme]
 * - Koto-style grouping: dedicated Unread highlight container + Earlier segmented cards
 * - Floating Material 3 Expressive [HorizontalFloatingToolbar] + primary FAB
 */
@Composable
fun HaydnInboxScreen(
    fixture: HaydnFixture = FixtureState.sample(privacyClaims = true),
    modifier: Modifier = Modifier,
    darkTheme: Boolean = isSystemInDarkTheme(),
    colorSchemeOverride: ColorScheme? = null,
    onOpenConversation: ((String) -> Unit)? = null,
    onOpenRequests: (() -> Unit)? = null,
    /** The recovery words still have to be saved, which is done in "You". */
    wordsToSave: Boolean = false,
    onNewChat: (() -> Unit)? = null,
    onSelectContacts: (() -> Unit)? = null,
    onSelectYou: (() -> Unit)? = null,
    onProfileClick: (() -> Unit)? = null,
    // The host supplies the pure shared policy. It returns an @username or the original invite.
    normalizeStartChatInput: (String) -> String? = { null },
    onSearchMessages: (suspend (String, Map<String, Long>) -> MessageSearchPage)? = null,
    onOpenMessageHit: ((conversationId: String, messageId: String) -> Unit)? = null,
    onStartChatWithInput: ((String) -> Unit)? = null,
    onOpenSpaces: (() -> Unit)? = null,
    spacesUnreadCount: Int = 0,
    chatOptions: ChatOptions? = null,
) {
    HaydnTheme(darkTheme = darkTheme, colorSchemeOverride = colorSchemeOverride) {
        PixelFrame(modifier.fillMaxSize(), includeIme = false) {
            val colors = MaterialTheme.colorScheme
            val type = MaterialTheme.typography
            val actions = LocalShowcase.current
            val motion = MaterialTheme.motionScheme
            var filter by remember { mutableStateOf(ChatFilter.All) }
            val unreadTotal = fixture.conversations.count { it.unread }
            val filtered = remember(fixture.conversations, filter) { fixture.conversations.filter(filter::matches) }
            val (pinned, others) = filtered.partition { it.pinned }
            val (unread, earlier) = others.partition { it.unread }

            InboxSearchLayout(
                initials = fixture.meInitials,
                account = fixture.meAccount,
                conversations = fixture.conversations,
                onOpenConversation = onOpenConversation,
                onProfileClick = onProfileClick,
                normalizeStartChatInput = normalizeStartChatInput,
                onStartChatWithInput = onStartChatWithInput,
                onSearchMessages = onSearchMessages,
                onOpenMessageHit = onOpenMessageHit,
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(bottom = 96.dp),
                    verticalArrangement = if (filtered.isEmpty()) EmptyInboxArrangement else Arrangement.Top,
                ) {
                    item(key = "header") {
                        InboxStatus(fixture, onOpenRequests ?: actions?.devices)
                        FlowRow(
                            Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            ChatFilter.entries.forEach { option ->
                                val active = filter == option
                                val fill by animateColorAsState(
                                    if (active) colors.secondaryContainer else colors.surface,
                                    motion.fastEffectsSpec(),
                                )
                                FilterChip(
                                    selected = active,
                                    onClick = { filter = option },
                                    colors = FilterChipDefaults.filterChipColors(containerColor = fill, selectedContainerColor = fill),
                                    label = {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            AnimatedVisibility(
                                                active,
                                                enter = expandHorizontally(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()),
                                                exit = shrinkHorizontally(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
                                            ) {
                                                Icon(Icons.Rounded.Check, null, Modifier.padding(end = 6.dp).size(16.dp))
                                            }
                                            Text(option.label(unreadTotal))
                                        }
                                    },
                                    shape = CircleShape,
                                )
                            }
                        }
                    }

                    chatCards("Pinned", pinned, onOpenConversation, chatOptions)
                    if (unread.isNotEmpty()) {
                        item(key = "unread") {
                            Text(
                                "Unread",
                                Modifier.animateItem()
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, top = 4.dp)
                                    .background(colors.surfaceContainer, RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp))
                                    .padding(start = 16.dp, top = 14.dp, bottom = 2.dp),
                                color = colors.primary,
                                style = type.titleSmall,
                            )
                        }
                        // One card, but only the rows on the screen are made.
                        itemsIndexed(unread, key = { _, chat -> "chat-${chat.id}" }) { index, chat ->
                            val last = index == unread.lastIndex
                            Box(
                                Modifier.animateItem()
                                    .padding(start = 16.dp, end = 16.dp, bottom = if (last) 4.dp else 0.dp)
                                    .background(colors.surfaceContainer, if (last) RoundedCornerShape(bottomStart = 28.dp, bottomEnd = 28.dp) else RectangleShape)
                                    .padding(bottom = if (last) 8.dp else 0.dp),
                            ) {
                                HaydnConversationRow(
                                    chat = chat,
                                    previewLines = 2,
                                    onOpenConversation = onOpenConversation,
                                    options = chatOptions,
                                )
                            }
                        }
                    }

                    chatCards("Earlier", earlier, onOpenConversation, chatOptions)

                    if (filtered.isEmpty()) {
                        item(key = "empty") {
                            InboxEmptyState(
                                modifier = Modifier.animateItem(),
                                firstChat = fixture.conversations.isEmpty() && filter == ChatFilter.All,
                                privacyClaims = fixture.privacyClaims,
                                onNewChat = onNewChat,
                            )
                        }
                    }
                }

                HaydnFloatingToolbar(
                    modifier = Modifier.align(Alignment.BottomCenter),
                    onNewChat = onNewChat,
                    onSelectContacts = onSelectContacts,
                    onOpenSpaces = onOpenSpaces,
                    spacesUnreadCount = spacesUnreadCount,
                    onSelectYou = onSelectYou,
                    dotOnYou = if (wordsToSave) "Save your recovery words" else null,
                )
            }
        }
    }
}

private fun LazyListScope.chatCards(
    title: String, chats: List<ConversationItem>, onOpenConversation: ((String) -> Unit)?, options: ChatOptions?,
) {
    if (chats.isEmpty()) return
    item(key = title) {
        Text(
            title,
            Modifier.animateItem().padding(start = 32.dp, top = 14.dp, bottom = 4.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.titleSmall,
        )
    }
    itemsIndexed(chats, key = { _, chat -> "chat-${chat.id}" }) { index, chat ->
        val top = if (index == 0) 28.dp else 6.dp
        val bottom = if (index == chats.lastIndex) 28.dp else 6.dp
        Surface(
            modifier = Modifier.animateItem().padding(start = 16.dp, end = 16.dp, top = 4.dp),
            shape = RoundedCornerShape(top, top, bottom, bottom),
            color = MaterialTheme.colorScheme.surfaceContainerLow,
        ) {
            HaydnConversationRow(chat = chat, previewLines = 1, onOpenConversation = onOpenConversation, options = options)
        }
    }
}

/** What holding a chat in the list offers. */
class ChatOptions(
    val onPin: (id: String, pinned: Boolean) -> Unit,
    val onMute: (id: String, muted: Boolean) -> Unit,
    val onMarkRead: (id: String) -> Unit,
    val onMarkUnread: (id: String) -> Unit,
)

@Composable
private fun ChatOptionsMenu(chat: ConversationItem, options: ChatOptions, open: Boolean, onDismiss: () -> Unit) {
    DropdownMenu(open, onDismiss) {
        @Composable
        fun choice(text: String, icon: ImageVector, action: () -> Unit) = DropdownMenuItem(
            text = { Text(text) }, onClick = { onDismiss(); action() }, leadingIcon = { Icon(icon, null) },
        )
        choice(if (chat.pinned) "Unpin" else "Pin to the top", if (chat.pinned) Icons.Outlined.PushPin else Icons.Rounded.PushPin) { options.onPin(chat.id, !chat.pinned) }
        if (chat.muted) choice("Unmute", Icons.Rounded.Notifications) { options.onMute(chat.id, false) }
        else choice("Mute", Icons.Rounded.NotificationsOff) { options.onMute(chat.id, true) }
        if (chat.unread) choice("Mark as read", Icons.Rounded.MarkChatRead) { options.onMarkRead(chat.id) }
        else choice("Mark as unread", Icons.Rounded.MarkChatUnread) { options.onMarkUnread(chat.id) }
    }
}

/** Only takes space when there is something to say. */
@Composable
private fun InboxStatus(fixture: HaydnFixture, onOpenRequests: (() -> Unit)?) {
    val count = fixture.contactRequestsCount
    val status = fixture.syncStatus
    if (status == null && count == 0) return
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        if (count > 0) {
            StatusButton(if (count == 1) "1 contact request" else "$count contact requests") { onOpenRequests?.invoke() }
        }
        if (status != null) Row(
            Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.CloudOff, contentDescription = null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(status, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun StatusButton(text: String, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        modifier = Modifier.heightIn(min = 48.dp),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelLarge)
    }
}

// Keep the header scrollable with the empty state when the keyboard or large type limits space.
private object EmptyInboxArrangement : Arrangement.Vertical {
    override fun Density.arrange(totalSize: Int, sizes: IntArray, outPositions: IntArray) {
        Arrangement.Top.run { arrange(totalSize, sizes, outPositions) }
        if (sizes.size == 2) outPositions[1] += (totalSize - sizes.sum()).coerceAtLeast(0) / 2
    }
}

@Composable
internal fun InboxEmptyState(
    modifier: Modifier = Modifier,
    firstChat: Boolean = false,
    privacyClaims: Boolean = false,
    onNewChat: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier.fillMaxWidth().padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            if (firstChat) haydnMark else Icons.Rounded.Search,
            contentDescription = null,
            modifier = Modifier.size(64.dp).background(colors.secondaryContainer, CircleShape).padding(if (firstChat) 12.dp else 16.dp),
            tint = colors.onSecondaryContainer,
        )
        Text(
            if (firstChat) "No chats yet" else "No current chats",
            style = MaterialTheme.typography.titleLarge,
            textAlign = TextAlign.Center,
        )
        if (firstChat) {
            Text(
                if (privacyClaims) "Share a private invite link or paste one from a friend to start chatting."
                else "Share an invite link or paste one from a friend to start chatting.",
                modifier = Modifier.widthIn(max = 300.dp),
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            if (onNewChat != null) {
                FilledTonalButton(onClick = onNewChat, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Start a chat")
                }
            }
        }
    }
}

@Composable
internal fun HaydnVerificationBadge() {
    val semantics = LocalHaydnSemantics.current
    Box(
        Modifier
            .size(18.dp)
            .background(semantics.verifiedBadge, MaterialShapes.Cookie12Sided.toShape()),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            Icons.Rounded.Check,
            contentDescription = "Verified contact",
            modifier = Modifier.size(13.dp),
            tint = semantics.onVerifiedBadge,
        )
    }
}

@Composable
internal fun HaydnConversationRow(
    chat: ConversationItem,
    previewLines: Int,
    onOpenConversation: ((String) -> Unit)? = null,
    options: ChatOptions? = null,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val haptics = LocalHapticFeedback.current
    var menuOpen by remember(chat.id) { mutableStateOf(false) }
    if (options != null) Box { ChatOptionsMenu(chat, options, menuOpen) { menuOpen = false } }
    val semantics = LocalHaydnSemantics.current
    val actions = LocalShowcase.current
    val largeText = LocalDensity.current.fontScale > 1.3f
    val unread = chat.unread
    val warning = chat.trust as? TrustState.KeyChanged
    val delivery = chat.tailState.takeIf { warning == null }
    val check = delivery?.receiptIcon
    val status = warning?.label() ?: delivery?.takeIf { check == null }?.label()
    val statusColor = when {
        warning != null -> semantics.warning
        chat.tailState == DeliveryState.Failed -> colors.error
        else -> colors.onSurfaceVariant
    }
    Row(
        Modifier
            .fillMaxWidth()
            .combinedClickable(
                onLongClickLabel = "Chat options".takeIf { options != null },
                onLongClick = if (options == null) null else ({
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    menuOpen = true
                }),
                hapticFeedbackEnabled = false,
            ) {
                if (onOpenConversation != null) onOpenConversation(chat.id)
                else actions?.thread?.invoke()
            }
            .heightIn(min = 72.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Monogram(
            initials = chat.initials,
            shape = if (chat.isGroup) RoundedCornerShape(16.dp) else CircleShape,
            group = chat.isGroup,
            account = chat.account,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    chat.title,
                    Modifier.weight(1f, fill = false),
                    color = colors.onSurface,
                    style = type.titleMedium,
                    maxLines = if (largeText) 2 else 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!chat.isGroup && chat.trust is TrustState.Verified) {
                    Spacer(Modifier.width(5.dp))
                    HaydnVerificationBadge()
                }
                if (chat.muted) {
                    Spacer(Modifier.width(5.dp))
                    Icon(Icons.Rounded.NotificationsOff, "Muted", Modifier.size(16.dp), tint = colors.onSurfaceVariant)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (check != null) {
                    Icon(
                        check,
                        contentDescription = delivery.label(),
                        modifier = Modifier.size(15.dp),
                        tint = if (delivery is DeliveryState.Read) semantics.readReceipt else colors.onSurfaceVariant,
                    )
                }
                Text(
                    chat.previewLine,
                    style = type.bodyMedium,
                    maxLines = if (largeText) 2 else previewLines,
                    color = if (unread) colors.onSurface else colors.onSurfaceVariant,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (status != null) {
                Text(status, style = type.labelMedium, color = statusColor)
            }
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                chat.timeLabel,
                style = type.labelMedium,
                color = if (unread) colors.primary else colors.onSurfaceVariant,
            )
            val motion = MaterialTheme.motionScheme
            AnimatedContent(
                targetState = chat.unreadCount,
                transitionSpec = { motion.haydnFadeScale() },
                contentAlignment = Alignment.Center,
                label = "Unread count",
            ) { count ->
                if (count == 0 && chat.markedUnread) {
                    Box(
                        Modifier.padding(6.dp).size(12.dp).background(colors.primary, CircleShape)
                            .clearAndSetSemantics { contentDescription = "Marked as unread" },
                    )
                } else if (count > 0) {
                    Box(
                        Modifier.defaultMinSize(24.dp, 24.dp).background(if (chat.muted) colors.outline else colors.primary, CircleShape)
                            .padding(horizontal = 6.dp)
                            .clearAndSetSemantics {
                                contentDescription = if (count == 1) "1 unread message" else "$count unread messages"
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("$count", color = if (chat.muted) colors.surface else colors.onPrimary, style = type.labelMedium)
                    }
                } else Spacer(Modifier.height(20.dp))
            }
        }
    }
}

@Composable
internal fun HaydnFloatingToolbar(
    onOpenSpaces: (() -> Unit)? = null,
    spacesUnreadCount: Int = 0,
    onChats: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    onNewChat: (() -> Unit)? = null,
    onSelectContacts: (() -> Unit)? = null,
    onSelectYou: (() -> Unit)? = null,
    /** What a dot on "You" is about, for a screen reader. */
    dotOnYou: String? = null,
) {
    val actions = LocalShowcase.current
    val colors = MaterialTheme.colorScheme
    val compact = LocalDensity.current.fontScale > 1.3f ||
        (onOpenSpaces != null && androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 360)
    val items = listOf(
        "Chats" to Icons.Rounded.ChatBubble,
        if (onOpenSpaces == null) "Contacts" to Icons.Rounded.People else "Spaces" to Icons.Rounded.Workspaces,
        "You" to Icons.Rounded.Person,
    )
    Row(
        modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        HorizontalFloatingToolbar(
            expanded = true,
            modifier = Modifier.weight(1f, fill = false),
            colors = FloatingToolbarDefaults.standardFloatingToolbarColors(),
            contentPadding = PaddingValues(6.dp),
        ) {
            items.forEachIndexed { index, (label, icon) ->
                val active = index == (if (onChats == null) 0 else 1)
                val fill = if (active) colors.primaryContainer else Color.Transparent
                val ink = if (active) colors.onPrimaryContainer else LocalContentColor.current
                Column(
                    Modifier
                        .width(if (compact) 60.dp else 80.dp)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(fill)
                        .semantics { selected = active }
                        .clickable {
                            when (index) {
                                0 -> (onChats ?: actions?.inbox)?.invoke()
                                1 -> (onOpenSpaces ?: onSelectContacts ?: actions?.devices)?.invoke()
                                else -> (onSelectYou ?: actions?.devices)?.invoke()
                            }
                        },
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    if (index == 1 && onOpenSpaces != null && spacesUnreadCount > 0) {
                        BadgedBox(badge = {
                            Badge(Modifier.clearAndSetSemantics { contentDescription = "$spacesUnreadCount unread" }) {
                                Text(if (spacesUnreadCount > 99) "99+" else spacesUnreadCount.toString())
                            }
                        }) { Icon(icon, if (compact) label else null, Modifier.size(20.dp), tint = ink) }
                    } else if (index == 2 && dotOnYou != null) {
                        BadgedBox(badge = { Badge(Modifier.clearAndSetSemantics { contentDescription = dotOnYou }) }) {
                            Icon(icon, if (compact) label else null, Modifier.size(20.dp), tint = ink)
                        }
                    } else Icon(icon, if (compact) label else null, Modifier.size(20.dp), tint = ink)
                    if (!compact) Text(label, color = ink, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        if (onChats == null) FloatingActionButton(
            onClick = { (onNewChat ?: actions?.thread)?.invoke() },
            containerColor = colors.primary,
            contentColor = colors.onPrimary,
        ) {
            Icon(Icons.Rounded.Edit, "New chat")
        }
    }
}
