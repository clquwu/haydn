package chat.haydn.app

import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.HaydnKeyBackup
import chat.haydn.shared.MessageBackupResult
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** The encrypted file while the user chooses a place for it. It outlives the lock screen and a turned phone, but not the app. */
internal class KeyBackupExport : ViewModel() {
    var json: String? = null
}

/** Runs [clear] when the form closes, and when the app comes back after as long as the app lock allows. Until then, people can paste from other apps. */
@Composable
internal fun ClearSecrets(clear: () -> Unit) {
    DisposableEffect((LocalActivity.current as MainActivity).authSession.generation) { onDispose(clear) }
}

internal class KeyBackupDocument(
    val save: EditorAction,
    val create: (String) -> Unit,
)

// Recovery closes on ON_STOP, including when Android opens the document picker.
// Only the encrypted file and its result handler need to outlive the editor.
@Composable
internal fun rememberKeyBackupDocument(): KeyBackupDocument {
    val context = LocalContext.current.applicationContext
    val save = rememberEditorAction()
    val export = (LocalActivity.current as MainActivity).keyBackupExport

    // Register outside the expandable content so a picker return after recreation gets feedback.
    val createDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val json = export.json
        export.json = null
        if (uri == null) return@rememberLauncherForActivityResult
        // Not in this screen's scope, because the lock screen may take over in a moment.
        val saving = export.viewModelScope.async {
            try {
                saveBackupDocument(context, uri, json)
            } catch (e: BackupFileError) {
                Toast.makeText(context, e.userMessage, Toast.LENGTH_LONG).show()
                throw e
            }
            Toast.makeText(context, "Key backup saved.", Toast.LENGTH_SHORT).show()
            "Key backup saved."
        }
        save.run("Saving backup…", "Couldn’t save the file. Try another location.") { saving.await() }
    }
    return KeyBackupDocument(save) { json ->
        export.json = json
        try {
            createDocument.launch("haydn-account.haydn-backup")
        } catch (e: Exception) {
            export.json = null
            throw BackupFileError("Couldn’t open the file picker. Try again.")
        }
    }
}

@Composable
internal fun KeyBackupRow(state: HaydnAppState, controller: HaydnBetaController) {
    val document = rememberKeyBackupDocument()
    val export = rememberEditorAction()
    val subtitle = "Export a password-protected .haydn-backup file"
    ExpandableRow(
        "Encrypted key backup",
        Icons.Rounded.FileUpload,
        if (LocalDensity.current.fontScale >= 1.5f) subtitle.replace(" .", "\n.") else subtitle,
    ) {
        KeyBackupEditor(state, controller, document, export)
        SheetDivider()
        ContactSync(state, controller)
    }
}

@Composable
internal fun KeyBackupEditor(
    state: HaydnAppState,
    controller: HaydnBetaController,
    document: KeyBackupDocument,
    export: EditorAction,
) {
    val activity = LocalActivity.current as MainActivity
    SheetHint("Encrypted on this phone with Argon2id. Your password is never sent anywhere.")
    KeyBackupForm(
        state.wordsSaved,
        enabled = !export.busy && !document.save.busy,
        onEdit = { export.clear(); document.save.clear() },
    ) { password, words ->
        export.run("Preparing backup…", "Couldn’t prepare the backup. Check your 24 words and try again.") {
            authenticateForLoginOrLinking(
                activity, state, AuthAction.BACKUP_ACCESS, "Export key backup",
                "Confirm your identity to create a backup of your account.",
            ).getOrThrow()
            val json = withBackupPassword(password) { passphrase ->
                controller.exportEncryptedKeyBackup(passphrase, words).getOrThrow()
            }
            currentCoroutineContext().ensureActive()
            check(state.sameAuthAs(controller.state.value))
            document.create(json)
            null
        }
    }
    export.Feedback()
    document.save.Feedback()
}

