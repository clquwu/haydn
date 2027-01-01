package chat.haydn.app

import androidx.compose.ui.platform.LocalContext
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import chat.haydn.shared.*
import chat.haydn.ui.haydn.spaces.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// Each opening owns fresh editor state, even when the same link is opened twice.
internal class SpaceSheetRequest(
    val page: SpaceSheet,
    val invite: ParsedSpaceInvite? = null,
    val channelId: String? = null,
    val messageId: String? = null,
    /** Of the link that opened this. It waits until this is closed, because turning the phone closes it too. */
    val linkId: Long? = null,
)

private val addsSpace = listOf(SpaceSheet.Add, SpaceSheet.Create, SpaceSheet.Join)

/** The connection of an open channel brings the list when it starts and with every change. */
internal fun asksForVoice(channels: List<SpaceChannelInfo>, live: Boolean) =
    !live && channels.any { it.kind == SpaceChannelKind.AUDIO_STAGE }

@Composable
internal fun SpacesScreenHost(
    appState: HaydnAppState,
    controller: HaydnBetaController,
    drafts: Drafts,
    onChats: () -> Unit,
    onYou: () -> Unit,
    onShare: (String) -> Unit,
    freeMicrophone: suspend () -> Unit,
    spaceInvite: Pair<Long, ParsedSpaceInvite>?,
    onConsumeSpaceInvite: (Long) -> Unit,
    onForward: (BetaConversation?, BetaMessage) -> Unit,
    /** Gets the ID of a vault's group. */
    onShowMembers: (String) -> Unit,
    files: ChatFiles,
) {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val liveVoice by controller.activeSpaceVoice.collectAsState()
    val voice = liveVoice?.toVoiceSession()
    var selected by rememberSaveable { mutableStateOf(appState.activeSpaceId) }
    var sheet by remember { mutableStateOf<SpaceSheetRequest?>(null) }
    var hub by remember(appState.spaceHubUrls) {
        mutableStateOf(appState.spaceHubUrls.firstOrNull() ?: "http://127.0.0.1:8788")
    }
    val context = LocalContext.current
    val shown = remember { mutableMapOf<String, String>() }
    LaunchedEffect(appState.spaces) {
        val now = appState.spaces.associate { it.id to it.name }
        val gone = shown - now.keys
        shown.clear()
        shown += now
        // Adding or joining another Space can go on.
        if (gone.isNotEmpty() && sheet?.page !in addsSpace) sheet = null
        val left = gone - appState.deletedSpaces.map { it.id }.toSet()
        if (left.isNotEmpty()) Toast.makeText(context, "You’re no longer in ${left.values.joinToString()}.", Toast.LENGTH_LONG).show()
    }
    val space = appState.spaces.find { it.id == selected } ?: appState.spaces.firstOrNull()
    val sid = space?.id
    val request = sheet
    val roster = rememberSpaceRoster(space, space?.me.orEmpty(), controller, request)
    val access = roster.access
    val icons = rememberSpaceIcons(appState.spaces, controller)
    val spaces = remember(appState.spaces, appState.conversations, voice, sid, access, icons) {
        appState.spaces.map { item ->
            item.toSpace(voice, appState.conversations, if (item.id == sid) access else SpaceAccess(), icons[item.manifest.icon])
        }
    }
    var channelId by rememberSaveable(sid) {
        mutableStateOf(if (sid == appState.activeSpaceId) appState.activeSpaceChannelId else space?.activeChannelId)
    }
    val channel = spaces.find { it.id == sid }?.channel(channelId)
    val cid = channel?.id
    var visible by remember { mutableStateOf(false) }
    /** A message that a search found. */
    var goTo by remember(sid) { mutableStateOf<String?>(null) }
    var barMessageId by remember(sid, cid) { mutableStateOf<String?>(null) }
    val hosted = channel?.canReadHosted == true && space?.supportsHostedText(channel.id) == true
    val vault = if (channel?.kind == ChannelKind.Vault) {
        space?.vaultConversation(channel.id, appState.conversations)
    } else null
    val feed = rememberSpacesFeed(space, channel, vault, controller, drafts, space?.me.orEmpty(), appState.nameIn(space), visible,
        members = roster.firstPage?.getOrNull()?.members.orEmpty(),
        goTo = goTo, notShown = { goTo = null }) { barMessageId = it.id }
    // Files go to a vault's group like in Chats, and to other channels through their hub.
    val fileChat = when {
        channel?.canChat != true -> null
        vault != null -> vault.id
        hosted && sid != null -> SpaceChat(sid, channel.id).id
        else -> null
    }
    val channelFiles = rememberChannelFiles(files, fileChat, "#${channel?.name}", feed, controller) { goTo = it }
    val messageBar = spaceMessageBar(space, cid, space?.me.orEmpty(), controller, feed, access, barMessageId,
        dismiss = { barMessageId = null }, forward = onForward, save = { id, name -> if (fileChat != null) files.save(fileChat, id, name) }) { id ->
        sheet = SpaceSheetRequest(SpaceSheet.Message, channelId = cid, messageId = id)
    }
    var joining by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf(false) }
    var voiceJoinError by remember(sid) { mutableStateOf<String?>(null) }
    val joinVoice = rememberVoiceJoin(controller, space, freeMicrophone) { voiceJoinError = it }

    // A search shows only what matches, so what comes meanwhile stays unread until the channel itself is on the screen again.
    val reading = visible && feed.query.isBlank()
    // Messages in an open channel arrive live. New channels, names and unread counts of this Space are checked for, sooner while
    // the list with them is on screen, and right away when it opens. The other Spaces are asked once a minute.
    LaunchedEffect(lifecycle, controller, sid, visible) {
        if (sid == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                controller.refreshSpacesAndDigests(open = sid)
                delay(if (visible) 20_000 else 5_000)
            }
        }
    }
    val live = reading && hosted
    LaunchedEffect(lifecycle, controller, sid, visible, live) {
        if (sid == null || live) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                val channels = controller.state.value.spaces.firstOrNull { it.id == sid }?.manifest?.channels.orEmpty()
                if (asksForVoice(channels, live)) controller.refreshSpaceVoice(sid)
                delay(if (visible) 20_000 else 5_000)
            }
        }
    }
    LaunchedEffect(lifecycle, controller, sid, cid, reading, hosted) {
        if (!reading || !hosted || sid == null || cid == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            controller.streamForegroundSpaceChannel(sid, cid)
        }
    }
    // A private vault is also a chat, so reading it here has to clear its unread mark there.
    LaunchedEffect(lifecycle, controller, vault?.id, reading, (vault?.unreadCount ?: 0) > 0) {
        if (!reading || vault == null || vault.unreadCount == 0) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { saveOrSay({}) { controller.markRead(vault.id) } }
    }
    ProvideSpacePictures(space, appState.pictures[appState.meAccountIdHex], controller) {
    HaydnSpacesScreen(
        spaces, sid, cid, feed.messages, voice,
        hub = hub, onHubChange = { hub = it }, searchQuery = feed.query, status = feed.status, sending = feed.sending,
        voiceJoinError = voiceJoinError, waitingSpaces = appState.waitingSpaces.size, joinsHaydnSpace = appState.joinsChosenSpace, joining = joining,
        spacesOpenLater = appState.spacesOpenLater.isNotEmpty(), opening = opening,
        actions = SpacesActions(
            canManageChannels = access.channels,
            canActivateVaults = space?.isAdmin() == true,
            useOfferedGroup = {
                if (sid != null && cid != null) scope.launch { saveOrSay(context) { controller.useOfferedVault(sid, cid).getOrThrow() } }
            },
            vaultMembers = { vault?.id?.let(onShowMembers) },
            joinHaydnSpace = {
                scope.launch {
                    joining = true
                    try { saveOrSay(context) { controller.joinChosenSpace().getOrThrow() } } finally { joining = false }
                }
            },
            openAllSpaces = {
                scope.launch {
                    opening = true
                    try { saveOrSay(context) { controller.openWaitingSpaces().getOrThrow() } } finally { opening = false }
                }
            },
            chats = onChats, you = onYou, selectSpace = { selected = it },
            sheet = { sheet = SpaceSheetRequest(it, channelId = cid) },
            selectChannel = { channelId = it; goTo = null }, goTo = goTo, wentTo = { goTo = null },
            openFound = { channel, message ->
                feed.search("")
                channelId = channel
                goTo = message
            }, chatVisible = { visible = it },
            search = feed.search, searchEverywhere = feed.everywhere, setSearchEverywhere = feed.setEverywhere,
            send = { body, sent ->
                val words = { if (body.isNotBlank()) feed.send(body, sent) }
                if (fileChat != null && files.photosWait(fileChat)) files.sendPhotos(fileChat, words) else words()
            }, draft = sid?.let { { id -> drafts.inSpace(appState.meAccountIdHex, it, id) } },
            channel = feed.actions?.withBar(messageBar), files = channelFiles,
            joinVoice = joinVoice, mute = controller::toggleSpaceVoiceMute, speaker = controller::toggleSpaceVoiceSpeaker,
            leaveVoice = {
                scope.launch {
                    controller.leaveSpaceVoice()
                    if (sid != null) controller.refreshSpaceVoice(sid)
                }
            },
        ),
    )
    }
    SpaceNotices(appState, space, controller)
    // A Space that is added can become the open one before its sheet has closed. That must not end what the sheet is doing.
    key(request, sid.takeUnless { request?.page in addsSpace }) {
        val action = rememberEditorAction()
        // Let an already confirmed operation finish before replacing its editor.
        LaunchedEffect(spaceInvite?.first, action.busy) {
            val (id, invite) = spaceInvite ?: return@LaunchedEffect
            if (!action.busy && request?.linkId != id) sheet = SpaceSheetRequest(SpaceSheet.Join, invite, linkId = id)
        }
        fun replaceSheet(next: SpaceSheetRequest?) {
            request?.linkId?.let(onConsumeSpaceInvite)
            sheet = next
        }
        val scoped = request?.page in setOf(SpaceSheet.Message, SpaceSheet.Pinned, SpaceSheet.Vault)
        if ((scoped && request?.channelId != cid) || (request?.page == SpaceSheet.Pinned && !hosted)) {
            LaunchedEffect(request) { sheet = null }
        } else if (request != null) {
            SpacesSheet(request, space, appState, controller, hub, onShare, action, feed, roster,
                navigate = { page -> replaceSheet(page?.let { SpaceSheetRequest(it) }) },
                joined = { selected = it.id; replaceSheet(null) })
        }
    }
}
