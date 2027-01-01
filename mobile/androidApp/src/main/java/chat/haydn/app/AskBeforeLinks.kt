package chat.haydn.app

import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler

internal class LinkGate(private val asks: () -> Boolean, private val open: (String) -> Unit) : UriHandler {
    var waiting by mutableStateOf<String?>(null)
        private set

    override fun openUri(uri: String) {
        if (asks()) waiting = uri else open(uri)
    }

    /** False if no app could open it. */
    fun answer(yes: Boolean): Boolean {
        val uri = waiting ?: return true
        waiting = null
        return !yes || runCatching { open(uri) }.isSuccess
    }
}

/** A browser doesn't use Haydn's proxy, and whoever hides the IP address should know that. */
@Composable
internal fun AskBeforeLinks(asks: Boolean, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val browser = LocalUriHandler.current
    val asksNow by rememberUpdatedState(asks)
    val gate = remember(browser) { LinkGate({ asksNow }, browser::openUri) }
    CompositionLocalProvider(LocalUriHandler provides gate, content = content)
    gate.waiting?.let { address ->
        AlertDialog(
            onDismissRequest = { gate.answer(false) },
            title = { Text("Open this link?") },
            text = { Text("$address\n\nIt opens in your browser, not through Haydn. The website then sees your IP address.") },
            confirmButton = {
                TextButton({
                    if (!gate.answer(true)) {
                        Toast.makeText(context, "No app on this phone can open this link.", Toast.LENGTH_LONG).show()
                    }
                }) { Text("Open link") }
            },
            dismissButton = { TextButton({ gate.answer(false) }) { Text("Cancel") } },
        )
    }
}
