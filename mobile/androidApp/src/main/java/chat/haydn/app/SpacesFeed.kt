package chat.haydn.app

import androidx.compose.runtime.*
import chat.haydn.shared.*
import chat.haydn.ui.haydn.spaces.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal class SpacesFeed(
    val messages: List<SpaceMessage>,
    val query: String,
    val search: (String) -> Unit,
    val status: String?,
    val sending: Boolean,
    val send: (String, () -> Unit) -> Unit,
    val actions: ChannelActions?,
    val reply: (SpaceMessage) -> Unit,
    val react: suspend (SpaceMessage, String) -> Unit,
)

@Composable
internal fun rememberSpacesFeed(
    space: BetaSpace?, channel: SpaceChannel?, vault: BetaConversation?, controller: HaydnBetaController,
    me: String, visible: Boolean, openMessage: (SpaceMessage) -> Unit,
): SpacesFeed = key(space?.id, channel?.id, channel?.kind, vault?.id, channel?.readOnly, channel?.canBrowse) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var reply by remember { mutableStateOf<SpaceMessage?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var exhausted by remember { mutableStateOf(false) }
    val sid = space?.id.orEmpty()
    val cid = channel?.id.orEmpty()
    val hosted = channel?.canReadHosted == true && space?.supportsHostedText(cid) == true
    val browsing = visible && channel?.canBrowse == true && (hosted || vault != null)
    val active = browsing && channel?.canChat == true
    val recent = space?.messagesByChannel?.get(cid).orEmpty()
    var hits by remember(query) { mutableStateOf<List<SpaceMessageInfo>?>(null) }
    var searchError by remember(query) { mutableStateOf<String?>(null) }

    LaunchedEffect(controller, browsing, hosted, query, recent) {
        if (!browsing || !hosted || query.trim().length < 2) return@LaunchedEffect
        delay(300)
        val result = controller.searchSpaceChannel(sid, cid, query.trim())
        ensureActive()
        result.onSuccess { hits = it.sortedBy { msg -> msg.seq }; searchError = null }
            .onFailure { searchError = "Could not search this channel." }
    }
    val events = remember(recent, hosted) { space?.hostedEvents(cid, recent).orEmpty() }
    val messages = remember(events, space?.manifest, vault, query, hits) {
        when {
            vault != null -> vault.vaultMessages(query)
            !hosted -> emptyList()
            else -> {
                val rows = if (query.isBlank()) events else space.hostedEvents(cid, hits.orEmpty())
                val byId = if (query.isBlank()) events.associateBy { it.eventId }
                    else (rows + events).associateBy { it.eventId }
                rows.map { (byId[it.eventId] ?: it).toMessage(space.manifest, byId) }
            }
        }
    }
    val status = when {
        vault?.isLocked == true -> "Unlock this chat to view its messages."
        vault?.isReadOnlyArchive == true -> "This chat is read-only."
        loading -> "Loading older messages…"
        query.isBlank() || !hosted -> feedback
        query.trim().length < 2 -> "Enter at least two characters."
        searchError != null -> searchError
        hits == null -> "Searching…"
        else -> feedback
    }
    val before = events.minOfOrNull { it.seq }
    val canPage = !loading && !exhausted && query.isBlank() &&
        (vault?.hasOlderMessages == true || (hosted && before != null && events.size < 400))
    val loadOlder: () -> Unit = {
        if (browsing && !loading) {
            loading = true
            scope.launch {
                val result = if (vault != null) controller.loadOlderMessages(vault.id)
                    else controller.loadOlderSpaceMessages(sid, cid, requireNotNull(before), 50)
                result.onSuccess {
                    exhausted = it == 0
                    feedback = if (exhausted) "No older messages." else null
                }.onFailure { feedback = "Could not load older messages." }
                loading = false
            }
        }
    }
    val react: suspend (SpaceMessage, String) -> Unit = { message, emoji ->
        check(active && !message.deleted)
        if (vault != null) {
            val current = vault.messages.first { it.eventIdHex == message.id }.reactions[me]
            controller.sendReaction(vault.id, message.id, emoji.takeUnless { current == emoji }).getOrThrow()
        } else {
            check(hosted)
            controller.toggleSpaceMessageReaction(sid, cid, message.id, emoji).getOrThrow()
        }
    }
    val startReply: (SpaceMessage) -> Unit = { message ->
        if (active && !message.deleted) {
            query = ""
            reply = message
        }
    }
    SpacesFeed(
        messages, query, { query = it; feedback = null }, status, sending,
        send = { body, confirm ->
            if (active && !sending) {
                sending = true
                feedback = null
                val target = reply
                scope.launch {
                    controller.sendSpaceMessage(sid, cid, body, target?.id)
                        .onSuccess {
                            if (reply == target) reply = null
                            confirm()
                        }
                        .onFailure { feedback = "Send failed. Check your connection and posting permissions." }
                    sending = false
                }
            }
        },
        actions = if (channel?.canBrowse != true) null else ChannelActions(
            openMessage, react = { message, emoji ->
                scope.launch {
                    feedback = null
                    runCatching { react(message, emoji) }.onFailure {
                        ensureActive()
                        feedback = "Could not update your reaction."
                    }
                }
            },
            loadOlder = if (canPage) loadOlder else null,
            replyingTo = reply?.author, cancelReply = { reply = null },
            reply = if (active) startReply else null,
        ),
        reply = startReply, react = react,
    )
}
