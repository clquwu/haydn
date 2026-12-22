package chat.haydn.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class WakeKind(val wire: String) { MESSAGE("message"), CALL("call"), CALL_END("call_end") }

/** Relay times of the last message, call and end of a call on one channel. 0 means none. */
@Serializable
data class WakeTimes(val message: Long = 0, val call: Long = 0, @SerialName("call_end") val callEnd: Long = 0)

@Serializable
data class WakeReport(val now: Long, val channels: Map<String, WakeTimes> = emptyMap())

/** What a locked phone should do about a [WakeReport]. */
data class WakeSignal(val message: Boolean, val ringing: Boolean)

object WakeUps {
    /** What to tell a locked phone about [event]: null for anything that never alerts, such as a reaction. */
    fun kindOf(event: HaydnEvent): WakeKind? = when (val kind = event.kind) {
        is EventKind.Text, is EventKind.VoiceNote, is EventKind.FileCard -> WakeKind.MESSAGE
        is EventKind.CallOffer -> WakeKind.CALL
        is EventKind.CallEnd -> WakeKind.CALL_END
        // Joining a call that already rang is no reason to ring again.
        is EventKind.GroupSync -> kind.payloadJson?.takeIf { kind.action == "message" || kind.action == "call" }
            ?.let { runCatching { HaydnEvent.decode(it.hexToBytes()) }.getOrNull() }
            ?.takeIf { it.kind !is EventKind.GroupSync }
            ?.let(::kindOf)
        else -> null
    }

    /** [since] is the relay time up to which this phone has already seen everything. */
    fun signal(report: WakeReport, since: Long, ringMs: Long): WakeSignal = WakeSignal(
        message = report.channels.values.any { it.message > since },
        ringing = report.channels.values.any { it.call > since && it.call > it.callEnd && report.now - it.call < ringMs },
    )
}
