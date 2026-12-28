package chat.haydn.app

import chat.haydn.shared.CallCamera
import android.graphics.Outline
import android.view.View
import android.view.ViewOutlineProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import chat.haydn.shared.HaydnBetaController
import org.webrtc.EglBase
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

internal val LocalVideoRadius = 16.dp

@Composable
internal fun CallVideo(
    controller: HaydnBetaController,
    egl: EglBase.Context,
    local: Boolean,
    mirror: Boolean,
    modifier: Modifier,
    /** One of the others in a group call. */
    peer: CallCamera? = null,
    onFailure: () -> Unit,
) {
    val context = LocalContext.current
    val radius = with(LocalDensity.current) { LocalVideoRadius.toPx() }
    var renderer by remember(controller, egl, local, peer?.account, context, radius) { mutableStateOf<SurfaceViewRenderer?>(null) }
    DisposableEffect(controller, egl, local, peer?.account, context, radius) {
        val view = SurfaceViewRenderer(context)
        try {
            view.init(egl, null)
            view.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            view.contentDescription = if (local) "Your camera" else if (peer != null) "Video of ${peer.name}" else "Other person’s video"
            if (local) {
                view.setZOrderMediaOverlay(true)
                view.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, outline: Outline) {
                        outline.setRoundRect(0, 0, v.width, v.height, radius)
                    }
                }
                view.clipToOutline = true
                view.addOnLayoutChangeListener { v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
                    if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                        v.invalidateOutline()
                    }
                }
                controller.attachLocalVideoSink(view)
            } else {
                if (peer != null) controller.attachPeerVideoSink(peer.account, view) else controller.attachRemoteVideoSink(view)
            }
            renderer = view
        } catch (_: RuntimeException) {
            onFailure()
        }
        onDispose {
            try {
                if (local) controller.attachLocalVideoSink(null) else if (peer != null) controller.attachPeerVideoSink(peer.account, null) else controller.attachRemoteVideoSink(null)
            } finally {
                view.release()
            }
        }
    }
    renderer?.let { view ->
        AndroidView(factory = { view }, modifier = modifier, update = { it.setMirror(mirror) })
    }
}
