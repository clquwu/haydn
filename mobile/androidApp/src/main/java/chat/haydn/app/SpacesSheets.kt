package chat.haydn.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import chat.haydn.shared.*
import chat.haydn.ui.haydn.spaces.SpaceSheet
import java.util.UUID

private val SpaceSheet.title get() = when (this) {
    SpaceSheet.Add -> "Add a Space"
    SpaceSheet.Create -> "Create Space"
    SpaceSheet.Join -> "Join Space"
    SpaceSheet.Channel -> "Create Channel"
    SpaceSheet.Invite -> "Invite people"
    SpaceSheet.Info -> "Space info"
    SpaceSheet.Vault -> "Activate encrypted vault"
    SpaceSheet.Message -> "Edit message"
    SpaceSheet.Pinned -> "Pinned messages"
}

@Composable
internal fun SpacesSheet(
    request: SpaceSheetRequest, space: BetaSpace?, state: HaydnAppState, controller: HaydnBetaController,
    hub: String, share: (String) -> Unit, action: EditorAction, feed: SpacesFeed, roster: SpaceRoster,
    navigate: (SpaceSheet?) -> Unit, joined: (BetaSpace) -> Unit,
) {
    val channelId = request.channelId
    val page = request.page
    if (!roster.access.channels && page in setOf(SpaceSheet.Channel, SpaceSheet.Invite) ||
        page == SpaceSheet.Vault && space?.isAdmin() != true) {
        LaunchedEffect(request) { navigate(null) }
        return
    }
    val invite = request.invite
    EditorSheet(page.title, action.busy, { navigate(null) }, footer = {
        Column(Modifier.padding(horizontal = 16.dp)) {
            action.Feedback()
            Spacer(Modifier.height(16.dp))
        }
    }) {
        when (page) {
            SpaceSheet.Add -> {
                SheetRow("Create Space", Icons.Rounded.Add) { navigate(SpaceSheet.Create) }
                SheetRow("Join Space", Icons.Rounded.GroupAdd) { navigate(SpaceSheet.Join) }
                WaitingSpaces(state, controller, action, joined)
            }
            SpaceSheet.Create, SpaceSheet.Join -> {
                val create = page == SpaceSheet.Create
                val fields = remember { SpaceFormFields(hub, invite, state.nameInSpaces) }
                val name = fields.name
                val detail = fields.detail
                val address = fields.address
                val origin = canonicalizeOperatorOriginUrl(address.text.toString())
                val id = name.value()
                val linkInput = !create && id.contains("://")
                val parsed = remember(id, linkInput) { if (linkInput) SpaceInviteLink.parse(id) else null }
                if (parsed != null) {
                    LaunchedEffect(parsed) { fields.fill(parsed) }
                } else if (linkInput) {
                    SheetHint("Check the link or enter the Space ID and invite code.")
                }
                val keyboard = if (create) KeyboardOptions.Default
                    else KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri)
                SheetTextField(name, if (create) "Space name" else "Space ID or invite link",
                    enabled = !action.busy, singleLine = true, keyboardOptions = keyboard, isError = linkInput && parsed == null)
                if (create) LimitedField(detail, "Description (optional)", MAX_DESCRIPTION, enabled = !action.busy)
                else SheetTextField(detail, "Invite code", enabled = !action.busy, singleLine = true, keyboardOptions = keyboard)
                val myName = fields.myName.value()
                SheetTextField(fields.myName, "Your name in this Space", enabled = !action.busy, singleLine = true,
                    isError = myName.isEmpty() || !DisplayNamePolicy.fits(myName), supportingText = { Text("Its members and servers see it.") })
                var addressFocused by remember { mutableStateOf(false) }
                Box(Modifier.onFocusChanged { addressFocused = it.hasFocus }) {
                    SheetTextField(address, "Space hub address", enabled = !action.busy, singleLine = true, isError = origin == null)
                }
                if (origin == null) SheetHint("Use an HTTPS address or a local test hub.")
                val code = if (create) codeForServer(origin, addressFocused, controller, action.busy, asBackup = false) else null
                val backups = fields.backupsOf(origin)
                if (!create && backups.isNotEmpty()) {
                    SheetHint("If it doesn’t answer, Haydn asks ${backups.joinToString(" or ") { it.substringAfter("://") }}.")
                }
                val valid = if (create) id.encodeToByteArray().size in 1..64 && detail.value().characters <= MAX_DESCRIPTION
                    else id.matches(Regex("[a-zA-Z0-9_-]{1,64}")) && detail.value().isNotBlank()
                Button(
                    onClick = {
                        // On a hub that doesn't know this account yet, the phone has to compute something first.
                        if (origin != null) action.run(if (create) "Creating your Space…" else "Joining the Space…", "Check the hub address and Space details.") {
                            val result = if (create) {
                                if (state.spaceHubUrls.firstOrNull() != origin) {
                                    controller.setSpaceHubUrls((listOf(origin) + state.spaceHubUrls.drop(1)).distinct()).getOrThrow()
                                }
                                controller.createSpace(id, detail.value(), myName, code?.typed.orEmpty())
                                    .onFailure { if (it is SpaceCodeException) code?.isNeeded = true }
                            } else controller.joinSpace(id, detail.value(), origin, backups, myName)
                            joined(result.getOrThrow())
                            null
                        }
                    },
                    modifier = SheetControl, enabled = !action.busy && valid && origin != null && myName.isNotEmpty() && DisplayNamePolicy.fits(myName),
                ) { Text(page.title) }
            }
            SpaceSheet.Channel -> if (space != null) {
                CreateChannel(space, roster.access, controller, action) { navigate(null) }
            }
            SpaceSheet.Vault -> if (space != null && channelId != null) {
                val ids = GroupContactPicker(state, action.busy)
                Button({
                    action.run("Activating…", "Could not activate this vault. Check the selected chats.") {
                        controller.activateSpacePrivateVault(space.id, channelId, ids).getOrThrow()
                        navigate(null)
                        null
                    }
                }, SheetControl, enabled = !action.busy && ids.isNotEmpty()) { Text("Activate encrypted vault") }
            }
            SpaceSheet.Message -> if (space != null && channelId != null) {
                EditSpaceMessage(space, channelId, controller, action, feed, request.messageId) { navigate(null) }
            }
            SpaceSheet.Pinned -> if (space != null && channelId != null && space.supportsHostedText(channelId)) {
                PinnedMessages(space, channelId, controller)
            }
            SpaceSheet.Invite, SpaceSheet.Info -> if (space != null) {
                Text(space.name, style = MaterialTheme.typography.titleMedium)
                if (space.manifest.description.isNotBlank()) SheetHint(space.manifest.description)
                val me = space.me
                val info = page == SpaceSheet.Info
                val desk = rememberSpaceDesk(space, roster.access, controller, action)
                if (info) {
                    if (space.isOverOnMain) SheetHint("The first server of this Space says that it was deleted, or that you aren’t in it any more. Another one hasn’t confirmed that, so what you have stays on this phone. You can leave the Space.")
                    if (space.isMine && space.id !in state.spacesInBackup) NotInBackup(controller, action)
                    if (space.isMine) space.hubsShortOfFiles()?.let { SheetHint(it) }
                    AlertsOf(space, controller, action)
                    SettingSwitchRow(
                        title = "Show my profile picture here",
                        subtitle = if (state.meAccountIdHex in state.pictures) "The members and servers of this Space can see it." else "You have none yet. Choose one in the settings.",
                        checked = space.showsMyPicture, enabled = !action.busy, modifier = Modifier.padding(horizontal = 4.dp),
                    ) { show ->
                        action.run("Saving…", "Could not save that.") {
                            controller.showPictureInSpace(space.id, show).getOrThrow()
                            null
                        }
                    }
                    SpaceManagement(space, me, controller, action, roster, channelId, desk) { navigate(null) }
                    if (roster.access.channels) ExpandableRow("Invite people", Icons.Rounded.PersonAdd) {
                        InviteDetails(space, action, share)
                        RotateInvite(space, controller, action)
                        if (desk != null) EndingInvites(space, desk, action, share)
                    }
                    ExpandableRow("Hub settings", Icons.Rounded.Settings) {
                        HubSettings(space, space.isMine, controller, action)
                    }
                } else {
                    InviteDetails(space, action, share)
                    RotateInvite(space, controller, action)
                    if (desk != null) EndingInvites(space, desk, action, share)
                }
            }
        }
    }
}

