@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package chat.haydn.app

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

internal fun recoveryInput(text: CharSequence): List<String>? =
    RecoveryWord.findAll(text).map { it.value.lowercase() }.toList().takeIf { it.size == 24 }

@Composable
internal fun DeviceConfirmation(
    label: String,
    wordsSaved: Boolean,
    busy: Boolean,
    onCancel: () -> Unit,
    onConfirm: (List<String>?) -> Unit,
) {
    // Never use saveable state or a pairing payload for the recovery phrase.
    val words = remember(wordsSaved) { TextFieldState() }
    DisposableEffect(words) { onDispose { words.clearText() } }
    val count = RecoveryWord.findAll(words.text).count()
    val focus = LocalFocusManager.current
    if (wordsSaved) {
        SheetHint("Enter your 24 recovery words on this phone, separated by spaces.")
        OutlinedSecureTextField(
            state = words,
            modifier = SheetControl.semantics { contentDescription = "24 recovery words" },
            keyboardOptions = BackupKeyboard,
            textObfuscationMode = TextObfuscationMode.Hidden,
            enabled = !busy,
            isError = count > 24,
            supportingText = { Text("$count of 24 words") },
        )
    }
    Button(
        onClick = {
            val input = if (wordsSaved) recoveryInput(words.text) ?: return@Button else null
            focus.clearFocus()
            words.clearText()
            onConfirm(input)
        },
        enabled = !busy && (!wordsSaved || count == 24),
        modifier = SheetControl,
    ) { Text(label) }
    OutlinedButton(onClick = onCancel, enabled = !busy, modifier = SheetControl) { Text("Cancel") }
}
