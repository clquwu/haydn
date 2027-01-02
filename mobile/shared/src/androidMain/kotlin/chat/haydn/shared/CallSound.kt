package chat.haydn.shared

/** How this phone sends its sound. The other phone needn't know: what counts is what this one believes the other asked for. */
internal object CallSound {
    const val SHORT_MS = 20
    const val LONG_MS = 60
    private const val LOUDNESS = "urn:ietf:params:rtp-hdrext:ssrc-audio-level"

    /**
     * Longer packets save a third of the data and add 40 ms of delay. That is worth it once the sound goes to many phones.
     * The space between 5 and 3 people keeps it from changing back and forth.
     */
    fun packetMs(people: Int, now: Int) = when {
        people >= 5 -> LONG_MS
        people <= 3 -> SHORT_MS
        else -> now
    }

    /**
     * [sdp] of the other phone, as WebRTC is to read it here:
     * - Every packet has the same size, because the size of encrypted ones can give words away.
     * - When [pauses] is true (default), next to nothing is sent while nobody speaks (`usedtx=1`). Debug tests can turn it off via `files/sound-always`.
     * - No loudness: it would be readable outside the encryption, and nothing here uses it.
     */
    fun tuned(sdp: String, packetMs: Int, pauses: Boolean = true): String {
        val opus = Regex("(?m)^a=rtpmap:(\\d+) opus/48000", RegexOption.IGNORE_CASE).find(sdp)?.groupValues?.get(1) ?: return sdp
        val own = "usedtx=${if (pauses) 1 else 0};cbr=1;maxaveragebitrate=${if (packetMs == LONG_MS) 20_000 else 32_000}"
        val out = StringBuilder(sdp.length + 100)
        var inAudio = false
        for (line in sdp.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotEmpty() }) {
            if (line.startsWith("m=")) inAudio = line.startsWith("m=audio")
            if (inAudio) {
                if (line.startsWith("a=ptime:") || line.startsWith("a=maxptime:") || line.startsWith("a=fmtp:$opus ")) continue
                if (line.startsWith("a=extmap:") && line.contains(LOUDNESS)) continue
            }
            out.append(line).append("\r\n")
            if (inAudio && line.startsWith("a=rtpmap:$opus ")) {
                out.append("a=fmtp:$opus minptime=10;useinbandfec=1;$own\r\n").append("a=ptime:$packetMs\r\n")
            }
        }
        return out.toString()
    }
}

/**
 * Keeps a muted phone from sending. WebRTC goes on sending silence for a muted microphone, to each of the others.
 *
 * If no connection sent any more, WebRTC would close the microphone, and the first word after unmuting would be lost while
 * it opens again. So one connection stays on, and what it would send is dropped. Not safe for several threads by itself.
 */
internal class MuteSwitch<K>(private val microphone: (on: Boolean) -> Unit, private val later: (Long, () -> Unit) -> Unit) {
    /** The way to one of the others. */
    interface Line {
        fun send(on: Boolean)

        /** Drops everything while [on]. */
        fun drop(on: Boolean)
        fun close()
    }

    private val lines = LinkedHashMap<K, Line>()
    private var changes = 0
    private var quiet = false
    var isMuted = false
        private set

    fun set(muted: Boolean) {
        val change = ++changes
        isMuted = muted
        if (!muted) {
            quiet = false
            apply()
            microphone(true)
        } else {
            microphone(false)
            // Silence goes out first. Otherwise the others hear the last sound drag on for a moment.
            if (!quiet) later(SILENCE_FIRST_MS) {
                if (change == changes) {
                    quiet = true
                    apply()
                }
            }
        }
    }

    fun add(key: K, line: Line) {
        remove(key)
        lines[key] = line
        if (quiet) apply()
    }

    /** To be called before the connection closes, so that another one keeps the microphone open. */
    fun remove(key: K) {
        val line = lines.remove(key) ?: return
        if (quiet) apply()
        line.close()
    }

    /** The next call starts with the microphone on. */
    fun end() {
        changes++
        lines.values.forEach { it.close() }
        lines.clear()
        quiet = false
        isMuted = false
    }

    private fun apply() {
        val keeper = lines.values.firstOrNull() ?: return
        keeper.drop(quiet)
        keeper.send(true)
        for (line in lines.values) if (line !== keeper) line.send(!quiet)
    }

    private companion object {
        const val SILENCE_FIRST_MS = 200L
    }
}
