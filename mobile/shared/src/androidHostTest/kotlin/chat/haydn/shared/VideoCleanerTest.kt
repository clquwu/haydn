package chat.haydn.shared

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Real videos of a test picture. All of them say in many places where, when and with what they were made. */
class VideoCleanerTest {
    private val secrets = listOf("SECRETNAME", "SECRETCAM", "SECRETNOTE", "SECRETTRACK", "+48.8584", "Lavf", "2026-12-24")
    private fun video(name: String) = checkNotNull(javaClass.getResourceAsStream("/videos/$name")) { name }.use { it.readBytes() }
    private fun ByteArray.says(text: String) = text in toString(Charsets.ISO_8859_1)
    private fun send(name: String, bytes: ByteArray, mime: String = "video/mp4") = ExifStripper.stripImageMetadata(bytes, mime, name)

    @Test
    fun nothingHiddenStaysInAVideo() {
        for (name in listOf("a.mp4", "fast.mp4", "a.mov", "a.3gp", "drone.mp4", "frag.mp4", "a.webm", "a.mkv")) {
            val before = video(name)
            val after = send(name, before)
            assertTrue(secrets.any { before.says(it) }, "$name is a bad example")
            for (secret in secrets) assertFalse(after.says(secret), "$name still says $secret")
            assertEquals(before.size, after.size, name)
            // To look at them with a player: -Dvideos=FOLDER
            System.getenv("HAYDN_CLEAN_VIDEOS")?.let { File(it, name).writeBytes(after) }
            assertContentEquals(after, send(name, after), "$name changes again")
        }
    }

    @Test
    fun aVideoIsFoundWhateverItIsCalled() {
        val after = ExifStripper.stripImageMetadata(video("a.mp4"), "application/octet-stream", "notes.txt")
        assertFalse(after.says("SECRETNAME"))
    }

    @Test
    fun oneThatCannotBeReadIsNotSent() {
        val good = video("a.mp4")
        for (length in listOf(20, 1_000, good.size - 100)) assertEquals(
            HaydnErrorCopy.UNREADABLE_VIDEO, assertFailsWith<IllegalArgumentException> { send("cut.mp4", good.copyOf(length)) }.message,
        )
        assertFailsWith<IllegalArgumentException> { send("old.avi", "RIFF....AVI LIST".encodeToByteArray(), "video/x-msvideo") }
        assertEquals(HaydnErrorCopy.UNREADABLE_VIDEO, HaydnErrorCopy.send(IllegalArgumentException(HaydnErrorCopy.UNREADABLE_VIDEO), "other"))
    }

    @Test
    fun damagedVideosNeverHangOrCrash() {
        val random = kotlin.random.Random(7)
        for (name in listOf("a.mp4", "a.webm", "frag.mp4", "drone.mp4")) {
            val good = video(name)
            repeat(400) {
                val bad = good.copyOf()
                repeat(1 + random.nextInt(6)) { bad[random.nextInt(if (random.nextBoolean()) minOf(5_000, bad.size) else bad.size)] = random.nextInt().toByte() }
                try { VideoCleaner.clean(bad) } catch (_: IllegalArgumentException) { }
            }
        }
    }

    @Test
    fun otherFilesStayAsTheyAre() {
        val text = "Just a list".encodeToByteArray()
        assertContentEquals(text, ExifStripper.stripImageMetadata(text, "text/plain", "list.txt"))
        val song = video("a.mp4").also { "M4A ".encodeToByteArray().copyInto(it, 8) }
        assertContentEquals(song, ExifStripper.stripImageMetadata(song, "audio/mp4", "song.m4a"))
    }

    /** Notes in its tracks that only [lengthMs] from [fromMs] on are shown, as apps do that trim a video. */
    private fun ByteArray.trimmed(fromMs: Int, lengthMs: Int) = copyOf().also { new ->
        val data = java.nio.ByteBuffer.wrap(new)
        fun places(name: String) = (0..size - 4).filter { copyOfRange(it, it + 4).decodeToString() == name }
        // Both tracks have one part, and the movie counts in milliseconds.
        for ((list, clock) in places("elst") zip places("mdhd").map { data.getInt(it + 16) }) {
            data.putInt(list + 12, lengthMs)
            data.putInt(list + 16, data.getInt(list + 16) + (fromMs.toLong() * clock / 1000).toInt())
        }
    }
    private fun trimOf(bytes: ByteArray): TrimmedVideo? {
        val file = File.createTempFile("haydn", null)
        try {
            file.writeBytes(bytes)
            return java.io.FileInputStream(file).channel.use { VideoCleaner.trimOf(VideoOnDisk(it)) }
        } finally {
            file.delete()
        }
    }

