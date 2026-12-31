@file:OptIn(ExperimentalMaterial3Api::class)

package chat.haydn.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.PersonRemove
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import chat.haydn.shared.DisappearingMessages
import chat.haydn.shared.GroupMember
import chat.haydn.ui.haydn.DeviceChangedCard
import chat.haydn.ui.model.DeliveryState
import chat.haydn.ui.model.HaydnFixture
import chat.haydn.ui.model.TrustState
import chat.haydn.ui.variants.codex.Monogram

/** What can be done in a group. The first ones are null for everybody who didn't make it. */
internal class GroupActions(
    val members: List<GroupMember>,
    val onAdd: (() -> Unit)?,
    val onRename: (() -> Unit)?,
    val onRemove: ((GroupMember) -> Unit)?,
    /** Null once nothing can be written any more. */
    val onLeave: (() -> Unit)?,
)

private fun deleteButton(chat: HaydnFixture) = if (chat.isNotes) "Delete all notes" else if (chat.groupMemberNames != null) "Delete group" else "Delete chat"

/** Says what happens elsewhere, and that it takes a while there. */
internal fun deleteQuestion(chat: HaydnFixture, group: GroupActions?): String {
    val name = chat.activeConversationTitle
    val now = "It goes from this phone now, and from your backup usually within 8 hours. If you restore before that, it can come back."
    val waiting = if (chat.threadMessages.any { it.delivery == DeliveryState.WaitingForConnection || it.delivery == DeliveryState.WaitingForPhone }) " Messages that are still waiting won’t be sent." else ""
    return when {
        chat.isNotes -> "Your notes and their files go from this phone now, and from your backup usually within 8 hours."
        group?.onLeave != null && group.onAdd != null -> "This closes the group for everyone first. $now The others keep what they have.$waiting"
        group?.onLeave != null -> "You leave the group first, and the others see that. $now They keep what they have.$waiting"
        chat.groupMemberNames != null -> "$now The others keep what they have."
        else -> "$now What you sent already can still arrive, so the servers keep it for up to 14 days.$waiting $name keeps their copy and isn’t told. What they write here won’t reach you."
    }
}

