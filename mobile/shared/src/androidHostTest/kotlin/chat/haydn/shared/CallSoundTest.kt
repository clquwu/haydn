package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CallSoundTest {
    private val sdp = listOf(
        "v=0", "a=group:BUNDLE 0 1", "a=extmap-allow-mixed",
        "m=audio 9 UDP/TLS/RTP/SAVPF 111 63", "a=ice-ufrag:abcd", "a=mid:0",
        "a=extmap:1 urn:ietf:params:rtp-hdrext:ssrc-audio-level", "a=extmap:4 urn:ietf:params:rtp-hdrext:sdes:mid",
        "a=rtpmap:111 opus/48000/2", "a=rtcp-fb:111 transport-cc", "a=fmtp:111 minptime=10;useinbandfec=1;maxaveragebitrate=510000",
        "a=rtpmap:63 red/48000/2", "a=fmtp:63 111/111", "a=ptime:20",
        "m=video 9 UDP/TLS/RTP/SAVPF 96", "a=mid:1", "a=rtpmap:96 VP8/90000", "a=fmtp:96 max-fr=30",
    ).joinToString("") { "$it\r\n" }

    @Test
    fun soundHasOneSizeAndSaysNothingAboutLoudness() {
        val tuned = CallSound.tuned(sdp, CallSound.SHORT_MS)
        val lines = tuned.split("\r\n")
        assertFalse("ssrc-audio-level" in tuned)
        assertEquals(listOf("a=fmtp:111 minptime=10;useinbandfec=1;usedtx=1;cbr=1;maxaveragebitrate=32000"), lines.filter { it.startsWith("a=fmtp:111") })
        assertEquals(listOf("a=ptime:20"), lines.filter { "ptime:" in it })
        // Everything else stays, in its order.
        val touched = listOf("ssrc-audio-level", "a=fmtp:111", "a=ptime")
        fun rest(of: String) = of.split("\r\n").filter { line -> touched.none { it in line } }
        assertEquals(rest(sdp), rest(tuned))
    }

    @Test
    fun aConnectionCanBeChangedAgainAndAgain() {
        val long = CallSound.tuned(sdp, CallSound.LONG_MS)
        assertTrue("a=ptime:60\r\n" in long && "maxaveragebitrate=20000" in long)
        assertEquals(CallSound.tuned(sdp, CallSound.SHORT_MS), CallSound.tuned(long, CallSound.SHORT_MS))
    }

    @Test
    fun pausesCanBeTurnedOffForSilentTestPhones() {
        val always = CallSound.tuned(sdp, CallSound.SHORT_MS, pauses = false)
        assertTrue("usedtx=0;cbr=1;maxaveragebitrate=32000" in always)
        assertFalse("usedtx=1" in always)
    }

    @Test
    fun aDescriptionWithoutOpusStaysAsItIs() {
        assertEquals("v=0\r\nm=audio 9 X 0\r\n", CallSound.tuned("v=0\r\nm=audio 9 X 0\r\n", CallSound.LONG_MS))
    }

    @Test
    fun onlyCallsWithManyPeopleGetLongPackets() {
        var ms = CallSound.SHORT_MS
        val seen = listOf(2, 3, 4, 5, 8, 4, 3, 4, 2).map { people -> CallSound.packetMs(people, ms).also { ms = it } }
        assertEquals(listOf(20, 20, 20, 60, 60, 60, 20, 20, 20), seen)
    }

    private val waiting = ArrayDeque<() -> Unit>()
    private var microphoneOn = true
    private val mute = MuteSwitch<String>({ microphoneOn = it }, { _, action -> waiting.addLast(action) })

    private class FakeLine : MuteSwitch.Line {
        var sends = true
        var drops = false
        var closed = false
        val isHeard get() = sends && !drops
        override fun send(on: Boolean) { sends = on }
        override fun drop(on: Boolean) { drops = on }
        override fun close() { closed = true }
    }

    private fun later() { while (waiting.isNotEmpty()) waiting.removeFirst()() }

    @Test
    fun aMutedPhoneSendsToNobodyButKeepsTheMicrophoneOpen() {
        val lines = List(3) { FakeLine().also { line -> mute.add("$it", line) } }
        mute.set(true)
        assertFalse(microphoneOn)
        assertTrue(lines.all { it.isHeard }, "silence goes out first")
        later()
        assertTrue(lines.none { it.isHeard })
        assertEquals(1, lines.count { it.sends }, "WebRTC closes the microphone when none sends")
        mute.set(false)
        assertTrue(microphoneOn && lines.all { it.isHeard })
    }

    @Test
    fun aShortMuteNeverStopsAnything() {
        val line = FakeLine().also { mute.add("a", it) }
        mute.set(true)
        mute.set(false)
        later()
        assertTrue(microphoneOn && line.isHeard)
    }

    @Test
    fun whoComesWhileMutedHearsNothingAndSomebodyAlwaysKeepsTheMicrophone() {
        mute.set(true)
        later()
        val first = FakeLine().also { mute.add("a", it) }
        val second = FakeLine().also { mute.add("b", it) }
        assertFalse(first.isHeard || second.isHeard)
        mute.remove("a")
        assertTrue(first.closed && second.sends && second.drops)
        // A new connection to the same person takes the place of the old one.
        val again = FakeLine().also { mute.add("b", it) }
        assertTrue(second.closed && again.sends && again.drops)
        mute.set(false)
        assertTrue(again.isHeard)
    }

    @Test
    fun theNextCallStartsWithTheMicrophoneOn() {
        mute.add("a", FakeLine())
        mute.set(true)
        mute.end()
        later()
        assertFalse(mute.isMuted)
        assertTrue(FakeLine().also { mute.add("b", it) }.isHeard)
    }
}
