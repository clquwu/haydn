package chat.haydn.app

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.haydn.shared.DeviceLinkSession
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.LinkedDeviceInfo
import chat.haydn.ui.variants.codex.Mono
import kotlinx.coroutines.delay

internal val DEVICES_TITLE = if (BuildConfig.LINKED_BROWSER) "Linked devices & browsers" else "Linked devices"

/** Without the linked browser there is only something to see here for people who have another device. */
internal fun HaydnAppState.showsLinkedDevices(canLink: Boolean = BuildConfig.LINKED_BROWSER): Boolean =
    canLink || linkedDevices.any { !it.isCurrentDevice } || removalNotConfirmedBy.isNotEmpty() || activeDeviceLinkSession != null

internal val HaydnAppState.deviceCountLabel: String get() = "${linkedDevices.size.coerceAtLeast(1)} of 15"

internal fun DeviceLinkSession.canApprove(current: DeviceLinkSession?, now: Long): Boolean =
    pendingRequest != null && sessionIdHex == current?.sessionIdHex &&
        pendingRequest == current.pendingRequest && now < expiresAtMs

@Composable
internal fun LinkedDevicesSheet(state: HaydnAppState, controller: HaydnBetaController, onDismiss: () -> Unit) {
    val activity = LocalActivity.current as MainActivity
    val session = state.activeDeviceLinkSession
    val action = rememberEditorAction()
    var removingId by remember(session?.sessionIdHex) { mutableStateOf<String?>(null) }
    val removing = state.linkedDevices.firstOrNull { !it.isCurrentDevice && it.deviceIdHex == removingId }
    val full = state.linkedDevices.size >= 15
    val page = removing?.deviceIdHex ?: session?.pendingRequest?.deviceIdHex ?: session?.sessionIdHex
    EditorSheet(DEVICES_TITLE, action.busy, onDismiss, page) {
        action.Feedback()
        SheetHint(
            if (state.passkeyEnabled) "Linking, approving or removing a device needs your phone’s screen lock and your passkey."
            else "Use your phone’s screen lock to link, approve or remove a device.",
        )
        when {
            removing != null -> {
                DeviceIdentity(removing.label, removing.deviceIdHex)
                SheetHint("Remove this device from your account? This won’t erase messages already on it.")
                DeviceConfirmation("Remove", state.wordsSaved, action.busy, onCancel = {
                    removingId = null
                    action.clear()
                }) { words ->
                    action.run("Removing device…", deviceFailure(state.wordsSaved)) {
                        authenticateForLoginOrLinking(
                            activity, state, AuthAction.LINK_DEVICE, "Remove device", "Confirm removal of ${removing.label}.",
                        ).getOrThrow()
                        check(removing in controller.state.value.linkedDevices)
                        controller.revokeLinkedDevice(removing.deviceIdHex, words).getOrThrow()
                        removingId = null
                        if (controller.state.value.removalNotConfirmedBy.isEmpty()) "Device removed."
                        else "Device removed on the servers that answered. Haydn tells the others as soon as they answer."
                    }
                }
            }
            session != null -> key(session.sessionIdHex) {
                val request = session.pendingRequest
                fun cancel() {
                    action.run("Cancelling…", "Couldn’t cancel linking. Try again.") {
                        controller.cancelDeviceLinkSession()
                        null
                    }
                }
                LaunchedEffect(session.expiresAtMs) {
                    delay((session.expiresAtMs - System.currentTimeMillis()).coerceAtLeast(0))
                    // The controller clears expired codes, including pending requests.
                    controller.pollDeviceLinkSession()
                }
                SheetHint("Your 24 recovery words never leave this phone.")
                if (request == null) {
                    PairingCode(session.pairingLink, action.busy)
                    Button(
                        onClick = {
                            action.run("Checking…", "Couldn’t check for a request. Check your connection.") {
                                val result = controller.pollDeviceLinkSession().getOrThrow()
                                when {
                                    result != null -> null
                                    controller.state.value.activeDeviceLinkSession == null -> "Code expired. Start again."
                                    else -> "No request yet. Scan the code on your other device."
                                }
                            }
                        },
                        modifier = SheetControl, enabled = !action.busy,
                    ) { Text("Check for request") }
                    OutlinedButton(onClick = ::cancel, modifier = SheetControl, enabled = !action.busy) { Text("Cancel") }
                } else if (session.sealedReplyHex != null) {
                    DeviceIdentity(request.deviceLabel, request.deviceIdHex)
                    // Every sync tries again.
                    if (!action.busy) SheetHint("Approved, but your other device hasn’t been told yet. Haydn keeps trying.")
                    OutlinedButton(onClick = ::cancel, modifier = SheetControl, enabled = !action.busy) { Text("Stop trying") }
                } else {
                    LaunchedEffect(request) { if (!action.busy) action.clear() }
                    DeviceIdentity(request.deviceLabel, request.deviceIdHex)
                    SheetHint("Only approve if you started this request and the device ID matches your other screen.")
                    key(request.deviceIdHex) {
                        DeviceConfirmation("Approve", state.wordsSaved, action.busy, ::cancel) { words ->
                            action.run("Linking device…", deviceFailure(state.wordsSaved)) {
                                authenticateForLoginOrLinking(
                                    activity, state, AuthAction.LINK_DEVICE, "Approve device", "Confirm linking ${request.deviceLabel}.",
                                ).getOrThrow()
                                check(session.canApprove(controller.state.value.activeDeviceLinkSession, System.currentTimeMillis()))
                                controller.approveDeviceLinkRequest(words).getOrThrow()
                                "Device approved.".takeIf { controller.state.value.activeDeviceLinkSession == null }
                            }
                        }
                    }
                }
            }
            else -> {
                DeviceList(state, action.busy) {
                    action.clear()
                    removingId = it
                }
                if (state.linkedDevices.any { !it.isCurrentDevice }) {
                    SheetHint("A linked browser works while Haydn is open on this phone.")
                }
                if (state.removalNotConfirmedBy.isNotEmpty()) {
                    SheetHint(
                        "Not confirmed yet by ${state.removalNotConfirmedBy.joinToString { it.substringAfter("://") }}. " +
                            "A device you removed may still have access there.",
                    )
                }
                if (!BuildConfig.LINKED_BROWSER) return@EditorSheet
                SheetHint("A browser contacts the server directly, so the server sees that computer’s IP address together with your account.")
                SheetHint("The page in the browser comes from a website. Whoever runs that website could change the page and read your chats.")
                if (full) SheetHint("Remove a device before linking another.")
                Button(
                    onClick = {
                        action.run("Preparing a code…", "Couldn’t start linking. Check your connection and try again.") {
                            authenticateForLoginOrLinking(
                                activity, state, AuthAction.LINK_DEVICE, "Link browser or device",
                                "Confirm your identity to create a linking code.",
                            ).getOrThrow()
                            check(controller.state.value.activeDeviceLinkSession == null)
                            controller.startDeviceLinkSession().getOrThrow()
                            null
                        }
                    },
                    modifier = SheetControl, enabled = !full && !action.busy,
                ) { Text("Link browser or device") }
            }
        }
    }
}

