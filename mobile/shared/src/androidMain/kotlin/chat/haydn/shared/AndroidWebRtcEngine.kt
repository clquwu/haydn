package chat.haydn.shared

import android.content.Context
import android.media.AudioManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Live Android WebRTC Engine (`io.github.webrtc-sdk:android`) wired strictly over Coppice-encrypted
 * signaling (`CallOffer` / `CallAnswer` / `CallIce` / `CallEnd`).
 *
 * Security & product invariants:
 * - **Strict IP privacy (`AGENTS.md §2.5`):** When `iceMode == IceTransportMode.RELAY_ONLY`, configures
 *   `PeerConnection.IceTransportsType.RELAY` AND double-filters every gathered & received ICE candidate
 *   through [CallStateMachine.allowIceCandidate]. Fails closed if TURN credentials are absent.
 * - **1:1 calls:** Live Audio + Video (camera capturer + local/remote `VideoSink`).
 * - **Group calls:** Strictly **Audio-only** multi-peer mesh (up to 7 peers, zero video tracks!).
 */
class AndroidWebRtcEngine(
    private val appContext: Context,
    private val onLocalIceCandidate: (callIdHex: String, peerKey: String, sdpMid: String, sdpMLineIndex: Int, candidateSdp: String) -> Unit,
    private val onPeerConnected: (callIdHex: String, peerKey: String) -> Unit,
    private val onPeerDisconnected: (callIdHex: String, peerKey: String, reason: String) -> Unit,
    private val onCameraFacing: (callIdHex: String, front: Boolean) -> Unit = { _, _ -> },
    /** The camera stopped or never started, for example because another app has it, or there is none. */
    private val onCameraFailed: (callIdHex: String) -> Unit = {},
) {
    private val lock = Any()
    /** WebRTC calls back on the thread that most calls into it wait for. Waiting for a lock there can hang the app. */
    private val callbacks = Executors.newSingleThreadExecutor { Thread(it, "haydn-rtc-callbacks").apply { isDaemon = true } }
    private val later = Executors.newSingleThreadScheduledExecutor { Thread(it, "haydn-rtc-later").apply { isDaemon = true } }
    private var initialized = false
    private var eglBase: EglBase? = null
    private var factory: PeerConnectionFactory? = null

    private var activeCallId: String = ""
    /** An offer or answer for it may still be in the making, and must not turn the microphone on again. */
    private var endedCallId: String = ""
    private var activeIceMode: IceTransportMode = IceTransportMode.RELAY_ONLY
    private var activeIsGroup: Boolean = false
    // Audit H01/M20: persist mute/speaker preference across lazy audio track creation so muting
    // before the first peer connects NEVER silently unmutes the microphone!
    private var desiredMuted: Boolean = false
    private var desiredSpeaker: Boolean? = null
    /** Two engines share the phone's audio. Only the one that set it up may put it back. */
    private var audioConfigured = false
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var videoCapturer: CameraVideoCapturer? = null
    private var noCamera = false
    private val camera: CameraSwitch = CameraSwitch(
        start = {
            val callId = activeCallId
            runCatching { videoCapturer?.startCapture(640, 480, 24) }.onFailure { cameraFailed(callId) }
        },
        stop = { runCatching { videoCapturer?.stopCapture() } },
        later = ::later,
    )
    private var surfaceTextureHelper: SurfaceTextureHelper? = null

    private val peerConnections = ConcurrentHashMap<String, PeerConnection>()
    private val pendingRemoteIce = ConcurrentHashMap<String, MutableList<IceCandidate>>()
    // Room for all seven others in a group.
    private val ringingIce = RingingIceBuffer<IceCandidate>(maxPerCall = 448)
    private val remoteDescSet = ConcurrentHashMap<String, Boolean>()
    private val iceModes = ConcurrentHashMap<String, IceTransportMode>()

    @Volatile
    private var localSink: VideoSink? = null
    @Volatile
    private var remoteSink: VideoSink? = null
    @Volatile
    private var currentRemoteVideoTrack: VideoTrack? = null

    val eglBaseContext: EglBase.Context?
        get() = synchronized(lock) {
            ensureInitializedLocked()
            eglBase?.eglBaseContext
        }

    fun attachLocalVideoSink(sink: VideoSink?) {
        synchronized(lock) {
            localSink?.let { prev -> localVideoTrack?.removeSink(prev) }
            localSink = sink
            if (sink != null && !activeIsGroup) {
                localVideoTrack?.addSink(sink)
            }
        }
    }

    fun attachRemoteVideoSink(sink: VideoSink?) {
        synchronized(lock) {
            remoteSink?.let { prev -> currentRemoteVideoTrack?.removeSink(prev) }
            remoteSink = sink
            if (sink != null && !activeIsGroup) {
                currentRemoteVideoTrack?.addSink(sink)
            }
        }
    }

    private fun ensureInitializedLocked() {
        if (initialized) return
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(appContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions(),
        )
        val egl = EglBase.create()
        eglBase = egl
        val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
        initialized = true
    }

    private fun ensureLocalMediaLocked(enableVideo: Boolean) {
        ensureInitializedLocked()
        val f = requireNotNull(factory)
        if (localAudioTrack == null) {
            val aSrc = f.createAudioSource(MediaConstraints())
            audioSource = aSrc
            localAudioTrack = f.createAudioTrack("haydn-audio-0", aSrc).apply {
                setEnabled(!desiredMuted)
            }
        }
        // Strictly prohibit video capture in group calls!
        if (enableVideo && !activeIsGroup && localVideoTrack == null) {
            val enumerator = Camera2Enumerator(appContext)
            val deviceName = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
                ?: enumerator.deviceNames.firstOrNull()
            if (deviceName != null) {
                val callId = activeCallId
                val capturer = enumerator.createCapturer(deviceName, object : CameraVideoCapturer.CameraEventsHandler {
                    override fun onCameraError(error: String?) = cameraFailed(callId)
                    override fun onCameraDisconnected() = cameraFailed(callId)
                    override fun onCameraFreezed(error: String?) = cameraFailed(callId)
                    override fun onCameraOpening(camera: String?) = Unit
                    override fun onFirstFrameAvailable() = Unit
                    override fun onCameraClosed() = Unit
                })
                if (capturer != null) {
                    val vSrc = f.createVideoSource(capturer.isScreencast)
                    val helper = SurfaceTextureHelper.create("HaydnCaptureThread", eglBase!!.eglBaseContext)
                    capturer.initialize(helper, appContext, vSrc.capturerObserver)
                    videoSource = vSrc
                    videoCapturer = capturer
                    surfaceTextureHelper = helper
                    localVideoTrack = f.createVideoTrack("haydn-video-0", vSrc).apply {
                        setEnabled(camera.isOn)
                        localSink?.let { addSink(it) }
                    }
                    camera.ready()
                    val front = enumerator.isFrontFacing(deviceName)
                    callbacks.execute { onCameraFacing(callId, front) }
                }
            }
            // The call goes on with sound, and the other person's video.
            noCamera = localVideoTrack == null
            if (noCamera) cameraFailed(activeCallId)
        }
    }

    private fun buildRtcConfig(
        iceMode: IceTransportMode,
        turnServers: List<TurnCredentials>,
    ): PeerConnection.RTCConfiguration {
        val iceServers = turnServers.flatMap { cred ->
            cred.urls.map { url ->
                PeerConnection.IceServer.builder(url)
                    .setUsername(cred.username)
                    .setPassword(cred.credential)
                    .createIceServer()
            }
        }
        return PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            // Strictly enforce TURN-only routing whenever IP hiding is requested (zero direct-IP fallback!)
            iceTransportsType = if (iceMode == IceTransportMode.RELAY_ONLY) {
                PeerConnection.IceTransportsType.RELAY
            } else {
                PeerConnection.IceTransportsType.ALL
            }
        }
    }

    private fun createPeerConnectionLocked(
        callIdHex: String,
        peerKey: String,
        iceMode: IceTransportMode,
        turnServers: List<TurnCredentials>,
        enableVideo: Boolean,
    ): PeerConnection {
        ensureLocalMediaLocked(enableVideo)
        val f = requireNotNull(factory)
        peerConnections.remove(peerKey)?.let { previous ->
            closeLocked(previous)
            // Its video is freed with it.
            if (!activeIsGroup) {
                remoteSink?.let { sink -> currentRemoteVideoTrack?.removeSink(sink) }
                currentRemoteVideoTrack = null
            }
        }
        remoteDescSet[peerKey] = false
        iceModes[peerKey] = iceMode
        val cfg = buildRtcConfig(iceMode, turnServers)
        var mine: PeerConnection? = null
        // One that was closed or replaced meanwhile has nothing to say about the person any more.
        fun report(action: () -> Unit) = callbacks.execute {
            if (synchronized(lock) { mine != null && peerConnections[peerKey] === mine }) action()
        }
        val pc = f.createPeerConnection(
            cfg,
            object : PeerConnection.Observer {
                override fun onIceCandidate(candidate: IceCandidate) {
                    val sdp = candidate.sdp.orEmpty()
                    if (iceMode == IceTransportMode.RELAY_ONLY && !isRelayCandidate(sdp)) {
                        return // Double defense: drop any non-relay candidate before encryption
                    }
                    val mid = candidate.sdpMid.orEmpty()
                    val line = candidate.sdpMLineIndex
                    report { onLocalIceCandidate(callIdHex, peerKey, mid, line, sdp) }
                }

                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
                    when (newState) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED,
                        -> report { onPeerConnected(callIdHex, peerKey) }
                        PeerConnection.IceConnectionState.FAILED ->
                            report { onPeerDisconnected(callIdHex, peerKey, "ice_failed") }
                        else -> Unit
                    }
                }

                override fun onTrack(transceiver: RtpTransceiver?) {
                    val track = transceiver?.receiver?.track()
                    if (track is VideoTrack) callbacks.execute {
                        synchronized(lock) {
                            if (activeIsGroup || activeCallId != callIdHex) return@execute
                            remoteSink?.let { prev -> currentRemoteVideoTrack?.removeSink(prev) }
                            currentRemoteVideoTrack = track
                            remoteSink?.let { track.addSink(it) }
                        }
                    }
                }

                override fun onSignalingChange(s: PeerConnection.SignalingState) = Unit
                override fun onIceConnectionReceivingChange(b: Boolean) = Unit
                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState) = Unit
                override fun onIceCandidatesRemoved(c: Array<out IceCandidate>) = Unit
                override fun onAddStream(s: MediaStream) = Unit
                override fun onRemoveStream(s: MediaStream) = Unit
                override fun onDataChannel(d: DataChannel) = Unit
                override fun onRenegotiationNeeded() = Unit
                override fun onAddTrack(r: RtpReceiver, s: Array<out MediaStream>) = Unit
            },
        ) ?: error("Failed to create WebRTC PeerConnection")

        val streamIds = listOf("haydn-stream")
        localAudioTrack?.let { pc.addTrack(it, streamIds) }
        if (enableVideo && !activeIsGroup) {
            localVideoTrack?.let { pc.addTrack(it, streamIds) }
        }
        mine = pc
        peerConnections[peerKey] = pc
        return pc
    }

    /** Create an outgoing real WebRTC SDP offer for `peerKey` (1:1 or one peer in a group audio call). */
    suspend fun createOutgoingOfferSdp(
        callIdHex: String,
        peerKey: String,
        video: Boolean,
        isGroupCall: Boolean,
        iceMode: IceTransportMode,
        turnServers: List<TurnCredentials>,
        /** Asked in the same step in which the connection is made, so one that is unwanted by then never opens the microphone. */
        isWanted: () -> Boolean = { true },
    ): String {
        val effectiveVideo = if (isGroupCall) false else video
        val pc = synchronized(lock) {
            check(callIdHex != endedCallId && isWanted()) { "This call has ended." }
            if (activeCallId.isNotEmpty() && activeCallId != callIdHex) {
                endSessionLocked()
            }
            activeCallId = callIdHex
            activeIceMode = iceMode
            activeIsGroup = isGroupCall
            configureAudioManager(speaker = desiredSpeaker ?: effectiveVideo)
            createPeerConnectionLocked(callIdHex, peerKey, iceMode, turnServers, effectiveVideo)
        }
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", if (effectiveVideo) "true" else "false"))
        }
        val offer = createOfferAsync(pc, constraints)
        setLocalDescAsync(pc, offer)
        return offer.description
    }

    /** Accept an incoming WebRTC SDP offer and return the real local SDP answer. */
    suspend fun acceptIncomingOfferSdp(
        callIdHex: String,
        peerKey: String,
        remoteOfferSdp: String,
        withVideo: Boolean,
        isGroupCall: Boolean,
        iceMode: IceTransportMode,
        turnServers: List<TurnCredentials>,
        isWanted: () -> Boolean = { true },
    ): String {
        val effectiveVideo = if (isGroupCall) false else withVideo
        val pc = synchronized(lock) {
            check(callIdHex != endedCallId && isWanted()) { "This call has ended." }
            if (activeCallId.isNotEmpty() && activeCallId != callIdHex) {
                endSessionLocked()
            }
            activeCallId = callIdHex
            activeIceMode = iceMode
            activeIsGroup = isGroupCall
            configureAudioManager(speaker = desiredSpeaker ?: effectiveVideo)
            createPeerConnectionLocked(callIdHex, peerKey, iceMode, turnServers, effectiveVideo).also {
                for ((peer, candidate) in ringingIce.take(callIdHex)) {
                    if (iceMode == IceTransportMode.RELAY_ONLY && !isRelayCandidate(candidate.sdp.orEmpty())) continue
                    pendingRemoteIce.addWaitingIce(peer, candidate)
                }
            }
        }
        setRemoteDescAsync(pc, SessionDescription(SessionDescription.Type.OFFER, remoteOfferSdp))
        remoteDescriptionIsSet(peerKey, pc)
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", if (effectiveVideo) "true" else "false"))
        }
        val answer = createAnswerAsync(pc, constraints)
        setLocalDescAsync(pc, answer)
        return answer.description
    }

    /** Apply a remote WebRTC SDP answer received over Coppice. */
    suspend fun applyRemoteAnswerSdp(callIdHex: String, peerKey: String, answerSdp: String) {
        val pc = synchronized(lock) {
            if (activeCallId != callIdHex) return
            peerConnections[peerKey] ?: return
        }
        setRemoteDescAsync(pc, SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
        remoteDescriptionIsSet(peerKey, pc)
    }

    /** Add a verified remote ICE candidate received over Coppice (filtering non-relay when RELAY_ONLY). */
    fun addRemoteIceCandidate(
        callIdHex: String,
        peerKey: String,
        sdpMid: String,
        sdpMLineIndex: Int,
        candidateSdp: String,
    ) {
        synchronized(lock) {
            val candidate = IceCandidate(sdpMid, sdpMLineIndex, candidateSdp)
            if (activeCallId != callIdHex) {
                // Still ringing here. acceptIncomingOfferSdp filters these once the ICE mode is known.
                if (activeCallId.isEmpty()) ringingIce.add(callIdHex, peerKey, candidate)
                return
            }
            if ((iceModes[peerKey] ?: activeIceMode) == IceTransportMode.RELAY_ONLY && !isRelayCandidate(candidateSdp)) {
                return
            }
            val pc = peerConnections[peerKey]
            if (pc != null && remoteDescSet[peerKey] == true) {
                pc.addIceCandidate(candidate)
            } else {
                pendingRemoteIce.addWaitingIce(peerKey, candidate)
            }
        }
    }

    /** In one step, so a candidate that arrives meanwhile is neither lost nor given to a newer connection. */
    private fun remoteDescriptionIsSet(peerKey: String, pc: PeerConnection) {
        synchronized(lock) {
            if (peerConnections[peerKey] !== pc) return
            remoteDescSet[peerKey] = true
            pendingRemoteIce.remove(peerKey)?.forEach { pc.addIceCandidate(it) }
        }
    }

    fun setMuted(muted: Boolean) {
        synchronized(lock) {
            desiredMuted = muted
            localAudioTrack?.setEnabled(!muted)
        }
    }

    fun setSpeaker(speakerOn: Boolean) {
        synchronized(lock) {
            desiredSpeaker = speakerOn
            configureAudioManager(speakerOn)
        }
    }

    fun setVideoEnabled(enabled: Boolean) {
        synchronized(lock) {
            if (activeIsGroup) return
            localVideoTrack?.setEnabled(enabled)
            camera.set(enabled)
            if (enabled && noCamera) cameraFailed(activeCallId)
        }
    }

    /** Afterwards the user can turn it on again. */
    private fun cameraFailed(callId: String): Unit = callbacks.execute {
        synchronized(lock) {
            if (activeCallId != callId) return@execute
            localVideoTrack?.setEnabled(false)
            camera.failed()
        }
        onCameraFailed(callId)
    }

    private fun later(delayMs: Long, action: () -> Unit) {
        later.schedule({ synchronized(lock) { action() } }, delayMs, TimeUnit.MILLISECONDS)
    }

    fun switchCamera() {
        synchronized(lock) {
            if (activeIsGroup) return
            val callId = activeCallId
            videoCapturer?.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(front: Boolean) = callbacks.execute { onCameraFacing(callId, front) }
                override fun onCameraSwitchError(error: String?) = Unit
            })
        }
    }

    /**
     * Its memory is given back later: an offer or answer that is still being made uses the connection outside the
     * lock, and using a freed one crashes the app.
     */
    private fun closeLocked(connection: PeerConnection) {
        runCatching { connection.close() }
        later(FREE_AFTER_MS) { runCatching { connection.dispose() } }
    }

    /** Closes the connection to one person in a group call. */
    fun removePeer(callIdHex: String, peerKey: String) {
        synchronized(lock) {
            if (activeCallId != callIdHex) return
            peerConnections.remove(peerKey)?.let(::closeLocked)
            pendingRemoteIce.remove(peerKey)
            remoteDescSet.remove(peerKey)
            iceModes.remove(peerKey)
        }
    }

    /** With [callIdHex], leaves the session of any other call alone. */
    fun endSession(callIdHex: String? = null) {
        synchronized(lock) {
            if (callIdHex != null) endedCallId = callIdHex
            if (callIdHex != null && activeCallId.isNotEmpty() && activeCallId != callIdHex) return
            ringingIce.clear()
            endSessionLocked()
        }
    }

    private fun endSessionLocked() {
        activeCallId = ""
        activeIsGroup = false
        desiredMuted = false
        desiredSpeaker = null
        peerConnections.values.forEach(::closeLocked)
        peerConnections.clear()
        pendingRemoteIce.clear()
        remoteDescSet.clear()
        iceModes.clear()
        camera.end()
        runCatching { videoCapturer?.dispose() }
        videoCapturer = null
        noCamera = false
        runCatching { surfaceTextureHelper?.dispose() }
        surfaceTextureHelper = null
        remoteSink?.let { prev -> currentRemoteVideoTrack?.removeSink(prev) }
        currentRemoteVideoTrack = null
        localSink?.let { prev -> localVideoTrack?.removeSink(prev) }
        runCatching { localVideoTrack?.dispose() }
        localVideoTrack = null
        runCatching { videoSource?.dispose() }
        videoSource = null
        runCatching { localAudioTrack?.dispose() }
        localAudioTrack = null
        runCatching { audioSource?.dispose() }
        audioSource = null
        resetAudioManager()
    }

    private fun configureAudioManager(speaker: Boolean) {
        runCatching {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            audioConfigured = true
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = speaker
        }
    }

    private fun resetAudioManager() {
        if (!audioConfigured) return
        audioConfigured = false
        runCatching {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            @Suppress("DEPRECATION")
            am.isSpeakerphoneOn = false
            am.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun isRelayCandidate(sdp: String): Boolean {
        val tokens = sdp.trim().lowercase().split(Regex("\\s+"))
        val idx = tokens.indexOf("typ")
        return idx >= 0 && tokens.getOrNull(idx + 1) == "relay"
    }

    private suspend fun createOfferAsync(pc: PeerConnection, constraints: MediaConstraints): SessionDescription {
        val d = CompletableDeferred<SessionDescription>()
        pc.createOffer(
            object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription) { d.complete(sdp) }
                override fun onCreateFailure(err: String?) { d.completeExceptionally(IllegalStateException(err ?: "createOffer failed")) }
                override fun onSetSuccess() = Unit
                override fun onSetFailure(err: String?) = Unit
            },
            constraints,
        )
        return withTimeout(10_000L) { d.await() }
    }

    private suspend fun createAnswerAsync(pc: PeerConnection, constraints: MediaConstraints): SessionDescription {
        val d = CompletableDeferred<SessionDescription>()
        pc.createAnswer(
            object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription) { d.complete(sdp) }
                override fun onCreateFailure(err: String?) { d.completeExceptionally(IllegalStateException(err ?: "createAnswer failed")) }
                override fun onSetSuccess() = Unit
                override fun onSetFailure(err: String?) = Unit
            },
            constraints,
        )
        return withTimeout(10_000L) { d.await() }
    }

    private suspend fun setLocalDescAsync(pc: PeerConnection, sdp: SessionDescription) {
        val d = CompletableDeferred<Unit>()
        pc.setLocalDescription(
            object : SdpObserver {
                override fun onSetSuccess() { d.complete(Unit) }
                override fun onSetFailure(err: String?) { d.completeExceptionally(IllegalStateException(err ?: "setLocalDescription failed")) }
                override fun onCreateSuccess(s: SessionDescription) = Unit
                override fun onCreateFailure(err: String?) = Unit
            },
            sdp,
        )
        withTimeout(10_000L) { d.await() }
    }

    private suspend fun setRemoteDescAsync(pc: PeerConnection, sdp: SessionDescription) {
        val d = CompletableDeferred<Unit>()
        pc.setRemoteDescription(
            object : SdpObserver {
                override fun onSetSuccess() { d.complete(Unit) }
                override fun onSetFailure(err: String?) { d.completeExceptionally(IllegalStateException(err ?: "setRemoteDescription failed")) }
                override fun onCreateSuccess(s: SessionDescription) = Unit
                override fun onCreateFailure(err: String?) = Unit
            },
            sdp,
        )
        withTimeout(10_000L) { d.await() }
    }

    private companion object {
        /** Longer than any offer or answer may take. */
        const val FREE_AFTER_MS = 60_000L
    }
}

/**
 * Turns the camera off while a call goes on without video. The other phone only sees a black picture because the
 * disabled track still sends some, so the camera stops a moment later. Not safe for several threads by itself.
 */
internal class CameraSwitch(
    private val start: () -> Unit,
    private val stop: () -> Unit,
    private val later: (Long, () -> Unit) -> Unit,
) {
    private var changes = 0
    private var running = false
    private var ready = false
    /** What the user wants, who can turn the video off before the camera is there. */
    var isOn = true
        private set

    fun ready() {
        ready = true
        set(isOn)
    }

    fun set(on: Boolean) {
        isOn = on
        val change = ++changes
        if (!ready) return
        if (!on) later(BLACK_PICTURES_MS) { if (change == changes) halt() }
        else if (!running) {
            running = true
            start()
        }
    }

    /** One that only froze still has to be stopped. */
    fun failed() {
        halt()
        isOn = false
    }

    /** The next call starts with video on. */
    fun end() {
        halt()
        ready = false
        isOn = true
    }

    private fun halt() {
        if (running) stop()
        running = false
    }

    private companion object {
        const val BLACK_PICTURES_MS = 1_000L
    }
}
