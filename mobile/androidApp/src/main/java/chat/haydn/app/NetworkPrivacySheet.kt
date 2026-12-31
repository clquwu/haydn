package chat.haydn.app

import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.parseSocks5Address
import java.net.URI

internal class NetworkPrivacyInput(proxy: String) {
    val socks = proxy.trim()

    val invalidProxy = socks.isNotEmpty() && parseSocks5Address(socks)?.let { (host, port) ->
        // Without the prefix that somebody may have typed.
        val parsed = runCatching { URI("socks5://${socks.substringAfter("://")}") }.getOrNull()
        parsed?.host == host && parsed.port == port
    } != true
}

@Composable
internal fun ProxyField(state: TextFieldState, input: NetworkPrivacyInput, enabled: Boolean) {
    SheetTextField(
        state, "SOCKS5 proxy", singleLine = true, enabled = enabled,
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri), isError = input.invalidProxy,
        placeholder = { Text("127.0.0.1:9050") },
        supportingText = {
            Text(if (input.invalidProxy) "Enter a host and port, like 127.0.0.1:9050." else "For Tor or Orbot, use host:port. Everything goes through it. Calls can take longer to connect and sound worse.")
        },
    )
}

@Composable
internal fun NetworkPrivacySheet(state: HaydnAppState, controller: HaydnBetaController, onDismiss: () -> Unit) {
    val proxy = remember { TextFieldState(state.socks5ProxyAddress) }
    val input = remember(proxy.text) { NetworkPrivacyInput(proxy.text.toString()) }
    val action = rememberEditorAction()
    val focus = LocalFocusManager.current
    EditorSheet("Network privacy", action.busy, onDismiss) {
        SheetHint("This is optional. Clear the field and save to turn it off.")
        ProxyField(proxy, input, enabled = !action.busy)
        action.Feedback()
        Button(
            enabled = !input.invalidProxy && !action.busy,
            onClick = {
                focus.clearFocus()
                action.run("Saving…", "Couldn’t save network settings. Check the address and try again.") {
                    controller.updateNetworkPrivacyConfig(input.socks).getOrThrow()
                    onDismiss()
                    null
                }
            },
            modifier = SheetControl,
        ) { Text("Save network settings") }
    }
}
