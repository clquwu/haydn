package chat.haydn.shared

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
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
}
