package chat.haydn.app

import chat.haydn.shared.MAX_CALL_CAMERAS
import chat.haydn.shared.CallCamera
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.BoxWithConstraints
import chat.haydn.ui.haydn.LocalPictures
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.CallEnd
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.Group
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material.icons.rounded.VideocamOff
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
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
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import chat.haydn.shared.ActiveCallState
import chat.haydn.shared.CallPhase
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.IceTransportMode
import chat.haydn.ui.model.firstLetter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.webrtc.EglBase
import android.os.SystemClock

internal val ActiveCallState.hasVideo: Boolean get() = videoEnabled && !isGroupCall

/** In a group call, anybody's camera. */
internal val ActiveCallState.showsGroupVideo: Boolean get() = isGroupCall && (videoEnabled || cameras.isNotEmpty())

/** Also while only the other person's camera is on. */
internal val ActiveCallState.showsVideo: Boolean get() = hasVideo || (remoteVideo && !isGroupCall)

internal fun ActiveCallState.callLabel(privacyClaims: Boolean): String {
    val encrypted = privacyClaims && liveMediaActive
    return when {
        showsGroupVideo -> if (encrypted) "Encrypted group video call" else "Group video call"
        isGroupCall -> if (encrypted) "Encrypted group audio call" else "Group audio call"
        showsVideo -> if (encrypted) "Encrypted video call" else "Video call"
        else -> if (encrypted) "Encrypted audio call" else "Audio call"
    }
}

@Composable
internal fun HaydnCallOverlay(
    call: ActiveCallState,
    controller: HaydnBetaController,
    privacyClaims: Boolean,
    /** The other person, not in a group call. */
    account: String?,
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
        // A locked phone can't read the other one's answer, so it must not lock by itself before the call is connected.
        if (call.phase != CallPhase.ACTIVE || call.showsVideo || call.showsGroupVideo) Spacer(Modifier.keepScreenOn())
        key(call.callIdHex) {
            val incoming = call.phase == CallPhase.INCOMING_RINGING
            val showVideo = (call.showsVideo || call.showsGroupVideo) && !incoming
            var egl by remember(controller, showVideo) { mutableStateOf<EglBase.Context?>(null) }
            var failed by remember(controller, showVideo) { mutableStateOf(false) }
            LaunchedEffect(controller, showVideo) {
                if (!showVideo) return@LaunchedEffect
                // Accessing the shared context may initialize the WebRTC factory.
                egl = withContext(Dispatchers.Default) { controller.webRtcEglContext as? EglBase.Context }
                failed = egl == null
            }
            val video = egl?.takeUnless { failed }
            // This window doesn't follow the app's: dark clock and signs on the plain light screen, white ones on the dimmed app or a video.
            val view = LocalView.current
            val darkSigns = !incoming && video == null && MaterialTheme.colorScheme.surface.luminance() > 0.5f
            SideEffect {
                val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
                WindowCompat.getInsetsController(window, view).apply {
                    isAppearanceLightStatusBars = darkSigns
                    isAppearanceLightNavigationBars = darkSigns
                }
            }
            if (incoming) {
                // Ringing takes only the room it needs. The app stays visible, dimmed, behind it.
                Box(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp), contentAlignment = Alignment.TopCenter) {
                    IncomingCall(call, account, privacyClaims, onAnswer, onHangup)
                }
            } else Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
                Box(Modifier.fillMaxSize()) {
                    if (video != null && !call.isGroupCall) {
                        CallVideo(controller, video, local = false, mirror = false, Modifier.fillMaxSize()) { failed = true }
                    }
                    Column(
                        Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                    ) {
                        if (video == null) {
                            CallPerson(call, account, privacyClaims, failed, Modifier.weight(1f).fillMaxWidth())
                        } else {
                            Row(if (call.isGroupCall) Modifier.fillMaxWidth() else Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Surface(
                                    Modifier.weight(1f, fill = false), shape = SheetShape,
                                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                ) {
                                    Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 10.dp)) {
                                        CallName(call, MaterialTheme.typography.titleMedium)
                                        CallStatus(call, MaterialTheme.typography.bodyMedium)
                                        SheetHint(call.details(privacyClaims))
                                    }
                                }
                                if (call.hasVideo && !call.isGroupCall) {
                                    Spacer(Modifier.width(12.dp))
                                    val shape = RoundedCornerShape(LocalVideoRadius)
                                    CallVideo(
                                        controller, video, local = true, mirror = call.frontCamera,
                                        modifier = Modifier.size(96.dp, 136.dp).clip(shape)
                                            .border(1.dp, Color.White.copy(alpha = 0.32f), shape),
                                    ) { failed = true }
                                }
                            }
                        }
                        if (video != null && call.isGroupCall) GroupVideos(call, controller, video, Modifier.weight(1f).fillMaxWidth()) { failed = true }
                        CallControls(call, controller, onResumeVideo, onHangup)
                    }
                }
            }
        }
    }
}