@Composable
private fun KeyBackupForm(
    wordsSaved: Boolean,
    enabled: Boolean,
    onEdit: () -> Unit,
    onExport: (String, List<String>?) -> Unit,
) {
    val focus = LocalFocusManager.current
    var password by remember { mutableStateOf("") }
    var confirmation by remember { mutableStateOf("") }
    val words = remember { TextFieldState() }
    ClearSecrets {
        password = ""
        confirmation = ""
        words.clearText()
    }
    val minimum = HaydnKeyBackup.MIN_PASSPHRASE_LENGTH
    val mismatch = !password.startsWith(confirmation)
    val wordCount = if (wordsSaved) RecoveryWord.findAll(words.text).count() else 0
    SheetHint("Use at least $minimum characters. Keep this password somewhere safe.")
    BackupPasswordField(password, enabled) {
        password = it
        onEdit()
    }
    BackupPasswordField(
        confirmation, enabled, label = "Confirm password",
        error = if (mismatch) "Passwords don’t match." else null,
    ) {
        confirmation = it
        onEdit()
    }
    if (wordsSaved) {
        SheetTextField(
            state = words,
            label = "Enter your 24 recovery words once to lock them into a backup file",
            minLines = 3,
            keyboardOptions = BackupKeyboard,
            enabled = enabled,
            isError = wordCount > 24,
            supportingText = { Text("$wordCount of 24 words") },
        )
    }
    Button(
        onClick = {
            focus.clearFocus()
            val explicitWords = if (wordsSaved) RecoveryWord.findAll(words.text).map { it.value }.toList() else null
            onExport(password, explicitWords)
            password = ""
            confirmation = ""
            words.clearText()
        },
        enabled = enabled && password.length >= minimum && password == confirmation && (!wordsSaved || wordCount == 24),
        modifier = SheetControl,
    ) { Text("Export .haydn-backup") }
}

@Composable
private fun ContactSync(state: HaydnAppState, controller: HaydnBetaController) {
    val connected = state.relayConnected
    val chatsLeftOut = state.chatsNotInBackup
    val spacesLeftOut = state.spacesNotInBackup
    val sync = rememberEditorAction()
    SheetHint("Your encrypted contact list syncs automatically with a key made from your 24 words.")
    OutlinedButton(
        onClick = {
            sync.run("Syncing contacts…", "Couldn’t sync contacts. Try again.") {
                controller.syncRecoveryDirectoryNow().getOrThrow()
                "Contact sync requested."
            }
        },
        enabled = connected && !sync.busy,
        modifier = SheetControl,
    ) { Text("Sync contact list now") }
    if (!connected) SheetHint("Connect to your server to sync contacts.")
    else if (state.contactListNotSaved) SheetHint("Your newest contacts aren’t saved on a server yet. Haydn tries again later.")
    else if (state.contactListSavedAtMs > 0L) {
        val saved = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(state.contactListSavedAtMs))
        SheetHint("Last saved: $saved. Haydn saves it every 4 to 8 hours. Newer contacts would be missing if you lost this phone now.")
    }
    if (chatsLeftOut > 0) {
        SheetHint(
            if (chatsLeftOut == 1) "Your contact list is full. 1 chat isn’t in it and would be missing after a restore."
            else "Your contact list is full. $chatsLeftOut chats aren’t in it and would be missing after a restore.",
        )
    }
    val stopped = state.chatsThatStopAfterRestore
    if (stopped > 0) {
        SheetHint(
            if (stopped == 1) "Your contact list is full. After a restore, 1 chat would need a new invite."
            else "Your contact list is full. After a restore, $stopped chats would need a new invite.",
        )
    }
    val withoutName = state.namesNotInBackup
    if (withoutName > 0) {
        SheetHint(
            if (withoutName == 1) "Your contact list is full. After a restore, 1 chat would be there without its name."
            else "Your contact list is full. After a restore, $withoutName chats would be there without their names.",
        )
    }
    if (spacesLeftOut > 0) {
        SheetHint(
            if (spacesLeftOut == 1) "1 Space doesn’t fit into your backup. After a restore, you’d have to join it again."
            else "$spacesLeftOut Spaces don’t fit into your backup. After a restore, you’d have to join them again.",
        )
    }
    sync.Feedback()
}

internal fun backupResultText(result: MessageBackupResult): String {
    val done = when (result.newMessages) {
        0 -> "Message backup is up to date"
        1 -> "Backed up 1 new message"
        else -> "Backed up ${result.newMessages} new messages"
    }
    if (result.changesWait) {
        return if (result.newMessages == 0) "Part of your backup couldn’t be updated. Haydn tries again later."
        else "$done, but part of your backup couldn’t be updated. Haydn tries again later."
    }
    return when (result.serversNotReached) {
        0 -> if (result.unreadHistory) "$done, but some older messages couldn’t be read. Try again later." else done
        1 -> "$done, but 1 server couldn’t be reached. Haydn tries again later."
        else -> "$done, but ${result.serversNotReached} servers couldn’t be reached. Haydn tries again later."
    }
}

