@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.ui.variants.codex

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import chat.haydn.ui.model.ChatMessage
import chat.haydn.ui.model.FileAttachment
import chat.haydn.ui.model.FileNote
import chat.haydn.ui.model.FileTransport
import chat.haydn.ui.model.HaydnFixture
import chat.haydn.ui.model.TrustState
import chat.haydn.ui.model.label
import kotlin.math.roundToInt

@Composable
internal fun ColumnScope.History(
    fixture: HaydnFixture,
    bubble: @Composable (ChatMessage) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(
        Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                Icons.Rounded.Lock,
                null, Modifier.size(16.dp), tint = colors.onSurfaceVariant,
            )
            Text(
                fixture.openingNote(),
                color = colors.onSurfaceVariant, style = type.bodyMedium,
            )
        }
        (fixture.activeConversationTrust as? TrustState.KeyChanged)?.let {
            Text(it.detail, color = Warning, style = type.bodyMedium)
        }
        Text(
            "Today", Modifier.fillMaxWidth().padding(vertical = 8.dp), color = colors.onSurfaceVariant,
            style = type.labelMedium, textAlign = TextAlign.Center,
        )
        val lastOutgoing = fixture.threadMessages.lastOrNull { it.fromMe }
        fixture.threadMessages.forEach { message ->
            Spacer(Modifier.height(if (message.isFirstInRun) 16.dp else 4.dp))
            Box(
                Modifier.fillMaxWidth(),
                contentAlignment = if (message.fromMe) Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                bubble(message)
            }
            if (message == lastOutgoing && message.delivery != null) {
                Text(
                    "${message.delivery.label()} · ${message.timeLabel}",
                    Modifier.align(Alignment.End).padding(top = 8.dp, end = 8.dp),
                    color = colors.onSurfaceVariant, style = type.labelMedium,
                )
            }
        }
    }
}

internal fun ChatMessage.runShape(radius: Int): Shape {
    val outer = radius.dp
    val top = if (isFirstInRun) outer else 4.dp
    val bottom = if (isLastInRun) 12.dp else 4.dp
    return if (fromMe) RoundedCornerShape(outer, top, bottom, outer)
    else RoundedCornerShape(top, outer, outer, bottom)
}

internal enum class TransferStyle { Wave, Ring, PercentWave }

@Composable
internal fun MessageContent(
    fixture: HaydnFixture,
    message: ChatMessage,
    transfer: TransferStyle,
    note: FileNote? = null,
    finalText: @Composable (String, TextStyle) -> Unit,
) {
    message.text?.let {
        if (message.file == null) finalText(it, MaterialTheme.typography.bodyLarge)
        else Text(it, style = MaterialTheme.typography.bodyLarge)
    }
    message.file?.let { FileCard(fixture, it, transfer, note, finalText) }
}

@Composable
private fun FileCard(
    fixture: HaydnFixture,
    file: FileAttachment,
    transfer: TransferStyle,
    note: FileNote?,
    metadata: @Composable (String, TextStyle) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val progress = (note?.progress ?: (file.transport as? FileTransport.Sia)?.downloadingProgress)?.coerceIn(0f, 1f)
    val about = if (note == null) fixture.fileMetaLabel(file) else listOfNotNull(file.sizeLabel, note.text).joinToString(" · ")
    val percent = progress?.let { "${(it * 100).roundToInt()}%" }
    val ring = transfer == TransferStyle.Ring && progress != null
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (ring && progress != null) {
                Box(contentAlignment = Alignment.Center) {
                    CircularWavyProgressIndicator(
                        progress = { progress }, modifier = Modifier.size(56.dp),
                        trackColor = colors.outlineVariant,
                    )
                    BadgeText(percent.orEmpty(), style = type.labelMedium, color = colors.primary)
                }
            } else {
                Box(
                    Modifier.size(40.dp).background(colors.tertiaryContainer, RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    BadgeText(file.typeLabel, color = colors.onTertiaryContainer, style = type.labelMedium)
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(file.name, style = type.titleSmall)
                if (progress == null || ring) {
                    metadata(about, type.bodySmall)
                }
            }
            if (percent != null && transfer == TransferStyle.PercentWave) {
                Text(percent, style = type.labelLarge, color = colors.primary)
            }
        }
        if (progress != null && !ring) {
            LinearWavyProgressIndicator(
                progress = { progress }, modifier = Modifier.fillMaxWidth(),
                trackColor = colors.outlineVariant,
            )
            metadata(about, type.bodySmall)
        }
    }
}

@Composable
internal fun Composer(fixture: HaydnFixture, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val state = rememberTextFieldState()
    Row(
        modifier.fillMaxWidth().padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilledTonalIconButton(onClick = {}) { Icon(Icons.Rounded.Add, "Attach a file") }
        BasicTextField(
            state = state,
            modifier = Modifier.weight(1f),
            lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 4),
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
            cursorBrush = SolidColor(colors.primary),
            decorator = { inner ->
                Box(contentAlignment = Alignment.CenterStart) {
                    if (state.text.isEmpty()) {
                        Text(
                            fixture.composerPlaceholder(fixture.activeConversationFirstName),
                            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                        )
                    }
                    inner()
                }
            },
        )
        FilledIconButton(onClick = {}) { Icon(Icons.AutoMirrored.Rounded.Send, "Send message") }
    }
}
