package chat.haydn.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import chat.haydn.shared.*
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

@Composable
internal fun SpaceManagement(
    space: BetaSpace, me: String, controller: HaydnBetaController, action: EditorAction,
    roster: SpaceRoster, channelId: String?, close: () -> Unit,
) {
    val access = roster.access
    val manifest = space.manifest
    if (access.channels) {
        ExpandableRow("Channel settings", Icons.Rounded.Tune) {
            ChannelSettings(space, channelId, access, controller, action)
        }
    }
    ExpandableRow("Roles", Icons.Rounded.Badge,
        manifest.roles.sortedByDescending { it.position }.joinToString(" · ") { it.name }) {
        if (access.roles) {
            SheetHint("Assign roles under Members.")
            CreateRole(space, access, controller, action)
        } else manifest.roles.forEach { Text(it.name) }
    }
    ExpandableRow("Members", Icons.Rounded.Group, "${manifest.memberCount} in this Space") {
        SpaceMembers(space, me, controller, action, roster)
    }
    if (manifest.channels.any { it.kind == SpaceChannelKind.AUDIO_STAGE }) {
        ExpandableRow("Audio stage", Icons.Rounded.Mic) {
            AudioStage(space, me, controller, access, action, roster)
        }
    }
    ExpandableRow("Quilibrium anchor", Icons.Rounded.Verified) {
        key(space.id, manifest.manifestRevision) {
            SpaceAnchor(space, controller, action, admin = space.isAdmin(me))
        }
    }
    if (access.admin) {
        var synced by remember { mutableStateOf<Int?>(null) }
        FilledTonalButton({
            synced = null
            action.run("Syncing backup hubs…", "Could not sync backup hubs.") {
                synced = controller.replicateSpaceToBackupHubs(space.id).getOrThrow()
                null
            }
        }, SheetControl, enabled = !action.busy) { Text("Sync backup hubs") }
        synced?.let {
            SheetHint(if (it == 1) "1 backup hub synced." else "$it backup hubs synced.")
            if (me != manifest.founderAccountHex) SheetHint("Messages that aren’t signed are only copied by the owner’s phone.")
        }
    }
    if (me == manifest.founderAccountHex) {
        SheetHint("Transfer ownership under Members before leaving this Space.")
        DeleteSpace(space, controller, action, close)
    } else {
        var silent by remember { mutableStateOf(false) }
        ConfirmSpaceAction("Leave Space", "You’ll need an invite to rejoin ${space.name}.", action) {
            action.run("Leaving…", "Could not leave this Space.") {
                controller.leaveSpace(space.id).onFailure { silent = it is SpaceHubSilentException }.getOrThrow()
                close()
                null
            }
        }
        if (silent) ForgetSpace(space, "Its server may still list you as a member and keep what you wrote.", controller, action, close)
    }
}

/** The phone only checks that a checkpoint is about these settings. Who signed it, and whether it was sent, is the hub's word. */
internal fun SpaceAnchorStatusInfo.checkpointLabel(manifest: SpaceManifestInfo): String {
    val checkpoint = anchor
    if (!matchesCurrentManifest || spaceId != manifest.spaceId || currentManifestRevision != manifest.manifestRevision ||
        checkpoint == null || !currentAnchorDigestHex.equals(checkpoint.anchorDigestHex, ignoreCase = true) ||
        !SpaceManifestVerifier.verifyAnchor(checkpoint, manifest)
    ) return "Not anchored at current revision yet"
    val status = checkpoint.quilDispatchStatus
    return when {
        status.startsWith("quil_broadcast_confirmed:") -> "Its server says: sent to Quilibrium"
        status == "quil_frame_ready" -> "Its server says: ready for Quilibrium (rev $currentManifestRevision)"
        else -> "Its server says: signed by an admin (rev $currentManifestRevision)"
    }
}

@Composable
private fun SpaceAnchor(space: BetaSpace, controller: HaydnBetaController, action: EditorAction, admin: Boolean) {
    if (space.manifest.channels.any { it.needsUpdate }) {
        // A checkpoint covers everything about each channel, also what this version doesn't know.
        SheetHint("This Space has a channel from a newer version. Update Haydn to check its anchor.")
        return
    }
    var refresh by remember { mutableIntStateOf(0) }
    val result by key(refresh) {
        produceState<Result<SpaceAnchorStatusInfo>?>(null) {
            value = controller.refreshSpaceAnchor(space.id)
        }
    }
    val status = result?.getOrNull()?.takeIf { it.spaceId == space.id }
    val manifest = space.manifest
    when {
        result == null -> SheetHint("Checking anchor…")
        status == null -> {
            SheetHint("Could not check the current anchor.")
            val saved = space.latestAnchor
            if (saved != null && SpaceManifestVerifier.verifyAnchor(saved, manifest)) {
                SheetHint("Last one from its server · rev ${saved.manifestRevision} · ${saved.anchorDigestHex.take(12)}")
            }
            TextButton({ refresh++ }, SheetControl, enabled = !action.busy) { Text("Try again") }
        }
        else -> {
            Text(status.checkpointLabel(manifest), style = MaterialTheme.typography.titleSmall)
            SheetHint("Manifest revision · ${status.currentManifestRevision}")
            SheetHint("Anchor digest · ${status.currentAnchorDigestHex.take(12)}")
            SheetHint("Quilibrium Dispatch topic · ${status.quilTopicHex.take(12)}")
            SheetHint("Bloom filter · ${status.quilBloomFilterHex.take(6)}")
        }
    }
    if (admin) {
        Button({
            action.run("Saving signed checkpoint…", "Could not save the signed checkpoint.") {
                controller.publishSpaceManifestAnchor(space.id).getOrThrow()
                refresh++
                null
            }
        }, SheetControl, enabled = result != null && !action.busy) { Text("Save signed checkpoint") }
    }
}

