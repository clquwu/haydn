package chat.haydn.app

import chat.haydn.shared.BetaMessage
import chat.haydn.shared.LargeFileState
import chat.haydn.shared.LargeFileView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LargeFileNotesTest {
    @Test
    fun a_tap_only_does_something_where_it_helps() {
        fun tap(state: LargeFileState, mine: Boolean = false, percent: Int? = null) = noteOf(LargeFileView(state, mine), percent).tapLabel
        assertEquals("Get this file", tap(LargeFileState.OFFERED))
        assertEquals("Save this file", tap(LargeFileState.HERE))
        assertEquals("Try again now", tap(LargeFileState.WAITS))
        assertNull(tap(LargeFileState.WAITS, mine = true))
        assertNull(tap(LargeFileState.WAITS, percent = 40))
        assertNull(tap(LargeFileState.GONE))
        assertEquals(0.4f, noteOf(LargeFileView(LargeFileState.WAITS, true), 40).progress)
        assertEquals("No longer available", noteOf(null, null).text)
        // A video that is here is played, and only waits for a tap before that.
        assertNull(noteOf(LargeFileView(LargeFileState.HERE, false), null, isVideo = true).tapLabel)
        assertEquals("Get this file", noteOf(LargeFileView(LargeFileState.OFFERED, false), null, isVideo = true).tapLabel)
    }

    @Test
    fun a_photo_that_comes_later_only_says_so_until_it_is_there() {
        fun note(state: LargeFileState, mine: Boolean = false, percent: Int? = null, isMetered: Boolean = false) = noteOfLater(LargeFileView(state, mine), percent, isMetered)
        assertEquals("Sends when you’re both online", note(LargeFileState.WAITS, mine = true)?.text)
        assertEquals("Arrives when you’re both online", note(LargeFileState.WAITS)?.text)
        assertEquals("Getting it", note(LargeFileState.WAITS, percent = 10)?.text)
        assertEquals("Arrives when you’re both online", note(LargeFileState.OFFERED)?.text)
        assertEquals("on mobile data it needs a tap", "Get this file", note(LargeFileState.OFFERED, isMetered = true)?.tapLabel)
        for (state in listOf(LargeFileState.HERE, LargeFileState.ON_SERVERS, LargeFileState.ARRIVED, LargeFileState.GONE)) assertNull(note(state))
    }

    @Test
    fun a_video_that_comes_later_plays_once_it_can() {
        val video = BetaMessage("m", fromMe = false, senderName = null, createdAtMs = 1, timeLabel = "")
        assertTrue(video.canPlayNow(null))
        assertFalse(video.canPlayNow(LargeFileView(LargeFileState.WAITS, false)))
        assertFalse(video.canPlayNow(LargeFileView(LargeFileState.OFFERED, false)))
        assertTrue(video.canPlayNow(LargeFileView(LargeFileState.WAITS, true)))
        assertTrue(video.canPlayNow(LargeFileView(LargeFileState.ON_SERVERS, false)))
        assertFalse(video.copy(largeFileIdHex = "a").canPlayNow(LargeFileView(LargeFileState.ON_SERVERS, false)))
    }

    @Test
    fun counts_a_file_that_doesnt_say_its_size() {
        assertEquals(100_000L, ByteArray(100_000).inputStream().countAtMost(200_000))
        assertEquals(100_001L, ByteArray(300_000).inputStream().countAtMost(100_000))
    }
}
