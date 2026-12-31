package chat.haydn.app

import chat.haydn.shared.isNotes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaTrustStatus
import chat.haydn.shared.DisplayNamePolicy
import chat.haydn.shared.GroupBoxFormat
import chat.haydn.shared.HaydnAppState

internal fun HaydnAppState.groupContacts(): List<BetaConversation> = conversations.filter {
    it.isLocalCoppiceBacked && !it.isNotes && !it.isGroup && !it.isReadOnlyArchive && !it.isLocked &&
        it.trustStatus != BetaTrustStatus.KEY_CHANGED && it.peerAccountIdHex != meAccountIdHex
}.distinctBy { it.peerAccountIdHex }.sortedBy { it.title.lowercase() }

/** What whoever made a group can change in it. */
internal enum class GroupSheet { ADD, RENAME }

/** With the user. */
internal const val MOST_IN_GROUP = GroupBoxFormat.MAX_MEMBERS

internal fun canCreateGroup(title: String, selectedCount: Int) =
    title.isNotBlank() && DisplayNamePolicy.fits(title.trim()) && selectedCount in 1 until MOST_IN_GROUP

@Composable
internal fun NewGroupSheet(
    state: HaydnAppState,
    progress: String?,
    error: String?,
    onDismiss: () -> Unit,
    onCreate: (String, List<String>) -> Unit,
) {
    val name = remember { TextFieldState() }
    val title = name.text.toString().trim()
    val busy = progress != null
    EditorSheet("New group", busy, onDismiss) {
        SheetTextField(
            state = name, label = "Group name", singleLine = true, enabled = !busy,
            isError = !DisplayNamePolicy.fits(title),
            supportingText = { Text(if (DisplayNamePolicy.fits(title)) "Shown to everyone in the group" else "This name is too long. Try a shorter one.") },
        )
        val ids = GroupContactPicker(state, busy)
        InlineFeedback(progress ?: error, isError = !busy, loading = busy)
        Button(
            onClick = { onCreate(title, ids) },
            enabled = !busy && canCreateGroup(title, ids.size),
            modifier = SheetControl,
        ) { Text("Create group") }
    }
}

@Composable
internal fun GroupContactPicker(state: HaydnAppState, busy: Boolean, alreadyIn: List<String> = listOf(state.meAccountIdHex)): List<String> {
    val contacts = remember(state.conversations, state.meAccountIdHex, alreadyIn) { state.groupContacts().filter { it.peerAccountIdHex !in alreadyIn } }
    val room = MOST_IN_GROUP - alreadyIn.size
    var selected by remember { mutableStateOf(emptySet<String>()) }
    // A chat can be archived or paused while the picker is open.
    val availableIds = remember(contacts) { contacts.mapTo(mutableSetOf()) { it.id } }
    val ids = selected.filter { it in availableIds }
    LaunchedEffect(availableIds) { selected = selected.intersect(availableIds) }
    if (contacts.isEmpty()) {
        SheetHint(if (alreadyIn.size > 1) "Everyone you have a chat with is in this group." else "Start a chat with someone first. You can add them once their chat is ready.")
    } else {
        SheetGroup(if (ids.isEmpty()) "Choose contacts" else "${ids.size} selected") {
            contacts.forEachIndexed { index, contact ->
                if (index != 0) SheetDivider()
                val checked = contact.id in ids
                val enabled = !busy && (checked || ids.size < room)
                Row(
                    SheetControl.toggleable(checked, enabled, Role.Checkbox) { add ->
                        if (!add) selected = selected - contact.id
                        else if (selected.size < room) selected = selected + contact.id
                    }.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Checkbox(checked, onCheckedChange = null, enabled = enabled)
                    Text(contact.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                }
            }
        }
    }
    return ids
}

@Composable
internal fun AddToGroupSheet(state: HaydnAppState, group: BetaConversation, progress: String?, error: String?, onDismiss: () -> Unit, onAdd: (List<String>) -> Unit) {
    val busy = progress != null
    val alreadyIn = remember(group.groupMembers) { group.groupMembers.map { it.account } }
    EditorSheet("Add people", busy, onDismiss) {
        SheetHint("They see what is written from now on, not what was before.")
        val ids = GroupContactPicker(state, busy, alreadyIn)
        InlineFeedback(progress ?: error, isError = !busy, loading = busy)
        Button(onClick = { onAdd(ids) }, enabled = !busy && ids.isNotEmpty(), modifier = SheetControl) { Text("Add") }
    }
}

@Composable
internal fun RenameGroupSheet(group: BetaConversation, progress: String?, error: String?, onDismiss: () -> Unit, onRename: (String) -> Unit) {
    val name = remember { TextFieldState(group.title) }
    val title = name.text.toString().trim()
    val busy = progress != null
    EditorSheet("Rename group", busy, onDismiss) {
        SheetTextField(
            state = name, label = "Group name", singleLine = true, enabled = !busy, isError = !DisplayNamePolicy.fits(title),
            supportingText = { Text(if (DisplayNamePolicy.fits(title)) "Shown to everyone in the group" else "This name is too long. Try a shorter one.") },
        )
        InlineFeedback(progress ?: error, isError = !busy, loading = busy)
        Button(onClick = { onRename(title) }, enabled = !busy && canCreateGroup(title, 1), modifier = SheetControl) { Text("Save") }
    }
}
