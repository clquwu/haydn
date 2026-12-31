package chat.haydn.shared

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Offers a connection to a person until it stands, and again when it breaks. An offer or its answer gets lost when the
 * connection to the hub does, and nothing else would try again.
 */
internal class VoiceOffers(
    private val scope: CoroutineScope,
    private val everyMs: Long = 15_000L,
    private val isConnected: (String) -> Boolean,
) {
    private val running = ConcurrentHashMap<String, Any>()
    val peers: Set<String> get() = running.keys

    /** [offer] can ask whether it is still wanted. It isn't after [stop], also when the same person was started again. */
    fun start(peer: String, offer: suspend (isWanted: () -> Boolean) -> Unit) {
        val mine = Any()
        if (running.putIfAbsent(peer, mine) != null) return
        scope.launch {
            while (running[peer] === mine) {
                // One that takes too long fails with a cancellation too, and that must not end this.
                if (!isConnected(peer)) runCatching { offer { running[peer] === mine } }
                delay(everyMs)
            }
        }
    }

    fun stop(peer: String) {
        running.remove(peer)
    }

    fun clear() = running.clear()
}

/**
 * What a new connection in a room needs. The room can stay open for longer than the credentials are good, so they are asked
 * for again when they get old. [fetch] gives some that are good for at least half of their time.
 */
internal class RoomTurnServers(private val nowMs: () -> Long, private val fetch: suspend () -> List<TurnCredentials>) {
    private val lock = Mutex()
    private var held = emptyList<TurnCredentials>()
    private var askAgainAtMs = 0L

    suspend fun current(): List<TurnCredentials> = lock.withLock {
        if (nowMs() >= askAgainAtMs) {
            val new = runCatching { fetch() }.getOrDefault(emptyList())
            currentCoroutineContext().ensureActive()
            if (new.isNotEmpty()) held = new
            // If nothing came, everybody in the room would ask again right away, one after the other.
            askAgainAtMs = nowMs() + if (new.isEmpty()) ASK_AGAIN_MS else new.minOf { it.ttlSeconds } * 1000 / 4
        }
        // Old ones are better than none, but not once they expired.
        held.filter { nowMs() < it.goodUntilMs }
    }

    private companion object {
        /** Less than the time between two offers. */
        const val ASK_AGAIN_MS = 10_000L
    }
}

/** The hub doesn't let this account into a voice channel. Trying again right away doesn't help. */
internal class VoiceRefused(val why: String, val fromHub: Boolean = false) : IOException(why)

/** In a room that this phone was in, a missing answer can just be the network. A no from the hub is one: kicked, for example. */
internal fun VoiceRefused.isFinal(wasIn: Boolean) = fromHub || !wasIn

/** Whether the others may hear this phone. Without the hub nobody knows who is still in the room, so not while it is away. */
internal val ActiveSpaceVoiceState.isHeard: Boolean get() = transportLive && !muted

/** The hub forgets a raised hand with the connection, so it has to be told again on the new one. */
internal class RaisedHand {
    @Volatile
    private var again = false

    fun connected(raised: Boolean) {
        again = raised
    }

    fun lowered() {
        again = false
    }

    /** Whether to raise it again, now that the hub lists this phone as [mine]. While that is still the connection before, the hand is up. */
    fun wasLost(mine: SpaceVoiceParticipant?): Boolean {
        if (!again || mine == null || mine.handRaised) return false
        again = false
        return mine.role == VoiceStageRole.LISTENER
    }
}

/** Ends [stream] if nobody [isIn] a while after it asked: a hub doesn't always answer somebody it keeps out. */
internal suspend fun whileLetIn(
    isIn: () -> Boolean, afterMs: Long = 20_000L, stream: suspend (asked: () -> Unit) -> Unit,
) = coroutineScope {
    stream { launch { delay(afterMs); if (!isIn()) throw VoiceRefused(VOICE_NOT_LET_IN) } }
    coroutineContext.cancelChildren()
}