/** A server may only take new Spaces with a code from whoever runs it. */
internal class CodeForServer {
    val input = TextFieldState()
    var creators by mutableStateOf<SpaceCreators?>(null)
    /** It refused, whatever it said before. */
    var isNeeded by mutableStateOf(false)
    val typed: String get() = input.value()
}

/**
 * Says who may put Spaces on the server at [origin], with a field for the code if it wants one. The code goes with the
 * address: no other server may get it. Asks once nobody is [typing] in the address any more, so that no other name hears of it.
 */
@Composable
internal fun codeForServer(origin: String?, typing: Boolean, controller: HaydnBetaController, busy: Boolean, asBackup: Boolean): CodeForServer {
    val code = remember(origin) { CodeForServer() }
    LaunchedEffect(code, typing) {
        if (origin != null && !typing && code.creators == null) code.creators = controller.whoCreatesSpaces(origin)
    }
    whoCreatesHint(code.creators, asBackup)?.let { SheetHint(it) }
    if (code.isNeeded || whoCreatesHint(code.creators, asBackup) != null) {
        SheetTextField(code.input, "Code for this server", enabled = !busy, singleLine = true,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
            supportingText = { Text("You can join Spaces there without one.") })
    }
    return code
}

internal fun whoCreatesHint(creators: SpaceCreators?, asBackup: Boolean): String? {
    val (alone, invited) = if (asBackup) "put Spaces on it" to "To put a Space on this server" else "create Spaces on it" to "To create a Space on this server"
    return when (creators) {
        SpaceCreators.ME -> "Only the person who runs this server can $alone. If that’s you, enter your code. Otherwise, use the address of another server."
        SpaceCreators.INVITED -> "$invited, you need a code from whoever runs it. Ask them for one, or use the address of another server."
        SpaceCreators.EVERYBODY, null -> null
    }
}

