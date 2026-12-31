package chat.haydn.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import chat.haydn.shared.*
import chat.haydn.ui.haydn.rememberNow
import chat.haydn.ui.haydn.rememberZone
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.util.UUID

@Composable
internal fun SpaceManagement(
    space: BetaSpace, me: String, controller: HaydnBetaController, action: EditorAction,
    roster: SpaceRoster, channelId: String?, desk: SpaceDeskState?, close: () -> Unit,
) {
    val access = roster.access
    val manifest = space.manifest
    if (access.admin) {
        ExpandableRow("Name and icon", Icons.Rounded.Edit) { SpaceLook(space, controller, action) }
        ExpandableRow("Files from new members", Icons.Rounded.Schedule, waitLabel(space.manifest.newMembersWaitHours)) { WaitForFiles(space, controller, action) }
    }
    if (access.channels) {
        ExpandableRow("Order and categories", Icons.Rounded.SwapVert) { SortChannels(space, controller, action) }
        ExpandableRow("Channel settings", Icons.Rounded.Tune) {
            ChannelSettings(space, channelId, access, controller, action)
        }
    }
    ExpandableRow("Roles", Icons.Rounded.Badge,
        manifest.roles.sortedByDescending { it.position }.joinToString(" · ") { it.name }) {
        if (access.roles) {
            SheetHint("Assign roles under Members.")
            Roles(space, access, controller, action)
        } else manifest.roles.forEach { Text(it.name) }
    }
    ExpandableRow("Members", Icons.Rounded.Group, "${manifest.memberCount} in this Space") {
        SpaceMembers(space, me, controller, action, roster, desk)
    }
    if (desk != null && (access.messages || access.members)) {
        Reports(space, desk, access, action)
        ModerationLog(space, desk)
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
    if (me == manifest.founderAccountHex) {
        SheetHint("Transfer ownership under Members before leaving this Space.")
        DeleteSpace(space, controller, action, close)
    } else {
        var silent by remember { mutableStateOf(false) }
        ConfirmSpaceAction("Leave Space", "You’ll need an invite to rejoin ${space.name}." +
            if (space.manifest.channels.any { it.privacyTier == SpaceChannelPrivacyTier.PRIVATE_VAULT }) " You also leave its private vaults, except those you made." else "", action) {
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
        channels.filter(access::lists).forEach { option ->
            FilterChip(channel.channelId == option.channelId, { selected = option.channelId },
                { Text("#${option.name}") }, Modifier.sizeIn(48.dp, 48.dp), enabled = !action.busy)
        }
    }
    if (!access.canManage(channel)) {
        SheetHint("Only an admin can change this channel.")
        return
    }
    val cid = channel.channelId
    key(cid) {
        val name = rememberTextDraft(channel.name)
        val topic = rememberTextDraft(channel.topic)
        var slow by rememberDraft(channel.slowModeSecs)
        var send by rememberDraft(channel.minSendPerm or SEND)
        var only by rememberDraft(channel.onlyRoles.toSet())
        var keep by rememberDraft(channel.keepFilesDays)
        val title = name.text.toString().trim()
        val detail = topic.text.toString().trim()
        if (channel.needsUpdate) SheetHint(NEWER_CHANNEL) else {
            SheetTextField(name, "Channel name", singleLine = true, enabled = !action.busy)
            LimitedField(topic, "Topic", MAX_TOPIC, enabled = !action.busy)
        }
        if (channel.hostedText) {
            Text("Who can post", style = MaterialTheme.typography.titleSmall)
            SheetHint("Moderators are those whose role can manage channels. Everyone in the Space can still read and react.")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // Nobody shuts themselves out by mistake.
                PostingRule.entries.filter { access.has(it.needs) }.forEach { rule ->
                    FilterChip(PostingRule.of(send) == rule, { send = rule.needs }, { Text(rule.label) },
                        Modifier.sizeIn(48.dp, 48.dp), enabled = !action.busy)
                }
            }
            Text("Slow mode", style = MaterialTheme.typography.titleSmall)
            SheetHint("How long members wait between messages. Off lets them post at any time.")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0, 5, 15, 60, 300, 900, 3600).forEach { seconds ->
                    FilterChip(slow == seconds, { slow = seconds }, { Text(slowModeLabel(seconds)) },
                        Modifier.sizeIn(48.dp, 48.dp), enabled = !action.busy)
                }
            }
            Text("How long files stay", style = MaterialTheme.typography.titleSmall)
            val kept = channel.keptDays(rememberNow())
            SheetHint(keepFilesHint(keep))
            if (kept != channel.keepFilesDays) {
                SheetHint("Until ${momentOf(channel.keepFilesFromMs, rememberZone())} it is still “${keepFilesLabel(kept)}”. Nothing is deleted before that.")
                TextButton({
                    action.run("Saving…", "Could not update the channel.") {
                        controller.updateSpaceChannel(space.id, cid, keepFilesDays = kept).getOrThrow()
                        "Files here stay as long as before."
                    }
                }, SheetControl, enabled = !action.busy) { Text("Undo the shorter time") }
            } else if (isShorterForFiles(kept, keep)) SheetHint("A shorter time starts 24 hours after you save it. Until then you can undo it here.")
            if (!access.admin) SheetHint("Only admins can make this time shorter.")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(1, 7, 30, 365, 0, FILES_FOREVER).forEach { days ->
                    FilterChip(keep == days, { keep = days }, { Text(keepFilesLabel(days)) }, Modifier.sizeIn(48.dp, 48.dp),
                        enabled = !action.busy && (access.admin || days == channel.keepFilesDays || !isShorterForFiles(kept, days)))
                }
            }
        }
        if (canLimit(channel.channelId, channel.privacyTier) && !channel.needsUpdate) WhoGetsIn(space.manifest, only, access, action) { only = it }
        val changed = only != channel.onlyRoles.toSet() || title != channel.name || detail != channel.topic || slow != channel.slowModeSecs ||
            send != channel.minSendPerm or SEND || keep != channel.keepFilesDays
        if (!channel.needsUpdate) Button({
            action.run("Saving…", "Could not update the channel.") {
                controller.updateSpaceChannel(space.id, cid, title, detail, slow, send.takeIf { it != channel.minSendPerm or SEND },
                    only.toList().takeIf { only != channel.onlyRoles.toSet() }, keep.takeIf { it != channel.keepFilesDays }).getOrThrow()
                "Channel settings saved."
            }
        }, SheetControl, enabled = changed && !action.busy && title.isShortName &&
            detail.characters <= MAX_TOPIC && access.canLimitTo(only.toList())) { Text("Save channel") }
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

