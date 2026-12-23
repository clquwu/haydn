package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class PhotosTest {
    @Test
    fun onlyThePreviewThatWasSentFitsAPhoto() {
        val key = ByteArray(32) { 7 }
        val address = PreviewAddress(key)
        assertEquals(address.idHex, PreviewAddress(key).idHex, "both phones find the same one")
        assertNotEquals(address.idHex, address.key.toHexLower())
        assertNotEquals(address.idHex, PreviewAddress(ByteArray(32) { 8 }).idHex)
        val photo = PreviewAddress.photoIdHex(key, byteArrayOf(1, 2, 3))
        assertTrue(Regex("[0-9a-f]{64}").matches(photo))
        assertEquals(photo, PreviewAddress.photoIdHex(key, byteArrayOf(1, 2, 3)))
        assertNotEquals(photo, PreviewAddress.photoIdHex(key, byteArrayOf(1, 2, 4)), "somebody else's preview")
        assertNotEquals(photo, PreviewAddress.photoIdHex(ByteArray(32) { 8 }, byteArrayOf(1, 2, 3)))
    }

    @Test
    fun aMissingPreviewIsNotLookedFor() {
        val photo = EventKind.FileCard("photo.jpg", "image/jpeg", 2_000_000, EncryptedMediaRef("sia", "1".repeat(64), "2".repeat(64), "3".repeat(64), 1))
        fun received(card: EventKind.FileCard): Pair<String, Boolean> {
            val bytes = HaydnEvent(eventIdHex = "ab".repeat(16), createdAtMs = 1, kind = card).encode()
            return bytes.decodeToString() to (HaydnEvent.decode(bytes).kind as EventKind.FileCard).hasNoPreview()
        }
        assertTrue(received(photo.copy(noPreview = true)).second)
        val (text, missing) = received(photo)
        assertFalse(missing || "no_preview" in text, "as older apps send it")
        assertTrue(received(photo.copy(sizeBytes = 10_000)).second)
    }

    @Test
    fun heifIsRecognized() {
        val heif = byteArrayOf(0, 0, 0, 24) + "ftypheic".encodeToByteArray() + ByteArray(12)
        assertTrue(isHeif(heif, "image/HEIC"))
        assertFalse(isHeif(heif, "video/mp4"))
        assertFalse(isHeif(ByteArray(20), "image/heic"))
    }
}