@Composable
internal fun ChatInfoSheet(
    fixture: HaydnFixture,
    onDismiss: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
    onStartVideoCall: (() -> Unit)?,
    onNewChat: () -> Unit,
    muted: Boolean,
    onMute: ((Boolean) -> Unit)?,
    blocked: Boolean,
    /** Null in groups. */
    onBlock: ((Boolean) -> Unit)?,
    onArchive: (() -> Unit)?,
    onDelete: () -> Unit,
    disappearingSeconds: Int,
    onSetDisappearing: ((Int) -> Unit)?,
    /** Null in groups and before the other person has joined. */
    securityCode: String?,
    onCodeChecked: () -> Unit,
    /** Null for a chat between two people, and for a group of which only the messages were restored. */
    group: GroupActions? = null,
) {
    val name = fixture.activeConversationTitle
    var confirmBlock by remember { mutableStateOf(false) }
    var confirmLeave by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmRemove by remember { mutableStateOf<GroupMember?>(null) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Monogram(fixture.activeConversationInitials, account = fixture.activeAccount, modifier = Modifier.clearAndSetSemantics {})
                Column(Modifier.weight(1f)) {
                    Text(name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                    SheetHint(fixture.chatStatus)
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Rounded.Close, "Close chat info")
                }
            }
            if (fixture.isReplaced) {
                SheetHint("Your account was set up on another phone, and this one can only be read now.")
            } else if (fixture.activeConversationTrust is TrustState.KeyChanged) {
                DeviceChangedCard(name, onNewChat)
            } else if (!fixture.isEnrolling && !fixture.isReadOnlyArchive) {
                SheetHint(
                    if (fixture.isNotes) fixture.openingNote()
                    else "New messages are protected automatically.",
                )
            }
            val videoCall = onStartVideoCall.takeIf { fixture.groupMemberNames == null }
            if (onStartVoiceCall != null || videoCall != null) {
                SheetGroup("Calls") {
                    if (onStartVoiceCall != null) {
                        SheetRow("Audio call", Icons.Rounded.Call, onClick = onStartVoiceCall)
                    }
                    if (onStartVoiceCall != null && videoCall != null) SheetDivider()
                    if (videoCall != null) {
                        SheetRow("Video call", Icons.Rounded.Videocam, onClick = videoCall)
                    }
                }
            }
            if (onMute != null) {
                SheetGroup("Alerts") {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(muted, role = Role.Switch, onValueChange = onMute).padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Mute")
                            SheetHint("New messages don’t alert. Calls still ring.")
                        }
                        Switch(muted, onCheckedChange = null)
                    }
                }
            }
            if (group != null) SheetGroup("${group.members.size} people") {
                if (group.onAdd != null) {
                    SheetRow("Add people", Icons.Rounded.PersonAdd, onClick = group.onAdd)
                    SheetDivider()
                }
                if (group.onRename != null) {
                    SheetRow("Rename group", Icons.Rounded.Edit, onClick = group.onRename)
                    SheetDivider()
                }
                group.members.forEachIndexed { index, member ->
                    if (index > 0) SheetDivider()
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 16.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                            Text(if (member.isMe) "You" else member.name)
                            if (member.isOwner) SheetHint("Made this group")
                        }
                        if (group.onRemove != null && !member.isMe) IconButton(onClick = { confirmRemove = member }, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Rounded.PersonRemove, "Remove ${member.name}")
                        }
                    }
                }
            } else fixture.groupMemberNames?.let { names ->
                SheetGroup("Group members (${names.size})") {
                    names.forEachIndexed { index, member ->
                        if (index > 0) SheetDivider()
                        Text(member, Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                    }
                }
            }
            if (securityCode != null) {
                SheetGroup("Security code") {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SelectionContainer {
                            Text(
                                securityCode.split(' ').chunked(4).joinToString("\n") { it.joinToString("  ") },
                                style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace,
                            )
                        }
                        SheetHint("$name sees the same code in this chat’s info. Compare the two when you meet, or in another way you trust, but not in this chat. If they differ, somebody may be reading along. The code belongs to your two accounts, so it stays the same when one of you gets a new phone.")
                        when (val trust = fixture.activeConversationTrust) {
                            is TrustState.Verified -> SheetHint(if (trust.dateLabel.isEmpty()) "You checked this code." else "You checked this code on ${trust.dateLabel}.")
                            TrustState.Unverified -> OutlinedButton(onClick = onCodeChecked, modifier = SheetControl) { Text("The codes are the same") }
                            TrustState.NewPhone -> {
                                SheetHint("$name has a new phone since you checked this code. Ask $name in a call or in person if it’s really theirs. Somebody who has the 24 words of $name could use the account too.")
                                OutlinedButton(onClick = onCodeChecked, modifier = SheetControl) { Text("I asked, it’s really $name") }
                            }
                            is TrustState.KeyChanged -> Unit
                        }
                    }
                }
            }
            if (onSetDisappearing != null) {
                SheetGroup("Disappearing messages") {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DisappearingMessages.choices(disappearingSeconds).forEach { seconds ->
                                FilterChip(
                                    selected = seconds == disappearingSeconds,
                                    onClick = { onSetDisappearing(seconds) },
                                    label = { Text(DisappearingMessages.label(seconds)) },
                                )
                            }
                        }
                        SheetHint("New messages are deleted from every phone in this chat after this time. A phone that is off deletes them when Haydn next runs. Everyone here sees the change.")
                    }
                }
            }
            if (group?.onLeave != null) TextButton(
                onClick = { confirmLeave = true }, modifier = SheetControl,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(if (group.onAdd != null) "Close group for everyone" else "Leave group") }
            if (onArchive != null) {
                OutlinedButton(onClick = onArchive, modifier = SheetControl) {
                    Text("Archive this chat and stop sending here")
                }
            }
            if (onBlock != null) {
                if (blocked) OutlinedButton(onClick = { onBlock(false) }, modifier = SheetControl) { Text("Unblock $name") }
                else TextButton(
                    onClick = { confirmBlock = true }, modifier = SheetControl,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("Block $name") }
            }
            TextButton(
                onClick = { confirmDelete = true }, modifier = SheetControl,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(deleteButton(fixture)) }
        }
    }
    if (confirmLeave && group?.onLeave != null) AlertDialog(
        onDismissRequest = { confirmLeave = false },
        title = { Text(if (group.onAdd != null) "Close $name?" else "Leave $name?") },
        text = {
            Text(
                if (group.onAdd != null) "Nobody can write here any more. Everyone keeps what was written."
                else "You keep what was written, but get nothing new. The others see that you left.",
            )
        },
        confirmButton = {
            TextButton(
                { confirmLeave = false; group.onLeave.invoke() }, Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(if (group.onAdd != null) "Close" else "Leave") }
        },
        dismissButton = { TextButton({ confirmLeave = false }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text(if (fixture.isNotes) "Delete your notes?" else if (fixture.groupMemberNames != null) "Delete $name?" else "Delete the chat with $name?") },
        text = { Text(deleteQuestion(fixture, group)) },
        confirmButton = {
            TextButton(
                { confirmDelete = false; onDelete() }, Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("Delete") }
        },
        dismissButton = { TextButton({ confirmDelete = false }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
    confirmRemove?.let { member ->
        AlertDialog(
            onDismissRequest = { confirmRemove = null },
            title = { Text("Remove ${member.name}?") },
            text = { Text("${member.name} can’t read anything that is written after this. What they have already stays on their phone.") },
            confirmButton = {
                TextButton(
                    { confirmRemove = null; group?.onRemove?.invoke(member) }, Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("Remove") }
            },
            dismissButton = { TextButton({ confirmRemove = null }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
        )
    }
    if (confirmBlock && onBlock != null) AlertDialog(
        onDismissRequest = { confirmBlock = false },
        title = { Text("Block $name?") },
        text = { Text("Messages, calls and requests from $name don’t reach you any more, and this chat becomes read-only. In groups you’re both in, you no longer see what they write, but they can still read what you write. $name isn’t told.") },
        confirmButton = {
            TextButton(
                { confirmBlock = false; onBlock(true) }, Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("Block") }
        },
        dismissButton = { TextButton({ confirmBlock = false }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}
