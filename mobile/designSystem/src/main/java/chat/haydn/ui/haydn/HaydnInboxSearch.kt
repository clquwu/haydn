@file:OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalMaterial3Api::class)

package chat.haydn.ui.haydn

import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.Image
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import chat.haydn.ui.model.ConversationItem
import chat.haydn.ui.variants.codex.BadgeText
import chat.haydn.ui.variants.codex.LocalShowcase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

data class MessageSearchHit(
    val conversationId: String,
    val conversationTitle: String,
    val messageId: String,
    val snippet: String,
    val timeLabel: String,
    /** When the message disappears. */
    val expiresAtMs: Long? = null,
)

data class MessageSearchPage(
    val hits: List<MessageSearchHit> = emptyList(),
    val nextResumeCursors: Map<String, Long> = emptyMap(),
    /** Some older messages couldn't be read. */
    val incomplete: Boolean = false,
) {
    internal fun withoutExpired(nowMs: Long) = copy(hits = hits.filter { it.expiresAtMs == null || it.expiresAtMs > nowMs })

    internal fun append(page: MessageSearchPage) = page.copy(
        hits = (hits + page.hits).distinctBy { it.conversationId to it.messageId },
        incomplete = incomplete || page.incomplete,
    )
}

internal class MessageSearchState {
    var result by mutableStateOf(MessageSearchPage())
    var loading by mutableStateOf(true)
    var failed by mutableStateOf(false)

    suspend fun load(query: String, search: suspend (String, Map<String, Long>) -> MessageSearchPage) {
        try {
            val page = search(query, result.nextResumeCursors)
            currentCoroutineContext().ensureActive()
            result = result.append(page)
            failed = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
        loading = false
    }

    /** The line below the results. [nothingElse] if the screen shows no other match either. */
    fun status(nothingElse: Boolean): String? {
        val more = result.nextResumeCursors.isNotEmpty()
        return when {
            loading -> "Searching messages…"
            failed -> "Couldn’t search messages on this phone."
            result.incomplete && !more ->
                if (result.hits.isEmpty()) "Nothing found, but some older messages couldn’t be read." else "Some older messages couldn’t be read."
            result.hits.isNotEmpty() -> null
            more -> "No matching messages yet."
            nothingElse -> "No matching chats or messages on this phone."
            else -> "No matching messages on this phone."
        }
    }
}

/**
 * The pill owns a permanent slot. Only results respond to the IME, so neither typing nor
 * the keyboard animation changes the scroll position or viewport of the underlying inbox.
 */
@Composable
internal fun InboxSearchLayout(
    initials: String,
    account: String? = null,
    conversations: List<ConversationItem>,
    onOpenConversation: ((String) -> Unit)?,
    onProfileClick: (() -> Unit)?,
    normalizeStartChatInput: (String) -> String?,
    onStartChatWithInput: ((String) -> Unit)?,
    onSearchMessages: (suspend (String, Map<String, Long>) -> MessageSearchPage)?,
    onOpenMessageHit: ((String, String) -> Unit)?,
    inbox: @Composable BoxScope.() -> Unit,
) {
    val motion = MaterialTheme.motionScheme
    val actions = LocalShowcase.current
    val focus = LocalFocusManager.current
    var active by remember { mutableStateOf(false) }
    // Invite tokens must never enter SavedInstanceState. Reopening starts a fresh session
    // even if the previous results have not finished fading out.
    var field by remember { mutableStateOf(TextFieldState()) }
    fun dismiss() {
        focus.clearFocus()
        active = false
    }
    if (active) BackHandler(onBack = ::dismiss)

    Column(Modifier.fillMaxSize()) {
        SearchPill(
            field, active, initials,
            onOpen = {
                field = TextFieldState()
                active = true
            },
            searchMessages = onSearchMessages != null && onOpenMessageHit != null,
            onDismiss = ::dismiss,
            onProfile = { (onProfileClick ?: actions?.devices)?.invoke() },
            account = account,
        )
        Box(Modifier.fillMaxWidth().weight(1f)) {
            Box(
                Modifier.fillMaxSize().then(if (active) Modifier.clearAndSetSemantics {} else Modifier),
                content = inbox,
            )
            androidx.compose.animation.AnimatedVisibility(
                visible = active,
                enter = fadeIn(motion.defaultEffectsSpec()),
                exit = fadeOut(motion.fastEffectsSpec()),
            ) {
                Box(
                    Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)
                        .clickable(interactionSource = null, indication = null, onClick = ::dismiss)
                        .clearAndSetSemantics {},
                )
            }
            val pivot = TransformOrigin(0.5f, 0f)
            androidx.compose.animation.AnimatedVisibility(
                visible = active,
                enter = fadeIn(motion.defaultEffectsSpec()) +
                    scaleIn(motion.defaultSpatialSpec(), initialScale = 0.97f, transformOrigin = pivot),
                exit = fadeOut(motion.fastEffectsSpec()) +
                    scaleOut(motion.fastSpatialSpec(), targetScale = 0.97f, transformOrigin = pivot),
            ) {
                val query = field.text.toString().trim()
                val history = if (query.isNotEmpty() && onSearchMessages != null && onOpenMessageHit != null) {
                    // A new query/session replaces the entire page chain, including any pending older page. So does a deleted chat,
                    // but not a new message.
                    val chats = conversations.map { it.id }.toSet()
                    val search = remember(field, query, chats) { MessageSearchState() }
                    if (active && search.loading) {
                        LaunchedEffect(search) { search.load(query, onSearchMessages) }
                    }
                    val nextExpiry = search.result.hits.mapNotNull { it.expiresAtMs }.minOrNull()
                    if (nextExpiry != null) LaunchedEffect(search, nextExpiry) {
                        delay((nextExpiry - System.currentTimeMillis()).coerceAtLeast(0L) + 1)
                        search.result = search.result.withoutExpired(System.currentTimeMillis())
                    }
                    search
                } else null
                SearchResults(
                    field, conversations, normalizeStartChatInput,
                    history = history,
                    onOpenMessageHit = { chatId, messageId ->
                        if (active) {
                            dismiss()
                            onOpenMessageHit?.invoke(chatId, messageId)
                        }
                    },
                    onStartChat = onStartChatWithInput?.let { start ->
                        { input -> if (active) { dismiss(); start(input) } }
                    },
                    onOpenConversation = { id ->
                        if (active) {
                            dismiss()
                            if (onOpenConversation != null) onOpenConversation(id) else actions?.thread?.invoke()
                        }
                    },
                )
            }
        }
    }
}