    @Test
    fun whatWasCutOffIsKnown() {
        for (name in listOf("a.mp4", "fast.mp4", "a.mov", "a.3gp", "drone.mp4", "frag.mp4", "a.webm")) assertEquals(null, trimOf(video(name)), "$name wasn't trimmed")
        val trim = assertNotNull(trimOf(video("a.mp4").trimmed(500, 1000)))
        val pictures = assertNotNull(trim.pictures)
        // Whether Android's times begin with the file or with the shown part, the same pictures stay.
        for (saidUs in listOf(0L, -500_000L)) {
            val shift = pictures.shift(saidUs)
            assertEquals(-500_000, saidUs + shift, "the first picture lies half a second before the beginning")
            assertEquals(listOf(false, true, true, false), listOf(499L, 500L, 1499L, 1500L).map { pictures.shows(saidUs + it * 1000 + shift) })
        }
        val sound = assertNotNull(trim.sound)
        assertEquals(1_000_000, sound.untilUs)
        // The encoder puts 1,024 empty steps in front.
        assertTrue(sound.shift(0) in -523_300L..-523_200L, "${sound.shift(0)}")
    }

    @Test
    fun damagedTrimsNeverHangOrCrash() {
        val random = kotlin.random.Random(11)
        val good = video("a.mp4").trimmed(500, 1000)
        val from = good.toString(Charsets.ISO_8859_1).indexOf("moov")
        repeat(400) {
            val bad = good.copyOf()
            repeat(1 + random.nextInt(6)) { bad[random.nextInt(from, bad.size)] = random.nextInt().toByte() }
            trimOf(bad)
        }
    }

    private fun inAFile(bytes: ByteArray): ByteArray {
        val file = File.createTempFile("haydn", null)
        try {
            file.writeBytes(bytes)
            java.io.RandomAccessFile(file, "rw").use { VideoCleaner.cleanFile(it) }
            return file.readBytes()
        } finally {
            file.delete()
        }
    }

    @Test
    fun aLargeOneIsCleanedInItsFileInTheSameWay() {
        for (name in listOf("a.mp4", "fast.mp4", "a.mov", "a.3gp", "drone.mp4", "frag.mp4", "a.webm", "a.mkv")) {
            assertContentEquals(VideoCleaner.clean(video(name)), inAFile(video(name)), name)
        }
        assertFailsWith<IllegalArgumentException> { inAFile(video("a.mp4").copyOf(1_000)) }
        // Damaged ones too, whatever happens to them.
        val random = kotlin.random.Random(9)
        for (name in listOf("a.mp4", "a.webm", "drone.mp4")) repeat(60) {
            val bad = video(name)
            repeat(1 + random.nextInt(4)) { bad[random.nextInt(minOf(5_000, bad.size))] = random.nextInt().toByte() }
            val expected = runCatching { VideoCleaner.clean(bad) }
            val got = runCatching { inAFile(bad) }
            assertEquals(expected.isSuccess, got.isSuccess, name)
            if (expected.isSuccess) assertContentEquals(expected.getOrThrow(), got.getOrThrow(), name)
            else assertTrue(got.exceptionOrNull() is IllegalArgumentException)
        }
    }

    /** Its places don't fit into 32 bits any more. Only the beginning of it really exists. */
    @Test
    fun aFileOfThreeGigabytes() {
        val small = video("a.mp4")
        val head = java.nio.ByteBuffer.allocate(26).putInt(1).put("uuid".encodeToByteArray()).putLong(3L shl 30).put("SECRETNAME".encodeToByteArray()).array()
        val start = small + head
        val cleared = ArrayList<LongRange>()
        VideoCleaner.clean(object : VideoBytes {
            override val size = small.size + (3L shl 30)
            override fun get(at: Long) = if (at < start.size) start[at.toInt()] else 0
            override fun set(at: Long, value: Byte) { start[at.toInt()] = value }
            override fun clear(from: Long, to: Long) {
                require(to <= size)
                cleared += from until to
                if (from < start.size) start.fill(0, from.toInt(), minOf(to, start.size.toLong()).toInt())
            }
        })
        assertContentEquals(VideoCleaner.clean(small), start.copyOf(small.size))
        assertFalse(start.says("SECRETNAME"))
        assertEquals("free", String(start, small.size + 4, 4, Charsets.ISO_8859_1))
        assertTrue((small.size + 16L until small.size + (3L shl 30)) in cleared)
    }
}
