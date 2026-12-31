package chat.haydn.shared

import java.io.IOException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest

class ChatFilesTest {
    private val space = SpaceChat("sp-1", "general").id

    @Test
    fun aFileIsClearedOnceItIsEncryptedAndOpensAgain() = runBlocking {
        for (chat in listOf("chat", space)) {
            val content = Random(1).nextBytes(700_000)
            val given = content.copyOf()
            val sealed = sealFile(chat, given)
            assertTrue(given.all { it == 0.toByte() })
            val file = sealed.file
            // In a Space its name says what it is, and elsewhere it says nothing.
            assertEquals(chat == space, file.id == file.listHash)
            assertEquals(sealed.parts.indices.map { "file:${file.id}:$it" }, file.partNames(chat))
            val list = checkNotNull(file.pieces(chat).listIn(sealed.parts[0], file.listHash))
            val key = file.keyHex.hexToBytes()
            val back = sealed.parts.indices.fold(ByteArray(0)) { all, n -> all + checkNotNull(list.open(key, chat, if (chat == space) "" else file.id, n, sealed.parts[n])) }
            assertContentEquals(content, back)
            assertNull(list.open(key, "$chat-2", if (chat == space) "" else file.id, 0, sealed.parts[0]), "in another chat")
        }
    }

    @Test
    fun theSameFileIsNeverEncryptedWithTheSameKeyAgain() = runBlocking {
        val (one, two) = List(2) { sealFile("chat", ByteArray(9) { 1 }) }
        assertEquals(one.content, two.content)
        assertNotEquals(one.file.keyHex, two.file.keyHex)
        assertNotEquals(one.file.id, two.file.id)
    }

    @Test
    fun anUploadThatBrokeOffGoesOnInTheSameChatAndNotForLong() = runBlocking {
        var now = 0L
        val broken = BrokenUploads { now }
        val sealed = sealFile("chat", ByteArray(9) { 1 })
        broken.note("chat", sealed)
        assertNull(broken.take("other", sealed.content))
        assertEquals(sealed.file, broken.take("chat", sealed.content))
        assertNull(broken.take("chat", sealed.content), "only once")
        broken.note("chat", sealed)
        now += 3_600_000L
        assertNull(broken.take("chat", sealed.content), "nobody knows any more what is on the server")
        repeat(100) { n -> broken.note("chat-$n", sealed) }
        assertNull(broken.take("chat-1", sealed.content))
        assertEquals(sealed.file, broken.take("chat-99", sealed.content))
    }

    @Test
    fun anUploadWaitsForTheConnectionOnceItHasBegun() = runTest {
        val clock = { testScheduler.currentTime }
        var tries = 0
        assertEquals("done", goingOn(hasBegun = true, now = clock) { if (++tries < 5) throw IOException("broken") else "done" })
        assertEquals(5, tries)
        tries = 0
        assertFailsWith<IOException> { goingOn(hasBegun = false, now = clock) { tries++; throw IOException("broken") } }
        assertTrue(tries in 2..3, "whoever waits for the first part hears of it soon")
        tries = 0
        assertFailsWith<NotTakenException> { goingOn(hasBegun = true, now = clock) { tries++; throw NotTakenException(400) } }
        assertEquals(1, tries, "the server said no")
        val from = clock()
        assertFailsWith<IOException> { goingOn(hasBegun = true, now = clock) { throw IOException("broken") } }
        assertTrue(clock() - from in 5 * 60_000L..6 * 60_000L)
    }

    @Test
    fun whatAMessageSaysAboutAFile() {
        val ref = EncryptedMediaRef("1".repeat(64), "2".repeat(64), "3".repeat(64), listOf("https://one.example"))
        fun event(kind: EventKind) = HaydnEvent(eventIdHex = "ab".repeat(16), createdAtMs = 1, kind = kind)
        val photo = EventKind.FileCard("photo.jpg", "image/jpeg", 2_000_000, ref, width = 4000, height = 3000)
        val back = HaydnEvent.decode(event(photo).encode()).kind as EventKind.FileCard
        assertEquals(ChatFile("1".repeat(64), "2".repeat(64), "3".repeat(64), 2_000_000, listOf("https://one.example"), 4000, 3000), back.file)
        for (wrong in listOf(
            photo.copy(width = -1), photo.copy(height = 1_000_000), photo.copy(sizeBytes = 9L * 1024 * 1024),
            EventKind.VoiceNote(500, listOf(1), 0, ref), EventKind.VoiceNote(500, listOf(1), 9L * 1024 * 1024, ref),
        )) assertFailsWith<IllegalArgumentException>("$wrong") { event(wrong).encode() }
    }
}
