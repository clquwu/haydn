package chat.haydn.shared

import kotlin.jvm.Synchronized
import kotlin.math.abs
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class WakeKind(val wire: String) { MESSAGE("message"), CALL("call"), CALL_END("call_end") }

/** Relay times of the last message, call and end of a call on one channel. 0 means none. */
@Serializable
data class WakeTimes(val message: Long = 0, val call: Long = 0, @SerialName("call_end") val callEnd: Long = 0)

/** [now] is the server's time. [waits]: it holds the next question until there is news, so that can be asked at once. */
@Serializable
data class WakeReport(val now: Long, val channels: Map<String, WakeTimes> = emptyMap(), val waits: Boolean = false)

/** `POST /v1/wake/check`. [since] is the time of an earlier answer: without anything newer, this one may take [waitSeconds]. */
@Serializable
internal data class WakeQuestion(val channels: List<String>, val since: Long? = null, @SerialName("wait_seconds") val waitSeconds: Int? = null)

/** What a locked phone should do now. */
data class WakeSignal(val message: Boolean, val ringing: Boolean)

/** The caller gives up after a minute. What arrives later is a missed call. */
internal fun HaydnEvent.isCurrentCall(nowMs: Long) = abs(nowMs - createdAtMs) <= 60_000L

object WakeUps {
    /**
     * What to tell a locked phone about [event]: null for anything that never alerts, such as a reaction or what has disappeared.
     * [onCall] is the call this phone is on with that person, if any. The other phone doesn't hear which call began or ended.
     */
    fun kindOf(event: HaydnEvent, nowMs: Long, onCall: String?): WakeKind? = if (event.expiresAtMs?.let { it <= nowMs } == true) null else when (val kind = event.kind) {
        is EventKind.Text, is EventKind.VoiceNote, is EventKind.FileCard, is EventKind.ViewOnce -> WakeKind.MESSAGE
        // One that was sent late doesn't ring, but the missed call is news.
        is EventKind.CallOffer -> if (event.isCurrentCall(nowMs) && onCall == kind.callIdHex) WakeKind.CALL else WakeKind.MESSAGE
        is EventKind.CallEnd -> WakeKind.CALL_END.takeIf { event.isCurrentCall(nowMs) && (onCall == null || onCall == kind.callIdHex) }
        // Joining a call that already rang is no reason to ring again.
        is EventKind.GroupSync -> kind.payloadJson?.takeIf { kind.action == "message" || kind.action == "call" }
            ?.let { runCatching { HaydnEvent.decode(it.hexToBytes()) }.getOrNull() }
            ?.takeIf { it.kind !is EventKind.GroupSync }
            ?.let { kindOf(it, nowMs, onCall) }
        else -> null
    }
}

/** Up to when each wake channel was read, by the phone's clock. [behind] are the ones where that is longer ago than [others]. */
class ReadUpTo(private val others: Long = 0, private val behind: Map<String, Long> = emptyMap()) {
    fun of(channel: String): Long = behind[channel] ?: others

    /** After a sync that began at [startedAtMs] and read everything but the [unread] channels. */
    fun after(startedAtMs: Long, unread: Collection<String>) = ReadUpTo(startedAtMs, unread.associateWith(::of))
}

/** What [server] said about [channels]. Channels it knows nothing about are missing from the [report]. */
data class WakeAnswer(val server: String, val channels: List<String>, val report: WakeReport)

/**
 * Decides what a locked phone alerts, and only once. Each answer counts for its own channels and server: servers have
 * different clocks, and something can arrive between two questions.
 */
class WakeWatch(private val ringMs: Long) {
    /** The times on one server up to which everything was alerted. */
    private class Seen(var messages: Long, var calls: Long, var ringing: Long = 0)

    private val seen = HashMap<Pair<String, String>, Seen>()
    /** What a [server] told about, and when that was by its clock and by the phone's. */
    private class Told(val server: String, val serverMs: Long, val atMs: Long) {
        /**
         * By the clock of the server that [answer]s, which is [aheadMs] ahead of the phone's. That is measured anew each
         * time and never quite the same. Another server may hear of the same a little later.
         */
        fun on(answer: WakeAnswer, aheadMs: Long) = when {
            answer.server != server -> atMs + aheadMs + LATER_ELSEWHERE_MS
            serverMs <= answer.report.now -> serverMs
            // Its clock was set back.
            else -> atMs + aheadMs
        }
    }

    private fun HashMap<String, Told>.note(channel: String, server: String, serverMs: Long, atMs: Long) {
        if (atMs > (this[channel]?.atMs ?: Long.MIN_VALUE)) this[channel] = Told(server, serverMs, atMs)
    }

    /** By channel, the last message and the last call that any server told about, and the last end of a call. */
    private val heard = HashMap<String, Told>()
    private val called = HashMap<String, Told>()
    private val ended = HashMap<String, Long>()
    /** When the open app itself rang for a call on a channel. A phone that locks right after doesn't ring for it again. */
    private val rangInApp = HashMap<String, Long>()
    /** Channels with a call, and until when it rings. A server that doesn't answer for a moment doesn't end it. */
    private val ringing = HashMap<String, Long>()
    /** A call that began at [beganMs] and was declined at [atMs]. */
    private class Declined(val beganMs: Long, val atMs: Long) {
        /**
         * Whether this is the call that another server tells about. It may have heard of it a little later. Whoever calls
         * again has ended the first call before.
         */
        fun covers(callMs: Long, lastEndMs: Long) = callMs <= if (lastEndMs > beganMs) atMs else atMs + LATER_ELSEWHERE_MS
    }