@Composable
internal fun MessageBackupRow(state: HaydnAppState, controller: HaydnBetaController) {
    val activity = LocalActivity.current as MainActivity
    val enabled = state.messageBackupEnabled
    var confirmRemoval by remember { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }
    val action = rememberEditorAction()

    fun changeBackup(turnOn: Boolean) {
        action.run(
            if (turnOn) "Turning on message backup…" else "Turning off message backup…",
            "Couldn’t change message backup. Try again.",
        ) {
            // Only turning it off deletes something.
            if (!turnOn) authenticateForLoginOrLinking(
                activity, state, AuthAction.BACKUP_ACCESS, "Turn off message backup",
                "Confirm your identity to delete the message backup from the server.",
            ).getOrThrow()
            controller.setMessageBackupEnabled(turnOn).getOrThrow()
            null
        }
    }

    Column(Modifier.padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingSwitchRow(
            title = "Encrypted message backup",
            subtitle = "On by default, every 4 to 8 hours. Encrypts text history on this phone in fixed-size chunks before saving on your server.",
            checked = enabled,
            enabled = !action.busy,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
            onCheckedChange = { if (it) changeBackup(true) else confirmRemoval = true },
        )
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (enabled) {
                FilledTonalButton(
                    onClick = {
                        action.run("Backing up messages…", "Couldn’t back up messages. Try again.") {
                            val result = controller.backupMessageArchiveNow().getOrThrow()
                            if (!controller.state.value.relayConnected) "Connect to your server to check your backup."
                            else backupResultText(result)
                        }
                    },
                    enabled = !action.busy && state.relayConnected,
                    modifier = SheetControl,
                ) { Text("Back up messages now") }
                if (!state.relayConnected) SheetHint("Connect to your server to back up messages.")
                if (state.messagesSavedUpToMs > 0L) {
                    val saved = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(state.messagesSavedUpToMs))
                    SheetHint("Last backup: $saved. If you lost this phone now, newer messages would be missing.")
                } else SheetHint("No backup yet. The first one usually comes within 8 hours, or when you tap the button.")
                if (state.restoringMessages) {
                    SheetHint("Some messages are still missing from your restore. Haydn keeps trying to get them.")
                    TextButton(onClick = { confirmStop = true }, enabled = !action.busy) { Text("Stop trying") }
                }
                // A server that is away for a few hours is nothing to worry about.
                if (state.messageBackupFailsSinceMs > 0L && System.currentTimeMillis() - state.messageBackupFailsSinceMs > 24 * 3_600_000L) {
                    val date = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(state.messageBackupFailsSinceMs))
                    SheetHint("Your messages haven’t been backed up since $date. Haydn keeps trying.")
                }
                if (state.olderMessagesUnreadSinceMs > 0L && System.currentTimeMillis() - state.olderMessagesUnreadSinceMs > 24 * 3_600_000L) {
                    SheetHint("Some older messages on this phone can’t be read, so they may be missing from your backup. Haydn keeps trying.")
                }
                if (state.messageBackupKeepsSinceMs > 0L) {
                    val date = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(state.messageBackupKeepsSinceMs))
                    SheetHint("Your message backup is full. In your largest chats, messages from before $date aren’t backed up any more. They stay on this phone.")
                }
            } else if (state.oldBackupsToDelete > 0) {
                SheetHint(
                    if (state.oldBackupsToDelete == 1) "1 server still has your old message backup. Haydn deletes it as soon as the server can be reached."
                    else "${state.oldBackupsToDelete} servers still have your old message backup. Haydn deletes it as soon as they can be reached.",
                )
            }
            action.Feedback()
        }
    }

    if (confirmStop && state.restoringMessages) {
        AlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text("Stop looking for the missing messages?") },
            text = { Text("They will be left out of your backup, and you can’t get them back later.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmStop = false
                    action.run("Stopping…", "Couldn’t stop. Try again.") {
                        controller.stopRestoringMessages().getOrThrow()
                        null
                    }
                }) { Text("Stop trying") }
            },
            dismissButton = {
                TextButton(onClick = { confirmStop = false }) { Text("Keep trying") }
            },
        )
    }

    if (confirmRemoval && enabled) {
        AlertDialog(
            onDismissRequest = { confirmRemoval = false },
            title = { Text("Turn off message backup?") },
            text = {
                Text("Turning off deletes your encrypted message archive from the server. If a server can’t be reached now, Haydn deletes the copy there later. Messages on this phone stay here.")
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmRemoval = false
                    changeBackup(false)
                }) { Text("Turn off") }
            },
            dismissButton = {
                TextButton(onClick = { confirmRemoval = false }) { Text("Keep on") }
            },
        )
    }
}
