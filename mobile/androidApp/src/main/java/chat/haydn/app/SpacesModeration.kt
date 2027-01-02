package chat.haydn.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chat.haydn.shared.*

@Composable
internal fun SpaceMembers(
    space: BetaSpace, me: String, controller: HaydnBetaController, action: EditorAction, roster: SpaceRoster,
    desk: SpaceDeskState?,
) {
    var cursors by remember(roster) { mutableStateOf(listOf(0)) }
    val cursor = cursors.last()
    val result = if (cursor == 0) roster.firstPage else key(roster, cursor) {
        val next by produceState<Result<SpaceMembersPage>?>(null) {
            value = controller.spaceMembers(space.id, cursor)
        }
        next
    }
    val page = result?.getOrNull()
    if (result?.isFailure == true) SheetHint("Could not load members.") else if (page == null) SheetHint("Loading members…")
    else if (cursor == 0 && roster.refreshFailed) SheetHint("Couldn’t refresh the member list.")
    val access = roster.access
    page?.members?.forEach { member ->
        val id = member.accountIdHex
        val roles = member.roleIds.joinToString(" · ") { rid ->
            space.manifest.roles.find { it.roleId == rid }?.name ?: rid
        }
        val them = space.manifest.accessOf(member)
        if (id != me && !them.owner && (access.canRemove(them) || access.canChangeRolesOf(them) || access.owner)) {
            key(id) {
                ExpandableRow(member.displayName, Icons.Rounded.Person, roles) {
                    SelectionContainer { SheetHint(id) }
                    if (access.canChangeRolesOf(them)) AssignRoles(space, member, access, controller, action)
                    if (desk != null && access.canRemove(them)) Timeout(member, desk, action)
                    MemberActions(space, member, access, access.canRemove(them), controller, action)
                }
            }
        } else {
            Text(member.displayName)
            SheetHint(roles)
        }
    }
    FlowRow {
        if (cursors.size > 1) TextButton({ cursors = cursors.dropLast(1) }, Modifier.sizeIn(48.dp, 48.dp),
            enabled = !action.busy) { Text("Previous members") }
        page?.nextCursor?.takeIf { it > cursor }?.let { next ->
            TextButton({ cursors = cursors + next }, Modifier.sizeIn(48.dp, 48.dp),
                enabled = !action.busy) { Text("More members") }
        }
    }
    val banned = roster.firstPage?.getOrNull()?.banned
    if (access.members && !banned.isNullOrEmpty()) {
        Text("Banned", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
        banned.forEach { member ->
            key(member.accountIdHex) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(member.displayName, Modifier.weight(1f))
                    TextButton({
                        action.run("Removing ban…", "Could not remove the ban.") {
                            controller.unbanSpaceMember(space.id, member.accountIdHex).getOrThrow()
                            "Ban removed."
                        }
                    }, Modifier.heightIn(min = 48.dp).semantics { contentDescription = "Unban ${member.displayName}" },
                        enabled = !action.busy) { Text("Unban") }
                }
            }
        }
    }
}

@Composable
private fun AssignRoles(
    space: BetaSpace, member: SpaceMemberInfo, access: SpaceAccess, controller: HaydnBetaController, action: EditorAction,
) {
    val assigned = member.roleIds.toSet()
    var selected by remember(assigned) { mutableStateOf(assigned) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        space.manifest.roles.filterNot { it.roleId == "owner" }.forEach { role ->
            val id = role.roleId
            FilterChip(id in selected, {
                selected = if (id in selected) selected - id else selected + id
            }, { Text(role.name) }, Modifier.sizeIn(48.dp, 48.dp), enabled = !action.busy && access.canGive(role))
        }
    }
    if (space.manifest.roles.any { it.roleId != "owner" && !access.canGive(it) }) SheetHint("You can only give or take roles that can do no more than you.")
    Button({
        action.run("Saving…", "Could not assign roles.") {
            controller.assignSpaceMemberRoles(space.id, member.accountIdHex, selected.toList()).getOrThrow()
            "Roles saved."
        }
    }, SheetControl, enabled = !action.busy && assigned != selected && selected.isNotEmpty()) { Text("Save roles") }
}

@Composable
private fun MemberActions(
    space: BetaSpace, member: SpaceMemberInfo, access: SpaceAccess, canRemove: Boolean,
    controller: HaydnBetaController, action: EditorAction,
) {
    val id = member.accountIdHex
    val who = "${member.displayName} at ${space.name}\n$id"
    if (canRemove) {
        val vaultNote = if (space.manifest.channels.any { it.privacyTier == SpaceChannelPrivacyTier.PRIVATE_VAULT }) {
            "\nPrivate vaults are separate. If they are in one, whoever made it has to remove them there."
        } else ""
        ConfirmSpaceAction("Kick member", "Remove $who\nThey can rejoin with an invite.$vaultNote", action) {
            action.run("Removing…", "Could not remove this member.") {
                controller.kickSpaceMember(space.id, id).getOrThrow()
                "Member removed."
            }
        }
        val files = "Delete their photos and files too. Pinned ones stay."
        val invites = "End all invites and make a new link."
        ConfirmSpaceAction("Ban member", "Block $who\nThis account can’t rejoin until you remove the ban. With an invite, the same person can come back with a new account.$vaultNote",
            listOfNotNull(files.takeIf { access.messages }, invites.takeIf { access.channels }), action) { chosen ->
            action.run("Banning…", "Could not ban this member.") {
                controller.banSpaceMember(space.id, id, files in chosen).getOrThrow()
                when {
                    invites !in chosen -> "Member banned."
                    controller.replaceSpaceInvites(space.id).isSuccess -> "Member banned, and the old invites don’t work any more."
                    else -> "Member banned. Could not end all invites. Try it again under Invite people."
                }
            }
        }
    }
    if (access.owner) {
        ConfirmSpaceAction("Transfer ownership", "Make ${member.displayName} the owner of ${space.name}? " +
            "Only the new owner can transfer it back.\n$id", action) {
            action.run("Transferring…", "Could not transfer ownership.") {
                controller.transferSpaceOwner(space.id, id).getOrThrow()
                "Ownership transferred."
            }
        }
    }
}
