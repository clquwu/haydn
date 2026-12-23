package chat.haydn.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class WakeKind(val wire: String) { MESSAGE("message"), CALL("call"), CALL_END("call_end") }

/** Relay times of the last message, call and end of a call on one channel. 0 means none. */
@Serializable
data class WakeTimes(val message: Long = 0, val call: Long = 0, @SerialName("call_end") val callEnd: Long = 0)

@Serializable
data class WakeReport(val now: Long, val channels: Map<String, WakeTimes> = emptyMap())

/** What a locked phone should do now. */
data class WakeSignal(val message: Boolean, val ringing: Boolean)

object WakeUps {
    /** What to tell a locked phone about [event]: null for anything that never alerts, such as a reaction or what has disappeared. */
    fun kindOf(event: HaydnEvent, nowMs: Long): WakeKind? = if (event.expiresAtMs?.let { it <= nowMs } == true) null else when (val kind = event.kind) {
        is EventKind.Text, is EventKind.VoiceNote, is EventKind.FileCard -> WakeKind.MESSAGE
        is EventKind.CallOffer -> WakeKind.CALL
        is EventKind.CallEnd -> WakeKind.CALL_END
        // Joining a call that already rang is no reason to ring again.
        is EventKind.GroupSync -> kind.payloadJson?.takeIf { kind.action == "message" || kind.action == "call" }
            ?.let { runCatching { HaydnEvent.decode(it.hexToBytes()) }.getOrNull() }
            ?.takeIf { it.kind !is EventKind.GroupSync }
            ?.let { kindOf(it, nowMs) }
        else -> null
    }
}

/** What [server] said about [channels]. Channels it knows nothing about are missing from the [report]. */
data class WakeAnswer(val server: String, val channels: List<String>, val report: WakeReport)

/**
 * Decides what a locked phone alerts, and only once. Each answer counts for its own channels and server: servers have
 * different clocks, and something can arrive between two questions.
 */
class WakeWatch(private val ringMs: Long) {
    /** The times on one server up to which everything was alerted. */
    private class Seen(var messages: Long, var calls: Long)

    private val seen = HashMap<Pair<String, String>, Seen>()
    /** When a channel was last asked about, on any server. */
    private val asked = HashMap<String, Long>()
    /** Channels with a call, and until when it rings. A server that doesn't answer for a moment doesn't end it. */
    private val ringing = HashMap<String, Long>()

    fun clear() {
        seen.clear()
        asked.clear()
        ringing.clear()
    }

    /** All times are the phone's. Everything up to [upToDateAtMs] was read before it was locked. */
    fun take(answers: List<WakeAnswer>, upToDateAtMs: Long, askedAtMs: Long, nowMs: Long): WakeSignal {
        var message = false
        for (answer in answers) for (channel in answer.channels) {
            val now = answer.report.now
            val before = seen.getOrPut(answer.server to channel) {
                val since = (now - (nowMs - (asked[channel] ?: upToDateAtMs))).coerceAtLeast(0L)
                Seen(since, since)
            }
            val times = answer.report.channels[channel] ?: WakeTimes()
            if (times.message > before.messages) message = true
            before.messages = now
            if (times.call > before.calls && times.call > times.callEnd && now - times.call < ringMs) {
                // It counts as new until it stops ringing.
                ringing[channel] = nowMs + ringMs - (now - times.call)
            } else {
                before.calls = now
                ringing -= channel
            }
        }
        for (answer in answers) for (channel in answer.channels) asked[channel] = askedAtMs
        ringing.values.removeAll { it <= nowMs }
        return WakeSignal(message, ringing.isNotEmpty())
    }
}
