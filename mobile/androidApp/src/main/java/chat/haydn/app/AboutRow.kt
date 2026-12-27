package chat.haydn.app

import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import chat.haydn.ui.haydn.haydnMark

private const val REPOSITORY = "https://github.com/clquwu/haydn"
private val REPORTS = listOf(
    "Report a bug" to "$REPOSITORY/issues/new/choose",
    "Report a security problem" to "$REPOSITORY/security/advisories/new",
)
private val PAGES = listOf(
    "Privacy notice" to "$REPOSITORY/blob/main/docs/PRIVACY.md",
    "Source code of the app" to REPOSITORY,
    "Source code of the servers" to "https://github.com/clquwu/haydn-nodes-source",
)

/** Everybody may read, change and share Haydn, so it has to say where its source is. */
@Composable
internal fun AboutRow() {
    var licences by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf<String?>(null) }
    ExpandableRow("About Haydn", haydnMark, "Version ${BuildConfig.VERSION_NAME}") {
        SheetHint("Haydn is free software under the GNU AGPL 3.0. It comes without any warranty. The pages below open in your browser.")
        for (page in PAGES) PageButton(page) { failed = it }
        FilledTonalButton(onClick = { licences = true }, modifier = SheetControl) { Text("Licenses of others’ work") }
        SheetHint(
            "Bug reports on GitHub are public. Never post your recovery words or private messages there. " +
                "Security problems go through a private form.",
        )
        for (page in REPORTS) PageButton(page) { failed = it }
        InlineFeedback(failed?.let { "No browser opened. The address is $it" }, isError = true)
    }
    if (licences) Licences { licences = false }
}

@Composable
private fun PageButton(page: Pair<String, String>, onOpened: (failed: String?) -> Unit) {
    val browser = LocalUriHandler.current
    val (title, address) = page
    FilledTonalButton(
        onClick = { onOpened(address.takeIf { runCatching { browser.openUri(address) }.isFailure }) },
        modifier = SheetControl,
    ) { Text(title) }
}

@Composable
private fun Licences(onDismiss: () -> Unit) {
    val context = LocalContext.current
    // The notices of every library and font in the app. A new one belongs there too.
    val parts = remember { context.assets.open("licences.txt").bufferedReader().use { it.readText() }.split("\n\n") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Licenses") },
        text = { LazyColumn { items(parts) { Text(it.trim('\n') + "\n", style = MaterialTheme.typography.bodySmall) } } },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Close") } },
    )
}
