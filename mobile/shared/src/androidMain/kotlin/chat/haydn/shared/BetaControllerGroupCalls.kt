package chat.haydn.shared

import kotlinx.coroutines.launch

/**
 * The part of a group call after someone answers: connecting everyone in it with each other (see [GroupCallPeers]).
 *
 * What a received message sets off is launched, not run in place: the chat it came from is still being read.
 */

/** This phone just answered. Connects it to the other members, first to the ones already in the call. */
internal fun AndroidHaydnBetaController.joinOthersInCall(call: ActiveCallState, early: Map<String, GroupCallPeers.Offer>) {
    val group = bundle.smallGroups[call.conversationId] ?: return
    val others = group.memberAccountIds.filter { it != bundle.appState.meAccountIdHex && it != call.callerAccountIdHex }
    val (joined, silent) = others.partition { it in early }
    for (account in joined) answerIfWanted(call.callIdHex, account, early.getValue(account))
    for (account in silent) controllerScope.launch {
        serializedTx { if (groupCall.isIn(call.callIdHex) && groupCall.needsOffer(account)) offerConnection(account) }
    }
}

/** [account] joined the call this phone may be in, and offers to connect. */
internal fun AndroidHaydnBetaController.memberJoinedCall(groupIdHex: String, account: String, offer: EventKind.CallOffer) {
    val call = synchronized(callSm) { callSm.state }
    if (groupCall.isIn(offer.callIdHex) && call.conversationId != groupIdHex) return
    answerIfWanted(offer.callIdHex, account, GroupCallPeers.Offer(offer.sdp, offer.relayOnly))
}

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
    groupCall.left(callIdHex, account)
    if (!groupCall.isIn(callIdHex)) return
    webRtcEngine.removePeer(callIdHex, account)
    noteCamera(callIdHex, account, on = false)
    val ringing = synchronized(callSm) { callSm.state.phase } == CallPhase.OUTGOING_RINGING
    if (if (ringing) !groupCall.isEmpty() else groupCall.hasJoined()) return
    controllerScope.launch {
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
        sendCallEvent(call.conversationId, account, "call", answer)
    }.onFailure { groupCallPeerLeft(callIdHex, account) }
}

private suspend fun AndroidHaydnBetaController.offerConnection(account: String) {
    val call = synchronized(callSm) { callSm.state }
    if (!groupCall.isIn(call.callIdHex) || findActiveDmMetaForAccount(account) == null) return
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
        sendCallEvent(call.conversationId, account, "call_join", offer)
    }.onFailure { groupCallPeerLeft(call.callIdHex, account) }
}

private suspend fun AndroidHaydnBetaController.sendCallEvent(groupIdHex: String, account: String, action: String, kind: EventKind) =
    sendGroupInnerEvent(
        groupIdHex = groupIdHex,
        innerEvent = HaydnEvent(eventIdHex = PlatformCrypto.randomBytes(16).toHexLower(), createdAtMs = PlatformCrypto.nowEpochMillis(), kind = kind),
        action = action,
        targetMemberAccountIds = listOf(account),
    ).getOrThrow()