@Composable
internal fun SearchPill(
    field: TextFieldState,
    active: Boolean,
    initials: String,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
    onProfile: () -> Unit,
    searchMessages: Boolean = false,
    account: String? = null,
) {
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    val progress by animateFloatAsState(
        if (active) 1f else 0f, motion.fastSpatialSpec(), label = "Search elevation",
    )
    val requester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    val label = if (searchMessages) "Search chats & messages" else "Search your chats"
    val hint = if (LocalDensity.current.fontScale > 1.3f) "Search" else label
    val shape = RoundedCornerShape(28.dp)
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
            .graphicsLayer {
                scaleX = 1f + 0.015f * progress
                scaleY = 1f + 0.015f * progress
                shadowElevation = 4.dp.toPx() * progress.coerceAtLeast(0f)
                this.shape = shape
            }
            .clip(shape).background(colors.surfaceContainerHigh)
            .then(if (active) Modifier else Modifier.clickable(role = Role.Button, onClick = onOpen))
            .heightIn(min = 56.dp).padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Crossfade(active, animationSpec = motion.fastEffectsSpec(), label = "Search navigation") { editing ->
            if (editing) {
                IconButton(onClick = onDismiss) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back to chats") }
            } else {
                Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Search, null, tint = colors.onSurfaceVariant)
                }
            }
        }
        Box(Modifier.weight(1f).heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
            if (!active || field.text.isEmpty()) {
                Text(
                    hint, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge,
                    modifier = if (active) Modifier.clearAndSetSemantics {} else Modifier,
                )
            }
            if (active) {
                BasicTextField(
                    state = field,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).focusRequester(requester)
                        .semantics { contentDescription = label },
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    lineLimits = TextFieldLineLimits.SingleLine,
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Search),
                    onKeyboardAction = { keyboard?.hide() },
                    decorator = { inner -> Box(contentAlignment = Alignment.CenterStart) { inner() } },
                )
                LaunchedEffect(field) { requester.requestFocus() }
            }
        }
        Crossfade(active, animationSpec = motion.fastEffectsSpec(), label = "Search actions") { editing ->
            if (editing) {
                val empty = field.text.isEmpty()
                IconButton(onClick = { if (empty) onDismiss() else field.clearText() }) {
                    Icon(Icons.Rounded.Close, if (empty) "Close search" else "Clear search")
                }
            } else {
                FilledTonalIconButton(
                    onClick = onProfile,
                    modifier = Modifier.semantics { contentDescription = "My card and devices" },
                ) {
                    val picture = account?.let { LocalPictures.current(it) }
                    if (picture != null) Image(picture, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    else BadgeText(initials, style = MaterialTheme.typography.titleSmall)
                }
            }
        }
    }
}