private fun TextFieldState.value() = text.toString().trim()

/** What a hub keeps of a Space's description and of a channel's topic. It would cut off the rest. */
internal const val MAX_DESCRIPTION = 240
internal const val MAX_TOPIC = 160

/** As hubs count them: an emoji isn't two. */
internal val String.characters: Int get() = codePointCount(0, length)

/** Whether a hub takes it as the name of a channel or a role. */
internal val String.isShortName: Boolean get() = encodeToByteArray().size in 1..48

@Composable
internal fun LimitedField(state: TextFieldState, label: String, most: Int, enabled: Boolean) {
    val length = state.value().characters
    SheetTextField(state, label, enabled = enabled, isError = length > most, supportingText = { Text("$length of $most characters") })
}

internal class SpaceFormFields(private val hub: String, private var invite: ParsedSpaceInvite?, usualName: String = "") {
    val name = TextFieldState(invite?.spaceId.orEmpty())
    val detail = TextFieldState(invite?.inviteCode.orEmpty())
    val address = TextFieldState(invite?.hubUrl ?: hub)
    val myName = TextFieldState(usualName)

    /** The backup hubs in the link. Nobody there may hear of another Space, or the code for one, that was typed in. */
    fun backupsOf(origin: String?): List<String> = invite
        ?.takeIf { it.hubUrl != null && it.hubUrl == origin && it.spaceId == name.value() && it.inviteCode == detail.value() }
        ?.backupHubs.orEmpty()