    /** By channel. Outlives unlocking, because only then the caller can be told. */
    private val declined = HashMap<String, Declined>()
    /** A call that was declined on [channel], and when it can have begun. It is the one made at [createdAtMs], once that was read. */
    private class TurnedAway(val channel: String, val began: LongRange, var createdAtMs: Long? = null)

    /** Every call that was declined, also after its end. They are only read after unlocking. */
    private val turnedAway = ArrayDeque<TurnedAway>()

    /** Stops the calls that ring now. Another call rings again, also on the same channel. */
    @Synchronized
    fun decline(nowMs: Long) {
        for ((place, before) in seen) if (place.second in ringing) before.calls = maxOf(before.calls, before.ringing)
        for ((channel, until) in ringing) {
            declined[channel] = Declined(beganMs = until - ringMs, atMs = nowMs)
            // The phones' clocks differ a little, either way.
            turnedAway += TurnedAway(channel, until - ringMs - CLOCKS_DIFFER_MS..nowMs + CLOCKS_DIFFER_MS)
        }
        while (turnedAway.size > 100) turnedAway.removeFirst()
        ringing.clear()
    }

    /** True once for a call that came over one of [channels] and was declined. The caller gives up after a minute. */
    @Synchronized
    fun takeDeclined(channels: Set<String>, nowMs: Long): Boolean =
        channels.mapNotNull { declined.remove(it) }.any { nowMs - it.atMs < 60_000L }

    /**
     * Whether the call made at [createdAtMs] on [channel], by the caller's clock and [agoMs] ago, was declined. Each one
     * that was declined stands for one call, so another right after it can still be a missed one.
     */
    @Synchronized
    fun wasDeclined(channel: String, createdAtMs: Long, agoMs: Long, nowMs: Long): Boolean {
        val here = turnedAway.filter { it.channel == channel }
        if (here.any { it.createdAtMs == createdAtMs }) return true
        val call = here.firstOrNull { it.createdAtMs == null && nowMs - agoMs in it.began } ?: return false
        call.createdAtMs = createdAtMs
        return true
    }

    @Synchronized
    fun rangInApp(channels: Set<String>, nowMs: Long) {
        for (channel in channels) rangInApp[channel] = nowMs
    }

    /** The phone was unlocked, and the app reads by itself. What was alerted until then stays known. */
    @Synchronized
    fun clear() {
        seen.clear()
        ringing.clear()
    }

    /**
     * All times are the phone's. Everything up to [readUpTo] was read before it was locked. [onCall] are the channels
     * of the call it is on, which doesn't ring again. Messages on [quiet] ones don't alert.
     */
    @Synchronized
    fun take(answers: List<WakeAnswer>, readUpTo: (String) -> Long, nowMs: Long, onCall: Set<String> = emptySet(), quiet: Set<String> = emptySet()): WakeSignal {
        var message = false
        for (answer in answers) for (channel in answer.channels) {
            val now = answer.report.now
            // The server's clock was set back, so its earlier times say nothing any more.
            if (seen[answer.server to channel].let { it != null && now < it.messages }) seen -= answer.server to channel
            val before = seen.getOrPut(answer.server to channel) {
                // Another server may have told about the same already. What none of them knew is still new.
                val ahead = now - nowMs
                fun onServer(vararg atMs: Long?) = (atMs.maxOf { it ?: 0L } + ahead).coerceAtLeast(0L)
                Seen(
                    messages = maxOf(onServer(readUpTo(channel)), heard[channel]?.on(answer, ahead) ?: 0L),
                    calls = maxOf(onServer(readUpTo(channel), rangInApp[channel], ended[channel]), called[channel]?.on(answer, ahead) ?: 0L),
                )
            }
            val times = answer.report.channels[channel] ?: WakeTimes()
            if (times.message > before.messages && channel !in quiet) message = true
            before.messages = now
            fun onPhone(serverMs: Long) = nowMs - (now - serverMs)
            if (times.message > 0) heard.note(channel, answer.server, times.message, onPhone(times.message))
            if (times.call > 0) called.note(channel, answer.server, times.call, onPhone(times.call))
            if (times.callEnd > 0) ended[channel] = maxOf(ended[channel] ?: 0L, onPhone(times.callEnd))
            if (declined[channel]?.covers(onPhone(times.call), onPhone(times.callEnd)) == true) before.calls = maxOf(before.calls, times.call)
            if (channel !in onCall && times.call > before.calls && times.call > times.callEnd && now - times.call < ringMs) {
                // It counts as new until it stops ringing.
                ringing[channel] = nowMs + ringMs - (now - times.call)
                before.ringing = times.call
                declined -= channel
            } else {
                // A server that missed the call, or only knows the end of an earlier one, says nothing about it.
                val ended = times.callEnd > before.calls
                if (ended) declined -= channel
                if (ended || channel in onCall) ringing -= channel
                before.calls = now
            }
        }
        ringing.values.removeAll { it <= nowMs }
        return WakeSignal(message, ringing.isNotEmpty())
    }

    /**
     * Whether nothing came since the last alert, as far as the servers that answer know. From one that is down, the phone
     * can't have got anything new either. False without any answer.
     */
    fun nothingSince(answers: List<WakeAnswer>, readUpTo: (String) -> Long, nowMs: Long): Boolean =
        answers.isNotEmpty() &&
            take(answers, readUpTo, nowMs).let { !it.message && !it.ringing }

    companion object {
        /** A server only takes this many in one question. */
        const val MOST_CHANNELS = 128
        private const val LATER_ELSEWHERE_MS = 5_000L
        private const val CLOCKS_DIFFER_MS = 15_000L
    }
}
