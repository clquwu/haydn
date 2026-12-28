package chat.haydn.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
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
    val access = roster.access
    val bannedAccount = remember(space.id) { TextFieldState() }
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
                    MemberActions(space, member, access, access.canRemove(them), controller, action, bannedAccount)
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
    // An older hub doesn't say who is banned.
    if (access.members && page != null && banned == null) {
        val account = bannedAccount.text.toString().trim().lowercase()
        SheetTextField(bannedAccount, "Banned account ID", singleLine = true, enabled = !action.busy)
        OutlinedButton({
            action.run("Removing ban…", "Could not remove the ban. Check the account ID.") {
                controller.unbanSpaceMember(space.id, account).getOrThrow()
                bannedAccount.setTextAndPlaceCursorAtEnd("")
                "Ban removed."
            }
        }, SheetControl, enabled = !action.busy && account.matches(Regex("[0-9a-f]+"))) { Text("Unban member") }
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
    controller: HaydnBetaController, action: EditorAction, bannedAccount: TextFieldState,
) {
    val id = member.accountIdHex
    val who = "${member.displayName} at ${space.name}\n$id"
    if (canRemove) {
        val vaultNote = if (space.vaultConversationIdByChannel.isNotEmpty()) {
            "\n\nNote: Removing this member from the Space does not automatically remove them from linked " +
                "Private Vault chats. Remove them in those vault chats too if needed."
        } else ""
        ConfirmSpaceAction("Kick member", "Remove $who\nThey can rejoin with an invite.$vaultNote", action) {
            action.run("Removing…", "Could not remove this member.") {
                controller.kickSpaceMember(space.id, id).getOrThrow()
                "Member removed."
            }
        }
        ConfirmSpaceAction("Ban member", "Block $who\nThey cannot rejoin until you remove the ban.$vaultNote", action) {
            action.run("Banning…", "Could not ban this member.") {
                controller.banSpaceMember(space.id, id).getOrThrow()
                bannedAccount.setTextAndPlaceCursorAtEnd(id)
                "Member banned."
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
