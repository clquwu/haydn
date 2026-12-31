package chat.haydn.app

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import chat.haydn.shared.*
import java.io.File
import kotlinx.coroutines.launch

/** What the user has to know about their Spaces: one was deleted, or its owner moved it to another server. */
@Composable
internal fun SpaceNotices(state: HaydnAppState, open: BetaSpace?, controller: HaydnBetaController) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val deleted = state.deletedSpaces.firstOrNull { !it.seen }
    if (deleted != null) {
        fun seen() { scope.launch { saveOrSay(context) { controller.acknowledgeDeletedSpace(deleted.id) } } }
        AlertDialog(
            onDismissRequest = ::seen,
            title = { Text("“${deleted.name}” was deleted") },
            text = { Text(deleted.explanation(), Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(::seen, Modifier.heightIn(min = 48.dp)) { Text("OK") } },
        )
        return
    }
    var laterFor by rememberSaveable { mutableStateOf(listOf<String>()) }
    val offered = open?.offeredHubs.orEmpty()
    val question = "${open?.id} ${offered.joinToString(" ")}"
    if (open == null || offered.isEmpty() || question in laterFor) return
    AlertDialog(
        onDismissRequest = { laterFor = laterFor + question },
        title = { Text("Use another server?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    if (open.hubs.isEmpty()) "The owner of ${open.name} moved it to a server you don’t use yet:"
                    else "${open.name} is now also on a server you don’t use yet:",
                )
                offered.forEach { Text(it, style = MaterialTheme.typography.titleMedium) }
                Text(
                    (if (open.hubs.isEmpty()) "Without it, you can’t read or post in this Space any more. "
                    else "With it, the Space goes on when the other server is down. ") +
                        "It can read this Space’s channels, except private vaults, and see your IP address unless you use a proxy.",
                )
            }
        },
        confirmButton = {
            TextButton({ scope.launch { saveOrSay(context) { controller.useOfferedSpaceHubs(open.id, offered).getOrThrow() } } }, Modifier.heightIn(min = 48.dp)) { Text("Use it") }
        },
        dismissButton = { TextButton({ laterFor = laterFor + question }, Modifier.heightIn(min = 48.dp)) { Text("Not now") } },
    )
}

internal fun DeletedSpace.explanation(): String = when {
    !byMe -> "Its owner deleted it, so nobody can open it any more."
    waitingFor.isEmpty() -> "All of its servers say they deleted it."
    else -> "These servers haven’t confirmed it yet:\n${waitingFor.joinToString("\n")}\n" +
        "Members may still see it there. Haydn asks them again while you use the app."
}

@Composable
internal fun DeleteSpace(space: BetaSpace, controller: HaydnBetaController, action: EditorAction, close: () -> Unit) {
    val members = space.manifest.memberCount
    val everyone = if (members > 1) " for all $members members" else ""
    val detail = "This deletes ${space.name} with all its channels and messages$everyone, on all its servers. You can’t undo it."
    var silent by remember { mutableStateOf(false) }
    ConfirmSpaceAction("Delete Space", detail, action) {
        action.run("Deleting…", "Could not delete this Space. Check your connection and try again.") {
            controller.deleteSpace(space.id).onFailure { silent = it is SpaceHubSilentException }.getOrThrow()
            close()
            null
        }
    }
    if (silent) ForgetSpace(space, "Its servers may still have it, and you can’t delete it there any more.", controller, action, close)
}

/** After no server confirmed that the user left a Space or deleted it. */
@Composable
internal fun ForgetSpace(space: BetaSpace, left: String, controller: HaydnBetaController, action: EditorAction, close: () -> Unit) =
    ForgetSpace(space.id, space.name, left, controller, action, close)

