package chat.haydn.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.haydn.shared.*

@Composable
internal fun MessageActions(
    space: BetaSpace, cid: String, me: String, controller: HaydnBetaController, action: EditorAction,
    feed: SpacesFeed, messageId: String?, access: SpaceAccess, close: () -> Unit,
) {
    val message = feed.messages.firstOrNull { it.id == messageId && !it.deleted }
    if (message == null || feed.actions == null) {
        SheetHint("This message is no longer available.")
        return
    }
    fun update(work: suspend () -> Unit) {
        action.run("Saving…", "Could not update this message. Check your connection and permissions.") {
            work()
            close()
            null
        }
    }
    val sid = space.id
    val hosted = space.supportsHostedText(cid)
    val moderate = hosted && access.messages
    val own = hosted && me.isNotBlank() && message.authorId == me
    var editing by remember { mutableStateOf(false) }
    if (!editing) QuickReactions(enabled = !action.busy) { emoji -> update { feed.react(message, emoji) } }
    Text(message.author, style = MaterialTheme.typography.titleMedium)
    if (editing && own) {
        val field = remember { TextFieldState(message.body) }
        val text = field.text.toString().trim()
        SheetTextField(field, "Edit message", enabled = !action.busy)
        Button({
            update { controller.editSpaceMessage(sid, cid, message.id, text).getOrThrow() }
        }, SheetControl, enabled = !action.busy && text != message.body && text.encodeToByteArray().size in 1..8192) {
            Text("Save changes")
        }
        return
    }
    Text(message.body, maxLines = 3, overflow = TextOverflow.Ellipsis)
    FilledTonalButton({ feed.reply(message); close() }, SheetControl, enabled = !action.busy && !feed.sending) {
        Text("Reply")
    }
    if (own) {
        OutlinedButton({ editing = true }, SheetControl, enabled = !action.busy) { Text("Edit") }
    }
    if (moderate) {
        OutlinedButton({
            update { controller.toggleSpaceMessagePin(sid, cid, message.id, !message.pinned).getOrThrow() }
        }, SheetControl, enabled = !action.busy) { Text(if (message.pinned) "Unpin" else "Pin") }
    }
    if (own || moderate) {
        ConfirmSpaceAction("Delete message", "Everyone in the channel will see that this message was deleted.", action) {
            update { controller.deleteSpaceMessage(sid, cid, message.id).getOrThrow() }
        }
    }
}

@Composable
internal fun PinnedMessages(space: BetaSpace, cid: String, controller: HaydnBetaController) {
    val result by produceState<Result<List<SpaceMessageInfo>>?>(null, space.id, cid) {
        value = controller.fetchSpacePinnedMessages(space.id, cid)
    }
    val pins = space.hostedEvents(cid, result?.getOrNull().orEmpty()).filterNot { it.deleted }
    when {
        result == null -> SheetHint("Loading pinned messages…")
        result?.isFailure == true -> SheetHint("Could not load pinned messages.")
        pins.isEmpty() -> SheetHint("No pinned messages yet.")
        else -> pins.forEach { event ->
            val message = event.toMessage(space.manifest)
            SheetHint("${message.author} · ${message.time}")
            Text(message.body)
            HorizontalDivider()
        }
    }
}

@Composable
internal fun ConfirmSpaceAction(label: String, detail: String, action: EditorAction, confirm: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    TextButton({ open = true }, SheetControl, enabled = !action.busy,
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(label) }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("$label?") },
        text = { Text(detail) },
        confirmButton = {
            TextButton({ open = false; confirm() }, Modifier.heightIn(min = 48.dp), enabled = !action.busy) {
                Text(label)
            }
        },
        dismissButton = { TextButton({ open = false }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}
