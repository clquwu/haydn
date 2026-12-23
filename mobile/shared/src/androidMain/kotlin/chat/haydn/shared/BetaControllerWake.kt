package chat.haydn.shared

import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.launch

/** Where to look for wake-ups, by relay. Read while the phone is unlocked and kept in memory only. */
typealias WakeChannels = Map<String, List<String>>

/** One direction of one chat. Both phones and their relay can derive it, nobody else knows the group ID. */
internal fun wakeChannel(groupIdHex: String, recipientAccountIdHex: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest("chat.haydn.wake.v1|$groupIdHex|$recipientAccountIdHex".toByteArray()).toHexLower()

/** Best effort and never waited for: the message is already delivered, this only alerts a locked phone. */
internal fun AndroidHaydnBetaController.wakePeer(meta: ConversationCryptoMeta, eventBytes: ByteArray) {
    val event = runCatching { HaydnEvent.decode(eventBytes) }.getOrNull() ?: return
    val relay = relayClient()
    val channel = wakeChannel(meta.groupIdHex, meta.peerAccountIdHex)
    // Both know, because the other phone asks the second one when the first is down.
    val servers = listOf(meta.originOperatorUrl, meta.secondOperatorUrl).filter { it.isNotEmpty() }
    controllerScope.launch {
        val kind = WakeUps.kindOf(event, PlatformCrypto.nowEpochMillis(), callWith(meta)) ?: return@launch
        for (server in servers) launch { runCatching { relay.postWake(channel, kind, server) } }
    }
}

/** The call this phone is on with the other person of [meta], alone or in a group. */
private fun AndroidHaydnBetaController.callWith(meta: ConversationCryptoMeta): String? = activeCall.value.takeIf {
    it.phase != CallPhase.IDLE && it.phase != CallPhase.ENDED &&
        (it.conversationId == meta.groupIdHex || meta.peerAccountIdHex in bundle.smallGroups[it.conversationId]?.memberAccountIds.orEmpty())
}?.callIdHex

/** Where [call] was announced while this phone was locked. A group call comes over the chat with the caller. */
fun AndroidHaydnBetaController.wakeChannelsOf(call: ActiveCallState): Set<String> = bundle.conversationMeta.values
    .filter { it.groupIdHex == call.conversationId || (call.isGroupCall && it.peerAccountIdHex == call.callerAccountIdHex) }
    .mapTo(HashSet()) { wakeChannel(it.groupIdHex, bundle.appState.meAccountIdHex) }

suspend fun AndroidHaydnBetaController.wakeChannels(): WakeChannels = serializedTx {
    val me = bundle.appState.meAccountIdHex
    val chats = bundle.conversationMeta.values
        .filter { it.enrollmentComplete && it.originOperatorUrl.isNotBlank() && !isConversationFenced(it.groupIdHex) }
    secondWakeServers = chats.filter { it.secondOperatorUrl.isNotEmpty() }.associate { wakeChannel(it.groupIdHex, me) to it.secondOperatorUrl }
    chats
        .groupBy({ it.originOperatorUrl }, { wakeChannel(it.groupIdHex, me) })
}

/**
 * Asks one relay what happened on [channels], and ends a call that the other phone ended according to the answer. Needs no
 * key, so it also works while the phone is locked.
 */
suspend fun AndroidHaydnBetaController.checkWake(relayUrl: String, channels: List<String>): List<WakeAnswer> {
    val relay = relayClient()
    suspend fun ask(server: String, those: List<String>) = those.chunked(WakeWatch.MOST_CHANNELS).map { WakeAnswer(server, it, relay.checkWake(it, server)) }
    val call = activeCall.value
    val callAgeMs = call.began?.elapsedNow()?.inWholeMilliseconds
    val answers = try {
        ask(relayUrl, channels)
    } catch (e: IOException) {
        val seconds = channels.mapNotNull { channel -> secondWakeServers[channel]?.let { it to channel } }.groupBy({ it.first }, { it.second })
        if (seconds.isEmpty()) throw e
        seconds.flatMap { (second, those) -> ask(second, those) }
    }
    if (callAgeMs != null) endIfOtherHungUp(call, callAgeMs, answers)
    return answers
}

/**
 * The same for up to [WakeWatch.MOST_CHANNELS] [channels], once there is news after the [last] answer or after a minute or so. When the server
 * can't be reached, this asks the second servers of those chats too, and the answer comes at once.
 */
suspend fun AndroidHaydnBetaController.awaitWake(relayUrl: String, channels: List<String>, last: WakeAnswer?): List<WakeAnswer> = try {
    val report = holdForNews { relayClient().awaitWake(channels, relayUrl, last?.report?.now, it) }
    listOf(WakeAnswer(relayUrl, channels, report))
} catch (_: IOException) {
    checkWake(relayUrl, channels)
}

/** The end of an earlier call can reach a server just after the next one began. */
private const val EARLIER_END_MS = 2_000L
/** This phone hears of a call a little later than the server. */
private const val HEARD_LATER_MS = 5_000L

/**
 * Whether the other phone ended the call that began [callAgeMs] before the question. Counted on each server's own clock.
 * While this one is [ringing], the server also knows when the other phone called, so even a very short call counts.
 */
internal fun hungUp(answers: List<WakeAnswer>, channel: String, callAgeMs: Long, ringing: Boolean = false): Boolean = answers.any {
    val news = it.report.channels[channel] ?: return@any false
    val began = it.report.now - callAgeMs
    news.callEnd > began + EARLIER_END_MS || (ringing && news.call > began - HEARD_LATER_MS && news.callEnd > news.call)
}

private fun ActiveCallState.canBeHungUp() = !isGroupCall && phase != CallPhase.IDLE && phase != CallPhase.ENDED

private fun AndroidHaydnBetaController.endIfOtherHungUp(call: ActiveCallState, callAgeMs: Long, answers: List<WakeAnswer>) {
    if (!call.canBeHungUp() || !hungUp(answers, wakeChannel(call.conversationId, bundle.appState.meAccountIdHex), callAgeMs, ringing = call.phase == CallPhase.INCOMING_RINGING)) return
    controllerScope.launch {
        runCatching {
            serializedTx {
                val ended = endCallFromPeer(EventKind.CallEnd(call.callIdHex, "hangup"))
                if (ended?.phase == CallPhase.INCOMING_RINGING) noteMissedCall(ended)
            }
        }
    }
}

/**
 * Ends a call when the other phone hung up. A locked phone can neither send nor read that as a message, but the wake
 * channel needs no key. Not for groups, where the call goes on when one person leaves.
 */
internal fun AndroidHaydnBetaController.checkIfOtherHungUp() {
    val call = activeCall.value
    if (!call.canBeHungUp() || !askingIfHungUp.tryLock()) return
    controllerScope.launch {
        // Without an answer it is asked again in a moment.
        runCatching {
            val meta = bundle.conversationMeta[call.conversationId] ?: return@runCatching
            checkWake(meta.originOperatorUrl, listOf(wakeChannel(meta.groupIdHex, bundle.appState.meAccountIdHex)))
        }
    }.invokeOnCompletion { askingIfHungUp.unlock() }
}
