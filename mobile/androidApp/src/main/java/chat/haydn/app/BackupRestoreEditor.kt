package chat.haydn.app

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalFocusManager
import chat.haydn.shared.HaydnKeyBackup

internal typealias ImportBackup = suspend (Uri, CharArray) -> Result<HaydnKeyBackup.DecryptedKeyBackup>

@Composable
internal fun BackupRestoreEditor(
    enabled: Boolean,
    onImportBackup: ImportBackup,
    onPendingChanged: (Boolean) -> Unit,
    onUnlocked: (HaydnKeyBackup.DecryptedKeyBackup) -> Unit,
) {
    val focus = LocalFocusManager.current
    val action = rememberEditorAction()
    // Keep only the selection until the user authenticates. Never save the URI or password.
    var selectedFile by remember { mutableStateOf<Uri?>(null) }
    var password by remember { mutableStateOf("") }

    fun clearImport() {
        password = ""
        selectedFile = null
        onPendingChanged(false)
    }

    DisposableEffect(Unit) { onDispose { clearImport() } }
    // The chosen file stays, so that somebody can take their time to look up the password.
    ClearSecrets { password = "" }

    val openDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        selectedFile = uri
        onPendingChanged(true)
    }

    val uri = selectedFile
    if (uri == null) {
        FilledTonalButton(
            onClick = {
                focus.clearFocus()
                action.run("Opening files…", "Couldn’t open the file picker. Try again.") {
                    openDocument.launch(arrayOf("application/json", "application/octet-stream", "*/*"))
                    null
                }
            },
            enabled = enabled && !action.busy,
            modifier = SheetControl,
        ) { Text("Import .haydn-backup file") }
    } else {
        BackupPasswordField(password, enabled && !action.busy) {
            password = it
            action.clear()
        }
        Button(
            onClick = {
                focus.clearFocus()
                action.run("Unlocking backup…", "Couldn’t unlock the backup. Check your password or choose another file.") {
                    val backup = withBackupPassword(password) { passphrase ->
                        password = ""
                        onImportBackup(uri, passphrase).getOrThrow()
                    }
                    clearImport()
                    onUnlocked(backup)
                    "Backup unlocked."
                }
            },
            enabled = enabled && !action.busy && password.isNotEmpty(),
            modifier = SheetControl,
        ) { Text("Unlock backup") }
        TextButton(
            onClick = {
                focus.clearFocus()
                clearImport()
                action.clear()
            },
            enabled = enabled && !action.busy,
            modifier = SheetControl,
        ) { Text("Cancel import") }
    }
    action.Feedback()
}
