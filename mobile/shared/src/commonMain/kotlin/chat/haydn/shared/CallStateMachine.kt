package chat.haydn.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Ephemeral TURN REST credentials issued by a Haydn operator (`GET /v1/turn/credentials`).
 * Contains zero user account identifiers.
 */
@Serializable
data class TurnCredentials(
    val urls: List<String>,
    val username: String,
    val credential: String,
    @SerialName("ttl_seconds") val ttlSeconds: Long,
    /** Counted from when this phone started, so that setting its clock changes nothing. Set when the server gives them out. */
    @Transient val goodUntilMs: Long = 0L,
)

enum class CallPhase {
    IDLE,
    OUTGOING_RINGING,
    INCOMING_RINGING,
    CONNECTING,
    ACTIVE,
    ENDED,
}

/** Why a call ended that had to go through a server for calls. */
const val NO_CALL_SERVER = "no_call_server"

enum class IceTransportMode {
    /** Strictly TURN relay candidates only — zero direct-IP fallback (`Hide my IP from contacts` ON). */
    RELAY_ONLY,
    /** Direct P2P with TURN relay fallback. */
    DIRECT_WITH_TURN_FALLBACK,
}

data class ActiveCallState(
    val callIdHex: String = "",
    val conversationId: String = "",
    val peerName: String = "",
    val phase: CallPhase = CallPhase.IDLE,
    val isGroupCall: Boolean = false,
    val groupParticipants: List<String> = emptyList(),
    val callerAccountIdHex: String = "",
    val videoEnabled: Boolean = false,
    /** The other person called or answered with video. It goes on when this phone's own camera is off. */
    val remoteVideo: Boolean = false,
    /** The others in a group call whose cameras are on, in the order in which they turned them on. */
    val cameras: List<CallCamera> = emptyList(),
    val muted: Boolean = false,
    val speakerOn: Boolean = false,
    val frontCamera: Boolean = true,
    val liveMediaActive: Boolean = false,
    val iceMode: IceTransportMode = IceTransportMode.RELAY_ONLY,
    val turnServerLabel: String = "",
    val turnServers: List<TurnCredentials> = emptyList(),
    /** `host:port` of the one that tells this phone its address while none of [turnServers] can. Never when it hides that. */
    val addressServers: List<String> = emptyList(),
    val remoteOfferSdp: String? = null,
    /** When it began to ring. */
    val began: TimeMark? = null,
    /** When the people were connected, by the clock that nobody can set. */
    val startedAtMs: Long? = null,
    /** Goes to the other phone in [EventKind.CallEnd], which takes 64 bytes at most. */
    val endReason: String? = null,
) {
    val hasRoomForCamera: Boolean get() = cameras.size < MAX_CALL_CAMERAS
}

/** Each phone sends its video to everybody itself, so more would be too much for it and its connection. */
const val MAX_CALL_CAMERAS = 4

data class CallCamera(val account: String, val name: String)

/**
 * Pure KMP WebRTC + TURN call state machine and strict IP-privacy ICE candidate filter.
 * Enforces `AGENTS.md` §2.5: NEVER silently fall back from TURN-only protected routing to direct IP!
 */
class CallStateMachine {
    private var current = ActiveCallState()

    val state: ActiveCallState get() = current

    /**
     * Filter an ICE candidate string according to [IceTransportMode].
     * When [IceTransportMode.RELAY_ONLY] is active, ONLY `typ relay` candidates pass —
     * `typ host`, `typ srflx`, and `typ prflx` are strictly dropped to prevent IP leakage.
     */
    fun allowIceCandidate(candidate: String, mode: IceTransportMode = current.iceMode): Boolean {
        val trimmed = candidate.trim()
        if (trimmed.isEmpty()) return false
        return when (mode) {
            IceTransportMode.DIRECT_WITH_TURN_FALLBACK -> true
            IceTransportMode.RELAY_ONLY -> {
                val tokens = trimmed.lowercase().split(Regex("\\s+"))
                val typIndex = tokens.indexOf("typ")
                typIndex >= 0 && tokens.getOrNull(typIndex + 1) == "relay"
            }
        }
    }

    /**
     * Start an outgoing voice or video call using all healthy operator TURN servers.
     * Fails closed if [hideIpFromContacts] is true and no TURN server credentials are available!
     */
    fun startOutgoing(
        callIdHex: String,
        conversationId: String,
        peerName: String,
        video: Boolean,
        hideIpFromContacts: Boolean,
        turn: TurnCredentials?,
    ): Result<ActiveCallState> = startOutgoingMultiTurn(
        callIdHex = callIdHex,
        conversationId = conversationId,
        peerName = peerName,
        video = video,
        hideIpFromContacts = hideIpFromContacts,
        turnServers = listOfNotNull(turn),
    )