private fun waitLabel(hours: Int) = if (hours == 0) "Off" else lengthOf(hours * 3_600L)

@Composable
private fun WaitForFiles(space: BetaSpace, controller: HaydnBetaController, action: EditorAction) {
    val now = space.manifest.newMembersWaitHours
    SheetHint("How long somebody who joins has to wait before they can send photos and files. They can write at once. Moderators never wait.")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(0, 1, 24, 72, 168).forEach { hours ->
            FilterChip(hours == now, {
                if (hours != now) action.run("Saving…", "Could not change this Space.") {
                    controller.updateSpace(space.id, newMembersWaitHours = hours).getOrThrow()
                    "Saved."
                }
            }, { Text(waitLabel(hours)) }, Modifier.sizeIn(48.dp, 48.dp), enabled = !action.busy)
        }
    }
}

internal fun keepFilesLabel(days: Int) = when (days) {
    0 -> "Automatic"
    1 -> "1 day"
    365 -> "1 year"
    FILES_FOREVER -> "Forever"
    else -> "$days days"
}

internal fun keepFilesHint(days: Int) = when (days) {
    0 -> "Until the Space is full. Then the channel with the most files loses its oldest ones first. Messages and pinned posts always stay."
    FILES_FOREVER -> "Photos and files here never make room for new ones. One person can use a tenth of the Space’s room this way, admins as much as they want."
    else -> "Older photos and files are deleted for everyone, also those that are here now. Messages and pinned posts always stay."
}

