@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.app

import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.FlowRow
import chat.haydn.shared.profilePicture
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import chat.haydn.shared.HandlePolicy
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.OhttpRoutingPolicy
import chat.haydn.shared.ServerChoice
import chat.haydn.shared.ServerList
import chat.haydn.shared.ListedServer
import kotlinx.coroutines.launch

@Composable
internal fun PasskeyRow(state: HaydnAppState, controller: HaydnBetaController, inset: Modifier) {
    val activity = LocalActivity.current as MainActivity
    val action = rememberEditorAction()
    var isLost by remember(state.passkeyEnabled) { mutableStateOf(false) }
    var failure by remember(state.passkeyEnabled) { mutableStateOf<AuthError?>(null) }
    SettingSwitchRow(
        title = "Passkey for login & linking",
        subtitle = "Haydn then only accepts your fingerprint, not your phone’s PIN. Your passkey stays on this phone.",
        checked = state.passkeyEnabled,
        enabled = !action.busy,
        modifier = inset,
    ) { enable ->
        action.run("Confirm your identity…", "Couldn’t change your passkey settings. Try again.") {
            try {
                changePasskeySetting(activity, controller, state, enable)
                failure = null
            } catch (e: AuthError) {
                failure = e
                isLost = e.passkeyLost
                throw e
            }
            null
        }
    }
    Column(Modifier.padding(horizontal = 16.dp)) {
        action.Feedback()
        if (isLost) LostPasskey(controller, onCancel = { isLost = false })
        else if (AuthRequirementPolicy.offersWords(state, failure)) {
            OutlinedButton({ isLost = true }, SheetControl) { Text("Use my 24 words instead", textAlign = TextAlign.Center) }
        }
    }
}

/** Also for the last step of the setup. */
internal suspend fun changeAppLock(activity: MainActivity, state: HaydnAppState, controller: HaydnBetaController, enable: Boolean) =
    activity.authSession.changeLock(state.meAccountIdHex, enable, confirm = {
        authenticateForLoginOrLinking(
            activity, state, AuthAction.SECURITY_SETTINGS,
            if (enable) "Turn on screen lock for Haydn" else "Turn off screen lock for Haydn",
            "Confirm your identity to change how you open Haydn.",
        ).getOrThrow()
    }, save = controller::setAppLockEnabled)