    fun fill(invite: ParsedSpaceInvite) {
        this.invite = invite
        name.setTextAndPlaceCursorAtEnd(invite.spaceId)
        detail.setTextAndPlaceCursorAtEnd(invite.inviteCode)
        address.setTextAndPlaceCursorAtEnd(invite.hubUrl ?: hub)
    }
}

@Composable
private fun CreateChannel(space: BetaSpace, access: SpaceAccess, controller: HaydnBetaController, action: EditorAction, close: () -> Unit) {
    val name = remember { TextFieldState() }
    val topic = remember { TextFieldState() }
    var kind by remember { mutableStateOf(SpaceChannelKind.TEXT) }
    var tier by remember { mutableStateOf(SpaceChannelPrivacyTier.MEMBERS_ONLY) }
    var only by remember { mutableStateOf(emptySet<String>()) }
    val id = name.value().lowercase().replace(Regex("\\s+"), "-")
    // Not made from the name: a channel that takes the place of a deleted one must not be taken for it. The same for another try.
    val channelId = remember(id) { UUID.randomUUID().toString() }
    val valid = id.matches(Regex("[a-z0-9_-]{1,48}")) && name.value().isShortName && topic.value().characters <= MAX_TOPIC
    SheetTextField(name, "Channel name", singleLine = true, enabled = !action.busy,
        supportingText = { Text("Use up to 48 letters, numbers, spaces, hyphens or underscores.") })
    LimitedField(topic, "Topic (optional)", MAX_TOPIC, enabled = !action.busy)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (SpaceChannelKind.entries - SpaceChannelKind.UNKNOWN).forEach { option ->
            FilterChip(kind == option, {
                kind = option
                if (kind == SpaceChannelKind.AUDIO_STAGE && tier == SpaceChannelPrivacyTier.PRIVATE_VAULT) {
                    tier = SpaceChannelPrivacyTier.MEMBERS_ONLY
                }
            }, { Text(if (option == SpaceChannelKind.TEXT) "Text" else "Audio VC") },
                Modifier.heightIn(min = 48.dp), enabled = !action.busy)
        }
    }
    Text("Access", style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        (SpaceChannelPrivacyTier.entries - SpaceChannelPrivacyTier.UNKNOWN).forEach { option ->
            if (kind == SpaceChannelKind.TEXT || option != SpaceChannelPrivacyTier.PRIVATE_VAULT) {
                FilterChip(tier == option, { tier = option }, { Text(when (option) {
                    SpaceChannelPrivacyTier.PUBLIC_SIGNED -> "Public"
                    SpaceChannelPrivacyTier.MEMBERS_ONLY -> "Members only"
                    SpaceChannelPrivacyTier.PRIVATE_VAULT -> "Private vault"
                    SpaceChannelPrivacyTier.UNKNOWN -> ""
                }) }, Modifier.heightIn(min = 48.dp), enabled = !action.busy)
            }
        }
    }
    when {
        tier == SpaceChannelPrivacyTier.PRIVATE_VAULT -> SheetHint("Open the vault after creating it to choose contacts.")
        kind == SpaceChannelKind.AUDIO_STAGE -> SheetHint("Audio only. People can join with their microphone.")
        tier == SpaceChannelPrivacyTier.PUBLIC_SIGNED -> SheetHint("The hosting server can read messages. Each one is signed by whoever wrote it.")
        else -> SheetHint("The hosting server can read messages. You also rely on it for who wrote them.")
    }
    val limited = if (canLimit(channelId, tier)) only else emptySet()
    if (canLimit(channelId, tier)) WhoGetsIn(space.manifest, only, access, action) { only = it }
    Button({
        action.run("Creating…", "Check your permissions or try a different channel name.") {
            controller.createSpaceChannel(space.id, channelId, name.value(), topic.value(), kind, tier, limited.toList()).getOrThrow()
            close()
            null
        }
    }, SheetControl, enabled = valid && access.canLimitTo(limited.toList()) && !action.busy) { Text("Create Channel") }
}

