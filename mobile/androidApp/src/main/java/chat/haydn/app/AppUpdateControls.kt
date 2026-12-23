package chat.haydn.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import chat.haydn.shared.AppRelease
import chat.haydn.shared.AppUpdateState
import chat.haydn.shared.AppUpdates
import kotlinx.coroutines.launch

/** In settings: the version, a check by hand, and the update. */
@Composable
internal fun AppUpdateRow(updates: AppUpdates) {
    val state by updates.state.collectAsState()
    val scope = rememberCoroutineScope()
    val release = state.release
    val status = when {
        release != null -> "Version ${release.version} is available"
        state.checkedAtMs > 0 -> "Version ${BuildConfig.VERSION_NAME} · Up to date"
        else -> "Version ${BuildConfig.VERSION_NAME}"
    }
    ExpandableRow("App updates", Icons.Rounded.SystemUpdate, status) {
        if (release != null) {
            UpdateDetails(release, state)
            Button(onClick = { scope.launch { updates.install() } }, enabled = !state.busy, modifier = SheetControl) {
                Text(if (state.progress != null) "Downloading…" else "Update")
            }
        } else {
            SheetHint("Haydn looks for updates once a day, on your own servers.")
            FilledTonalButton(onClick = { scope.launch { updates.checkNow() } }, enabled = !state.busy, modifier = SheetControl) {
                Text(if (state.busy) "Checking…" else "Check for updates")
            }
        }
        InlineFeedback(state.error, isError = true)
    }
}

/** Offers an update when it is this phone's turn. Also starts the daily check. */
@Composable
internal fun AppUpdateOffer(updates: AppUpdates, enabled: Boolean) {
    val state by updates.state.collectAsState()
    val scope = rememberCoroutineScope()
    LifecycleResumeEffect(updates, enabled) {
        val check = if (enabled) scope.launch { updates.checkDaily() } else null
        onPauseOrDispose { check?.cancel() }
    }
    val release = state.release
    if (!enabled || release == null || !state.offered) return
    AlertDialog(
        onDismissRequest = { if (!state.busy) updates.later() },
        title = { Text(if (state.needed) "Update needed" else "Update Haydn?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    if (state.needed) "This version is too old to stay safe. Version ${release.version} is ready."
                    else "Version ${release.version} is ready.",
                )
                UpdateDetails(release, state)
                InlineFeedback(state.error, isError = true)
            }
        },
        confirmButton = {
            TextButton(onClick = { scope.launch { updates.install() } }, enabled = !state.busy) {
                Text(if (state.progress != null) "Downloading…" else "Update")
            }
        },
        dismissButton = { TextButton(onClick = updates::later, enabled = !state.busy) { Text("Later") } },
    )
}

@Composable
private fun UpdateDetails(release: AppRelease, state: AppUpdateState) {
    if (release.notes.isNotBlank()) Text(release.notes)
    SheetHint("${(release.size + 999_999) / 1_000_000} MB. Android asks you before it installs.")
    state.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
}
