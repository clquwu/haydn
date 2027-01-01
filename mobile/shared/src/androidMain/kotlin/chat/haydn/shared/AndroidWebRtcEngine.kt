package chat.haydn.shared

import java.nio.ByteBuffer
import org.webrtc.RtpSender
import org.webrtc.MediaStreamTrack
import android.content.Context
import android.media.AudioManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.FrameCryptor
import org.webrtc.FrameCryptorAlgorithm
import org.webrtc.FrameCryptorFactory
import org.webrtc.FrameCryptorKeyDerivationAlgorithm
import org.webrtc.FrameCryptorKeyProvider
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
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Live Android WebRTC Engine (`io.github.webrtc-sdk:android`) wired strictly over Coppice-encrypted
 * signaling (`CallOffer` / `CallAnswer` / `CallIce` / `CallEnd`).
 *
 * Security & product invariants:
 * - **Strict IP privacy (`AGENTS.md §2.5`):** When `iceMode == IceTransportMode.RELAY_ONLY`, configures
 *   `PeerConnection.IceTransportsType.RELAY` AND double-filters every gathered & received ICE candidate
 *   through [isRelayCandidate]. Fails closed if TURN credentials are absent.
 * - **1:1 calls:** Live Audio + Video (camera capturer + local/remote `VideoSink`).
 * - **Group calls:** Everybody connects with everybody (up to 7 peers). Each connection has room for a video from the start,
 *   so turning a camera on needs no new offer. Phones tell each other over it whether theirs is on.
 */