/** Spaces from a restore that aren't open again. The backup has no names of Spaces. */
@Composable
internal fun WaitingSpaces(state: HaydnAppState, controller: HaydnBetaController, action: EditorAction, opened: (BetaSpace) -> Unit) {
    for (space in state.waitingSpaces) key(space.spaceId) {
        val server = space.hubUrl.substringAfter("://")
        fun open() = action.run("Opening…", "Could not reach the server. Haydn tries again later.") {
            controller.retryWaitingSpace(space.spaceId).getOrThrow()
            val back = controller.state.value.spaces.firstOrNull { it.id == space.spaceId }
            back?.let(opened)
            if (back == null) "The owner deleted this Space." else null
        }
        if (space.spaceId in state.spacesOpenLater && !space.isNowhere) SheetRow("Space on $server", Icons.Rounded.Schedule, "From your backup. Tap to open it now.") {
            if (!action.busy) open()
        } else ExpandableRow("Space on $server", Icons.Rounded.CloudOff, if (space.isNowhere) "From your backup. It can’t be found right now." else "From your backup. Its server hasn’t answered yet.") {
            SheetHint(if (space.isNowhere) "Its servers don’t know this Space right now, or say that you aren’t in it. Haydn asks them again now and then." else "Haydn keeps asking the server. The name comes back with the Space.")
            SheetHint("Space ID · ${space.spaceId}")
            TextButton(::open, SheetControl, enabled = !action.busy) { Text("Try again") }
            ForgetSpace(space.spaceId, "The Space on $server", "You may still be a member there.", controller, action) {}
        }
    }
}

@Composable
private fun ForgetSpace(id: String, name: String, left: String, controller: HaydnBetaController, action: EditorAction, close: () -> Unit) {
    val detail = "$name disappears from this phone. $left Haydn forgets the server unless another Space is on it, " +
        "so deleting your account later may not reach it."
    ConfirmSpaceAction("Remove from this phone", detail, action) {
        action.run("Removing…", "Could not remove this Space.") {
            controller.forgetSpace(id).getOrThrow()
            close()
            null
        }
    }
}

/** For the owner: which hubs the Space is on. */
@Composable
internal fun SpaceHubList(space: BetaSpace, controller: HaydnBetaController, action: EditorAction) {
    val hubs = space.listedHubs
    fun change(next: List<String>, done: String, code: CodeForServer? = null) =
        action.run("Changing hubs…", "Could not change the hubs. Check your connection and try again.") {
            controller.changeSpaceHubs(space.id, next, code?.typed.orEmpty()).onFailure { if (it is SpaceCodeException) code?.isNeeded = true }.getOrThrow()
            done
        }
    hubs.forEachIndexed { at, hub ->
        SheetHint(if (at == 0) "Main · $hub" else "Backup · $hub")
        if (at > 0) TextButton({ change(listOf(hub) + (hubs - hub), "The Space moved. Members follow by themselves.") },
            SheetControl, enabled = !action.busy) { Text("Make main hub") }
        if (hubs.size > 1) key(hub) {
            ConfirmSpaceAction("Remove hub", "$hub deletes its copy of ${space.name}. The Space goes on with the other hubs.", action) {
                change(hubs - hub, "Hub removed.")
            }
        }
    }
    if (hubs.size == 1) SheetHint("This Space has no backup hub yet.")
    (space.leavingHubs.keys - hubs.toSet()).forEach { SheetHint("$it was removed, but hasn’t confirmed yet that it deleted its copy.") }
    if (hubs.size >= MAX_SPACE_HUBS) return
    val field = remember(hubs) { TextFieldState() }
    val address = canonicalizeOperatorOriginUrl(field.text.toString())
    var typing by remember { mutableStateOf(false) }
    Box(Modifier.onFocusChanged { typing = it.hasFocus }) {
        SheetTextField(field, "Add a backup hub", enabled = !action.busy, singleLine = true, supportingText = {
            Text("Whoever runs this server can read the Space, except private vaults, and change it. Members who don’t use it yet are asked first.")
        })
    }
    val code = codeForServer(address, typing, controller, action.busy, asBackup = true)
    FilledTonalButton({ if (address != null) change(hubs + address, "Hub added.", code) }, SheetControl,
        enabled = address != null && address !in hubs && !action.busy) { Text("Add backup hub") }
}

/** Haydn's own Space. Tests name another one, so that they never go to the real one. */
internal fun haydnSpaceLink(context: Context): String {
    val link = if (BuildConfig.DEBUG) runCatching { File(context.filesDir, "haydn-space").readText().trim() }.getOrDefault("") else BuildConfig.HAYDN_SPACE
    return link.takeIf { SpaceInviteLink.parse(it) != null }.orEmpty()
}