@Composable
internal fun AppLockRow(state: HaydnAppState, controller: HaydnBetaController, inset: Modifier) {
    val activity = LocalActivity.current as MainActivity
    val action = rememberEditorAction()
    SettingSwitchRow(
        title = "Screen lock for Haydn",
        subtitle = "Asks for your fingerprint, PIN, pattern or password when you open Haydn or come back after 30 seconds. With a passkey, only your fingerprint works.",
        checked = state.appLockEnabled,
        enabled = !action.busy,
        modifier = inset,
    ) { enable ->
        action.run("Confirm your identity…", "Couldn’t change the app lock. Try again.") {
            changeAppLock(activity, state, controller, enable)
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
    val focus = LocalFocusManager.current
    val name = rememberTextDraft(state.meName)
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf<Boolean?>(null) }
    val trimmed = name.text.toString().trim()

    LaunchedEffect(name.text) { if (!saving && trimmed != state.meName) saved = null }
    ExpandableRow("Display name", Icons.Rounded.Person) {
        DisplayNameField(name, enabled = !saving)
        Button(
            onClick = {
                focus.clearFocus()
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
        SheetHint("Everybody you chat with gets the new name within some hours, or when you write to them. Spaces you’re in keep the old one.")
    }
}

@Composable
internal fun ProfilePictureRow(state: HaydnAppState, controller: HaydnBetaController) {
    val action = rememberEditorAction()
    val hasPicture = state.meAccountIdHex in state.pictures
    fun save(picture: ByteArray?) = action.run("Saving…", "Couldn’t save your picture. Try again.") {
        controller.setProfilePicture(picture).getOrThrow()
        if (picture == null) "Picture removed." else "Picture saved."
    }
    val pick = rememberPicturePicker(action, ::profilePicture) { save(it) }
    ExpandableRow("Profile picture", Icons.Rounded.AccountCircle) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(pick, Modifier.heightIn(min = 48.dp), enabled = !action.busy) { Text(if (hasPicture) "Change picture" else "Choose a picture") }
            if (hasPicture) TextButton({ save(null) }, Modifier.heightIn(min = 48.dp), enabled = !action.busy) { Text("Remove picture") }
        }
        action.Feedback()
        SheetHint("Everybody you chat with gets it within some hours, or when you write to them. In groups, only those you also chat with see it. It’s sent encrypted, so servers can’t see it.")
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
    val field = rememberTextDraft(state.meHandle)
    val input = field.text.toString()
    val busy = progress != null
    val invalid = !HandlePolicy.isValidOptional(input)
    ExpandableRow("Username", Icons.Rounded.AlternateEmail, progress ?: state.usernameStatus(inSettings = true)) {
        if (error != null) InlineFeedback(error, isError = true)
        SheetHint("Anyone who types your exact public username can request a chat. Haydn doesn’t suggest usernames.")
        val address = state.publishedHandleOrigins.firstNotNullOfOrNull { HandlePolicy.addressOn(state.meHandle, it) }
        if (state.publicHandlePublished && address != null) SheetHint("People on other servers type @$address")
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

/** Messages written for people pass through. Everything else is about a server that didn't answer as it should. */
private fun Throwable?.serverListMessage(): String =
    (this as? IllegalArgumentException)?.message ?: "Couldn’t check these servers. Look at the addresses and try again."

@Composable
internal fun ServerRow(state: HaydnAppState, list: ServerList?, onSave: suspend (List<String>) -> Result<Unit>) {
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    var saving by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<Result<Unit>?>(null) }
    val field = rememberTextDraft(state.relayUrls.joinToString(", "))
    ExpandableRow("Server addresses", Icons.Rounded.Dns, state.lastSyncLabel) {
        SheetHint(state.relayOperatorLabel)
        state.lastError?.let { InlineFeedback(it, isError = true) }
        SheetTextField(
            state = field,
            label = "Server addresses",
            supportingText = { Text("Separate addresses with commas. A server that isn’t on Haydn’s list can see your IP address once, when you add it.") },
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
        )
        val urls = field.text.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        val save = { wanted: List<String> ->
            // Otherwise the keyboard comes back over the result once the saved text is shown.
            focus.clearFocus()
            saving = true
            outcome = null
            scope.launch {
                try {
                    outcome = onSave(wanted)
                } finally {
                    saving = false
                }
            }
            Unit
        }
        FilledTonalButton(
            onClick = { save(urls) },
            enabled = !saving && urls.isNotEmpty(),
            modifier = SheetControl,
        ) {
            Text(if (saving) "Saving…" else "Save servers")
        }
        InlineFeedback(
            message = outcome?.let { result ->
                if (result.isSuccess) "Saved" else result.exceptionOrNull().serverListMessage()
            },
            isError = outcome?.isFailure == true,
        )
        if (list != null) ListedServers(state.relayUrls, list, enabled = !saving) {
            val wanted = (urls + it.address).distinct()
            field.setTextAndPlaceCursorAtEnd(wanted.joinToString(", "))
            save(wanted)
        }
    }
}

/** Servers from the signed list that aren't used yet, and a word about the ones that aren't on it. */
@Composable
private fun ListedServers(used: List<String>, list: ServerList, enabled: Boolean, onAdd: (ListedServer) -> Unit) {
    val origins = used.map(OhttpRoutingPolicy::normalizeOrigin)
    val unknown = origins.filter { list.identityOf(it) == null }
    if (unknown.isNotEmpty()) SheetHint("Not on the server list: ${unknown.joinToString { it.substringAfter("://") }}. They can’t read your private chats, but can keep a record of your IP address and when you write.")
    val choice = remember(list) { ServerChoice(list) }
    val more = list.servers.filter { it.address !in origins }
    if (more.isEmpty()) return
    Text("Other servers", style = MaterialTheme.typography.titleSmall)
    SheetHint("These are on Haydn’s signed list. Nobody can prove what a server keeps.")
    more.forEach { server ->
        val name = server.address.substringAfter("://")
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f)) {
                Text(name)
                Text(
                    listOf("Run by ${server.operator}", server.country, if (choice.onlyPassesOn(server.address)) "Hides your IP address from the servers above" else "")
                        .filter { it.isNotBlank() }.joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // It is used already. Whoever wants to keep chats there can still enter it above.
            if (!choice.onlyPassesOn(server.address)) TextButton(onClick = { onAdd(server) }, enabled = enabled, modifier = Modifier.semantics { contentDescription = "Add $name" }) { Text("Add") }
        }
    }
}
