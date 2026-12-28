@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.FactCheck
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Badge
import androidx.compose.material.icons.rounded.Block
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import chat.haydn.shared.AppUpdates
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.ServerList
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.P0SelfTestReport
import chat.haydn.ui.variants.codex.Monogram
import kotlinx.coroutines.launch

@Composable
internal fun SettingsSheet(
    state: HaydnAppState,
    controller: HaydnBetaController,
    updates: AppUpdates?,
    serverList: ServerList?,
    initials: String,
    onOpenDevices: () -> Unit,
    p0Report: P0SelfTestReport?,
    onDismiss: () -> Unit,
    onSaveRelayUrls: suspend (List<String>) -> Result<Unit>,
    onUpdateDisplayName: suspend (String) -> Result<Unit>,
    usernameProgress: String?,
    usernameError: String?,
    onPublishHandle: (String) -> Unit,
    onUnpublishHandle: () -> Unit,
    onToggleHideIp: (Boolean) -> Unit,
    onToggleStayConnected: (Boolean) -> Unit,
    onToggleGenericLockscreen: (Boolean) -> Unit,
    onToggleReadReceipts: (Boolean) -> Unit,
    onTogglePrivacyBanner: (Boolean) -> Unit,
    onOpenRecovery: () -> Unit,
    onRunP0Check: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val canUseQuilibrium = remember(controller, serverList) { controller.canUseQuilibrium }
    val readsQuilibrium = remember(controller, state.messagesOverQuilibrium) { controller.readsQuilibrium }
    var linkedDevices by remember { mutableStateOf(false) }
    var blockedPeople by remember(state) { mutableStateOf(controller.blockedPeople()) }
    var showsBlocked by remember { mutableStateOf(false) }
    var networkPrivacy by remember { mutableStateOf(false) }
    var deleteAccount by remember { mutableStateOf(false) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        // The sheet has its own window, including when recovery words are entered for export.
        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn),
        sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ProfileHeader(state, initials, onDismiss)
            if (!state.wordsSaved) SaveWordsCard(onOpenRecovery)
            SheetGroup("Account") {
                DisplayNameRow(state, onUpdateDisplayName)
                SheetDivider()
                ProfilePictureRow(state, controller)
                SheetDivider()
                UsernameRow(state, usernameProgress, usernameError, onPublishHandle, onUnpublishHandle)
                SheetDivider()
                SheetRow("My card", Icons.Rounded.Badge, onClick = onOpenDevices)
                SheetDivider()
                if (state.showsLinkedDevices()) {
                    SheetRow(DEVICES_TITLE, Icons.Rounded.Devices, state.deviceCountLabel) {
                        linkedDevices = true
                    }
                    SheetDivider()
                }
                SheetRow("Delete account", Icons.Rounded.DeleteForever) { deleteAccount = true }
            }

            SheetGroup("Privacy") {
                val inset = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                PasskeyRow(state, controller, inset)
                SheetDivider()
                AppLockRow(state, controller, inset)
                SheetDivider()
                SettingSwitchRow(
                    title = "Privacy notice in chats",
                    subtitle = "Show who can read each chat.",
                    checked = state.showChatPrivacyBanner,
                    modifier = inset,
                    onCheckedChange = onTogglePrivacyBanner,
                )
                SheetDivider()
                SettingSwitchRow(
                    title = "Hide my IP address from contacts",
                    subtitle = "Calls and files then go through a server, and calls stop if it’s unavailable. While this is off, your contacts and people in your voice channels can see your IP address.",
                    checked = state.hideIpFromContacts,
                    modifier = inset,
                    onCheckedChange = onToggleHideIp,
                )
                SheetDivider()
                SettingSwitchRow(
                    title = "Hide from Sia nodes",
                    subtitle = "Files then come through your servers. While this is off, your phone loads them from the computers that store them. Those see your IP address, but not who you are or what’s inside.",
                    checked = state.hideFromSia,
                    modifier = inset,
                    onCheckedChange = { on -> scope.launch { saveOrSay(context) { controller.updatePrivacySettings(hideFromSia = on) } } },
                )
                SheetDivider()
                SettingSwitchRow(
                    title = "Hide details when locked",
                    subtitle = "Don’t show who you’re in a call with. Messages never show on the lock screen.",
                    checked = state.genericLockscreenAlerts,
                    modifier = inset,
                    onCheckedChange = onToggleGenericLockscreen,
                )
                SheetDivider()
                SettingSwitchRow(
                    title = "Typing indicator",
                    subtitle = "In chats with one person, you both see when the other is writing. Turned off, neither of you does.",
                    checked = state.typingIndicatorEnabled,
                    modifier = inset,
                    onCheckedChange = { on -> scope.launch { saveOrSay(context) { controller.updatePrivacySettings(typingIndicatorEnabled = on) } } },
                )
                SheetDivider()
                SettingSwitchRow(
                    title = "Read receipts",
                    subtitle = "In chats with one person, you both see when messages are read. Turned off, neither of you does.",
                    checked = state.readReceiptsEnabled,
                    modifier = inset,
                    onCheckedChange = onToggleReadReceipts,
                )
                if (blockedPeople.isNotEmpty()) {
                    SheetDivider()
                    SheetRow("Blocked people", Icons.Rounded.Block, if (blockedPeople.size == 1) "1 person" else "${blockedPeople.size} people") { showsBlocked = true }
                }
                if (!state.tellAboutPhotoPlaces || !state.askBeforeFiles) {
                    SheetDivider()
                    SheetRow("Ask again before sending files", Icons.Rounded.Restore) {
                        scope.launch { saveOrSay(context) { controller.updatePrivacySettings(tellAboutPhotoPlaces = true, askBeforeFiles = true) } }
                    }
                }
                SheetDivider()
                ExpandableRow("Who can see what?", Icons.Rounded.Visibility) {
                    state.privacyTransparencyRows(serverList, canUseQuilibrium, readsQuilibrium).forEach { row ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(row.observer, style = MaterialTheme.typography.titleSmall)
                            SheetHint(row.visibility)
                        }
                    }
                }
            }

            SheetGroup("Notifications") {
                SettingSwitchRow(
                    title = "Messages in alerts",
                    subtitle = if (state.appLockEnabled) "Alerts say nothing about them while Haydn has a lock of its own."
                    else "While your phone is unlocked, alerts show who wrote and what, and you can answer there. Android and apps that may read your alerts see that too.",
                    checked = state.messagesInAlerts,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    onCheckedChange = { on -> scope.launch { saveOrSay(context) { controller.updatePrivacySettings(messagesInAlerts = on) } } },
                )
                SheetDivider()
                SettingSwitchRow(
                    title = "Stay connected",
                    subtitle = "Get calls and messages while Haydn is closed. Uses more battery.",
                    checked = state.stayConnected,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    onCheckedChange = onToggleStayConnected,
                )
            }

            SheetGroup("Backup & recovery") {
                if (state.wordsSaved) {
                    SheetRow("Recovery words saved", Icons.Rounded.Key, onClick = onOpenRecovery)
                    SheetDivider()
                }
                KeyBackupRow(state, controller)
                SheetDivider()
                MessageBackupRow(state, controller)
            }

            SheetGroup("Server & network") {
                ServerRow(state, serverList, onSaveRelayUrls)
                SheetDivider()
                SettingSwitchRow(
                    title = "Keep each chat on two servers",
                    subtitle = "If one is down, the chat goes on. Both see who chats and when, but not what you write. In each chat, the person who accepted the request decides this for both.",
                    checked = state.keepChatsOnTwoServers,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    onCheckedChange = { on -> scope.launch { saveOrSay(context) { controller.updatePrivacySettings(keepChatsOnTwoServers = on) } } },
                )
                SheetDivider()
                if (canUseQuilibrium) {
                    SettingSwitchRow(
                        title = "Send messages over Quilibrium",
                        subtitle = "A network of nodes that many people run. They see your IP address, but not your account or what you write. It’s used in chats where both of you have this on. Files, calls and usernames still need Haydn’s servers.",
                        checked = state.messagesOverQuilibrium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        onCheckedChange = { on -> scope.launch { saveOrSay(context) { controller.updatePrivacySettings(messagesOverQuilibrium = on) } } },
                    )
                    SheetDivider()
                }
                SheetRow("Network privacy & relay verification", Icons.Rounded.Shield, state.relayStatusLabel) {
                    networkPrivacy = true
                }
            }

            SheetGroup("App") {
                updates?.let {
                    AppUpdateRow(it)
                    SheetDivider()
                }
                AboutRow()
            }

            SheetGroup("Advanced") {
                ExpandableRow("Device self-test", Icons.AutoMirrored.Rounded.FactCheck) {
                    OutlinedButton(onClick = onRunP0Check, modifier = SheetControl) {
                        Text("Run device encryption self-test")
                    }
                    if (p0Report != null) InlineFeedback(p0Report.detail, isError = !p0Report.passed)
                }
            }
        }
    }
    if (linkedDevices) LinkedDevicesSheet(state, controller) { linkedDevices = false }
    if (showsBlocked) BlockedPeopleSheet(blockedPeople, controller, { blockedPeople = controller.blockedPeople() }) { showsBlocked = false }
    if (networkPrivacy) NetworkPrivacySheet(state, controller) { networkPrivacy = false }
    if (deleteAccount) DeleteAccountSheet(state, controller) { deleteAccount = false }
}

/** At the top until it is done, because without the words a lost phone is a lost account. */
@Composable
private fun SaveWordsCard(onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(onClick, shape = SheetShape, color = colors.primaryContainer, contentColor = colors.onPrimaryContainer) {
        Row(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Rounded.Key, null)
            Column(Modifier.weight(1f)) {
                Text("Save your 24 recovery words", style = MaterialTheme.typography.titleMedium)
                Text("Without them, you lose your account if you lose this phone.", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun ProfileHeader(state: HaydnAppState, initials: String, onDismiss: () -> Unit) {
    val below = listOfNotNull(
        "@${state.meHandle}".takeIf { state.publicHandlePublished && state.meHandle.isNotBlank() },
        "Offline".takeUnless { state.relayConnected },
    ).joinToString(" · ")
    Row(
        Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Monogram(initials, account = state.meAccountIdHex, modifier = Modifier.clearAndSetSemantics {})
        Column(Modifier.weight(1f)) {
            Text(state.meName.ifBlank { "You" }, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            if (below.isNotEmpty()) SheetHint(below)
        }
        IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, "Close settings") }
    }
}