internal fun slowModeLabel(seconds: Int) = when {
    seconds == 0 -> "Off"
    seconds < 60 -> "$seconds s"
    seconds == 60 -> "1 min"
    seconds < 3600 -> "${seconds / 60} min"
    else -> "1 hour"
}

/** Everybody new arrives in "general", and a vault has its own members. */
internal fun canLimit(channelId: String, tier: SpaceChannelPrivacyTier) = channelId != "general" && tier != SpaceChannelPrivacyTier.PRIVATE_VAULT

/** [only] are the roles that get in, or none for everybody. */
@Composable
internal fun WhoGetsIn(manifest: SpaceManifestInfo, only: Set<String>, access: SpaceAccess, action: EditorAction, change: (Set<String>) -> Unit) {
    // Everybody has the member role, or lost it for another one.
    val roles = manifest.roles.filter { it.roleId != "owner" && it.roleId != "member" }.sortedByDescending { it.position }
    Text("Who gets in", style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(only.isEmpty(), { change(emptySet()) }, { Text("Everyone here") }, Modifier.sizeIn(48.dp, 48.dp), enabled = !action.busy)
        roles.forEach { role ->
            FilterChip(role.roleId in only, { change((only - "owner").let { if (role.roleId in it) it - role.roleId else it + role.roleId }) },
                { Text(role.name) }, Modifier.sizeIn(48.dp, 48.dp), enabled = !action.busy)
        }
    }
    SheetHint(when {
        !access.canLimitTo(only.toList()) -> "Choose a role that you have too, or you would shut yourself out."
        only.isEmpty() && roles.isEmpty() -> "Create a role first to keep a channel for some people only."
        only.isEmpty() -> "Everybody in this Space. Choose roles to keep it for some people only."
        only == setOf("owner") -> "Only admins, because the role that could get in was deleted."
        else -> "Only people with these roles, and admins. It isn’t in the list for others, but its name is no secret, and the server can still read it."
    })
}

/** What somebody is changing. It follows what is [saved], for example by another admin, until they change it themselves. */
@Composable
private fun <T> rememberDraft(saved: T): MutableState<T> {
    val draft = remember { mutableStateOf(saved) }
    FollowSaved(saved, { draft.value }) { draft.value = it }
    return draft
}

@Composable
internal fun rememberTextDraft(saved: String): TextFieldState {
    val draft = remember { TextFieldState(saved) }
    FollowSaved(saved, { draft.text.toString() }, draft::setTextAndPlaceCursorAtEnd)
    return draft
}

@Composable
private fun <T> FollowSaved(saved: T, draft: () -> T, set: (T) -> Unit) {
    var before by remember { mutableStateOf(saved) }
    LaunchedEffect(saved) {
        if (draft() == before) set(saved)
        before = saved
    }
}

/** What a hub asks for before somebody may post in a channel. */
internal enum class PostingRule(val label: String, val needs: Long) {
    EVERYONE("Everyone", SEND), MODERATORS("Moderators", SEND or MANAGE_CHANNELS), ADMINS("Admins", SEND or ADMIN);

    companion object {
        /** Null for a rule that this version doesn't know. */
        fun of(minSendPerm: Long) = entries.find { it.needs == minSendPerm or SEND }
    }
}

/** The ones to choose from for a role. It keeps any other that it has. */
private val rolePermissions = listOf(MANAGE_MESSAGES to "Manage messages", BAN_MEMBERS to "Moderate members", MANAGE_CHANNELS to "Manage channels",
    MANAGE_ROLES to "Manage roles", ADMIN to "Admin")

