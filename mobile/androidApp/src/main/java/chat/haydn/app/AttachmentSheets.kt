@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.app

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import chat.haydn.shared.VoiceDraftState
import chat.haydn.ui.haydn.HaydnReveal
import chat.haydn.ui.haydn.VoiceNoteState

/** Accessible tap-to-record voice note bar (no hold required). */
@Composable
fun VoiceRecorderBar(
    draft: VoiceDraftState,
    sendBusy: Boolean = false,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onStopForReview: () -> Unit,
    onToggleReviewPlay: () -> Unit,
    onSend: () -> Unit,
    onDiscard: () -> Unit,
) {
    val visible = draft.phase != VoiceDraftState.Phase.IDLE || draft.error != null
    HaydnReveal(visible) {
        // Keep only presentation data during exit. Never retain recorded bytes.
        val phase = rememberExitFrame(visible, draft.phase)
        val secs = (draft.elapsedMs / 1000).coerceAtLeast(0)
        val label = draft.error ?: when (draft.phase) {
            VoiceDraftState.Phase.RECORDING -> "Recording · ${secs}s"
            VoiceDraftState.Phase.PAUSED -> "Paused · ${secs}s"
            VoiceDraftState.Phase.REVIEW -> "Review voice note · ${secs}s"
            VoiceDraftState.Phase.IDLE -> ""
        }
        Surface(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconButton(onClick = onDiscard, enabled = visible) {
                    Icon(Icons.Rounded.Delete, contentDescription = "Discard voice note")
                }
                Text(
                    text = rememberExitFrame(visible, label),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f),
                )
                when (phase) {
                    VoiceDraftState.Phase.RECORDING -> {
                        IconButton(onClick = onPause, enabled = visible) {
                            Icon(Icons.Rounded.Pause, contentDescription = "Pause recording")
                        }
                        IconButton(onClick = onStopForReview, enabled = visible) {
                            Icon(Icons.Rounded.Stop, contentDescription = "Review recording")
                        }
                    }
                    VoiceDraftState.Phase.PAUSED -> {
                        IconButton(onClick = onResume, enabled = visible) {
                            Icon(Icons.Rounded.PlayArrow, contentDescription = "Resume recording")
                        }
                        IconButton(onClick = onStopForReview, enabled = visible) {
                            Icon(Icons.Rounded.Stop, contentDescription = "Review recording")
                        }
                    }
                    VoiceDraftState.Phase.REVIEW -> {
                        IconButton(onClick = onToggleReviewPlay, enabled = visible) {
                            Icon(
                                if (draft.isPlayingReview) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                                contentDescription = if (draft.isPlayingReview) "Pause preview" else "Play preview",
                            )
                        }
                    }
                    VoiceDraftState.Phase.IDLE -> Unit
                }
                if (phase != VoiceDraftState.Phase.IDLE) {
                    IconButton(onClick = onSend, enabled = visible && !sendBusy) {
                        Icon(Icons.AutoMirrored.Rounded.Send, contentDescription = "Send voice note")
                    }
                }
            }
        }
    }
}

@Composable
internal fun AttachmentSheet(
    onDismiss: () -> Unit, onPhoto: () -> Unit, onFile: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
        containerColor = colors.surfaceContainerLow,
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            AttachmentOption(
                Icons.Rounded.Image, "Photo", "Choose a JPEG, PNG or WebP",
                RoundedCornerShape(20.dp, 20.dp, 6.dp, 6.dp), onPhoto,
            )
            AttachmentOption(
                Icons.Rounded.AttachFile, "File", "Documents, PDFs or other files up to 7 MB",
                RoundedCornerShape(6.dp, 6.dp, 20.dp, 20.dp), onFile,
            )
        }
    }
}

@Composable
private fun AttachmentOption(
    icon: ImageVector,
    title: String,
    subtitle: String,
    shape: RoundedCornerShape,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(shape).background(colors.surfaceContainerHigh)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SheetIcon(icon)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleMedium, color = colors.onSurface)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun QuickReactions(enabled: Boolean = true, onReact: (String) -> Unit) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(4.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
        ) {
            listOf("👍", "❤️", "😂", "😮", "😢", "🙏").forEach { emoji ->
                Box(
                    Modifier.clip(CircleShape)
                        .clickable(enabled = enabled, role = Role.Button, onClickLabel = "React") { onReact(emoji) }
                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp).padding(6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(emoji, style = MaterialTheme.typography.titleLarge)
                }
            }
        }
    }
}

@Composable
fun MessageActionsSheet(
    canSend: Boolean = true,
    hasVoiceNote: Boolean,
    hasFileAttachment: Boolean = false,
    onDismiss: () -> Unit,
    onPlayVoiceNote: (() -> Unit)?,
    onSaveFile: (() -> Unit)? = null,
    onReply: () -> Unit,
    onReact: (String) -> Unit,
    onHideHere: () -> Unit,
    voiceState: VoiceNoteState = VoiceNoteState.Idle,
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (canSend) QuickReactions { emoji ->
                onReact(emoji)
                onDismiss()
            }
            if (hasVoiceNote && onPlayVoiceNote != null) {
                Button(
                    onClick = { onPlayVoiceNote(); onDismiss() },
                    enabled = voiceState != VoiceNoteState.Loading,
                    modifier = SheetControl,
                ) {
                    Icon(if (voiceState == VoiceNoteState.Playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null)
                    Spacer(Modifier.width(8.dp))
                    Text(voiceState.actionLabel)
                }
            }
            if (hasFileAttachment && onSaveFile != null) {
                Button(
                    onClick = { onSaveFile(); onDismiss() },
                    modifier = SheetControl,
                ) {
                    Text("Save file")
                }
            }
            if (canSend) {
                FilledTonalButton(
                    onClick = { onReply(); onDismiss() },
                    modifier = SheetControl,
                ) {
                    Text("Reply to message")
                }
            }
            OutlinedButton(
                onClick = { onHideHere(); onDismiss() },
                modifier = SheetControl,
            ) {
                Text("Hide on this phone")
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}