    fun startOutgoingMultiTurn(
        callIdHex: String,
        conversationId: String,
        peerName: String,
        video: Boolean,
        hideIpFromContacts: Boolean,
        turnServers: List<TurnCredentials>,
        isGroupCall: Boolean = false,
        groupParticipants: List<String> = emptyList(),
        addressServers: List<String> = emptyList(),
    ): Result<ActiveCallState> {
        if (current.phase != CallPhase.IDLE && current.phase != CallPhase.ENDED) {
            return Result.failure(IllegalStateException("Another call is already active"))
        }
        // Group calls are strictly AUDIO ONLY (never enable video on group calls).
        if (isGroupCall && video) {
            return Result.failure(IllegalArgumentException("Group calls support audio only."))
        }
        val effectiveVideo = if (isGroupCall) false else video
        val validTurn = turnServers.filter { it.urls.isNotEmpty() }
        val iceMode = if (hideIpFromContacts) {
            IceTransportMode.RELAY_ONLY
        } else {
            IceTransportMode.DIRECT_WITH_TURN_FALLBACK
        }
        if (iceMode == IceTransportMode.RELAY_ONLY && validTurn.isEmpty()) {
            return Result.failure(
                IllegalStateException(
                    "Call blocked. No server is available to hide your IP address.",
                ),
            )
        }
        val label = when (validTurn.size) {
            0 -> ""
            1 -> "1 call server"
            else -> "${validTurn.size} call servers"
        }
        current = ActiveCallState(
            callIdHex = callIdHex,
            conversationId = conversationId,
            peerName = peerName,
            phase = CallPhase.OUTGOING_RINGING,
            isGroupCall = isGroupCall,
            groupParticipants = groupParticipants,
            videoEnabled = effectiveVideo,
            muted = false,
            speakerOn = effectiveVideo,
            iceMode = iceMode,
            turnServerLabel = label,
            turnServers = validTurn,
            addressServers = addressServers.takeIf { iceMode != IceTransportMode.RELAY_ONLY }.orEmpty(),
            began = TimeSource.Monotonic.markNow(),
        )
        return Result.success(current)
    }

    /** Receive an incoming Coppice-encrypted `CallOffer`. */
    fun onIncomingOffer(
        callIdHex: String,
        conversationId: String,
        peerName: String,
        video: Boolean,
        peerRequestsRelayOnly: Boolean,
        localHideIp: Boolean,
        sdp: String,
        isGroupCall: Boolean = false,
        groupParticipants: List<String> = emptyList(),
        callerAccountIdHex: String = "",
    ): ActiveCallState? {
        if (current.phase != CallPhase.IDLE && current.phase != CallPhase.ENDED) {
            return null // Busy
        }
        val effectiveVideo = if (isGroupCall) false else video
        val mode = if (localHideIp || peerRequestsRelayOnly) {
            IceTransportMode.RELAY_ONLY
        } else {
            IceTransportMode.DIRECT_WITH_TURN_FALLBACK
        }
        current = ActiveCallState(
            callIdHex = callIdHex,
            conversationId = conversationId,
            peerName = peerName,
            phase = CallPhase.INCOMING_RINGING,
            isGroupCall = isGroupCall,
            groupParticipants = groupParticipants,
            callerAccountIdHex = callerAccountIdHex,
            videoEnabled = effectiveVideo,
            speakerOn = effectiveVideo,
            iceMode = mode,
            remoteOfferSdp = sdp,
            began = TimeSource.Monotonic.markNow(),
        )
        return current
    }

    /** Accept an incoming ringing call (fails closed if RELAY_ONLY and TURN is missing). */
    fun acceptIncoming(
        withVideo: Boolean,
        turn: TurnCredentials?,
    ): Result<ActiveCallState> = acceptIncomingMultiTurn(
        withVideo = withVideo,
        turnServers = listOfNotNull(turn),
    )