@Composable
private fun ChannelSettings(space: BetaSpace, initial: String?, access: SpaceAccess, controller: HaydnBetaController, action: EditorAction) {
    val channels = space.manifest.channels
    var selected by remember { mutableStateOf(initial ?: space.activeChannelId) }
    val channel = channels.find { it.channelId == selected } ?: channels.firstOrNull() ?: return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        channels.forEach { option ->
            FilterChip(channel.channelId == option.channelId, { selected = option.channelId },
                { Text("#${option.name}") }, Modifier.sizeIn(48.dp, 48.dp), enabled = !action.busy)
        }
    }
    if (!access.canManage(channel)) {
        SheetHint("Only an admin can change this channel.")
        return
    }
    val cid = channel.channelId
    key(cid, channel.name, channel.topic, channel.slowModeSecs) {
        val name = remember { TextFieldState(channel.name) }
        val topic = remember { TextFieldState(channel.topic) }
        var slow by remember { mutableIntStateOf(channel.slowModeSecs) }
        val title = name.text.toString().trim()
        val detail = topic.text.toString().trim()
        if (channel.needsUpdate) SheetHint(NEWER_CHANNEL) else {
            SheetTextField(name, "Channel name", singleLine = true, enabled = !action.busy)
            LimitedField(topic, "Topic", MAX_TOPIC, enabled = !action.busy)
        }
        if (channel.hostedText) {
            Text("Slow mode", style = MaterialTheme.typography.titleSmall)
            SheetHint("How long members wait between messages. Set 0s to turn it off.")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0, 5, 15, 60).forEach { seconds ->
                    FilterChip(slow == seconds, { slow = seconds }, { Text("${seconds}s") },
                        Modifier.sizeIn(48.dp, 48.dp), enabled = !action.busy)
                }
            }
        }
        val changed = title != channel.name || detail != channel.topic || slow != channel.slowModeSecs
        if (!channel.needsUpdate) Button({
            action.run("Saving…", "Could not update the channel.") {
                controller.updateSpaceChannel(space.id, cid, title, detail, slow).getOrThrow()
                "Channel settings saved."
            }
        }, SheetControl, enabled = changed && !action.busy && title.isShortName &&
            detail.characters <= MAX_TOPIC) { Text("Save channel") }
        if (cid != "general") {
            ConfirmSpaceAction("Delete channel", "Remove #${channel.name} from ${space.name} for everyone?", action) {
                action.run("Deleting…", "Could not delete the channel.") {
                    // This sheet can close as soon as the channel is gone.
                    withContext(NonCancellable) {
                        controller.deleteSpaceChannel(space.id, cid).getOrThrow()
                        val voice = controller.activeSpaceVoice.value
                        if (voice?.spaceId == space.id && voice.channelId == cid) controller.leaveSpaceVoice()
                    }
                    "Channel deleted."
                }
            }
        }
    }
}

@Composable
private fun CreateRole(space: BetaSpace, access: SpaceAccess, controller: HaydnBetaController, action: EditorAction) {
    val name = remember { TextFieldState() }
    val title = name.text.toString().trim()
    val id = title.lowercase().replace(Regex("\\s+"), "-")
    val valid = id.matches(Regex("[a-z0-9_-]+")) && title.isShortName && space.manifest.roles.none { it.roleId == id }
    var permissions by remember { mutableLongStateOf(0L) }
    SheetTextField(name, "New role name", enabled = !action.busy, singleLine = true,
        supportingText = { Text("Choose a unique name of up to 48 letters, numbers, spaces, hyphens or underscores.") })
    val basics = access.only(DEFAULT_MEMBER_PERMS)
    SheetHint(if (basics == DEFAULT_MEMBER_PERMS) "This role can read and post messages. Choose any extra permissions."
        else "You can only give this role what you can do yourself.")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((bit, label) in listOf(MANAGE_MESSAGES to "Manage messages", BAN_MEMBERS to "Moderate members",
            MANAGE_CHANNELS to "Manage channels")) {
            // Nobody can give away what they don't have.
            if (access.has(bit)) FilterChip(permissions and bit != 0L, { permissions = permissions xor bit }, { Text(label) },
                Modifier.sizeIn(48.dp, 48.dp), enabled = !action.busy)
        }
    }
    Button({
        action.run("Creating…", "Could not create the role.") {
            controller.upsertSpaceRole(space.id, SpaceRoleInfo(id, title, basics or permissions, position = 20)).getOrThrow()
            "Role created. Open Members to assign it."
        }
    }, SheetControl, enabled = valid && !action.busy) { Text("Create role") }
}
