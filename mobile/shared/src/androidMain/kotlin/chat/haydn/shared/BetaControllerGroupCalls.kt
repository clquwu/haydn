package chat.haydn.shared

import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The part of a group call after someone answers: connecting everyone in it with each other (see [GroupCallPeers]).
 *
 * What a received message sets off is launched, not run in place: the chat it came from is still being read.
 */

/** [account] joined the call this phone may be in, and offers to connect. */
internal fun AndroidHaydnBetaController.memberJoinedCall(groupIdHex: String, account: String, offer: EventKind.CallOffer) {
    val call = synchronized(callSm) { callSm.state }
    if (groupCall.isIn(offer.callIdHex) && call.conversationId != groupIdHex) return
    answerIfWanted(offer.callIdHex, account, GroupCallPeers.Offer(offer.sdp, offer.relayOnly))
}

/** [account] answered, and everybody who is in the call offers them a connection. */
internal fun AndroidHaydnBetaController.memberCameToCall(groupIdHex: String, account: String, callIdHex: String) {
    val call = synchronized(callSm) { callSm.state }
    if (!groupCall.isIn(callIdHex) || call.conversationId != groupIdHex || !groupCall.needsOffer(account) || !groupCall.hasRoom()) return
    controllerScope.launch {
        serializedTx { if (groupCall.isIn(callIdHex) && groupCall.needsOffer(account)) offerConnection(account) }
        // The call waits for them, but not forever.
        delay(JOIN_MS)
        serializedTx { if (groupCall.waitsFor(callIdHex, account)) groupCallPeerLeft(callIdHex, account) }
    }
}

/** This phone answered a call that has nobody to connect to in it. Those who are there offer it a connection. */
internal suspend fun AndroidHaydnBetaController.joinGroupCall(call: ActiveCallState) {
    val early = groupCall.answerCall(call.callIdHex)
    groupCall.came(PlatformCrypto.nowEpochMillis())
    sendGroupCallEvent(call.conversationId, EventKind.GroupJoin(call.callIdHex))
    for ((account, offer) in early) answerIfWanted(call.callIdHex, account, offer)
    controllerScope.launch {
        delay(JOIN_MS)
        if (groupCall.isIn(call.callIdHex) && !groupCall.hasJoined()) endActiveCall("nobody there", call.callIdHex)
    }
}

/** After this long without an offer, the call is over or full. */
private const val JOIN_MS = 25_000L

internal suspend fun AndroidHaydnBetaController.memberAnsweredCall(account: String, answer: EventKind.CallAnswer) {
    if (!groupCall.answered(answer.callIdHex, account)) return
    val call = synchronized(callSm) { callSm.state }
    // They hide their IP address, and no server can carry the call.
    if (answer.relayOnly && call.turnServers.isEmpty()) return groupCallPeerLeft(answer.callIdHex, account)
    synchronized(callSm) { _activeCall.value = callSm.onRemoteAnswerConnecting(answer.callIdHex) }
    runCatching {
        check(answer.sdp.startsWith("v=")) { "no connection details" }
        webRtcEngine.applyRemoteAnswerSdp(answer.callIdHex, account, answer.sdp)
    }.onFailure { groupCallPeerLeft(answer.callIdHex, account) }
}

/** [account] hung up, declined or lost the connection. The call goes on for as long as anyone else is in it. */
internal fun AndroidHaydnBetaController.groupCallPeerLeft(callIdHex: String, account: String) {
    // Somebody who declined, while this phone just answered and still waits for the first connection.
    val matters = groupCall.knows(account) || synchronized(callSm) { callSm.state.callerAccountIdHex } == account
    groupCall.left(callIdHex, account)
    if (!groupCall.isIn(callIdHex)) return
    webRtcEngine.removePeer(callIdHex, account)
    noteCamera(callIdHex, account, on = false)
    if (!matters) return
    val ringing = synchronized(callSm) { callSm.state.phase } == CallPhase.OUTGOING_RINGING
    if (if (ringing) !groupCall.isEmpty() else groupCall.hasJoined()) return
    val waitsMs = if (!ringing) groupCall.waitsMs(PlatformCrypto.nowEpochMillis()) else null
    // Others are in the call, and their connections are on the way.
    if (waitsMs == Long.MAX_VALUE) return
    controllerScope.launch {
        if (waitsMs != null) {
            delay(waitsMs)
            if (serializedTx { !groupCall.isIn(callIdHex) || groupCall.waitsMs(PlatformCrypto.nowEpochMillis()) != null }) return@launch
        }
        endActiveCall("everyone left", callIdHex)
    }
}

/** Notes at once that [account] is in the call, in the order in which things arrive. Only connecting comes later. */
private fun AndroidHaydnBetaController.answerIfWanted(callIdHex: String, account: String, offer: GroupCallPeers.Offer) {
    if (groupCall.onOffer(callIdHex, bundle.appState.meAccountIdHex, account, offer)) {
        controllerScope.launch { serializedTx { answerMember(callIdHex, account, offer) } }
    }
}

private suspend fun AndroidHaydnBetaController.answerMember(callIdHex: String, account: String, offer: GroupCallPeers.Offer) {
    if (!groupCall.stillWants(callIdHex, account, offer)) return
    val call = synchronized(callSm) { callSm.state }
    // Hung up, and the others are told next.
    if (call.callIdHex != callIdHex) return
    val iceMode = if (offer.relayOnly) IceTransportMode.RELAY_ONLY else call.iceMode
    runCatching {
        check(iceMode != IceTransportMode.RELAY_ONLY || call.turnServers.isNotEmpty())
        val sdp = webRtcEngine.acceptIncomingOfferSdp(
            callIdHex = callIdHex,
            peerKey = account,
            remoteOfferSdp = offer.sdp,
            withVideo = false,
            isGroupCall = true,
            iceMode = iceMode,
            turnServers = call.turnServers,
            addressServers = call.addressServers,
        )
        val answer = EventKind.CallAnswer(callIdHex, video = false, relayOnly = iceMode == IceTransportMode.RELAY_ONLY, sdp = sdp)
        sendGroupCallEvent(call.conversationId, answer, to = account)
    }.onFailure { groupCallPeerLeft(callIdHex, account) }
}

private suspend fun AndroidHaydnBetaController.offerConnection(account: String) {
    val call = synchronized(callSm) { callSm.state }
    if (!groupCall.isIn(call.callIdHex)) return
    groupCall.offered(account)
    runCatching {
        val sdp = webRtcEngine.createOutgoingOfferSdp(
            callIdHex = call.callIdHex,
            peerKey = account,
            video = false,
            isGroupCall = true,
            iceMode = call.iceMode,
            turnServers = call.turnServers,
            addressServers = call.addressServers,
        )
        val offer = EventKind.CallOffer(call.callIdHex, video = false, relayOnly = call.iceMode == IceTransportMode.RELAY_ONLY, sdp = sdp)
        sendGroupCallEvent(call.conversationId, offer, to = account)
    }.onFailure { groupCallPeerLeft(call.callIdHex, account) }
}
