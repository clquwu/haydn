package chat.haydn.app

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import chat.haydn.shared.SiaAnswer
import chat.haydn.shared.SiaQuestion

/** The person hides from the Sia nodes, and the servers don't send a file. Nothing goes to the nodes without a yes. */
@Composable
internal fun SiaQuestionDialog(question: SiaQuestion) {
    val open by question.open.collectAsState(false)
    if (!open) return
    AlertDialog(
        onDismissRequest = { question.answer(SiaAnswer.WAIT) },
        title = { Text("Load files from Sia nodes?") },
        text = {
            Text(
                "Your servers don’t send this file right now. The computers that store it can, but they will see your IP address. They don’t see who you are or what’s inside.",
                Modifier.verticalScroll(rememberScrollState()),
            )
        },
        // Below each other, because three don't fit next to each other with large text.
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton({ question.answer(SiaAnswer.ONCE) }, Modifier.heightIn(min = 48.dp)) { Text("Only this time") }
                TextButton({ question.answer(SiaAnswer.ALWAYS) }, Modifier.heightIn(min = 48.dp)) { Text("Always") }
                TextButton({ question.answer(SiaAnswer.WAIT) }, Modifier.heightIn(min = 48.dp)) { Text("Wait for the servers") }
            }
        },
    )
}
