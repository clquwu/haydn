@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.ui.variants.codex

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.progressSemantics
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import chat.haydn.ui.model.DeterministicQrCode
import chat.haydn.ui.model.HaydnFixture
import chat.haydn.ui.model.LinkedDevice

@Composable
internal fun ContactQr(fixture: HaydnFixture, size: Dp) {
    DeterministicQrCode(
        data = fixture.meHandle,
        foreground = Color.Black, background = Color.White,
        modifier = Modifier.size(size).clip(RoundedCornerShape(16.dp)),
        contentDescription = fixture.qrCaption(),
    )
}

@Composable
internal fun ContactName(fixture: HaydnFixture) {
    Text(fixture.meName, style = MaterialTheme.typography.titleLarge)
    Text(
        fixture.meHandle, style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

internal enum class DeviceProgress { Ring, Ticks, Wave }

@Composable
internal fun LinkedDevices(
    fixture: HaydnFixture,
    style: DeviceProgress,
    onLinkBrowser: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val devices = fixture.devices.filterNot { it.isRemoved }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("Linked devices", Modifier.padding(start = 4.dp, bottom = 8.dp), style = type.titleLarge)
        devices.forEachIndexed { index, device ->
            SegmentedListItem(
                shapes = ListItemDefaults.segmentedShapes(index, devices.size),
                modifier = Modifier.fillMaxWidth(),
                colors = ListItemDefaults.segmentedColors(
                    containerColor = if (style == DeviceProgress.Wave) colors.surfaceContainerHigh
                    else colors.surfaceContainer,
                ),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            ) {
                DeviceContent(device, style)
            }
        }
        // Audit R4-L04: hide unfinished browser linking button unless an authorized seed-free callback is supplied!
        if (onLinkBrowser != null) {
            Text(
                "Browsers unused for 30 days are unlinked automatically.",
                Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                color = colors.onSurfaceVariant, style = type.bodySmall,
            )
            Button(onClick = onLinkBrowser, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Icon(Icons.Rounded.Add, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Link a browser")
            }
        }
    }
}

@Composable
private fun DeviceContent(device: LinkedDevice, style: DeviceProgress) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val progress = device.linkProgress
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Icon(
                if (device.isCurrent) Icons.Rounded.Smartphone else Icons.Rounded.DesktopWindows,
                null, tint = colors.primary,
            )
            Column(Modifier.weight(1f)) {
                Text(device.name, style = type.titleMedium)
                Text(
                    if (device.isCurrent) "This phone · ${device.subtitle}" else device.subtitle,
                    style = type.bodySmall, color = colors.onSurfaceVariant,
                )
            }
            if (progress != null) {
                if (style == DeviceProgress.Ring) {
                    CircularWavyProgressIndicator(
                        progress = { progress }, modifier = Modifier.size(36.dp),
                        trackColor = colors.outlineVariant,
                    )
                }
                Text("${device.readyCount} of ${device.totalCount}", style = type.labelLarge, color = colors.primary)
            }
        }
        if (progress != null) {
            when (style) {
                DeviceProgress.Wave -> LinearWavyProgressIndicator(
                    progress = { progress }, modifier = Modifier.fillMaxWidth(),
                    trackColor = colors.outlineVariant,
                )
                DeviceProgress.Ticks -> Row(
                    Modifier.fillMaxWidth().progressSemantics(progress),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    repeat(device.totalCount ?: 0) { index ->
                        val ready = index < (device.readyCount ?: 0)
                        Spacer(
                            Modifier.weight(1f).height(8.dp)
                                .background(if (ready) colors.primary else colors.outlineVariant, RoundedCornerShape(4.dp)),
                        )
                    }
                }
                DeviceProgress.Ring -> Unit
            }
        }
        if (device.waiting.isNotEmpty()) {
            Text("${device.waiting.size} chats waiting", style = type.titleSmall, color = colors.onSurfaceVariant)
            device.waiting.forEach { chat ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(chat.title, Modifier.weight(1f), style = type.labelLarge)
                    Text(
                        chat.reason.removePrefix("Opens here ").replaceFirstChar { it.uppercase() },
                        style = type.bodySmall, color = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