/**
 * Phase 7 Hardened Audio-Only Voice & Large Stage Engine for Haydn Spaces.
 * - Strictly audio-only (`isGroupCall = true`, `video = false`; never opens camera or negotiates `m=video`).
 * - Honors `hideIpFromContacts`: ALWAYS enforces `IceTransportMode.RELAY_ONLY` with TURN credentials,
 *   revalidating the privacy preference immediately before establishing media (zero silent direct-IP fallback!).
 * - Serializes ALL `_activeVoice` transitions under [stateLock] so concurrent callbacks/toggles can NEVER
 *   overwrite a moderator mute or role demotion.
 * - Immediately mutes and tears down WebRTC BEFORE suspending persistence on demotion/mod-mute/eviction.
 * - Fails closed on SFU grant errors/invalid grants; keeps `transportLive = false` when SFU client media
 *   is not connected (never falsely reports `"Audio ready"`).
 */
internal class SpaceVoiceController(
    appContext: Context,
    /** The user's account in a Space. */
    private val meAccountProvider: (spaceId: String) -> String,
    private val hideIpProvider: () -> Boolean,
    private val socks5Provider: () -> String,
    private val turnCredsProvider: suspend (spaceId: String) -> List<TurnCredentials>,
    private val tokenProvider: suspend (hubUrl: String, spaceId: String) -> String,
    private val sfuGrantProvider: suspend (hubUrl: String, spaceId: String, channelId: String) -> SpaceSfuGrantInfo? = { _, _, _ -> null },
    private val onAuthRejected: suspend (hubUrl: String, spaceId: String) -> Unit = { _, _ -> },
    private val onVoiceSnapshot: suspend (SpaceVoiceSnapshot) -> Unit,
    private val sinceStartMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()
    private val stateLock = Any()
    private val sessionGen = AtomicLong(0L)
    private val _activeVoice = MutableStateFlow<ActiveSpaceVoiceState?>(null)
    val activeVoice: StateFlow<ActiveSpaceVoiceState?> = _activeVoice.asStateFlow()

    @Volatile
    private var activeCallId: String = ""
    @Volatile
    private var sawSelfInRoom: Boolean = false
    @Volatile
    private var latestRoomSpeakers: Set<String> = emptySet()
    private val hand = RaisedHand()

    private var sessionJob: Job? = null
    private var outgoingCmds: Channel<String>? = null
    private val connectedPeers = ConcurrentHashMap.newKeySet<String>()
    /** Speakers this phone offers a connection to. */
    private val offers = VoiceOffers(scope) { it in connectedPeers || _activeVoice.value?.transportLive != true }
    /** Speakers whose offer this phone answered. */
    private val answeredPeers = ConcurrentHashMap.newKeySet<String>()
    /** Those whose offer it is answering right now, each with a mark for this one offer. */
    private val answering: ConcurrentMap<String, Any> = ConcurrentHashMap()
    private val peers: Set<String> get() = offers.peers + answeredPeers + connectedPeers

    private fun updateVoiceState(transform: (ActiveSpaceVoiceState) -> ActiveSpaceVoiceState) {
        synchronized(stateLock) {
            val cur = _activeVoice.value ?: return
            _activeVoice.value = transform(cur)
        }
    }

    private val rtc = AndroidWebRtcEngine(
        appContext = appContext,
        onLocalIceCandidate = { callId, peerKey, sdpMid, sdpMLineIndex, candidateSdp ->
            if (callId != activeCallId) return@AndroidWebRtcEngine
            val current = synchronized(stateLock) { _activeVoice.value } ?: return@AndroidWebRtcEngine
            if (current.sfuMode || current.myRole != VoiceStageRole.SPEAKER) return@AndroidWebRtcEngine
            val icePayload = JSONObject()
                .put("sdpMid", sdpMid)
                .put("sdpMLineIndex", sdpMLineIndex)
                .put("candidate", candidateSdp)
                .toString()
            sendSignal(current.spaceId, current.channelId, peerKey, "ice", icePayload)
        },
        onPeerConnected = { callId, peerKey ->
            if (callId != activeCallId) return@AndroidWebRtcEngine
            connectedPeers.add(peerKey)
            updateConnectedCount()
        },
        onPeerDisconnected = { callId, peerKey, _ ->
            if (callId != activeCallId) return@AndroidWebRtcEngine
            connectedPeers.remove(peerKey)
            // Otherwise they noticed it first, and the new connection is on its way.
            if (peerKey !in answering) answeredPeers.remove(peerKey)
            updateConnectedCount()
        },
    )

    private fun updateConnectedCount(transportLive: Boolean? = null) {
        val n = connectedPeers.size
        updateVoiceState { cur ->
            val live = if (cur.sfuMode) false else (transportLive ?: cur.transportLive)
            val label = when {
                cur.sfuMode -> "Large stage waiting for SFU client"
                !live -> "Connecting audio..."
                n == 0 -> "Audio ready"
                n == 1 -> "1 peer connected"
                else -> "$n peers connected"
            }
            cur.copy(
                connectedPeers = n,
                transportLive = live,
                statusLabel = label,
            )
        }
        if (transportLive != null) applyMute()
    }

    private fun applyMute() = synchronized(stateLock) { rtc.setMuted(_activeVoice.value?.isHeard != true) }

    private fun sendSignal(spaceId: String, channelId: String, toAccount: String, kind: String, payload: String) {
        val cmd = JSONObject()
            .put("op", "voice_signal")
            .put("space_id", spaceId)
            .put("channel_id", channelId)
            .put("to_account", toAccount)
            .put("kind", kind)
            .put("payload", payload)
            .toString()
        outgoingCmds?.trySend(cmd)
    }

    /** Audit H-08: strict client-side audio-only SDP gate matching `haydn-space-node`. */
    private fun isStrictAudioOnlySdp(sdp: String): Boolean {
        var sawAudio = false
        for (rawLine in sdp.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            if (line.startsWith("m=", ignoreCase = true)) {
                val media = line.substring(2).trimStart().substringBefore(' ')
                if (media.equals("audio", ignoreCase = true)) {
                    sawAudio = true
                } else {
                    return false
                }
            }
        }
        return sawAudio
    }

    private fun dropPeer(callId: String, peerId: String) {
        offers.stop(peerId)
        answering.remove(peerId)
        answeredPeers.remove(peerId)
        connectedPeers.remove(peerId)
        rtc.removePeer(callId, peerId)
    }

    private fun teardownMeshMedia() {
        rtc.setMuted(true)
        offers.clear()
        answering.clear()
        answeredPeers.clear()
        connectedPeers.clear()
        rtc.endSession()
        // Ending a session forgets the mute. The next connection must start muted, as the screen shows.
        rtc.setMuted(true)
    }

    /** Stops sending and playing at once, for example because a call starts. [leave] tidies up afterwards. */
    fun silence() {
        if (synchronized(stateLock) { _activeVoice.value } == null) return
        sessionGen.incrementAndGet()
        activeCallId = ""
        teardownMeshMedia()
    }

    suspend fun join(
        hubUrl: String,
        spaceId: String,
        channelId: String,
        channelName: String,
    ) = lifecycleMutex.withLock {
        leaveLocked()
        val cleanHub = canonicalizeOperatorOriginUrl(hubUrl, allowLanHttp = false)
            ?: throw IllegalArgumentException("Invalid Space hub URL.")
        val me = meAccountProvider(spaceId)
        require(me.isNotBlank()) { "Finish account setup before joining voice." }

        val proxy = socks5Provider()
        val turnServers = RoomTurnServers(sinceStartMs) { turnCredsProvider(spaceId) }
        // With the IP address hidden, no connection can come about without them. It is tried again later.
        suspend fun serversFor(mode: IceTransportMode) = turnServers.current().also {
            check(it.isNotEmpty() || mode != IceTransportMode.RELAY_ONLY) { "No call server can be used right now." }
        }
        // Ends here if the person left the screen meanwhile.
        val hasTurn = turnServers.current().isNotEmpty()
        // Audit H-K2: revalidate `hideIpProvider()` AFTER suspending TURN fetch so mid-join privacy toggle fails closed!
        val hideIp = hideIpProvider()
        val iceMode = if (hideIp) {
            require(hasTurn) {
                "Relay-only voice requires a TURN server while IP hiding is on."
            }
            IceTransportMode.RELAY_ONLY
        } else {
            IceTransportMode.DIRECT_WITH_TURN_FALLBACK
        }

        val gen = sessionGen.incrementAndGet()
        val callId = "space:$gen:$spaceId:$channelId"
        activeCallId = callId
        sawSelfInRoom = false
        latestRoomSpeakers = emptySet()
        // None may get lost while the connection is slow, or the hub and this phone disagree about who is muted.
        val cmds = Channel<String>(Channel.UNLIMITED)
        outgoingCmds = cmds
        offers.clear()
        answeredPeers.clear()
        connectedPeers.clear()
        // Fail-closed: keep mic muted until server confirms role & speaking permission!
        rtc.setMuted(true)
        rtc.setSpeaker(true)
        synchronized(stateLock) {
            _activeVoice.value = ActiveSpaceVoiceState(
                spaceId = spaceId,
                channelId = channelId,
                channelName = channelName,
                muted = true,
                speakerOn = true,
                connectedPeers = 0,
                relayOnlyEnforced = iceMode == IceTransportMode.RELAY_ONLY,
                transportLive = false,
                statusLabel = "Connecting audio...",
                myRole = VoiceStageRole.LISTENER,
                handRaised = false,
                mutedByMod = false,
                sfuMode = false,
            )
        }

        sessionJob = scope.launch {
            var backoffMs = 1_000L
            var wasIn = false
            while (sessionGen.get() == gen) {
                try {
                    // The servers for calls were chosen for the other one, and WebRTC connects to them itself.
                    if (socks5Provider() != proxy) {
                        updateVoiceState { it.copy(transportLive = false, statusLabel = "Paused: the proxy changed") }
                        teardownMeshMedia()
                        break
                    }
                    // Revalidate IP-hiding policy on every reconnect attempt!
                    if (hideIpProvider() && iceMode != IceTransportMode.RELAY_ONLY) {
                        updateVoiceState {
                            it.copy(transportLive = false, statusLabel = "Paused: IP hiding turned on")
                        }
                        teardownMeshMedia()
                        break
                    }
                    val token = tokenProvider(cleanHub, spaceId)
                    if (sessionGen.get() != gen) break
                    var admitted = false
                    whileLetIn(isIn = { sawSelfInRoom }) { asked -> SpaceWebSocketClient(socks5ProxyAddress = socks5Provider()).streamSession(
                        hubUrl = cleanHub,
                        sessionToken = token,
                        spaceId = spaceId,
                        channelId = null,
                        outgoingCommands = cmds,
                        onConnected = {
                            if (sessionGen.get() != gen) return@streamSession
                            // Left from the connection before. The hub takes nothing from somebody who isn't in the room yet.
                            while (cmds.tryReceive().isSuccess) Unit
                            sawSelfInRoom = false
                            hand.connected(synchronized(stateLock) { _activeVoice.value?.handRaised } == true)
                            val joinCmd = JSONObject()
                                .put("op", "voice_join")
                                .put("space_id", spaceId)
                                .put("channel_id", channelId)
                                .put("muted", synchronized(stateLock) { _activeVoice.value?.muted } != false)
                                .toString()
                            cmds.trySend(joinCmd)
                            asked()
                        },
                        onRefused = { error ->
                            if (error == "voice_room_full" && !sawSelfInRoom) throw VoiceRefused(VOICE_ROOM_FULL, fromHub = true)
                            if (error == "voice_denied" && !sawSelfInRoom) throw VoiceRefused(VOICE_NOT_LET_IN, fromHub = true)
                        },
                        onAuthRejected = {
                            onAuthRejected(cleanHub, spaceId)
                        },
                        onVoiceState = { snap ->
                            if (sessionGen.get() != gen) return@streamSession
                            val allRoomPeers = snap.channels[channelId].orEmpty()
                            val myEntry = allRoomPeers.firstOrNull { it.accountIdHex == me }
                            val speakers = allRoomPeers.filter { it.role == VoiceStageRole.SPEAKER }
                            val listenersCount = allRoomPeers.size - speakers.size
                            latestRoomSpeakers = speakers.map { it.accountIdHex }.toSet()
                            // Someone who left, was removed or moved to the audience must not hear the room any more.
                            val gone = peers - latestRoomSpeakers
                            for (peerId in gone) dropPeer(callId, peerId)
                            if (gone.isNotEmpty()) updateConnectedCount()

                            // Audit H-K2: apply forced mute & teardown IMMEDIATELY BEFORE any suspending work!
                            val wasInRoom = sawSelfInRoom
                            if (myEntry != null) {
                                sawSelfInRoom = true
                                wasIn = true
                            }
                            val evictedAfterJoin = wasInRoom && myEntry == null
                            val nextRole = when {
                                myEntry != null -> myEntry.role
                                evictedAfterJoin -> VoiceStageRole.LISTENER
                                else -> synchronized(stateLock) { _activeVoice.value?.myRole ?: VoiceStageRole.LISTENER }
                            }
                            val myMutedByMod = myEntry?.mutedByMod ?: evictedAfterJoin
                            val mustForceMute = evictedAfterJoin || nextRole == VoiceStageRole.LISTENER || myMutedByMod

                            val backAgain = admitted && myEntry != null && synchronized(stateLock) { _activeVoice.value?.statusLabel } == "Removed from stage"
                            var shouldTeardown = false
                            var sfuActive = false
                            updateVoiceState { cur ->
                                val demoted = cur.myRole == VoiceStageRole.SPEAKER && nextRole == VoiceStageRole.LISTENER
                                if (demoted || evictedAfterJoin) {
                                    shouldTeardown = true
                                }
                                sfuActive = cur.sfuMode
                                // The connections of a speaker before this one took the choice with them.
                                if (cur.myRole == VoiceStageRole.LISTENER && nextRole == VoiceStageRole.SPEAKER && !sfuActive) {
                                    rtc.setSpeaker(cur.speakerOn)
                                }
                                val nextMuted = if (mustForceMute || sfuActive) true else cur.muted
                                cur.copy(
                                    muted = nextMuted,
                                    myRole = nextRole,
                                    handRaised = myEntry?.handRaised ?: (cur.handRaised && !evictedAfterJoin),
                                    mutedByMod = myMutedByMod,
                                    speakerCount = speakers.size,
                                    listenerCount = listenersCount,
                                    statusLabel = if (evictedAfterJoin) "Removed from stage" else cur.statusLabel,
                                )
                            }
                            if (shouldTeardown) {
                                teardownMeshMedia()
                            } else if (mustForceMute || sfuActive) {
                                rtc.setMuted(true)
                            }

                            if (hand.wasLost(myEntry)) raiseHand(true)

                            if (backAgain && !sfuActive) updateConnectedCount(transportLive = true)

                            if (myEntry != null && !admitted) {
                                // The hub only says how the sound travels to somebody it has in the room.
                                val grant = sfuGrantProvider(cleanHub, spaceId, channelId)
                                    ?: throw IOException("The hub didn't say how to connect the audio")
                                if (sessionGen.get() != gen) return@streamSession
                                admitted = true
                                backoffMs = 1_000L
                                if (grant.mode == "sfu") {
                                    val grantValid = !grant.canPublishVideo &&
                                        !grant.sfuUrl.isNullOrBlank() &&
                                        !grant.token.isNullOrBlank() &&
                                        grant.expiresAtMs > System.currentTimeMillis()
                                    sfuActive = true
                                    teardownMeshMedia()
                                    updateVoiceState {
                                        it.copy(
                                            sfuMode = true,
                                            muted = true,
                                            transportLive = false,
                                            statusLabel = if (grantValid) {
                                                "Large stage waiting for SFU client"
                                            } else {
                                                "SFU grant invalid"
                                            },
                                        )
                                    }
                                } else {
                                    sfuActive = false
                                    updateVoiceState { it.copy(sfuMode = false) }
                                    updateConnectedCount(transportLive = true)
                                }
                            }

                            onVoiceSnapshot(snap)

                            if (admitted && !sfuActive && !evictedAfterJoin && nextRole == VoiceStageRole.SPEAKER) {
                                val meshPeers = speakers.take(MAX_MESH_PEERS)
                                for (p in meshPeers) {
                                    val peerId = p.accountIdHex
                                    if (me < peerId && peerId !in peers && peers.size < MAX_MESH_PEERS) offers.start(peerId) { isMine ->
                                        val servers = serversFor(iceMode)
                                        // The person can have left or been moved to the audience meanwhile, and so can this one.
                                        val isWanted = { isMine() && sessionGen.get() == gen }
                                        val offerSdp = rtc.createOutgoingOfferSdp(
                                            callIdHex = callId,
                                            peerKey = peerId,
                                            video = false,
                                            isGroupCall = true,
                                            roomForVideo = false,
                                            iceMode = iceMode,
                                            turnServers = servers,
                                            isWanted = isWanted,
                                        )
                                        if (isWanted()) sendSignal(spaceId, channelId, peerId, "offer", offerSdp)
                                    }
                                }
                            }
                        },
                        onVoiceSignal = { sig ->
                            if (sessionGen.get() != gen || sig.channelId != channelId) return@streamSession
                            if (sig.fromAccount == me) return@streamSession
                            val cur = synchronized(stateLock) { _activeVoice.value } ?: return@streamSession
                            // Audit H-K2: strictly disable mesh signaling when SFU mode is active or caller is a Listener!
                            if (cur.sfuMode || cur.myRole != VoiceStageRole.SPEAKER) return@streamSession
                            when (sig.kind) {
                                "offer" -> {
                                    if (sig.fromAccount >= me) return@streamSession
                                    if (sig.fromAccount !in latestRoomSpeakers) return@streamSession
                                    if (!isStrictAudioOnlySdp(sig.payload)) return@streamSession
                                    if (sig.fromAccount !in peers && peers.size >= MAX_MESH_PEERS) return@streamSession
                                    val mine = Any()
                                    if (answering.putIfAbsent(sig.fromAccount, mine) != null) return@streamSession
                                    val isWanted = { answering[sig.fromAccount] === mine && sessionGen.get() == gen }
                                    // They only offer again when their connection doesn't stand, so this one replaces it.
                                    answeredPeers.add(sig.fromAccount)
                                    if (connectedPeers.remove(sig.fromAccount)) updateConnectedCount()
                                    launch {
                                        runCatching {
                                            val servers = serversFor(iceMode)
                                            val answerSdp = rtc.acceptIncomingOfferSdp(
                                                callIdHex = callId,
                                                peerKey = sig.fromAccount,
                                                remoteOfferSdp = sig.payload,
                                                withVideo = false,
                                                isGroupCall = true,
                                                roomForVideo = false,
                                                iceMode = iceMode,
                                                turnServers = servers,
                                                isWanted = isWanted,
                                            )
                                            if (isWanted()) sendSignal(spaceId, channelId, sig.fromAccount, "answer", answerSdp)
                                        }.onFailure { if (answering[sig.fromAccount] === mine) answeredPeers.remove(sig.fromAccount) }
                                        answering.remove(sig.fromAccount, mine)
                                    }
                                }
                                "answer" -> {
                                    if (sig.fromAccount !in offers.peers) return@streamSession
                                    if (!isStrictAudioOnlySdp(sig.payload)) return@streamSession
                                    launch {
                                        if (sessionGen.get() != gen) return@launch
                                        runCatching {
                                            rtc.applyRemoteAnswerSdp(callId, sig.fromAccount, sig.payload)
                                        }
                                    }
                                }
                                "ice" -> {
                                    if (sig.fromAccount !in offers.peers && sig.fromAccount !in answeredPeers) return@streamSession
                                    val obj = runCatching { JSONObject(sig.payload) }.getOrNull()
                                    if (obj != null) {
                                        rtc.addRemoteIceCandidate(
                                            callIdHex = callId,
                                            peerKey = sig.fromAccount,
                                            sdpMid = obj.optString("sdpMid"),
                                            sdpMLineIndex = obj.optInt("sdpMLineIndex", 0),
                                            candidateSdp = obj.optString("candidate"),
                                        )
                                    }
                                }
                            }
                        },
                    ) }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Throwable) {
                    if (e is VoiceRefused && e.isFinal(wasIn) && sessionGen.get() == gen) {
                        teardownMeshMedia()
                        updateVoiceState { it.copy(muted = true, myRole = VoiceStageRole.LISTENER, handRaised = false, transportLive = false, statusLabel = e.why) }
                        break
                    }
                }
                if (sessionGen.get() != gen) break
                updateVoiceState { it.copy(transportLive = false, statusLabel = "Reconnecting audio...") }
                applyMute()
                delay(backoffMs)
                backoffMs = (backoffMs * 2L).coerceAtMost(10_000L)
            }
        }
    }

    fun toggleMute() {
        val nextMuted: Boolean
        synchronized(stateLock) {
            val cur = _activeVoice.value ?: return
            // Listeners, mod-muted users, and SFU-pending sessions CANNOT self-unmute!
            if (cur.sfuMode || cur.myRole == VoiceStageRole.LISTENER || cur.mutedByMod) {
                rtc.setMuted(true)
                return
            }
            nextMuted = !cur.muted
            _activeVoice.value = cur.copy(muted = nextMuted)
            applyMute()
        }
        outgoingCmds?.trySend(
            JSONObject()
                .put("op", "voice_mute")
                .put("muted", nextMuted)
                .put("speaking", false)
                .toString(),
        )
    }

    fun raiseHand(raised: Boolean) {
        if (!raised) hand.lowered()
        updateVoiceState { it.copy(handRaised = raised) }
        outgoingCmds?.trySend(
            JSONObject()
                .put("op", "voice_raise_hand")
                .put("raised", raised)
                .toString(),
        )
    }

    fun toggleSpeaker() {
        val nextSpeaker: Boolean
        synchronized(stateLock) {
            val cur = _activeVoice.value ?: return
            nextSpeaker = !cur.speakerOn
            rtc.setSpeaker(nextSpeaker)
            _activeVoice.value = cur.copy(speakerOn = nextSpeaker)
        }
    }

    suspend fun leave() = lifecycleMutex.withLock {
        leaveLocked()
    }

    private suspend fun leaveLocked() {
        sessionGen.incrementAndGet()
        activeCallId = ""
        // At once: the connection below can still be busy with a request to the hub.
        teardownMeshMedia()
        sawSelfInRoom = false
        latestRoomSpeakers = emptySet()
        outgoingCmds?.trySend("""{"op":"voice_leave"}""")
        outgoingCmds?.close()
        outgoingCmds = null
        val job = sessionJob
        sessionJob = null
        // Audit H15/H-02: await cancellation BEFORE ending WebRTC so no in-flight offer/answer can reopen the mic!
        runCatching { job?.cancelAndJoin() }
        teardownMeshMedia()
        synchronized(stateLock) {
            _activeVoice.value = null
        }
    }

    companion object {
        private const val MAX_MESH_PEERS = 8
    }
}
