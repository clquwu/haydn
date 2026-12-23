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
    val kind = runCatching { WakeUps.kindOf(HaydnEvent.decode(eventBytes)) }.getOrNull() ?: return
    val relay = relayClient()
    val channel = wakeChannel(meta.groupIdHex, meta.peerAccountIdHex)
    // Both know, because the other phone asks the second one when the first is down.
    for (server in listOf(meta.originOperatorUrl, meta.secondOperatorUrl).filter { it.isNotEmpty() }) {
        controllerScope.launch { runCatching { relay.postWake(channel, kind, server) } }
    }
}

suspend fun AndroidHaydnBetaController.wakeChannels(): WakeChannels = serializedTx {
    val me = bundle.appState.meAccountIdHex
    val chats = bundle.conversationMeta.values
        .filter { it.enrollmentComplete && it.originOperatorUrl.isNotBlank() && !isConversationFenced(it.groupIdHex) }
    secondWakeServers = chats.filter { it.secondOperatorUrl.isNotEmpty() }.associate { wakeChannel(it.groupIdHex, me) to it.secondOperatorUrl }
    chats
        .groupBy({ it.originOperatorUrl }, { wakeChannel(it.groupIdHex, me) })
}

/** Asks one relay what happened on [channels]. Needs no key, so it also works while the phone is locked. */
suspend fun AndroidHaydnBetaController.checkWake(relayUrl: String, channels: List<String>): WakeReport {
    val relay = relayClient()
    val reports = try {
        channels.chunked(128).map { relay.checkWake(it, relayUrl) }
    } catch (e: IOException) {
        val seconds = channels.mapNotNull { channel -> secondWakeServers[channel]?.let { it to channel } }.groupBy({ it.first }, { it.second })
        if (seconds.isEmpty()) throw e
        seconds.flatMap { (second, those) -> those.chunked(128).map { relay.checkWake(it, second) } }
    }
    return WakeReport(reports.last().now, reports.flatMap { it.channels.entries }.associate { it.key to it.value })
}