class AndroidWebRtcEngine(
    private val appContext: Context,
    private val onLocalIceCandidate: (callIdHex: String, peerKey: String, sdpMid: String, sdpMLineIndex: Int, candidateSdp: String) -> Unit,
    private val onPeerConnected: (callIdHex: String, peerKey: String) -> Unit,
    private val onPeerDisconnected: (callIdHex: String, peerKey: String, reason: String) -> Unit,
    private val onCameraFacing: (callIdHex: String, front: Boolean) -> Unit = { _, _ -> },
    /** The camera stopped or never started, for example because another app has it, or there is none. */
    private val onCameraFailed: (callIdHex: String) -> Unit = {},
    /** In a group call, the camera of somebody else was turned on or off. */
    private val onPeerCamera: (callIdHex: String, peerKey: String, on: Boolean) -> Unit = { _, _, _ -> },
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
    private val mute = MuteSwitch<String>(microphone = { localAudioTrack?.setEnabled(it) }, later = ::later)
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

    /** What fits the number of people, and what each connection that stands uses. */
    private var packetMs = CallSound.SHORT_MS
    private val packetMsOf = HashMap<String, Int>()
    private val changes = CoroutineScope(SupervisorJob() + callbacks.asCoroutineDispatcher())

    /** A connection's sound, for [MuteSwitch]. */
    private inner class SoundLine(private val sender: RtpSender) : MuteSwitch.Line {
        private var gate: FrameCryptor? = null

        override fun send(on: Boolean) {
            runCatching {
                val parameters = sender.parameters
                parameters.encodings.forEach { it.active = on }
                sender.setParameters(parameters)
            }
        }

        /** WebRTC's own encryption for sound, but without a key: it then lets nothing through. Nothing is encrypted with it here. */
        override fun drop(on: Boolean) {
            runCatching {
                if (on && gate == null) {
                    gate = FrameCryptorFactory.createFrameCryptorForRtpSender(factory, sender, "", FrameCryptorAlgorithm.AES_GCM, noKeys)
                }
                gate?.setEnabled(on)
            }
        }

        override fun close() {
            runCatching { gate?.dispose() }
            gate = null
        }
    }

    private val noKeys: FrameCryptorKeyProvider by lazy {
        FrameCryptorFactory.createFrameCryptorKeyProvider(false, ByteArray(0), 0, ByteArray(0), -1, 1, false, FrameCryptorKeyDerivationAlgorithm.HKDF)
    }

    /** What a connection in a group call has for video. */
    private class PeerVideo(var sender: RtpSender? = null, var channel: DataChannel? = null, var track: VideoTrack? = null)

    private val peerVideos = HashMap<String, PeerVideo>()
    /** The places on the screen, which can be there before the video. */
    private val peerSinks = HashMap<String, VideoSink>()
    private var sendsVideo = false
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
            if (sink != null) {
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

    /** In a group call, where the video of [peerKey] is shown. */
    fun attachPeerVideoSink(peerKey: String, sink: VideoSink?) {
        synchronized(lock) {
            val track = peerVideos[peerKey]?.track
            (if (sink == null) peerSinks.remove(peerKey) else peerSinks.put(peerKey, sink))?.let { runCatching { track?.removeSink(it) } }
            if (sink != null) runCatching { track?.addSink(sink) }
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
                setEnabled(!mute.isMuted)
            }
        }
        if (enableVideo && localVideoTrack == null) {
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
        addressServers: List<String>,
    ): PeerConnection.RTCConfiguration {
        // Somebody who hides their address doesn't show it to these either.
        val asked = if (iceMode == IceTransportMode.RELAY_ONLY) emptyList() else addressServers
        val iceServers = asked.map { PeerConnection.IceServer.builder("stun:$it").createIceServer() } + turnServers.flatMap { cred ->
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
        addressServers: List<String>,
        enableVideo: Boolean,
    ): PeerConnection {
        ensureLocalMediaLocked(enableVideo)
        val f = requireNotNull(factory)
        peerConnections.remove(peerKey)?.let { previous ->
            mute.remove(peerKey)
            packetMsOf.remove(peerKey)
            closeLocked(previous)
            peerVideos.remove(peerKey)
            // Its video is freed with it.
            if (!activeIsGroup) {
                remoteSink?.let { sink -> currentRemoteVideoTrack?.removeSink(sink) }
                currentRemoteVideoTrack = null
            }
        }
        remoteDescSet[peerKey] = false
        iceModes[peerKey] = iceMode
        val cfg = buildRtcConfig(iceMode, turnServers, addressServers)
        var mine: PeerConnection? = null
        val foundWay = AtomicBoolean()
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
                    foundWay.set(true)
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
                            if (activeCallId != callIdHex) return@execute
                            if (activeIsGroup) {
                                if (peerConnections[peerKey] !== mine) return@execute
                                peerVideos.getOrPut(peerKey, ::PeerVideo).track = track
                                peerSinks[peerKey]?.let { track.addSink(it) }
                                return@execute
                            }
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
        localAudioTrack?.let { mute.add(peerKey, SoundLine(pc.addTrack(it, streamIds))) }
        if (enableVideo && !activeIsGroup) {
            localVideoTrack?.let { pc.addTrack(it, streamIds) }
        }
        mine = pc
        peerConnections[peerKey] = pc
        fitPacketsLocked()
        // Only a server for calls can connect this one, and without an answer from any it would ring for nothing. WebRTC
        // itself says "done" either at once, before it knows of a network, or after 40 seconds.
        if (iceMode == IceTransportMode.RELAY_ONLY) {
            later.schedule({ report { if (!foundWay.get()) onPeerDisconnected(callIdHex, peerKey, NO_CALL_SERVER) } }, WAY_MS, TimeUnit.MILLISECONDS)
        }
        return pc
    }

    /** Room for a video in both directions, and a way to say whether the camera is on. [offered] is what the other phone asked for. */
    private fun addRoomForVideoLocked(callIdHex: String, peerKey: String, pc: PeerConnection, offered: String?) {
        if (peerConnections[peerKey] !== pc) return
        // Voice channels have no room for it, and then there is none on this side either.
        if (offered != null && ("m=video" !in offered || "m=application" !in offered)) return
        val video = peerVideos.getOrPut(peerKey, ::PeerVideo)
        val transceiver = if (offered == null) {
            pc.addTransceiver(
                MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV, listOf("haydn-stream")),
            )
        } else {
            pc.transceivers.firstOrNull { it.mediaType == MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO }
                ?.also { it.direction = RtpTransceiver.RtpTransceiverDirection.SEND_RECV }
        }
        // Every phone knows this one. A list of all of them would make the offer too large for a message.
        val formats = factory?.getRtpReceiverCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO)?.codecs.orEmpty()
        val chosen = formats.filter { it.name.equals("VP8", ignoreCase = true) } + formats.filter { it.name.equals("rtx", ignoreCase = true) }.take(1)
        if (chosen.size > 1) transceiver?.setCodecPreferences(chosen)
        video.sender = transceiver?.sender
        val channel = pc.createDataChannel("camera", DataChannel.Init().apply { negotiated = true; id = CAMERA_CHANNEL }) ?: return
        video.channel = channel
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(before: Long) = Unit
            override fun onStateChange() {
                callbacks.execute { synchronized(lock) { if (peerVideos[peerKey] === video) tellCameraLocked(video) } }
            }

            override fun onMessage(buffer: DataChannel.Buffer) {
                val on = buffer.data.remaining() > 0 && buffer.data.get().toInt() == 1
                callbacks.execute {
                    if (synchronized(lock) { activeCallId == callIdHex && peerVideos[peerKey] === video }) onPeerCamera(callIdHex, peerKey, on)
                }
            }
        })
        if (sendsVideo) sendVideoLocked()
    }

    private fun tellCameraLocked(video: PeerVideo) {
        val channel = video.channel ?: return
        if (channel.state() == DataChannel.State.OPEN) {
            channel.send(DataChannel.Buffer(ByteBuffer.wrap(byteArrayOf(if (sendsVideo) 1 else 0)), true))
        }
    }

    /** Gives every connection the picture of the camera, or none. The more people, the smaller the picture. */
    private fun sendVideoLocked() {
        val quality = GroupVideoQuality.of(peerVideos.size)
        for (video in peerVideos.values) runCatching {
            val sender = video.sender ?: return@runCatching
            sender.setTrack(localVideoTrack.takeIf { sendsVideo }, false)
            if (sendsVideo) {
                val parameters = sender.parameters
                parameters.encodings.forEach {
                    it.maxBitrateBps = quality.bitsPerSecond
                    it.maxFramerate = quality.picturesPerSecond
                    it.scaleResolutionDownBy = quality.smallerBy
                }
                sender.setParameters(parameters)
            }
            tellCameraLocked(video)
        }
    }

    /** Create an outgoing real WebRTC SDP offer for `peerKey` (1:1 or one peer in a group audio call). */
    suspend fun createOutgoingOfferSdp(
        callIdHex: String,
        peerKey: String,
        video: Boolean,
        isGroupCall: Boolean,
        /** Not in a voice channel. Its server refuses everything but sound. */
        roomForVideo: Boolean = isGroupCall,
        iceMode: IceTransportMode,
        turnServers: List<TurnCredentials>,
        addressServers: List<String> = emptyList(),
        /** Asked in the same step in which the connection is made, so one that is unwanted by then never opens the microphone. */
        isWanted: () -> Boolean = { true },
    ): String {
        val pc = synchronized(lock) {
            check(isWanted()) { "This call has ended." }
            connectLocked(callIdHex, peerKey, video, isGroupCall, iceMode, turnServers, addressServers)
                .also { if (roomForVideo) addRoomForVideoLocked(callIdHex, peerKey, it, offered = null) }
        }
        return describeThisPhone(pc, takesVideo = (video && !isGroupCall).takeIf { !roomForVideo }, "createOffer", pc::createOffer)
    }

    private fun connectLocked(
        callIdHex: String,
        peerKey: String,
        video: Boolean,
        isGroupCall: Boolean,
        iceMode: IceTransportMode,
        turnServers: List<TurnCredentials>,
        addressServers: List<String>,
    ): PeerConnection {
        check(callIdHex != endedCallId) { "This call has ended." }
        if (activeCallId.isNotEmpty() && activeCallId != callIdHex) endSessionLocked()
        activeCallId = callIdHex
        activeIceMode = iceMode
        activeIsGroup = isGroupCall
        val withVideo = video && !isGroupCall
        configureAudioManager(speaker = desiredSpeaker ?: withVideo)
        return createPeerConnectionLocked(callIdHex, peerKey, iceMode, turnServers, addressServers, withVideo)
    }

    /**
     * Has WebRTC [make] the offer or answer of this phone, and returns it once it counts.
     * Without [takesVideo] the connection says for itself what it takes. "false" would also refuse a video later.
     */
    private suspend fun describeThisPhone(
        pc: PeerConnection,
        takesVideo: Boolean?,
        what: String,
        make: (SdpObserver, MediaConstraints) -> Unit,
    ): String {
        val constraints = MediaConstraints().apply {
            if (takesVideo != null) {
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "$takesVideo"))
            }
        }
        val description = checkNotNull(sdpStep(what) { make(it, constraints) })
        sdpStep("setLocalDescription") { pc.setLocalDescription(it, description) }
        return description.description
    }

    /** Accept an incoming WebRTC SDP offer and return the real local SDP answer. */
    suspend fun acceptIncomingOfferSdp(
        callIdHex: String,
        peerKey: String,
        remoteOfferSdp: String,
        withVideo: Boolean,
        isGroupCall: Boolean,
        roomForVideo: Boolean = isGroupCall,
        iceMode: IceTransportMode,
        turnServers: List<TurnCredentials>,
        addressServers: List<String> = emptyList(),
        isWanted: () -> Boolean = { true },
    ): String {
        val pc = synchronized(lock) {
            check(isWanted()) { "This call has ended." }
            connectLocked(callIdHex, peerKey, withVideo, isGroupCall, iceMode, turnServers, addressServers).also {
                for ((peer, candidate) in ringingIce.take(callIdHex)) {
                    if (iceMode == IceTransportMode.RELAY_ONLY && !isRelayCandidate(candidate.sdp.orEmpty())) continue
                    pendingRemoteIce.addWaitingIce(peer, candidate)
                }
            }
        }
        val ms = setRemoteDescription(pc, SessionDescription.Type.OFFER, remoteOfferSdp)
        remoteDescriptionIsSet(peerKey, pc)
        if (roomForVideo) synchronized(lock) { addRoomForVideoLocked(callIdHex, peerKey, pc, remoteOfferSdp) }
        return describeThisPhone(pc, takesVideo = (withVideo && !isGroupCall).takeIf { !roomForVideo }, "createAnswer", pc::createAnswer)
            .also { connectionStands(peerKey, pc, ms) }
    }

    /** Apply a remote WebRTC SDP answer received over Coppice. */
    suspend fun applyRemoteAnswerSdp(callIdHex: String, peerKey: String, answerSdp: String) {
        val pc = synchronized(lock) {
            if (activeCallId != callIdHex) return
            peerConnections[peerKey] ?: return
        }
        val ms = setRemoteDescription(pc, SessionDescription.Type.ANSWER, answerSdp)
        remoteDescriptionIsSet(peerKey, pc)
        connectionStands(peerKey, pc, ms)
    }

    private fun connectionStands(peerKey: String, pc: PeerConnection, usesPacketMs: Int) = synchronized(lock) {
        if (peerConnections[peerKey] !== pc) return
        packetMsOf[peerKey] = usesPacketMs
        fitPacketsLocked()
    }

    /** Changes the connections that stand, when somebody came or left. One that is still being made gets it right by itself. */
    private fun fitPacketsLocked() {
        packetMs = CallSound.packetMs(people = peerConnections.size + 1, now = packetMs)
        for (peerKey in packetMsOf.filterValues { it != packetMs }.keys) {
            packetMsOf.remove(peerKey)
            val pc = peerConnections[peerKey] ?: continue
            changes.launch { runCatching { connectionStands(peerKey, pc, changePackets(pc)) } }
        }
    }

    /**
     * WebRTC only takes a new length together with a description of the connection. So it gets the same ones again, on this
     * phone only. The sound goes on meanwhile, also if this fails.
     */
    private suspend fun changePackets(pc: PeerConnection): Int {
        val remote = checkNotNull(pc.remoteDescription)
        check(pc.signalingState() == PeerConnection.SignalingState.STABLE)
        if (remote.type == SessionDescription.Type.ANSWER) {
            describeThisPhone(pc, takesVideo = null, "createOffer", pc::createOffer)
            return setRemoteDescription(pc, remote.type, remote.description)
        }
        return setRemoteDescription(pc, remote.type, remote.description)
            .also { describeThisPhone(pc, takesVideo = null, "createAnswer", pc::createAnswer) }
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
            mute.set(muted)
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
            if (activeIsGroup) {
                if (activeCallId.isEmpty()) return
                if (enabled) ensureLocalMediaLocked(enableVideo = true)
                sendsVideo = enabled && localVideoTrack != null
            }
            localVideoTrack?.setEnabled(enabled)
            camera.set(enabled)
            if (activeIsGroup) sendVideoLocked()
            if (enabled && noCamera) cameraFailed(activeCallId)
        }
    }

    /** Afterwards the user can turn it on again. */
    private fun cameraFailed(callId: String): Unit = callbacks.execute {
        synchronized(lock) {
            if (activeCallId != callId) return@execute
            localVideoTrack?.setEnabled(false)
            camera.failed()
            if (sendsVideo) {
                sendsVideo = false
                sendVideoLocked()
            }
        }
        onCameraFailed(callId)
    }

    private fun later(delayMs: Long, action: () -> Unit) {
        later.schedule({ synchronized(lock) { action() } }, delayMs, TimeUnit.MILLISECONDS)
    }

    fun switchCamera() {
        synchronized(lock) {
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
            mute.remove(peerKey)
            packetMsOf.remove(peerKey)
            peerConnections.remove(peerKey)?.let(::closeLocked)
            fitPacketsLocked()
            peerVideos.remove(peerKey)
            if (sendsVideo) sendVideoLocked()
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
        peerVideos.clear()
        sendsVideo = false
        mute.end()
        packetMs = CallSound.SHORT_MS
        packetMsOf.clear()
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

    /** Returns how long the packets of this connection are from now on. */
    private suspend fun setRemoteDescription(pc: PeerConnection, type: SessionDescription.Type, sdp: String): Int {
        val ms = synchronized(lock) { packetMs }
        val pauses = !(appContext.isTestBuild() && java.io.File(appContext.filesDir, "sound-always").exists())
        sdpStep("setRemoteDescription") { pc.setRemoteDescription(it, SessionDescription(type, CallSound.tuned(sdp, ms, pauses = pauses))) }
        return ms
    }

    /** Has WebRTC do one step and waits for its result, which only an offer or answer that it makes has. */
    private suspend fun sdpStep(what: String, ask: (SdpObserver) -> Unit): SessionDescription? {
        val done = CompletableDeferred<SessionDescription?>()
        fun failed(why: String?) { done.completeExceptionally(IllegalStateException(why ?: "$what failed")) }
        ask(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) { done.complete(sdp) }
            override fun onCreateFailure(why: String?) = failed(why)
            override fun onSetSuccess() { done.complete(null) }
            override fun onSetFailure(why: String?) = failed(why)
        })
        return withTimeout(10_000L) { done.await() }
    }

    private companion object {
        /** Longer than any offer or answer may take. */
        const val FREE_AFTER_MS = 60_000L
        const val WAY_MS = 20_000L
        const val CAMERA_CHANNEL = 1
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

/** A phone sends its own video once to each of the others. */
internal data class GroupVideoQuality(val bitsPerSecond: Int, val picturesPerSecond: Int, val smallerBy: Double) {
    companion object {
        fun of(others: Int) = when {
            others <= 2 -> GroupVideoQuality(700_000, 24, 1.0)
            others <= 4 -> GroupVideoQuality(350_000, 20, 1.5)
            else -> GroupVideoQuality(200_000, 15, 2.0)
        }
    }
}