    fun acceptIncomingMultiTurn(
        withVideo: Boolean,
        turnServers: List<TurnCredentials>,
        callIdHex: String = current.callIdHex,
        addressServers: List<String> = emptyList(),
    ): Result<ActiveCallState> {
        if (current.phase != CallPhase.INCOMING_RINGING || current.callIdHex != callIdHex) {
            return Result.failure(IllegalStateException("No incoming call to accept"))
        }
        val validTurn = turnServers.filter { it.urls.isNotEmpty() }
        if (current.iceMode == IceTransportMode.RELAY_ONLY && validTurn.isEmpty()) {
            return Result.failure(
                IllegalStateException("Can’t answer. No server is available to hide your IP address."),
            )
        }
        val label = when (validTurn.size) {
            0 -> ""
            1 -> "1 call server"
            else -> "${validTurn.size} call servers"
        }
        val effectiveVideo = if (current.isGroupCall) false else withVideo
        current = current.copy(
            phase = CallPhase.CONNECTING,
            remoteVideo = effectiveVideo && current.videoEnabled,
            videoEnabled = effectiveVideo,
            speakerOn = effectiveVideo,
            turnServerLabel = label,
            turnServers = validTurn,
            addressServers = addressServers.takeIf { current.iceMode != IceTransportMode.RELAY_ONLY }.orEmpty(),
        )
        return Result.success(current)
    }

    /**
     * Audit Neon R5-L02 / Codex R7-M18: record CONNECTING inside state machine when remote CallAnswer arrives,
     * enforcing the strongest routing requirement (`RELAY_ONLY`) from BOTH parties (failing closed if peer
     * requires `RELAY_ONLY` and no TURN relay credentials were provisioned!).
     */
    fun onRemoteAnswerConnecting(callIdHex: String, peerRequestsRelayOnly: Boolean = false, video: Boolean = false): ActiveCallState {
        if (current.callIdHex == callIdHex && current.phase == CallPhase.OUTGOING_RINGING) {
            if (peerRequestsRelayOnly && current.turnServers.isEmpty()) {
                return endCall("no call server")
            }
            val effectiveMode = if (peerRequestsRelayOnly) IceTransportMode.RELAY_ONLY else current.iceMode
            current = current.copy(phase = CallPhase.CONNECTING, iceMode = effectiveMode, remoteVideo = video && !current.isGroupCall)
        }
        return current
    }

    fun onRemoteAnswer(callIdHex: String, nowMs: Long): ActiveCallState {
        if (current.callIdHex == callIdHex && current.phase == CallPhase.OUTGOING_RINGING) {
            current = current.copy(phase = CallPhase.ACTIVE, startedAtMs = nowMs)
        }
        return current
    }

    fun markMediaConnected(callIdHex: String, nowMs: Long): ActiveCallState {
        if (current.callIdHex == callIdHex &&
            (current.phase == CallPhase.CONNECTING || current.phase == CallPhase.OUTGOING_RINGING)
        ) {
            current = current.copy(phase = CallPhase.ACTIVE, liveMediaActive = true, startedAtMs = nowMs)
        }
        return current
    }

    fun toggleMute() = change { copy(muted = !muted) }

    fun toggleSpeaker() = change { copy(speakerOn = !speakerOn) }

    fun toggleVideo() = change { if (isGroupCall && !videoEnabled && !hasRoomForCamera) this else copy(videoEnabled = !videoEnabled) }

    /** Somebody in a group call turned their camera on or off, or left. */
    fun onCamera(callId: String, camera: CallCamera, on: Boolean) = change {
        val others = cameras.filter { it.account != camera.account }
        when {
            callIdHex != callId || !isGroupCall || on == (others.size < cameras.size) -> this
            else -> copy(cameras = if (on) others + camera else others)
        }
    }

    /** Two people can take the last place at the same time. Then the one with the lower account keeps it. */
    fun losesPlaceTo(account: String, me: String, justTurnedOn: Boolean): Boolean =
        current.videoEnabled && justTurnedOn && current.cameras.size >= MAX_CALL_CAMERAS && me > account

    fun onCameraFacing(callId: String, front: Boolean) = change { if (callIdHex == callId) copy(frontCamera = front) else this }

    fun onCameraFailed(callId: String) = change { if (callIdHex == callId) copy(videoEnabled = false) else this }

    /** The call may have ended just before the button was tapped. Then nothing changes. */
    private fun change(next: ActiveCallState.() -> ActiveCallState): ActiveCallState {
        if (current.phase != CallPhase.IDLE && current.phase != CallPhase.ENDED) current = current.next()
        return current
    }

    /** Ends [callIdHex] and returns how it stood. Null if it isn't the current call, and then nothing changes. */
    fun endOnly(callIdHex: String, reason: String): ActiveCallState? {
        val before = current.takeIf { it.callIdHex == callIdHex && it.phase != CallPhase.IDLE } ?: return null
        endCall(reason)
        return before
    }

    fun endCall(reason: String = "hangup"): ActiveCallState {
        current = current.copy(phase = CallPhase.ENDED, endReason = reason)
        return current
    }

    fun resetToIdle(): ActiveCallState {
        current = ActiveCallState()
        return current
    }
}
