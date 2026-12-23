package chat.haydn.shared

import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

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

/** Asks one relay what happened on [channels]. Needs no key, so it also works while the phone is locked. */
suspend fun AndroidHaydnBetaController.checkWake(relayUrl: String, channels: List<String>): List<WakeAnswer> {
    val relay = relayClient()
    suspend fun ask(server: String, those: List<String>) = those.chunked(WakeWatch.MOST_CHANNELS).map { WakeAnswer(server, it, relay.checkWake(it, server)) }
    return try {
        ask(relayUrl, channels)
    } catch (e: IOException) {
        val seconds = channels.mapNotNull { channel -> secondWakeServers[channel]?.let { it to channel } }.groupBy({ it.first }, { it.second })
        if (seconds.isEmpty()) throw e
        seconds.flatMap { (second, those) -> ask(second, those) }
    }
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

/** Compares with what each server said when the call was new, because servers have their own clocks. */
internal class HangUpWatch {
    /** One question at a time. */
    val asking = Mutex()
    private var call = ""
    private val endsBefore = HashMap<String, Long>()

    fun hungUp(callIdHex: String, channel: String, answers: List<WakeAnswer>): Boolean {
        if (callIdHex != call) endsBefore.clear()
        call = callIdHex
        return answers.any {
            val lastEnd = it.report.channels[channel]?.callEnd ?: 0L
            lastEnd > endsBefore.getOrPut(it.server) { lastEnd }
        }
    }
}

/**
 * Ends a call when the other phone hung up. A locked phone can neither send nor read that as a message, but the wake
 * channel needs no key. Not for groups, where the call goes on when one person leaves.
 */
fun AndroidHaydnBetaController.checkIfOtherHungUp() {
    val call = activeCall.value
    if (call.isGroupCall || call.phase == CallPhase.IDLE || call.phase == CallPhase.ENDED || !hangUps.asking.tryLock()) return
    controllerScope.launch {
        try {
            val meta = bundle.conversationMeta[call.conversationId] ?: return@launch
            val channel = wakeChannel(meta.groupIdHex, bundle.appState.meAccountIdHex)
            if (!hangUps.hungUp(call.callIdHex, channel, checkWake(meta.originOperatorUrl, listOf(channel)))) return@launch
            serializedTx {
                val ended = endCallFromPeer(EventKind.CallEnd(call.callIdHex, "hangup"))
                if (ended?.phase == CallPhase.INCOMING_RINGING) noteMissedCall(ended)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Asked again in a moment.
        }
    }.invokeOnCompletion { hangUps.asking.unlock() }
}