@Composable
internal fun SearchResults(
    field: TextFieldState,
    conversations: List<ConversationItem>,
    normalizeStartChatInput: (String) -> String?,
    onStartChat: ((String) -> Unit)?,
    onOpenConversation: (String) -> Unit,
    history: MessageSearchState? = null,
    onOpenMessageHit: ((String, String) -> Unit)? = null,
) {
    // Clear after the exit frame so dismissal never flashes a full list of unfiltered chats.
    DisposableEffect(field) { onDispose { field.clearText() } }
    val query = field.text.toString().trim()
    val shortcut = if (query.isNotBlank() && onStartChat != null) normalizeStartChatInput(query) else null
    val matches = remember(conversations, query) {
        conversations.filter { it.title.contains(query, true) || it.previewLine.contains(query, true) }
    }
    val scroll = rememberLazyListState()
    LaunchedEffect(query) { scroll.scrollToItem(0) }
    Surface(
        modifier = Modifier.fillMaxWidth().imePadding().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
            .semantics { paneTitle = "Search results" },
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainer,
        shadowElevation = 4.dp,
    ) {
        LazyColumn(state = scroll, contentPadding = PaddingValues(vertical = 8.dp)) {
            if (shortcut != null && onStartChat != null) item(key = "shortcut") {
                StartChatShortcut(shortcut, onStartChat, Modifier.padding(horizontal = 8.dp))
            }
            if (history != null && matches.isNotEmpty()) item(key = "chats") { SearchHeading("Chats") }
            itemsIndexed(matches, key = { _, chat -> "chat-${chat.id}" }) { _, chat ->
                HaydnConversationRow(chat, previewLines = 1, onOpenConversation = onOpenConversation)
            }
            if (history != null && onOpenMessageHit != null) {
                item(key = "messages") { SearchHeading("Messages") }
                itemsIndexed(history.result.hits, key = { _, hit -> "hit-${hit.conversationId}-${hit.messageId}" }) { _, hit ->
                    Column(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) {
                            onOpenMessageHit(hit.conversationId, hit.messageId)
                        }.heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            listOf(hit.conversationTitle, hit.timeLabel).filter { it.isNotBlank() }.joinToString(" · "),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Text(
                            hit.snippet, style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                item(key = "paging") {
                    val more = history.result.nextResumeCursors.isNotEmpty()
                    val status = history.status(nothingElse = matches.isEmpty() && shortcut == null)
                    if (status != null) {
                        Text(
                            status, Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                                .semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!history.loading && (more || history.failed)) {
                        TextButton(
                            onClick = { history.loading = true },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) { Text(if (history.failed) "Try again" else "Search older messages") }
                    }
                }
            } else if (matches.isEmpty() && shortcut == null) {
                item(key = "empty") { InboxEmptyState() }
            }
        }
    }
}

@Composable
private fun SearchHeading(label: String) {
    Text(
        label, Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
    )
}

@Composable
internal fun StartChatShortcut(input: String, onStartChat: (String) -> Unit, modifier: Modifier) {
    val username = input.startsWith('@')
    Surface(
        onClick = { onStartChat(input) },
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = RoundedCornerShape(24.dp),
    ) {
        Row(
            Modifier.heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(if (username) Icons.Rounded.Person else Icons.Rounded.Link, null)
            Column(Modifier.weight(1f)) {
                Text(
                    if (username) "Start a chat with $input" else "Join with this invite link",
                    style = MaterialTheme.typography.titleSmall,
                )
                if (username) Text("Send a request by exact username", style = MaterialTheme.typography.bodySmall)
            }
            Icon(Icons.AutoMirrored.Rounded.ArrowForward, null)
        }
    }
}
