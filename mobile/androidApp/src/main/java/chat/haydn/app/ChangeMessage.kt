package chat.haydn.app

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.HaydnErrorCopy
import chat.haydn.shared.HaydnEvent
import kotlinx.coroutines.launch

/** Another text for one of the user's own messages. [message] is null once it is gone. */
@Composable
internal fun EditMessageSheet(message: BetaMessage?, onlyMine: Boolean, onDismiss: () -> Unit, save: suspend (String) -> Result<Unit>) {
    if (message == null) {
        LaunchedEffect(Unit) { onDismiss() }
        return
    }
    val scope = rememberCoroutineScope()
    val field = remember(message.eventIdHex) { TextFieldState(message.text.orEmpty()) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val text = field.text.toString().trim()
    val tooLong = text.encodeToByteArray().size > HaydnEvent.MAX_TEXT_BODY_BYTES
    EditorSheet("Edit message", busy, onDismiss, footer = {
        Button(
            {
                busy = true
                problem = null
                scope.launch {
                    save(text).onSuccess { onDismiss() }
                        .onFailure { problem = HaydnErrorCopy.send(it, "Couldn’t change your message. Try again.") }
                    busy = false
                }
            },
            SheetControl.padding(horizontal = 16.dp, vertical = 8.dp),
            enabled = !busy && !tooLong && text.isNotEmpty() && text != message.text,
        ) { Text(if (busy) "Saving…" else "Save changes") }
    }) {
        val note = if (tooLong) "This message is too long." else problem
        SheetTextField(
            field, "Message", enabled = !busy, isError = note != null, supportingText = note?.let { { Text(it) } },
        )
        if (!onlyMine) SheetHint("Everyone in this chat sees that you edited it. Somebody may have read the first version.")
    }
}

@Composable
internal fun DeleteMessageDialog(onlyMine: Boolean, onDismiss: () -> Unit, onDelete: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (onlyMine) "Delete this note?" else "Delete for everyone?") },
        text = { Text(if (onlyMine) "It can’t be brought back." else "The message is deleted from every phone in this chat once it is online. Everyone sees that a message was deleted, and somebody may have read it already.") },
        confirmButton = {
            TextButton(
                onDelete, Modifier.heightIn(min = 48.dp),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text("Delete") }
        },
        dismissButton = { TextButton(onDismiss, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}