private fun deviceFailure(wordsSaved: Boolean) = if (wordsSaved) {
    "Couldn’t confirm the change. Check your 24 words and your connection, then try again."
} else "Couldn’t confirm the change. Check your connection and try again."

@Composable
private fun DeviceList(state: HaydnAppState, busy: Boolean, onRemove: (String) -> Unit) {
    val devices = state.linkedDevices.ifEmpty {
        listOf(LinkedDeviceInfo(state.meDeviceIdHex, "This phone", isCurrentDevice = true))
    }
    SheetGroup(state.deviceCountLabel) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            repeat(15) { index ->
                val colors = MaterialTheme.colorScheme
                Spacer(
                    Modifier.weight(1f).height(8.dp)
                        .background(if (index < devices.size) colors.primary else colors.outlineVariant, CircleShape),
                )
            }
        }
        devices.forEachIndexed { index, device ->
            if (index > 0) SheetDivider()
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val name = if (device.isCurrentDevice && device.label == "This phone") "Android phone" else device.label
                DeviceIdentity(name, device.deviceIdHex)
                if (device.notConnectedYet) SheetHint("Not connected yet. If this stays, remove it and link it again.")
                if (device.isCurrentDevice) {
                    Surface(shape = SheetShape, color = MaterialTheme.colorScheme.secondaryContainer) {
                        Text("This phone", Modifier.padding(horizontal = 12.dp, vertical = 6.dp), style = MaterialTheme.typography.labelLarge)
                    }
                } else {
                    TextButton(
                        onClick = { onRemove(device.deviceIdHex) }, enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "Remove $name" },
                    ) {
                        Text("Remove")
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceIdentity(label: String, id: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.titleMedium)
        if (id.isNotBlank()) {
            Text("ID · ${id.take(12).chunked(4).joinToString(" ")}", fontFamily = Mono, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun PairingCode(link: String, busy: Boolean) {
    val context = LocalContext.current
    var copied by remember(link) { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SheetHint("Scan this code or paste the link in Haydn on your other device. The code expires after 5 minutes.")
        HaydnQrPlate(link, size = 240.dp, description = "Device linking QR code")
        Text(link.substringBefore('#'), maxLines = 1, overflow = TextOverflow.Ellipsis, fontFamily = Mono)
        FilledTonalButton(
            onClick = {
                context.copySensitiveLink("Haydn device link", link)
                copied = true
            },
            modifier = SheetControl, enabled = !busy,
        ) {
            Text(if (copied) "Copied" else "Copy link", Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
}
