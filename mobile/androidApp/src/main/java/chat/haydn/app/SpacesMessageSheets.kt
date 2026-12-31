package chat.haydn.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import chat.haydn.shared.*
import chat.haydn.ui.haydn.MessageBarActions

@Composable
internal fun EditSpaceMessage(
    space: BetaSpace, cid: String, controller: HaydnBetaController, action: EditorAction,
    feed: SpacesFeed, messageId: String?, close: () -> Unit,
) {
    val message = feed.messages.firstOrNull { it.id == messageId && !it.deleted }
    if (message == null || feed.actions == null) {
        SheetHint("This message is no longer available.")
        return
    }
    val field = remember { TextFieldState(message.body) }
    val text = field.text.toString().trim()
    SheetTextField(field, "Edit message", enabled = !action.busy)
    Button({
        action.run("Saving…", "Could not update this message. Check your connection and permissions.") {
            feed.edit(message, text)
            close()
            null
        }
    }, SheetControl, enabled = !action.busy && text != message.body && text.isNotEmpty()) {
        Text("Save changes")
    }
}

/** What the held message's bar offers: everyone can react, whoever may write can reply and edit, moderators can pin. */
@Composable
internal fun spaceMessageBar(
    space: BetaSpace?, cid: String?, me: String, controller: HaydnBetaController, feed: SpacesFeed,
    access: SpaceAccess, messageId: String?, dismiss: () -> Unit, forward: (BetaConversation?, BetaMessage) -> Unit,
    save: (messageId: String, name: String) -> Unit,
    edit: (String) -> Unit,
): MessageBarActions? {
    val context = LocalContext.current
    var deleting by remember(space?.id, cid) { mutableStateOf<String?>(null) }
    if (space == null || cid == null) return null
    deleting?.let { id ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete message?") },
            text = { Text("Everyone in the channel will see that this message was deleted.") },
            confirmButton = {
                TextButton({
                    deleting = null
                    feed.change("Could not delete the message.") { controller.deleteSpaceMessage(space.id, cid, id).getOrThrow() }
                }, Modifier.heightIn(min = 48.dp),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete") }
            },
            dismissButton = { TextButton({ deleting = null }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
        )
    }
    var reporting by remember(space.id, cid) { mutableStateOf<String?>(null) }
    reporting?.let { ReportMessage(space, cid, it, controller, feed) { reporting = null } }
    val message = feed.messages.firstOrNull { it.id == messageId && !it.deleted } ?: return null
    val hosted = space.supportsHostedText(cid)
    val moderate = hosted && access.messages
    val own = hosted && me.isNotBlank() && message.authorId == me
    val canWrite = feed.actions?.reply != null
    val file = feed.attached[message.place]
    return MessageBarActions(
        messageId = message.id,
        onDismiss = dismiss,
        onReact = { emoji -> feed.change("Could not update your reaction.") { feed.react(message, emoji) } },
        onReply = if (canWrite) ({ feed.reply(message) }) else null,
        onCopy = if (message.body.isBlank()) null else ({ copyMessage(context, message.body) }),
        onForward = file.let { attached ->
            if (attached != null) ({ forward(BetaConversation(attached.group, attached.group, "", ""), attached.message) })
            else ({ forward(null, BetaMessage("", fromMe = false, senderName = null, text = message.body, createdAtMs = 0L, timeLabel = "")) })
        },
        onSaveFile = file?.message?.fileName?.let { name -> { save(message.id, name) } },
        onEdit = if (own && canWrite && message.body.isNotBlank()) ({ edit(message.id) }) else null,
        pinned = message.pinned,
        onPin = if (moderate) ({
            feed.change("Could not update the pin.") {
                controller.toggleSpaceMessagePin(space.id, cid, message.id, !message.pinned).getOrThrow()
            }
        }) else null,
        onDelete = if (own || moderate) ({ deleting = message.id }) else null,
        // Moderators can act themselves.
        onReport = if (hosted && !own && !moderate) ({ reporting = message.id }) else null,
    )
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
            Text(message.summary)
            HorizontalDivider()
        }
    }
}

@Composable
internal fun ConfirmSpaceAction(label: String, detail: String, action: EditorAction, confirm: () -> Unit) =
    ConfirmSpaceAction(label, detail, emptyList(), action) { confirm() }

/** [also] can be done at the same time. All of it is off at first, and [confirm] gets what was chosen. */
@Composable
internal fun ConfirmSpaceAction(label: String, detail: String, also: List<String>, action: EditorAction, confirm: (Set<String>) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var chosen by remember(open) { mutableStateOf(emptySet<String>()) }
    TextButton({ open = true }, SheetControl, enabled = !action.busy,
        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(label) }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text("$label?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(detail)
                for (extra in also) Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(extra in chosen, role = Role.Checkbox) { chosen = if (it) chosen + extra else chosen - extra },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(extra in chosen, null)
                    Text(extra, Modifier.padding(start = 8.dp))
                }
            }
        },
        confirmButton = {
            TextButton({ val wanted = chosen; open = false; confirm(wanted) }, Modifier.heightIn(min = 48.dp), enabled = !action.busy) {
                Text(label)
            }
        },
        dismissButton = { TextButton({ open = false }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}