/** New Spaces are saved some hours later, so that their account and the real one don't act at the same moment. */
@Composable
private fun NotInBackup(controller: HaydnBetaController, action: EditorAction) {
    SheetHint("This Space isn’t in your backup yet. Haydn usually adds it within 8 hours. If you lost this phone before that, you’d lose the Space.")
    TextButton({
        action.run("Backing up…", "Could not back up now. Check your connection and try again.") {
            controller.syncRecoveryDirectoryNow().getOrThrow()
            "This Space is in your backup."
        }
    }, SheetControl, enabled = !action.busy) { Text("Back up now") }
}

/** For the owner. Null while no hub is too full for its files. */
internal fun BetaSpace.hubsShortOfFiles(): String? {
    fun List<String>.names() = joinToString(" and ") { it.substringAfter("://") }
    val (full, others) = hubs.partition { it in hubsWithoutRoom }
    return when {
        full.isEmpty() -> null
        others.isEmpty() -> "There isn’t room for all files of this Space on its servers. Some older ones are missing."
        else -> "There isn’t room for all files of this Space on ${full.names()}. Some older ones are only on ${others.names()}."
    }
}

@Composable
private fun InviteDetails(space: BetaSpace, action: EditorAction, share: (String) -> Unit) {
    val context = LocalContext.current
    val code = space.manifest.inviteCode
    val link = remember(space.id, code, space.activeHubUrl, space.hubs) {
        try {
            SpaceInviteLink.build(space.id, code, space.activeHubUrl, space.hubs)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
    if (link != null) {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            HaydnQrPlate(payload = link, size = 216.dp, description = "Space invite QR code")
        }
        FilledTonalButton({
            context.copySensitive("Space invite link", link)
        }, SheetControl, enabled = !action.busy) {
            Icon(Icons.Rounded.ContentCopy, null)
            Spacer(Modifier.width(8.dp))
            Text("Copy invite link")
        }
        Button({ share("Join ${space.name} on Haydn. $link\n$GET_HAYDN") }, SheetControl, enabled = !action.busy) {
            Icon(Icons.Rounded.Share, null)
            Spacer(Modifier.width(8.dp))
            Text("Share invite link")
        }
    } else {
        SheetHint("An invite link is unavailable for this Space.")
    }
    for ((label, value) in listOf("Space ID" to space.id, "Invite code" to code)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                SheetHint(label)
                Text(value.ifBlank { "Unavailable" })
            }
            IconButton({ context.copySensitive(label, value) }, Modifier.size(48.dp),
                enabled = value.isNotBlank() && !action.busy) { Icon(Icons.Rounded.ContentCopy, "Copy $label") }
        }
    }
}

@Composable
private fun RotateInvite(space: BetaSpace, controller: HaydnBetaController, action: EditorAction) {
    var confirm by remember(space.manifest.inviteCode) { mutableStateOf(false) }
    OutlinedButton({ confirm = true }, SheetControl, enabled = !action.busy) { Text("Rotate invite link") }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Rotate invite link?") },
            text = { Text("The old invite link, QR code and invite code for ${space.name} will stop working immediately.") },
            confirmButton = {
                TextButton({
                    confirm = false
                    action.run("Rotating invite link…", "Could not rotate the invite link. Check your permissions and connection.") {
                        controller.rotateSpaceInviteCode(space.id).getOrThrow()
                        "Invite link rotated."
                    }
                }, Modifier.heightIn(min = 48.dp), enabled = !action.busy) { Text("Rotate invite link") }
            },
            dismissButton = { TextButton({ confirm = false }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
        )
    }
}

@Composable
private fun HubSettings(space: BetaSpace, owner: Boolean, controller: HaydnBetaController, action: EditorAction) {
    Text("Space hubs", style = MaterialTheme.typography.titleMedium)
    Text("Active · ${space.activeHubUrl}")
    if (owner) SpaceHubList(space, controller, action)
    else space.listedHubs.filterNot { it == space.activeHubUrl }.forEach { SheetHint("Backup · $it") }
}
