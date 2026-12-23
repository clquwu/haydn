@file:OptIn(ExperimentalMaterial3Api::class)

package chat.haydn.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import chat.haydn.shared.DisappearingMessages
import chat.haydn.ui.haydn.DeviceChangedCard
import chat.haydn.ui.model.HaydnFixture
import chat.haydn.ui.model.TrustState
import chat.haydn.ui.variants.codex.Monogram

@Composable
internal fun ChatInfoSheet(
    fixture: HaydnFixture,
    onDismiss: () -> Unit,
    onStartVoiceCall: (() -> Unit)?,
    onStartVideoCall: (() -> Unit)?,
    onNewChat: () -> Unit,
    onArchive: (() -> Unit)?,
    disappearingSeconds: Int,
    onSetDisappearing: ((Int) -> Unit)?,
    /** Null in groups and before the other person has joined. */
    securityCode: String?,
    onCodeChecked: () -> Unit,
) {
    val name = fixture.activeConversationTitle
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Monogram(fixture.activeConversationInitials, modifier = Modifier.clearAndSetSemantics {})
                Column(Modifier.weight(1f)) {
                    Text(name, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                    SheetHint(fixture.chatStatus)
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
                    Icon(Icons.Rounded.Close, "Close chat info")
                }
            }
            if (fixture.activeConversationTrust is TrustState.KeyChanged) {
                DeviceChangedCard(name, onNewChat)
            } else if (fixture.privacyClaims && !fixture.isReadOnlyArchive) {
                SheetHint(
                    if (fixture.hasPreEnrollmentPlaintextIntro) fixture.openingNote()
                    else "New messages are protected automatically.",
                )
            }
            val videoCall = onStartVideoCall.takeIf { fixture.groupMemberNames == null }
            if (onStartVoiceCall != null || videoCall != null) {
                SheetGroup("Calls") {
                    if (onStartVoiceCall != null) {
                        SheetRow("Audio call", Icons.Rounded.Call, onClick = onStartVoiceCall)
                    }
                    if (onStartVoiceCall != null && videoCall != null) SheetDivider()
                    if (videoCall != null) {
                        SheetRow("Video call", Icons.Rounded.Videocam, onClick = videoCall)
                    }
                }
            }
            fixture.groupMemberNames?.let { names ->
                SheetGroup("Group members (${names.size})") {
                    names.forEachIndexed { index, member ->
                        if (index > 0) SheetDivider()
                        Text(member, Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                    }
                }
            }
            if (securityCode != null) {
                SheetGroup("Security code") {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SelectionContainer {
                            Text(
                                securityCode.split(' ').chunked(4).joinToString("\n") { it.joinToString("  ") },
                                style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace,
                            )
                        }
                        SheetHint("$name sees the same code in this chat’s info. Compare the two when you meet, or in another way you trust, but not in this chat. If they differ, somebody may be reading along.")
                        when (val trust = fixture.activeConversationTrust) {
                            is TrustState.Verified -> SheetHint(if (trust.dateLabel.isEmpty()) "You checked this code." else "You checked this code on ${trust.dateLabel}.")
                            TrustState.Unverified -> OutlinedButton(onClick = onCodeChecked, modifier = SheetControl) { Text("The codes are the same") }
                            is TrustState.KeyChanged -> Unit
                        }
                    }
                }
            }
            if (onSetDisappearing != null) {
                SheetGroup("Disappearing messages") {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            DisappearingMessages.choices(disappearingSeconds).forEach { seconds ->
                                FilterChip(
                                    selected = seconds == disappearingSeconds,
                                    onClick = { onSetDisappearing(seconds) },
                                    label = { Text(DisappearingMessages.label(seconds)) },
                                )
                            }
                        }
                        SheetHint("New messages are deleted from every phone in this chat after this time. A phone that is off deletes them when Haydn next runs. Everyone here sees the change.")
                    }
                }
            }
            if (onArchive != null) {
                OutlinedButton(onClick = onArchive, modifier = SheetControl) {
                    Text("Archive this chat and stop sending here")
                }
            }
        }
    }
}
