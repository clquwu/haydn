package chat.haydn.shared

import java.nio.file.Files
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProfilePictureTest {
    private fun event(picture: String?, name: String = "Alice") = HaydnEvent(eventIdHex = "a".repeat(32), createdAtMs = Long.MAX_VALUE, kind = EventKind.Profile(name, picture))

    @Test
    fun theLargestPictureIsAsLongAsALongerText() {
        val picture = Base64.getEncoder().encodeToString(Random(1).nextBytes(EventKind.Profile.MAX_PICTURE_BYTES))
        assertEquals(EventKind.Profile.MAX_PICTURE_LENGTH, picture.length)
        // Each quote takes two characters.
        assertEquals(8192, event(picture, "\"".repeat(48)).encode().size)
        assertEquals(512, event(null).encode().size)
        assertEquals(event(picture), HaydnEvent.decode(event(picture).encode()))
    }

    @Test
    fun aNameAloneSaysNothingAboutThePicture() {
        assertFalse("picture" in event(null).encode().decodeToString())
        assertNull((HaydnEvent.decode(event(null).encode()).kind as EventKind.Profile).pictureBytes())
        assertEquals(0, EventKind.Profile("Alice", "").pictureBytes()!!.size)
        assertNull(EventKind.Profile("Alice", "not base64!").pictureBytes())
        assertContentEquals(byteArrayOf(1, 2, 3), EventKind.Profile("Alice", "AQID").pictureBytes())
    }

    @Test
    fun aTooLargePictureIsSkippedQuietly() {
        val json = """{"version":${HaydnConstants.EVENT_ENVELOPE_VERSION},"event_id":"${"a".repeat(32)}","created_at_ms":1,"kind":{"type":"profile","display_name":"A","picture":"${"A".repeat(9_000)}"}}"""
        val event = HaydnEvent.decode(HaydnEvent.padEventJson(json.encodeToByteArray()))
        assertEquals(EventKind.Unknown, event.kind)
        assertFalse(event.important)
    }

    @Test
    fun everyChatGetsThePictureOnceAndNobodyBlocked() {
        val chats = listOf("one", "two").map { BetaConversation(id = it, coppiceGroupIdHex = it, title = it, peerAccountIdHex = "p$it") }
        val before = PersistedBetaBundle(appState = HaydnAppState(meAccountIdHex = "me", conversations = chats))
        assertFalse(before.owesProfile("one"))
        val now = before.withPicture("me", "hash")
        assertTrue(now.owesProfile("one") && now.owesProfile("two") && now.owesProfile("a new chat"))
        assertFalse(now.copy(pictureSentTo = mapOf("one" to "hash")).owesProfile("one"))
        assertTrue(now.copy(pictureSentTo = mapOf("one" to "hash")).withPicture("me", "").owesProfile("one"))
        val blocked = now.copy(appState = now.appState.copy(conversations = chats.map { it.copy(blocked = true) }))
        assertFalse(blocked.owesProfile("one"))
        // A new name still goes out.
        assertTrue(now.copy(pictureSentTo = mapOf("one" to "hash"), chatsWithOldName = setOf("one")).owesProfile("one"))
    }

    @Test
    fun picturesOfPeopleWithoutAChatGo() {
        val bundle = PersistedBetaBundle(appState = HaydnAppState(meAccountIdHex = "me")).withPicture("me", "mine").withPicture("gone", "theirs")
        assertEquals(mapOf("me" to "mine"), bundle.withPicturesInUse().appState.pictures)
        val folder = Files.createTempDirectory("pictures").toFile()
        val files = MediaCache(folder) { ByteArray(32) { 7 } }
        listOf("mine", "theirs").forEach { files.put(it, it.encodeToByteArray()) }
        files.keepOnly(listOf("mine"))
        assertTrue(files.has("mine"))
        assertFalse(files.has("theirs"))
        folder.deleteRecursively()
    }
}
