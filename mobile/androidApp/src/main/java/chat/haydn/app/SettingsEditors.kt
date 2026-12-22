@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.app

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AlternateEmail
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import chat.haydn.shared.HandlePolicy
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.RelayAttestationStatus
import kotlinx.coroutines.launch

@Composable
internal fun PasskeyRow(state: HaydnAppState, controller: HaydnBetaController, inset: Modifier) {
    val activity = LocalActivity.current as MainActivity
    val action = rememberEditorAction()
    SettingSwitchRow(
        title = "Passkey for login & linking",
        subtitle = "Confirm twice with your fingerprint. Your passkey stays on this phone.",
        checked = state.passkeyEnabled,
        enabled = !action.busy,
        modifier = inset,
    ) { enable ->
        action.run("Confirm your identity…", "Couldn’t change your passkey settings. Try again.") {
            changePasskeySetting(activity, controller, state, enable)
            null
        }
    }
    Column(Modifier.padding(horizontal = 16.dp)) { action.Feedback() }
}

@Composable
internal fun AppLockRow(state: HaydnAppState, controller: HaydnBetaController, inset: Modifier) {
    val activity = LocalActivity.current as MainActivity
    val action = rememberEditorAction()
    SettingSwitchRow(
        title = "Fingerprint lock on app open",
        subtitle = "Use your fingerprint and, if enabled, your passkey when opening Haydn or returning after 30 seconds. Off by default.",
        checked = state.appLockEnabled,
        enabled = !action.busy,
        modifier = inset,
    ) { enable ->
        action.run("Confirm your identity…", "Couldn’t change the app lock. Try again.") {
            authenticateForLoginOrLinking(
                activity, state, AuthAction.SECURITY_SETTINGS,
                if (enable) "Turn on fingerprint lock" else "Turn off fingerprint lock",
                "Confirm your identity to change how you open Haydn.",
            ).getOrThrow()
            // This check covers the current session, even if the state flow updates before the save returns.
            if (enable) activity.authSession.unlock(state.meAccountIdHex)
            controller.setAppLockEnabled(enable).getOrThrow()
            null
        }
    }
    Column(Modifier.padding(horizontal = 16.dp)) { action.Feedback() }
}

@Composable
internal fun DisplayNameRow(
    state: HaydnAppState,
    onUpdateDisplayName: suspend (String) -> Result<Unit>,
) {
    val scope = rememberCoroutineScope()
    val name = remember(state.meName) { TextFieldState(state.meName) }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf<Boolean?>(null) }
    val trimmed = name.text.toString().trim()

    LaunchedEffect(name.text) { if (!saving && trimmed != state.meName) saved = null }
    ExpandableRow("Display name", Icons.Rounded.Person) {
        DisplayNameField(name, enabled = !saving)
        Button(
            onClick = {
                saving = true
                saved = null
                scope.launch {
                    try {
                        saved = onUpdateDisplayName(trimmed).isSuccess
                    } finally {
                        saving = false
                    }
                }
            },
            enabled = !saving && trimmed.isNotEmpty() && trimmed != state.meName,
            modifier = SheetControl,
        ) {
            Text(if (saving) "Saving…" else "Save name")
        }
        InlineFeedback(
            message = saved?.let { if (it) "Saved" else "Couldn’t save your name. Try again." },
            isError = saved == false,
        )
        if (state.publicHandlePublished) {
            Text(
                "After saving, tap “Update username” so people who find you by username see your new name.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
internal fun UsernameRow(
    state: HaydnAppState,
    progress: String?,
    error: String?,
    onPublish: (String) -> Unit,
    onUnpublish: () -> Unit,
) {
    val field = remember(state.meHandle) { TextFieldState(state.meHandle) }
    val input = field.text.toString()
    val busy = progress != null
    val invalid = !HandlePolicy.isValidOptional(input)
    ExpandableRow("Username", Icons.Rounded.AlternateEmail, progress ?: state.usernameStatus(inSettings = true)) {
        if (error != null) InlineFeedback(error, isError = true)
        SheetHint("Anyone who types your exact public username can request a chat. Haydn doesn’t suggest usernames.")
        SheetTextField(
            state = field,
            label = "Username",
            enabled = !busy,
            isError = invalid,
            supportingText = if (invalid) ({ Text(HandlePolicy.FORMAT_ERROR) }) else null,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
            singleLine = true,
        )
        Button(
            onClick = { onPublish(input) },
            enabled = !busy && input.isNotBlank() && !invalid,
            modifier = SheetControl,
        ) {
            Text(if (state.publicHandlePublished) "Update username" else "Publish username")
        }
        // Keep removal available during partial publication, retry and post-restore discovery.
        if (state.publicHandlePublished || state.publishedHandleOrigins.isNotEmpty() ||
            state.pendingHandleUnpublishOrigins.isNotEmpty() || state.pendingHandlePublishOrigins.isNotEmpty() ||
            state.handleDiscoveryUnknown
        ) {
            OutlinedButton(onClick = onUnpublish, enabled = !busy, modifier = SheetControl) {
                Text(
                    when {
                        state.handleDiscoveryUnknown -> "Check & remove"
                        state.pendingHandleUnpublishOrigins.isNotEmpty() && !state.publicHandlePublished -> "Retry removal"
                        else -> "Remove"
                    },
                )
            }
        }
    }
}

internal val HaydnAppState.relayStatusLabel: String
    get() {
        val label = when (relayAttestationStatus) {
            RelayAttestationStatus.VERIFIED_TEE_ENCLAVE -> "Verified no-log enclave"
            RelayAttestationStatus.UNATTESTED_SOFTWARE -> "Standard server (unattested)"
            RelayAttestationStatus.PIN_MISMATCH -> "Server verification mismatch"
            RelayAttestationStatus.UNKNOWN -> return "Server verification pending"
        }
        return if (relayConnected) label else "Last check · $label"
    }

@Composable
internal fun ServerRow(state: HaydnAppState, onSave: (List<String>) -> Unit) {
    val field = remember(state.relayUrls) { TextFieldState(state.relayUrls.joinToString(", ")) }
    ExpandableRow("Server addresses", Icons.Rounded.Dns, state.lastSyncLabel) {
        SheetHint(state.relayOperatorLabel)
        if (state.relayAttestationSummary.isNotBlank()) SheetHint(state.relayAttestationSummary)
        state.lastError?.let { InlineFeedback(it, isError = true) }
        SheetTextField(
            state = field,
            label = "Server addresses",
            supportingText = { Text("Separate addresses with commas.") },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
        )
        val urls = field.text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        FilledTonalButton(onClick = { onSave(urls) }, enabled = urls.isNotEmpty(), modifier = SheetControl) {
            Text("Save servers")
        }
    }
}