private fun ActiveCallState.details(privacyClaims: Boolean) = callLabel(privacyClaims) + " · " +
    if (iceMode == IceTransportMode.RELAY_ONLY) "Call server required" else "Direct connections allowed"

@Composable
private fun CallAvatar(call: ActiveCallState, account: String?, size: Dp) {
    val picture = account?.let { LocalPictures.current(it) }
    if (picture != null) {
        Image(picture, null, Modifier.size(size).clip(CircleShape), contentScale = ContentScale.Crop)
        return
    }
    Box(
        Modifier.size(size).background(MaterialTheme.colorScheme.primaryContainer, CircleShape).clearAndSetSemantics {},
        contentAlignment = Alignment.Center,
    ) {
        val color = MaterialTheme.colorScheme.onPrimaryContainer
        if (call.isGroupCall) Icon(Icons.Rounded.Group, null, Modifier.size(size / 2), tint = color)
        else {
            // Sized by the circle, not the font setting, so the letter always fits.
            val letter = with(LocalDensity.current) { (size * 0.42f).toSp() }
            Text(firstLetter(call.peerName), color = color, fontSize = letter, lineHeight = letter)
        }
    }
}

@Composable
private fun CallName(call: ActiveCallState, style: TextStyle, align: TextAlign? = null) {
    Text(
        call.peerName, Modifier.semantics { heading() }, style = style, textAlign = align,
        maxLines = 2, overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun IncomingCall(call: ActiveCallState, account: String?, privacyClaims: Boolean, onAnswer: (Boolean) -> Unit, onHangup: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        Modifier.widthIn(max = 480.dp).fillMaxWidth(), shape = RoundedCornerShape(28.dp),
        color = colors.surfaceContainerHigh, shadowElevation = 6.dp,
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                CallAvatar(call, account, 56.dp)
                Column(Modifier.weight(1f)) {
                    CallStatus(call, MaterialTheme.typography.labelLarge)
                    CallName(call, MaterialTheme.typography.titleLarge)
                    SheetHint(call.details(privacyClaims))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AnswerButton(Icons.Rounded.CallEnd, "Decline", "Decline call", colors.error, colors.onError, onHangup)
                AnswerButton(
                    Icons.Rounded.Call, if (call.hasVideo) "Audio" else "Answer", "Answer with audio",
                    if (call.hasVideo) colors.secondaryContainer else colors.primary,
                    if (call.hasVideo) colors.onSecondaryContainer else colors.onPrimary,
                ) { onAnswer(false) }
                if (call.hasVideo) {
                    AnswerButton(Icons.Rounded.Videocam, "Video", "Answer with video", colors.primary, colors.onPrimary) { onAnswer(true) }
                }
            }
        }
    }
}

@Composable
private fun RowScope.AnswerButton(
    icon: ImageVector, label: String, description: String, container: Color, content: Color, onClick: () -> Unit,
) {
    Button(
        onClick, Modifier.weight(1f).heightIn(min = 56.dp).semantics { contentDescription = description },
        colors = ButtonDefaults.buttonColors(containerColor = container, contentColor = content),
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
    ) {
        // Large text goes under the icon, where a narrow button has room for it.
        if (LocalDensity.current.fontScale > 1.3f) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(icon, null)
                Text(label, Modifier.clearAndSetSemantics {}, maxLines = 1, style = MaterialTheme.typography.labelMedium)
            }
        } else {
            Icon(icon, null, Modifier.size(20.dp))
            Spacer(Modifier.width(6.dp))
            Text(label, Modifier.clearAndSetSemantics {}, maxLines = 1)
        }
    }
}

