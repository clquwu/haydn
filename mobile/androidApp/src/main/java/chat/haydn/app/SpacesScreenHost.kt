package chat.haydn.app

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
)

@Composable
internal fun SpacesScreenHost(
    appState: HaydnAppState,
    controller: HaydnBetaController,
    onChats: () -> Unit,
    onYou: () -> Unit,
    onShare: (String) -> Unit,
    pendingSpaceInvite: ParsedSpaceInvite? = null,
    onConsumePendingSpaceInvite: () -> Unit = {},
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
    val space = appState.spaces.find { it.id == selected } ?: appState.spaces.firstOrNull()
    val sid = space?.id
    val request = sheet
    val roster = rememberSpaceRoster(space, appState.meAccountIdHex, controller, request)
    val access = roster.access
    val spaces = remember(appState.spaces, appState.conversations, voice, sid, access) {
        appState.spaces.map { item ->
            item.toSpace(voice, appState.conversations, if (item.id == sid) access else SpaceAccess())
        }
    }
    var channelId by rememberSaveable(sid) {
        mutableStateOf(if (sid == appState.activeSpaceId) appState.activeSpaceChannelId else space?.activeChannelId)
    }
    val channel = spaces.find { it.id == sid }?.channel(channelId)
    val cid = channel?.id
    var visible by remember { mutableStateOf(false) }
    val hosted = channel?.canReadHosted == true && space?.supportsHostedText(channel.id) == true
    val vault = if (channel?.kind == ChannelKind.Vault) {
        space?.vaultConversation(channel.id, appState.conversations)
    } else null
    val feed = rememberSpacesFeed(space, channel, vault, controller, appState.meAccountIdHex, visible) {
        sheet = SpaceSheetRequest(SpaceSheet.Message, channelId = cid, messageId = it.id)
    }
    var voiceJoinError by remember(sid) { mutableStateOf<String?>(null) }
    val joinVoice = rememberVoiceJoin(controller, space) { voiceJoinError = it }

    LaunchedEffect(lifecycle, controller, sid) {
        if (sid == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                controller.refreshSpaceVoice(sid)
                controller.refreshSpacesAndDigests()
                delay(20_000)
            }
        }
    }
    LaunchedEffect(lifecycle, controller, sid, cid, visible, hosted) {
        if (!visible || !hosted || sid == null || cid == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            controller.streamForegroundSpaceChannel(sid, cid)
        }
    }
    HaydnSpacesScreen(
        spaces, sid, cid, feed.messages, voice,
        hub = hub, onHubChange = { hub = it }, searchQuery = feed.query, status = feed.status, sending = feed.sending,
        voiceJoinError = voiceJoinError,
        actions = SpacesActions(
            canManageChannels = access.channels,
            chats = onChats, you = onYou, selectSpace = { selected = it },
            sheet = { sheet = SpaceSheetRequest(it, channelId = cid) },
            selectChannel = { channelId = it }, chatVisible = { visible = it },
            search = feed.search, send = feed.send, channel = feed.actions,
            joinVoice = joinVoice, mute = controller::toggleSpaceVoiceMute, speaker = controller::toggleSpaceVoiceSpeaker,
            leaveVoice = {
                scope.launch {
                    controller.leaveSpaceVoice()
                    if (sid != null) controller.refreshSpaceVoice(sid)
                }
            },
        ),
    )
    key(request, sid) {
        val action = rememberEditorAction()
        // Let an already confirmed operation finish before replacing its editor.
        LaunchedEffect(pendingSpaceInvite, action.busy) {
            if (pendingSpaceInvite != null && !action.busy) {
                sheet = SpaceSheetRequest(SpaceSheet.Join, pendingSpaceInvite)
                onConsumePendingSpaceInvite()
            }
        }
        val scoped = request?.page in setOf(SpaceSheet.Message, SpaceSheet.Pinned, SpaceSheet.Vault)
        if ((scoped && request?.channelId != cid) || (request?.page == SpaceSheet.Pinned && !hosted)) {
            LaunchedEffect(request) { sheet = null }
        } else if (request != null) {
            SpacesSheet(request, space, appState, controller, hub, onShare, action, feed, roster,
                navigate = { page -> sheet = page?.let { SpaceSheetRequest(it) } },
                joined = { selected = it.id; sheet = null })
        }
    }
}
