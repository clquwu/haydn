package chat.haydn.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.haydn.shared.BlockedPerson
import chat.haydn.shared.HaydnBetaController

@Composable
internal fun BlockedPeopleSheet(people: List<BlockedPerson>, controller: HaydnBetaController, onChanged: () -> Unit, onDismiss: () -> Unit) {
    val action = rememberEditorAction()
    EditorSheet("Blocked people", action.busy, onDismiss) {
        action.Feedback()
        SheetHint(if (people.isEmpty()) "You haven’t blocked anybody." else "Nothing from them reaches you. After you unblock somebody, they can ask to chat with you again.")
        people.forEach { person ->
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                Text(person.name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                OutlinedButton({
                    action.run("Unblocking…", "Could not unblock ${person.name}.") {
                        controller.unblockPerson(person.accountIdHex).getOrThrow()
                        onChanged()
                        "${person.name} is no longer blocked."
                    }
                }, Modifier.sizeIn(48.dp, 48.dp).semantics { contentDescription = "Unblock ${person.name}" }, enabled = !action.busy) { Text("Unblock") }
            }
        }
    }
}
