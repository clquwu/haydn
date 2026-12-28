package chat.haydn.app

import androidx.compose.runtime.*
import chat.haydn.shared.*
import chat.haydn.ui.haydn.rememberZone
import chat.haydn.ui.haydn.spaces.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

internal class SpacesFeed(
    val messages: List<SpaceMessage>,
    val query: String,
    val search: (String) -> Unit,
    val everywhere: Boolean?,
    val setEverywhere: (Boolean) -> Unit,
    val status: String?,
    val sending: Boolean,
    val send: (String, () -> Unit) -> Unit,
    val actions: ChannelActions?,
    val reply: (SpaceMessage) -> Unit,
    val react: suspend (SpaceMessage, String) -> Unit,
    val edit: suspend (SpaceMessage, String) -> Unit,
    /** Runs a change to a message and shows the given text in the channel if it fails. */
    val change: (String, suspend () -> Unit) -> Unit,
    /** Searches again after a change. Found messages are only here as long as the search is. */
    val refresh: () -> Unit,
    /** The files of the messages here, by [place]. */
    val attached: Map<String, Attached> = emptyMap(),
)

@Composable
internal fun rememberSpacesFeed(
    space: BetaSpace?, channel: SpaceChannel?, vault: BetaConversation?, controller: HaydnBetaController,
    drafts: Drafts, me: String, myName: String, visible: Boolean, members: List<SpaceMemberInfo>,
    /** A found message to go to, and what to call if it can't be shown. */
    goTo: String?, notShown: () -> Unit, openMessage: (SpaceMessage) -> Unit,
): SpacesFeed = key(space?.id, channel?.id, channel?.kind, vault?.id, channel?.readOnly, channel?.canBrowse) {
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf("") }
    var reply by remember { mutableStateOf<SpaceMessage?>(null) }
    var replyNumber by remember { mutableIntStateOf(0) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    /** On the way to a found message. */
    var seeking by remember { mutableStateOf(false) }
    /** The oldest message when the hub had none before it. Older ones can leave the phone again, and then this isn't true any more. */
    var firstOfAll by remember { mutableStateOf<HubPosition?>(null) }
    var changes by remember { mutableIntStateOf(0) }
    val sid = space?.id.orEmpty()
    val cid = channel?.id.orEmpty()
    val draft = drafts.inSpace(me, sid, cid)
    val sending = drafts.isSending(draft)
    val hosted = channel?.canReadHosted == true && space?.supportsHostedText(cid) == true
    val browsing = visible && channel?.canBrowse == true && (hosted || vault != null)
    val active = browsing && channel?.canChat == true
    val recent = space?.messagesByChannel?.get(cid).orEmpty()
    // Only channels the hub can read: private vaults stay out of its search.
    val searchable = space?.manifest?.channels.orEmpty().count { it.hostedText && space?.supportsHostedText(it.channelId) == true }
    var everywhere by remember { mutableStateOf(false) }
    var page by remember(query, everywhere) { mutableStateOf<SpaceSearchPage?>(null) }
    /** What was here of this channel when the hub was asked. */
    var heldThen by remember(query, everywhere) { mutableStateOf(emptyMap<String, SpaceMessageInfo>()) }
    var searchError by remember(query, everywhere) { mutableStateOf<String?>(null) }
    fun held() = controller.state.value.spaces.firstOrNull { it.id == sid }?.messagesByChannel?.get(cid).orEmpty()

    // New messages don't repeat the search, so a busy channel costs the hub nothing extra.
    LaunchedEffect(controller, browsing, hosted, query, everywhere, changes) {
        if (!browsing || !hosted || query.trim().length < 2) return@LaunchedEffect
        delay(500)
        val before = held().associateBy { it.eventId }
        val result = controller.searchSpace(sid, cid.takeUnless { everywhere }, query.trim())
        ensureActive()
        result.onSuccess { page = it; heldThen = before; searchError = null }
            .onFailure { searchError = (it as? NotDoneException)?.userMessage ?: if (everywhere) "Could not search this Space." else "Could not search this channel." }
    }
    val events = remember(recent, hosted) { space?.hostedEvents(cid, recent).orEmpty() }
    val waiting = space?.waitingPosts.orEmpty()
    val zone = rememberZone()
    val messages = remember(events, waiting, space?.manifest, vault, query, page, heldThen, me, myName, zone) {
        when {
            vault != null -> vault.vaultMessages(query, myName)
            !hosted -> emptyList()
            else -> {
                val here = events.associateBy { it.eventId }
                val rows = if (query.isBlank()) events.map { it to here } else quotable(space.searchHits(page?.events.orEmpty()), cid, here, heldThen)
                rows.map { (row, byId) ->
                    row.toMessage(space.manifest, byId).copy(
                        fromMe = row.authorAccountHex == me,
                        forMe = !row.deleted && row.mentions.any { it.account == me },
                        foundIn = if (row.channelId == cid) null
                            else space.manifest.channels.first { it.channelId == row.channelId }.let { SpaceChannelRef(it.channelId, it.name) },
                    )
                } + if (query.isBlank()) space.waitingMessages(cid, me, myName, here) else emptyList()
            }
        }
    }
    val attached = remember(events, waiting, vault?.messages, page) {
        if (vault != null) vault.messages.filter { !it.hiddenLocally && it.fileName != null }.associate { it.eventIdHex to Attached(vault.coppiceGroupIdHex, it) }
        else buildMap {
            for (hit in page?.events.orEmpty()) hit.attached()?.let { put(if (hit.channelId == cid) hit.eventId else "${hit.channelId}:${hit.eventId}", it) }
            for (post in waiting) if (post.channelId == cid) {
                SpaceMessageInfo(0, sid, cid, post.eventId, me, "", body = "", files = post.files).attached()?.let { put(post.eventId, it) }
            }
            for (event in events) event.attached()?.let { put(event.eventId, it) }
        }
    }
    val searchingVault = vault != null && query.isNotBlank()
    val status = when {
        channel?.canReadHosted == true && space != null && cid in space.vaultConversationIdByChannel ->
            "This channel replaced a private vault, so it stays closed here. An admin can make it again with another name."
        vault?.isLocked == true -> "Unlock this chat to view its messages."
        vault?.isReadOnlyArchive == true -> "This chat is read-only."
        seeking -> "Loading older messages…"
        searchingVault && hasOlder(vault, null, null) -> feedback ?: "Only the messages loaded so far were searched."
        query.isBlank() || !hosted -> feedback
        query.trim().length < 2 -> "Enter at least two characters."
        searchError != null -> searchError
        page == null -> "Searching…"
        page?.complete == false -> "Showing the newest matches. Add a word to narrow them down."
        else -> feedback
    }
    val before = events.minOfOrNull { it.seq }
    val oldest = if (hosted && before != null) HubPosition(space?.activeHubUrl.orEmpty(), before) else null
    val canPage = browsing && (query.isBlank() || searchingVault) && hasOlder(vault, oldest, firstOfAll)
    val loadOlder: suspend () -> Boolean = older@{
        if (loading) {
            snapshotFlow { loading }.first { !it }
            return@older true
        }
        loading = true
        try {
            val asked = query
            fun now() = controller.state.value.conversations.firstOrNull { chat -> chat.id == vault?.id }
            val result = if (vault != null) loadOlderUntilShown(asked, ::now, { query == asked }) { controller.loadOlderMessages(vault.id) }
                else controller.loadOlderSpaceMessages(sid, cid, requireNotNull(before), 50)
            currentCoroutineContext().ensureActive()
            result.onSuccess {
                if (it == 0) firstOfAll = oldest
                feedback = null
            }.onFailure {
                // It wouldn't work the next time either.
                if (it is NotDoneException) {
                    firstOfAll = oldest
                    feedback = it.userMessage
                } else if (query.isNotBlank()) feedback = "Couldn’t search older messages. Try again."
            }.isSuccess
        } finally {
            loading = false
        }
    }
    LaunchedEffect(goTo, browsing, hosted, recent.isEmpty()) {
        if (goTo == null || !browsing || !hosted || recent.isEmpty() || held().any { it.eventId == goTo }) return@LaunchedEffect
        loading = true
        seeking = true
        try {
            if (!loadUntilFound(goTo, ::held) { before -> controller.loadOlderSpaceMessages(sid, cid, before, 200) }) {
                feedback = "Couldn’t go to that message. It may be too far back."
                notShown()
            }
        } finally {
            seeking = false
            loading = false
        }
    }
    fun found(message: SpaceMessage) = page?.events?.firstOrNull { it.eventId == message.id && it.channelId == cid }
        ?.let { found -> newerOf(found, held().firstOrNull { it.eventId == found.eventId }, heldThen[found.eventId]) }
    val react: suspend (SpaceMessage, String) -> Unit = { message, emoji ->
        check(browsing && channel?.canReact == true && !message.deleted)
        if (vault != null) {
            val current = vault.messages.first { it.eventIdHex == message.id }.reactions[me]
            controller.sendReaction(vault.id, message.id, emoji.takeUnless { current == emoji }).getOrThrow()
        } else {
            check(hosted)
            val now = controller.toggleSpaceMessageReaction(sid, cid, message.id, emoji, found(message)).getOrThrow()
            page = page?.run { copy(events = events.map { if (it.eventId == now.eventId && it.channelId == cid) now else it }) }
        }
    }
    val startReply: (SpaceMessage) -> Unit = { message ->
        if (active && !message.deleted) {
            query = ""
            reply = message
            replyNumber++
        }
    }
    val mentioning = rememberMentioning(sid, cid, controller, active, remember(recent, members, vault, me) { mentionable(recent, members, vault, me) }, isVault = vault != null)
    val refresh: () -> Unit = { if (query.isNotBlank()) changes++ }
    val change: (String, suspend () -> Unit) -> Unit = { failure, work ->
        scope.launch {
            feedback = null
            runCatching { work() }.onSuccess { refresh() }.onFailure {
                ensureActive()
                feedback = (it as? NotDoneException)?.userMessage ?: failure
            }
        }
    }
    SpacesFeed(
        messages, query, { query = it; feedback = null },
        everywhere.takeIf { hosted && searchable > 1 }, { everywhere = it }, status, sending,
        send = { body, confirm ->
            if (active && !sending) {
                feedback = null
                val target = reply
                val mentions = if (hosted) mentioning.inPost(body, target?.takeUnless { it.fromMe }?.authorId) else emptyList()
                drafts.send(draft) {
                    controller.sendSpaceMessage(sid, cid, body, target?.id, mentions)
                        .onSuccess {
                            if (reply == target) reply = null
                            mentioning.sent()
                            confirm()
                        }
                        .onFailure { feedback = (it as? NotDoneException)?.userMessage ?: HaydnErrorCopy.send(it, "Couldn’t send your message. Try again.") }
                }
            }
        },
        actions = if (channel?.canBrowse != true) null else ChannelActions(
            openMessage, react = { message, emoji ->
                change("Could not update your reaction.") { react(message, emoji) }
            },
            loadOlder = if (canPage) loadOlder else null,
            replyingTo = reply?.author, cancelReply = { reply = null },
            reply = if (active) startReply else null,
            sendAgain = { change("Couldn’t send your message. Try again.") { controller.retrySpacePost(sid, it.id).getOrThrow() } },
            discard = { change("Could not delete the message.") { controller.discardSpacePost(sid, it.id).getOrThrow() } },
            replyNumber = replyNumber,
            messageAfterGap = messages.firstAfterGap(vault?.olderUpToMs) { it.timestamp }?.id,
            mentioning = mentioning.actions.takeIf { active },
        ),
        reply = startReply, react = react,
        edit = { message, text ->
            controller.editSpaceMessage(sid, cid, message.id, text, found(message)).getOrThrow()
            refresh()
        },
        change = change, refresh = refresh, attached = attached,
    )
}
