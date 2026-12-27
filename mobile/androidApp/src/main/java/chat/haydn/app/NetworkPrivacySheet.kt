package chat.haydn.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import chat.haydn.shared.isTestBuild
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.RelayAttestationStatus
import chat.haydn.shared.RelayAttestationVerifier
import chat.haydn.shared.canonicalizeOperatorOriginUrl
import java.net.URI

internal class NetworkPrivacyInput(proxy: String, gateway: String, measurements: String, debug: Boolean) {
    val socks = proxy.trim()
    val url = gateway.trim()
    val pins = measurements.lines().map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()

    val invalidProxy = socks.isNotEmpty() && RelayAttestationVerifier.parseSocks5Address(socks)?.let { (host, port) ->
        // Without the prefix that somebody may have typed.
        val parsed = runCatching { URI("socks5://${socks.substringAfter("://")}") }.getOrNull()
        parsed?.host == host && parsed.port == port
    } != true
    val invalidUrl = url.isNotEmpty() && canonicalizeOperatorOriginUrl(url, allowLanHttp = debug) == null
    val invalidPin = pins.any { it.length !in 64..128 || it.any { digit -> digit !in "0123456789abcdef" } }
    val valid = !invalidProxy && !invalidUrl && !invalidPin
}

@Composable
internal fun NetworkPrivacySheet(state: HaydnAppState, controller: HaydnBetaController, onDismiss: () -> Unit) {
    val proxy = remember { TextFieldState(state.socks5ProxyAddress) }
    val gateway = remember { TextFieldState(state.ohttpGatewayUrl) }
    val pins = remember { TextFieldState(state.pinnedTeeMeasurements.joinToString("\n")) }
    val context = LocalContext.current
    val debug = remember(context) { context.isTestBuild() }
    val input = remember(proxy.text, gateway.text, pins.text, debug) {
        NetworkPrivacyInput(proxy.text.toString(), gateway.text.toString(), pins.text.toString(), debug)
    }
    val action = rememberEditorAction()
    val focus = LocalFocusManager.current
    val addressKeyboard = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri)
    EditorSheet("Network privacy & relay verification", action.busy, onDismiss) {
        SheetGroup("Server verification") {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    state.relayStatusLabel, style = MaterialTheme.typography.titleSmall,
                    color = if (state.relayAttestationStatus == RelayAttestationStatus.PIN_MISMATCH) {
                        MaterialTheme.colorScheme.error
                    } else MaterialTheme.colorScheme.onSurface,
                )
                if (state.relayAttestationSummary.isNotBlank()) SheetHint(state.relayAttestationSummary)
                SheetHint("This check compares the server’s reported measurement with the ones you save below. A server can report anything, so a match is no proof.")
            }
        }
        SheetHint("All fields are optional. Clear a field and save to turn that option off.")
        SheetTextField(
            proxy, "SOCKS5 proxy", singleLine = true, enabled = !action.busy,
            keyboardOptions = addressKeyboard, isError = input.invalidProxy,
            placeholder = { Text("127.0.0.1:9050") },
            supportingText = {
                Text(if (input.invalidProxy) "Enter a host and port, like 127.0.0.1:9050." else "For Tor or Orbot, use host:port. Everything goes through it. Calls can take longer to connect and sound worse.")
            },
        )
        SheetTextField(
            gateway, "2-hop OHTTP gateway URL", singleLine = true, enabled = !action.busy,
            keyboardOptions = addressKeyboard, isError = input.invalidUrl,
            supportingText = {
                Text(if (input.invalidUrl) "Enter an HTTPS address without a path, query or login." else "Example https://gateway.example")
            },
        )
        SheetTextField(
            pins, "Pinned enclave measurements (PCR0)", minLines = 3, enabled = !action.busy,
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false), isError = input.invalidPin,
            supportingText = {
                Text(
                    if (input.invalidPin) "Each line needs 64 to 128 characters using only 0–9 and A–F."
                    else "Enter one hex measurement per line. Only use values from a source you trust.",
                )
            },
        )
        action.Feedback()
        Button(
            enabled = input.valid && !action.busy,
            onClick = {
                focus.clearFocus()
                action.run("Saving…", "Couldn’t save network settings. Check the addresses and try again.") {
                    controller.updateNetworkPrivacyConfig(input.socks, input.url, input.pins).getOrThrow()
                    onDismiss()
                    null
                }
            },
            modifier = SheetControl,
        ) { Text("Save network settings") }
    }
}