/** Everybody whose camera is on. The others are only heard, and their names are above. */
@Composable
private fun GroupVideos(call: ActiveCallState, controller: HaydnBetaController, egl: EglBase.Context, modifier: Modifier, onFailure: () -> Unit) {
    val others = call.cameras.take(if (call.videoEnabled) MAX_CALL_CAMERAS - 1 else MAX_CALL_CAMERAS)
    val shown: List<CallCamera?> = others + if (call.videoEnabled) listOf(null) else emptyList()
    BoxWithConstraints(modifier) {
        val across = if (shown.size > 2 || maxWidth > maxHeight) 2 else 1
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            shown.chunked(across).forEach { row ->
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { camera ->
                        key(camera?.account) {
                            Box(Modifier.weight(1f).fillMaxHeight().clip(SheetShape)) {
                                CallVideo(controller, egl, local = camera == null, mirror = camera == null && call.frontCamera,
                                    modifier = Modifier.fillMaxSize(), peer = camera, onFailure = onFailure)
                                Surface(Modifier.align(Alignment.BottomStart).padding(8.dp), shape = RoundedCornerShape(12.dp),
                                    color = Color.Black.copy(alpha = 0.55f), contentColor = Color.White) {
                                    Text(camera?.name ?: "You", Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                                        style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Fills the screen of a call without video. */
@Composable
private fun CallPerson(call: ActiveCallState, account: String?, privacyClaims: Boolean, videoFailed: Boolean, modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            CallAvatar(call, account, 144.dp)
            Spacer(Modifier.height(14.dp))
            CallName(call, MaterialTheme.typography.headlineLarge, TextAlign.Center)
            CallStatus(call, MaterialTheme.typography.titleLarge)
            SheetHint(call.details(privacyClaims))
            if (videoFailed) InlineFeedback("Can’t display video. Your camera may still be on.", isError = true)
            if (call.isGroupCall && call.groupParticipants.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    call.groupParticipants.joinToString(", "), style = MaterialTheme.typography.bodyLarge,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

@Composable
private fun CallStatus(call: ActiveCallState, style: TextStyle) {
    var elapsed by remember(call.startedAtMs) { mutableLongStateOf(0L) }
    LaunchedEffect(call.phase, call.startedAtMs) {
        val start = call.startedAtMs ?: return@LaunchedEffect
        while (call.phase == CallPhase.ACTIVE) {
            elapsed = ((SystemClock.elapsedRealtime() - start) / 1000L).coerceAtLeast(0L)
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
        style = style,
    )
}

@Composable
private fun CallControls(
    call: ActiveCallState,
    controller: HaydnBetaController,
    onResumeVideo: () -> Unit,
    onHangup: () -> Unit,
) {
    // WebRTC negotiates a camera track only when starting or accepting with video.
    val negotiatedVideo = rememberSaveable { call.showsVideo }
    // Five buttons have to fit in one row on a narrow phone.
    // In a group anybody can turn a camera on later, once somebody is there.
    val cameraButtons = if (call.isGroupCall) call.phase == CallPhase.ACTIVE || call.videoEnabled else negotiatedVideo
    val noRoom = call.isGroupCall && !call.videoEnabled && !call.hasRoomForCamera
    if (cameraButtons && noRoom) Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { SheetHint("$MAX_CALL_CAMERAS cameras are on. That’s the most in one call.") }
    val button = Modifier.size(if (cameraButtons) 56.dp else 64.dp)
    FlowRow(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(if (cameraButtons) 12.dp else 20.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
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
        if (cameraButtons) {
            FilledTonalIconButton(
                onClick = if (call.videoEnabled) controller::toggleCallVideo else onResumeVideo,
                modifier = button, enabled = !noRoom,
            ) {
                Icon(
                    if (call.videoEnabled) Icons.Rounded.Videocam else Icons.Rounded.VideocamOff,
                    if (call.videoEnabled) "Turn video off" else "Turn video on",
                )
            }
            if (call.videoEnabled) {
                FilledTonalIconButton(onClick = controller::toggleCallCamera, modifier = button) {
                    Icon(Icons.Rounded.Cameraswitch, "Switch camera")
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
            Icon(Icons.Rounded.CallEnd, "End call")
        }
    }
}
