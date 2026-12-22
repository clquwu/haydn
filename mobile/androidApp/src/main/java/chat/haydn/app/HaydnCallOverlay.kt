package chat.haydn.app

import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.haydn.shared.ActiveCallState
import chat.haydn.shared.CallPhase
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.IceTransportMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.webrtc.EglBase

internal val ActiveCallState.hasVideo: Boolean get() = videoEnabled && !isGroupCall

internal fun ActiveCallState.callLabel(privacyClaims: Boolean): String {
    val encrypted = privacyClaims && liveMediaActive
    return when {
        isGroupCall -> if (encrypted) "Encrypted group audio call" else "Group audio call"
        hasVideo -> if (encrypted) "Encrypted video call" else "Video call"
        else -> if (encrypted) "Encrypted audio call" else "Audio call"
    }
}

@Composable
internal fun HaydnCallOverlay(
    call: ActiveCallState,
    controller: HaydnBetaController,
    privacyClaims: Boolean,
    onAnswer: (Boolean) -> Unit,
    onResumeVideo: () -> Unit,
    onHangup: () -> Unit,
) {
    // Stay above open sheets, including an incoming call while the user is in Settings.
    Dialog(
        onDismissRequest = {},
        properties = DialogProperties(
            dismissOnBackPress = false, dismissOnClickOutside = false,
            usePlatformDefaultWidth = false, decorFitsSystemWindows = false,
        ),
    ) {
        key(call.callIdHex) {
            val incoming = call.phase == CallPhase.INCOMING_RINGING
            val showVideo = call.hasVideo && !incoming
            var egl by remember(controller, showVideo) { mutableStateOf<EglBase.Context?>(null) }
            var failed by remember(controller, showVideo) { mutableStateOf(false) }
            LaunchedEffect(controller, showVideo) {
                if (!showVideo) return@LaunchedEffect
                // Accessing the shared context may initialize the WebRTC factory.
                egl = withContext(Dispatchers.Default) { controller.webRtcEglContext as? EglBase.Context }
                failed = egl == null
            }
            val video = egl?.takeUnless { failed }
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                Box(Modifier.fillMaxSize()) {
                    if (video != null) {
                        CallVideo(controller, video, local = false, mirror = false, Modifier.fillMaxSize()) { failed = true }
                    }
                    Column(
                        Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        Row(
                            Modifier.weight(1f).fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = if (video == null) Alignment.CenterVertically else Alignment.Top,
                        ) {
                            Surface(
                                Modifier.weight(1f), shape = SheetShape,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ) {
                                Column(
                                    Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(call.callLabel(privacyClaims), style = MaterialTheme.typography.labelLarge)
                                    Text(
                                        call.peerName, Modifier.semantics { heading() },
                                        style = MaterialTheme.typography.headlineSmall,
                                    )
                                    CallStatus(call)
                                    SheetHint(
                                        if (call.iceMode == IceTransportMode.RELAY_ONLY) "Call server required"
                                        else "Direct connections allowed",
                                    )
                                    if (failed) {
                                        InlineFeedback("Can’t display video. Your camera may still be on.", isError = true)
                                    }
                                    if (call.isGroupCall && call.groupParticipants.isNotEmpty()) {
                                        Text("Group members", style = MaterialTheme.typography.titleSmall)
                                        call.groupParticipants.forEach { Text(it) }
                                    }
                                }
                            }
                            if (video != null) {
                                val shape = RoundedCornerShape(LocalVideoRadius)
                                CallVideo(
                                    controller, video, local = true, mirror = call.frontCamera,
                                    modifier = Modifier.size(96.dp, 136.dp).clip(shape)
                                        .border(1.dp, Color.White.copy(alpha = 0.32f), shape),
                                ) { failed = true }
                            }
                        }
                        CallControls(call, controller, onAnswer, onResumeVideo, onHangup)
                    }
                }
            }
        }
    }
}

@Composable
private fun CallStatus(call: ActiveCallState) {
    var elapsed by remember(call.startedAtMs) { mutableLongStateOf(0L) }
    LaunchedEffect(call.phase, call.startedAtMs) {
        val start = call.startedAtMs ?: return@LaunchedEffect
        while (call.phase == CallPhase.ACTIVE) {
            elapsed = ((System.currentTimeMillis() - start) / 1000L).coerceAtLeast(0L)
            delay(1000)
        }
    }
    Text(
        when (call.phase) {
            CallPhase.OUTGOING_RINGING -> "Calling…"
            CallPhase.INCOMING_RINGING -> "Incoming call"
            CallPhase.CONNECTING -> "Connecting…"
            CallPhase.ACTIVE -> "%02d:%02d".format(elapsed / 60, elapsed % 60)
            else -> "Call ended"
        },
        style = MaterialTheme.typography.titleMedium,
    )
}

@Composable
private fun CallControls(
    call: ActiveCallState,
    controller: HaydnBetaController,
    onAnswer: (Boolean) -> Unit,
    onResumeVideo: () -> Unit,
    onHangup: () -> Unit,
) {
    val incoming = call.phase == CallPhase.INCOMING_RINGING
    val button = Modifier.size(56.dp)
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (incoming) {
            FilledIconButton(onClick = { onAnswer(false) }, modifier = button) {
                Icon(Icons.Rounded.Call, "Answer with audio")
            }
            if (call.hasVideo) {
                FilledIconButton(onClick = { onAnswer(true) }, modifier = button) {
                    Icon(Icons.Rounded.Videocam, "Answer with video")
                }
            }
        } else {
            FilledTonalIconButton(onClick = controller::toggleCallMute, modifier = button) {
                Icon(
                    if (call.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                    if (call.muted) "Unmute microphone" else "Mute microphone",
                )
            }
            FilledTonalIconButton(onClick = controller::toggleCallSpeaker, modifier = button) {
                Icon(
                    if (call.speakerOn) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeOff,
                    if (call.speakerOn) "Turn speaker off" else "Turn speaker on",
                )
            }
            // WebRTC negotiates a camera track only when starting or accepting with video.
            val negotiatedVideo = rememberSaveable { call.hasVideo }
            if (!call.isGroupCall && negotiatedVideo) {
                FilledTonalIconButton(
                    onClick = if (call.hasVideo) controller::toggleCallVideo else onResumeVideo,
                    modifier = button,
                ) {
                    Icon(
                        if (call.hasVideo) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                        if (call.hasVideo) "Turn video off" else "Turn video on",
                    )
                }
                if (call.hasVideo) {
                    FilledTonalIconButton(onClick = controller::toggleCallCamera, modifier = button) {
                        Icon(Icons.Rounded.Cameraswitch, "Switch camera")
                    }
                }
            }
        }
        FilledIconButton(
            onClick = onHangup, modifier = button,
            colors = IconButtonDefaults.filledIconButtonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError,
            ),
        ) {
            Icon(Icons.Rounded.CallEnd, if (incoming) "Decline call" else "End call")
        }
    }
}