@Composable
private fun Roles(space: BetaSpace, access: SpaceAccess, controller: HaydnBetaController, action: EditorAction) {
    val roles = space.manifest.roles.filter { it.roleId != "owner" }.sortedByDescending { it.position }
    var selected by remember { mutableStateOf<String?>(null) }
    val role = roles.find { it.roleId == selected }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(role == null, { selected = null }, { Text("New role") }, Modifier.sizeIn(48.dp, 48.dp), enabled = !action.busy)
        roles.forEach { option ->
            FilterChip(role == option, { selected = option.roleId }, { Text(option.name) }, Modifier.sizeIn(48.dp, 48.dp), enabled = !action.busy)
        }
    }
    if (role != null && !access.canGive(role)) SheetHint("You can only change roles that can do no more than you.")
    else key(role?.roleId) { RoleEditor(space, role, access, controller, action, created = { selected = it }) }
}

@Composable
private fun RoleEditor(
    space: BetaSpace, role: SpaceRoleInfo?, access: SpaceAccess, controller: HaydnBetaController, action: EditorAction, created: (String) -> Unit,
) {
    val name = rememberTextDraft(role?.name.orEmpty())
    val title = name.text.toString().trim()
    // Not made from the name: whoever had a deleted role must not get a new one that is called the same.
    val id = remember { role?.roleId ?: UUID.randomUUID().toString() }
    val taken = space.manifest.roles.any { it.roleId != id && it.name.equals(title, ignoreCase = true) }
    val basics = access.only(DEFAULT_MEMBER_PERMS)
    var permissions by rememberDraft(role?.permissions ?: basics)
    SheetTextField(name, if (role == null) "New role name" else "Role name", enabled = !action.busy, singleLine = true, isError = taken,
        supportingText = { Text(if (taken) "Another role has this name." else "Up to 48 characters.") })
    SheetHint(when {
        role?.roleId == "member" -> "Everyone who joins gets this role."
        role != null -> "Changes count for everyone who has this role."
        basics == DEFAULT_MEMBER_PERMS -> "This role can read and post messages. Choose any extra permissions."
        else -> "You can only give this role what you can do yourself."
    })
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((bit, label) in rolePermissions) {
            // Nobody can give away what they don't have.
            if (access.has(bit) && (bit != ADMIN || access.owner)) FilterChip(permissions and bit != 0L, {
                // An admin can do all of it.
                permissions = if (bit == ADMIN && permissions and ADMIN == 0L) permissions or EVERYTHING else permissions xor bit
            }, { Text(label) },
                Modifier.sizeIn(48.dp, 48.dp), enabled = !action.busy)
        }
    }
    when {
        permissions and ADMIN != 0L -> SheetHint("Admins can change everything here and get into every channel. Only you can make somebody an admin, or delete this Space.")
        permissions and MANAGE_ROLES != 0L -> SheetHint("They can give others any role that can do no more than they can.")
    }
    val changed = role == null || title != role.name || permissions != role.permissions
    Button({
        val saved = SpaceRoleInfo(id, title, permissions, role?.position ?: 20)
        if (role == null) action.run("Creating…", "Could not create the role.") {
            controller.upsertSpaceRole(space.id, saved).getOrThrow()
            // Otherwise the next new one would replace it.
            created(id)
            "Role created. Open Members to assign it."
        } else action.run("Saving…", "Could not save the role.") {
            controller.upsertSpaceRole(space.id, saved).getOrThrow()
            "Role saved."
        }
    }, SheetControl, enabled = changed && !taken && title.isShortName && !action.busy) { Text(if (role == null) "Create role" else "Save role") }
    if (role != null && role.roleId != "member") {
        ConfirmSpaceAction("Delete role", "Everyone who has ${role.name} loses it and what it allows.", action) {
            action.run("Deleting…", "Could not delete the role.") {
                controller.deleteSpaceRole(space.id, id).getOrThrow()
                "Role deleted."
            }
        }
    }
}
