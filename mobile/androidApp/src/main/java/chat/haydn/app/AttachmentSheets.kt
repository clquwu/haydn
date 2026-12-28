@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.app

import androidx.compose.ui.keepScreenOn
import androidx.compose.runtime.DisposableEffect
import androidx.activity.compose.LocalActivity
import android.content.pm.ActivityInfo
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import chat.haydn.shared.VoiceDraftState
import chat.haydn.ui.haydn.HaydnReveal
import chat.haydn.ui.haydn.quickReactions

/** A finished voice note is never 0 seconds long. */
internal fun voiceSeconds(durationMs: Int): Int = (durationMs / 1000).coerceAtLeast(1)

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
    // Otherwise the screen turns off while somebody talks, which ends the recording. So does turning the phone.
    if (draft.phase == VoiceDraftState.Phase.RECORDING) {
        val activity = LocalActivity.current
        Box(Modifier.keepScreenOn())
        DisposableEffect(activity) {
            val before = activity?.requestedOrientation
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
            onDispose { if (before != null) activity.requestedOrientation = before }
        }
    }
    HaydnReveal(visible) {
        // Keep only presentation data during exit. Never retain recorded bytes.
        val phase = rememberExitFrame(visible, draft.phase)
        val secs = (draft.elapsedMs / 1000).coerceAtLeast(0)
        val label = draft.error ?: when (draft.phase) {
            VoiceDraftState.Phase.RECORDING -> "Recording · ${secs}s"
            VoiceDraftState.Phase.PAUSED -> "Paused · ${secs}s"
            VoiceDraftState.Phase.REVIEW -> "Review voice note · ${voiceSeconds(draft.elapsedMs)}s"
            VoiceDraftState.Phase.IDLE -> ""
        }
        Surface(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.secondaryContainer,
        ) {
            // Large text has no room next to the buttons.
            val above = LocalDensity.current.fontScale > 1.3f
            val status = rememberExitFrame(visible, label)
            Column {
                if (above) {
                    Text(status, Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp), style = MaterialTheme.typography.labelLarge)
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IconButton(onClick = onDiscard, enabled = visible && !sendBusy) {
                        Icon(Icons.Rounded.Delete, contentDescription = "Discard voice note")
                    }
                    if (above) Spacer(Modifier.weight(1f))
                    else Text(status, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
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
                Icons.Rounded.Image, "Photo", "Choose up to $MOST_PHOTOS photos or GIFs",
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
            quickReactions.forEach { emoji ->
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
