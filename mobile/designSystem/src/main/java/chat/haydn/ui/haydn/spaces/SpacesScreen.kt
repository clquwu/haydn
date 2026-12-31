package chat.haydn.ui.haydn.spaces

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import chat.haydn.ui.haydn.HaydnFloatingToolbar
import chat.haydn.ui.haydn.HaydnTheme
import chat.haydn.ui.variants.codex.LocalSimulatedDeviceFrame
import chat.haydn.ui.variants.codex.PixelFrame
import kotlinx.coroutines.launch

@Composable
fun HaydnSpacesScreen(
    spaces: List<Space>,
    spaceId: String?,
    channelId: String?,
    messages: List<SpaceMessage>,
    voice: VoiceSession?,
    actions: SpacesActions,
    hub: String,
    onHubChange: (String) -> Unit,
    searchQuery: String = "",
    status: String? = null,
    sending: Boolean = false,
    initialPage: Int = 0,
    colorSchemeOverride: ColorScheme? = null,
    voiceJoinError: String? = null,
    waitingSpaces: Int = 0,
    /** It is joined by itself later. */
    joinsHaydnSpace: Boolean = false,
    joining: Boolean = false,
    /** Some from a restore open by themselves later. */
    spacesOpenLater: Boolean = false,
    opening: Boolean = false,
) {
    HaydnTheme(colorSchemeOverride = colorSchemeOverride) {
        PixelFrame(Modifier.fillMaxSize()) {
            val space = spaces.find { it.id == spaceId } ?: spaces.firstOrNull()
            @Composable fun Later() {
                if (joinsHaydnSpace) LaterLine("You’ll join the Haydn Space within a few hours.", if (joining) "Joining…" else "Join now", !joining, actions.joinHaydnSpace)
                if (spacesOpenLater || opening) LaterLine("Your Spaces open over the next hours, so they’re harder to connect.",
                    if (opening) "Opening…" else "Open all now", !opening, actions.openAllSpaces)
            }
            if (space == null) {
                Later()
                WelcomeCard(hub, onHubChange, waitingSpaces, actions)
                SpacesToolbar(actions)
                return@PixelFrame
            }
            val channel = space.channel(channelId)
            val pager = rememberPagerState(initialPage = initialPage) { 2 }
            val scope = rememberCoroutineScope()
            val focus = LocalFocusManager.current
            fun showList() {
                focus.clearFocus()
                scope.launch { pager.animateScrollToPage(0) }
            }
            if (!LocalSimulatedDeviceFrame.current) {
                BackHandler(enabled = pager.currentPage == 1) { showList() }
            }
            LaunchedEffect(pager.settledPage, space.id, channel?.id) {
                val visible = pager.settledPage == 1 && channel != null
                if (!visible) focus.clearFocus()
                actions.chatVisible(visible)
                if (channel == null) pager.scrollToPage(0)
            }
            HorizontalPager(
                state = pager,
                modifier = Modifier.fillMaxSize(),
                userScrollEnabled = channel != null,
                beyondViewportPageCount = 1,
            ) { page ->
                Column(Modifier.fillMaxSize()) {
                    if (page == 0) {
                        SpaceStrip(spaces, space, actions)
                        Later()
                        if (voiceJoinError != null) {
                            val colors = MaterialTheme.colorScheme
                            Text(
                                voiceJoinError,
                                Modifier.fillMaxWidth().background(colors.errorContainer).padding(12.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                color = colors.onErrorContainer, style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        key(space.id) {
                            ChannelList(space, channel, voice, actions) {
                                actions.selectChannel(it.id)
                                scope.launch { pager.animateScrollToPage(1) }
                            }
                        }
                        if (voice != null) VoiceBar(voice, actions)
                        SpacesToolbar(actions)
                    } else if (channel != null) {
                        key(space.id, channel.id, channel.kind, channel.privacyClaims, channel.readOnly, channel.canBrowse) {
                            ChannelChat(channel, messages, voice, searchQuery, status, sending, actions, ::showList)
                        }
                    }
                }
            }
        }
    }
}

/** About something that happens by itself, for those who don't want to wait. */
@Composable
private fun LaterLine(text: String, action: String, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick, Modifier.heightIn(min = 48.dp), enabled = enabled) { Text(action) }
    }
}

@Composable
private fun SpacesToolbar(actions: SpacesActions) {
    HaydnFloatingToolbar(onOpenSpaces = {}, onChats = actions.chats, onSelectYou = actions.you)
}

@Composable
private fun ColumnScope.WelcomeCard(hub: String, onChange: (String) -> Unit, waitingSpaces: Int, actions: SpacesActions) {
    val c = MaterialTheme.colorScheme
    Column(
        Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Column(
            Modifier.fillMaxWidth().background(c.surfaceContainer, RoundedCornerShape(32.dp)).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Icon(Icons.Rounded.Workspaces, null, Modifier.size(48.dp), tint = c.primary)
            Text("Welcome to Spaces", style = MaterialTheme.typography.headlineMedium)
            Text("Start a community or join one with an invite.", color = c.onSurfaceVariant)
            Text("Space hub address", style = MaterialTheme.typography.labelLarge)
            OutlinedTextField(hub, onChange, Modifier.fillMaxWidth().semantics {
                contentDescription = "Space hub address"
            }, singleLine = true)
            Button({ actions.sheet(SpaceSheet.Create) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Create Space")
            }
            FilledTonalButton({ actions.sheet(SpaceSheet.Join) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Join Space")
            }
            if (waitingSpaces > 0) TextButton({ actions.sheet(SpaceSheet.Add) }, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text("Spaces from your backup ($waitingSpaces)")
            }
        }
    }
}
