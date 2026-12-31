package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SmallerFilesTest {
    private fun plan(w: Int, h: Int, bits: Long = 20_000_000, from: VideoKind = VideoKind.H264, to: VideoKind = VideoKind.H264) = videoPlan(w, h, bits, from, to = to)?.let { Triple(it.width, it.height, it.bitsPerSecond) }

    @Test
    fun videosFitInto1080p() {
        assertEquals(Triple(1920, 1080, 6_000_000), plan(1920, 1080))
        assertEquals(Triple(1920, 1080, 6_000_000), plan(3840, 2160))
        assertEquals(Triple(1080, 1920, 6_000_000), plan(2160, 3840))
        assertEquals(1080 to 1080, assertNotNull(plan(2000, 2000)).let { it.first to it.second })
        assertEquals(1920 to 810, assertNotNull(plan(2560, 1080)).let { it.first to it.second })
        // Never larger than before, always even, and still something for a strange one.
        assertEquals(1280 to 720, assertNotNull(plan(1280, 720)).let { it.first to it.second })
        assertTrue(assertNotNull(plan(1280, 720)).third in 3_200_000..3_300_000)
        assertEquals(640 to 360, assertNotNull(plan(641, 361)).let { it.first to it.second })
        assertEquals(16, assertNotNull(plan(16_000, 20)).second)
    }

    @Test
    fun aSmallVideoStaysAsItIs() {
        assertNull(plan(1920, 1080, 9_000_000))
        assertNull(plan(1280, 720, 4_500_000))
        assertNull(plan(640, 360, 1_200_000))
        assertNotNull(plan(1280, 720, 8_000_000))
        // Not every phone can play it, and nobody knows how large that one is.
        assertNotNull(plan(1280, 720, 1_000_000, VideoKind.OTHER))
        assertNotNull(plan(1280, 720, 0))
        assertEquals(1_000_000, plan(3840, 2160, 1_000_000)?.third)
    }

    @Test
    fun aLongerVideoStillFitsOnTheServers() {
        val mb = 1024 * 1024L
        val (chat, group, space) = listOf(VideoRoom(50 * mb, false), VideoRoom(50 * mb, true), VideoRoom(20 * mb, true))
        fun of(seconds: Int, room: VideoRoom, bits: Long = 17_000_000, to: VideoKind = VideoKind.H264) = videoPlan(1920, 1080, bits, VideoKind.H264, seconds.toDouble(), room, to)
        fun VideoPlan?.bytes(seconds: Int) = (assertNotNull(this).bitsPerSecond + 200_000L) * seconds / 8
        for (seconds in 1..60) assertEquals(1920 to 6_000_000, assertNotNull(of(seconds, chat)).let { it.width to it.bitsPerSecond }, "$seconds")
        for (seconds in 61..120) assertTrue(of(seconds, chat).bytes(seconds) <= 48 * mb, "$seconds")
        assertEquals(1280, of(115, chat)?.width, "with fewer bits, fewer pixels look better")
        // From phone to phone there is room enough.
        assertEquals(6_000_000, of(300, chat)?.bitsPerSecond)
        for (seconds in 61..190) assertTrue(of(seconds, group).bytes(seconds) <= 48 * mb, "$seconds")
        for (seconds in 25..75) assertTrue(of(seconds, space).bytes(seconds) <= 19 * mb, "$seconds")
        assertEquals(1_800_000, of(1000, space)?.bitsPerSecond, "too long anyway, and the app says so")
        // It would stay as it is, but doesn't fit like that.
        assertNull(of(60, group, bits = 6_500_000))
        assertNotNull(of(60, space, bits = 6_500_000))
        assertNotNull(of(80, chat, bits = 6_500_000))
        assertNull(of(300, chat, bits = 6_500_000))
        // The same room holds a longer one.
        val hevc = VideoKind.HEVC
        assertEquals(4_500_000, of(80, chat, to = hevc)?.bitsPerSecond)
        for (seconds in 1..156) assertTrue(of(seconds, chat, to = hevc).bytes(seconds) <= 48 * mb, "$seconds")
        for (seconds in 81..240) assertTrue(of(seconds, group, to = hevc).bytes(seconds) <= 48 * mb, "$seconds")
        for (seconds in 25..95) assertTrue(of(seconds, space, to = hevc).bytes(seconds) <= 19 * mb, "$seconds")
    }

    @Test
    fun hevcNeedsFewerBits() {
        val hevc = VideoKind.HEVC
        assertEquals(Triple(1920, 1080, 4_500_000), plan(3840, 2160, to = hevc))
        // What is small stays, in either of the two that every phone can play, and is never written a second time.
        for (to in listOf(VideoKind.H264, hevc)) {
            assertNull(plan(1920, 1080, 9_000_000, to = to))
            assertNull(plan(1920, 1080, 4_700_000, hevc, to))
            assertNull(plan(1280, 720, 3_600_000, hevc, to))
            assertNotNull(plan(1920, 1080, 12_000_000, hevc, to))
            assertNotNull(plan(1920, 1080, 4_700_000, VideoKind.HEVC_OTHER, to))
        }
        // As good as the original, and not larger than it has to be for that.
        assertEquals(750_000, plan(3840, 2160, 1_000_000, to = hevc)?.third)
        assertEquals(3_000_000, plan(3840, 2160, 3_000_000, VideoKind.HEVC_OTHER, hevc)?.third)
        assertEquals(4_000_000, plan(3840, 2160, 3_000_000, VideoKind.HEVC_OTHER)?.third)
    }

    @Test
    fun whichHevcItIs() {
        fun start(profile: Int) = "0000000140010c01ffff${"00000001"}4201010${profile}60000003".hexToByteArray()
        assertEquals(1, hevcProfile(start(1)))
        assertEquals(2, hevcProfile(start(2)))
        assertEquals(1, hevcProfile("000000014201012160000003".hexToByteArray()), "the high tier")
        for (nothing in listOf("", "00000001", "0000000142", "0000000140010c01ffff6000")) assertNull(hevcProfile(nothing.hexToByteArray()))
    }

    @Test
    fun atMostThirtyPicturesASecond() {
        fun kept(rate: Int) = FrameChoice().let { choice -> (0 until rate * 10).count { choice.keeps(it * 1_000_000L / rate) } }
        assertEquals(240, kept(24))
        assertEquals(300, kept(30))
        assertEquals(300, kept(60))
        assertTrue(kept(240) in 290..320, "${kept(240)}")
        val trimmed = FrameChoice()
        assertFalse(trimmed.keeps(-40_000))
        assertTrue(trimmed.keeps(0))
    }

    private fun picture(start: String, size: Int) = ByteArray(size).also { bytes -> start.forEachIndexed { i, c -> bytes[i] = c.code.toByte() } }

    @Test
    fun whichPhotosAreMadeSmaller() {
        val jpeg = picture("\u00FF\u00D8\u00FF", 3_000_000)
        assertTrue(canBeSmaller(jpeg, "image/jpeg", 4000, 3000))
        assertTrue(canBeSmaller(jpeg, "image/jpeg", 2000, 1500))
        assertFalse(canBeSmaller(jpeg.copyOf(300_000), "image/jpeg", 2000, 1500))
        assertTrue(canBeSmaller(jpeg.copyOf(300_000), "image/jpeg", 4097, 10))
        assertFalse(canBeSmaller(jpeg, "image/gif", 4000, 3000))
        assertFalse(canBeSmaller(jpeg, "image/jpeg", -1, -1))
        val webp = picture("RIFF....WEBPVP8X", 3_000_000)
        assertTrue(canBeSmaller(webp, "image/webp", 4000, 3000))
        webp[20] = 0x12
        assertFalse(canBeSmaller(webp, "image/webp", 4000, 3000))
        assertTrue(isWorthIt(1000, 749))
        assertFalse(isWorthIt(1000, 750))
        assertTrue(isWorthIt(2_000_000_000, 1))
    }

    @Test
    fun animatedPngs() {
        fun part(name: String, size: Int) = ByteArray(12 + size).also { p -> p[3] = size.toByte(); name.forEachIndexed { i, c -> p[4 + i] = c.code.toByte() } }
        val start = picture("\u0089PNG\r\n\u001A\n", 8)
        assertTrue(isAnimatedPicture(start + part("IHDR", 13) + part("acTL", 8) + part("IDAT", 9)))
        assertFalse(isAnimatedPicture(start + part("IHDR", 13) + part("IDAT", 9) + part("acTL", 8)))
        assertFalse(isAnimatedPicture(start + ByteArray(7) { -1 }))
        assertFalse(isAnimatedPicture(start + ByteArray(40) { -1 }))
        assertFalse(isAnimatedPicture(ByteArray(0)))
    }

    private object InThrees : FileParts {
        override val count = 4
        override fun sealedLengthOf(index: Int) = 300
        override fun startOf(index: Int) = index * 300L
        override fun lengthOf(index: Int) = minOf(300, 1000 - index * 300)
    }

    @Test
    fun readingAFileInPieces() {
        val whole = ByteArray(1000) { it.toByte() }
        var loads = 0
        val reader = PieceReader(1000, InThrees) { loads++; whole.copyOfRange(it * 300, minOf(1000, (it + 1) * 300)) }
        val got = ByteArray(1000)
        var at = 0
        while (true) at += reader.read(at.toLong(), got, at, minOf(77, 1000 - at)).takeIf { at < 1000 && it > 0 } ?: break
        assertContentEquals(whole, got)
        assertEquals(4, loads)
        assertEquals(-1, reader.read(1000, got, 0, 5))
        assertEquals(-1, reader.read(-1, got, 0, 5))
        assertEquals(0, reader.read(3, got, 0, 0))
        // Pictures and sound lie in different places.
        loads = 0
        repeat(5) { for (place in listOf(10L, 700L)) reader.read(place + it, got, 0, 5) }
        assertEquals(2, loads)
        assertEquals(-1, PieceReader(1000, InThrees) { null }.read(0, got, 0, 5))
        assertEquals(5, PieceReader(whole).read(995, got, 0, 9))
        // An encrypted file isn't cut in even steps.
        val file = checkNotNull(FilePieces.of(3_000_000))
        val content = ByteArray(3_000_000) { (it / 251).toByte() }
        val uneven = PieceReader(3_000_000, file) { content.copyOfRange(file.startOf(it).toInt(), file.startOf(it).toInt() + file.lengthOf(it)) }
        val back = ByteArray(3_000_000)
        var done = 0
        while (done < back.size) done += uneven.read(done.toLong(), back, done, minOf(77_777, back.size - done))
        assertContentEquals(content, back)
    }

    @Test
    fun whatAMessageSaysAboutAVideo() {
        VideoLook(12, "abcd").validate()
        VideoLook(0).validate()
        for (bad in listOf(VideoLook(-1), VideoLook(1, ""), VideoLook(1, "a".repeat(VideoLook.MOST_STILL_LENGTH + 4)), VideoLook(1, "ab<d"), VideoLook(Int.MAX_VALUE)))
            assertFailsWith<IllegalArgumentException> { bad.validate() }
        val card = EventKind.FileCard("a.mp4", "video/mp4", 5, EncryptedMediaRef("1".repeat(64), "1".repeat(64), "1".repeat(64), emptyList()), video = VideoLook(7, "a".repeat(VideoLook.MOST_STILL_LENGTH)))
        val event = HaydnEvent(eventIdHex = "1".repeat(32), createdAtMs = 1, kind = card)
        assertEquals(8192, event.encode().size)
        assertEquals(card, (HaydnEvent.decode(event.encode()).kind))
        assertFalse("video" in event.copy(kind = card.copy(displayName = "a", mimeType = "a/b", video = null)).encode().decodeToString())
    }

    @Test
    fun howLongAVideoIs() {
        assertEquals(listOf("0:07", "12:30", "1:02:03"), listOf(7, 750, 3723).map(::videoTime))
        assertEquals("1 minute 5 seconds", spokenVideoTime(65))
        assertEquals("1 hour 1 second", spokenVideoTime(3601))
        assertEquals("0 seconds", spokenVideoTime(0))
    }

    /** A large file isn't cleaned, so a video must not go as one, whatever the other app calls it. */
    @Test
    fun aVideoIsKnownByItsFirstBytes() {
        val mp4 = byteArrayOf(0, 0, 0, 24) + "ftypisom".encodeToByteArray() + ByteArray(4)
        assertTrue(isVideoFile(mp4, "application/octet-stream", "file"))
        assertTrue(isVideoFile(ByteArray(16), "application/octet-stream", "Holiday.MKV"))
        assertTrue(isVideoFile(ByteArray(0), "video/mp4", "a"))
        assertFalse(isVideoFile("%PDF-1.7 and more".encodeToByteArray(), "application/pdf", "a.pdf"))
        assertFalse(isVideoFile(byteArrayOf(0, 0, 0, 24) + "ftypM4A ".encodeToByteArray(), "audio/mp4", "song.m4a"))
    }

    @Test
    fun findsTheColorProfile() {
        fun part(marker: Int, vararg bytes: Byte) = byteArrayOf(-1, marker.toByte(), 0, (bytes.size + 2).toByte()) + bytes
        fun colors(number: Byte, count: Byte, vararg bytes: Byte) = part(0xE2, *("ICC_PROFILE".encodeToByteArray() + 0 + number + count + bytes))
        val start = byteArrayOf(-1, 0xD8.toByte())
        val tables = part(0xDB, 1, 2, 3)
        val picture = part(0xDA, 9, 9)
        assertContentEquals(byteArrayOf(7, 8, 9), jpegProfile(start + part(0xE0, 4) + colors(1, 1, 7, 8, 9) + tables + picture))
        assertContentEquals(byteArrayOf(7, 8, 9), jpegProfile(start + colors(2, 2, 9) + colors(1, 2, 7, 8) + picture))
        assertNull(jpegProfile(start + colors(1, 2, 7, 8) + picture))
        assertNull(jpegProfile(start + tables + picture))
        assertNull(jpegProfile(start + picture + colors(1, 1, 7)))
        // Cut off, and nothing.
        assertNull(jpegProfile((start + colors(1, 1, 7, 8, 9)).copyOf(12)))
        assertNull(jpegProfile(ByteArray(0)))
        assertFalse(needsFullColor(start))
        assertTrue(needsFullColor(byteArrayOf(0x89.toByte(), 0x50)))
    }

    @Test
    fun onlySoundPicturesReachTheLibrary() {
        assertTrue(isSoundPicture(4096, 3072, 4096 * 4, 4096 * 4 * 3072))
        assertTrue(isSoundPicture(1, 1, 64, 64))
        for ((width, height) in listOf(0 to 10, 10 to 0, -1 to 10, 10 to -1, 16_385 to 1, 1 to 16_385, Int.MAX_VALUE to 1, Int.MIN_VALUE to 1))
            assertFalse(isSoundPicture(width, height, Int.MAX_VALUE, Int.MAX_VALUE), "$width x $height")
        assertFalse(isSoundPicture(100, 10, 399, 1_000_000))
        assertFalse(isSoundPicture(100, 10, -400, 1_000_000))
        assertFalse(isSoundPicture(100, 10, 400, 3_999))
        assertFalse(isSoundPicture(100, 10, 400, -1))
        // More than an Int holds.
        assertFalse(isSoundPicture(16_384, 16_384, 1 shl 20, Int.MAX_VALUE))
    }
}
