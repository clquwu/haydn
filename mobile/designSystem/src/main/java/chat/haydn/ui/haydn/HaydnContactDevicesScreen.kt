@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.ui.haydn

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ReportProblem
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chat.haydn.ui.model.FixtureState
import chat.haydn.ui.model.HaydnFixture
import chat.haydn.ui.model.TrustState
import chat.haydn.ui.variants.codex.ContactName
import chat.haydn.ui.variants.codex.DeviceProgress
import chat.haydn.ui.variants.codex.LinkedDevices
import chat.haydn.ui.variants.codex.LocalShowcase
import chat.haydn.ui.variants.codex.PixelFrame

/**
 * Locked Haydn Contact Card & Linked Devices Screen:
 * - Lumen's "My card" layout + 15-pill linked devices bar
 * - Phone Dynamic Color (Material You) via [HaydnTheme]
 * - Only a changed device needs attention.
 */
@Composable
fun HaydnContactDevicesScreen(
    fixture: HaydnFixture = FixtureState.sample(privacyClaims = true),
    modifier: Modifier = Modifier,
    darkTheme: Boolean = true,
    colorSchemeOverride: ColorScheme? = null,
    onClose: (() -> Unit)? = null,
    onShareInvite: (() -> Unit)? = null,
    onScanOrPasteInvite: (() -> Unit)? = null,
    footerContent: (@Composable () -> Unit)? = null,
) {
    HaydnTheme(darkTheme = darkTheme, colorSchemeOverride = colorSchemeOverride) {
        PixelFrame(modifier.fillMaxSize()) {
            val colors = MaterialTheme.colorScheme
            val type = MaterialTheme.typography
            val actions = LocalShowcase.current

            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("My card", Modifier.weight(1f), style = type.headlineLarge)
                    IconButton(onClick = { (onClose ?: actions?.inbox)?.invoke() }) {
                        Icon(Icons.Rounded.Close, "Close")
                    }
                }
                Surface(
                    color = colors.surfaceContainerLow,
                    shape = RoundedCornerShape(24.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            ContactName(fixture)
                            Spacer(Modifier.height(12.dp))
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                FilledTonalButton(
                                    onClick = { onShareInvite?.invoke() },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                    contentPadding = PaddingValues(horizontal = 16.dp),
                                ) {
                                    Icon(Icons.Rounded.Share, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Invite")
                                }
                                TextButton(
                                    onClick = { onScanOrPasteInvite?.invoke() },
                                    modifier = Modifier.heightIn(min = 48.dp),
                                ) {
                                    Icon(Icons.Rounded.ContentPaste, null, Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Paste invite link")
                                }
                            }
                        }
                        // Audit R4-L04: hide decorative placeholder QR until a real invite QR encoder is wired!
                    }
                }
                if (fixture.activeConversationTrust is TrustState.KeyChanged) {
                    DeviceChangedCard(fixture.activeConversationTitle)
                }
                LinkedDevices(fixture, DeviceProgress.Ticks, onLinkBrowser = null)
                footerContent?.invoke()
            }
        }
    }
}

@Composable
fun DeviceChangedCard(name: String, onNewChat: (() -> Unit)? = null) {
    val colors = LocalHaydnSemantics.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = colors.warningContainer, contentColor = colors.onWarningContainer),
        shape = RoundedCornerShape(20.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Rounded.ReportProblem, null, Modifier.size(20.dp))
                Text("Check it’s $name", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            }
            Text(
                "$name’s device changed. Sending is paused until you start a new chat.",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (onNewChat != null) {
                Button(onClick = onNewChat, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text("Start a new chat")
                }
            }
        }
    }
}
