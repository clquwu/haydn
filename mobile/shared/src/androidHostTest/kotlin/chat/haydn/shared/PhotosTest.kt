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
    fun heifIsRecognized() {
        val heif = byteArrayOf(0, 0, 0, 24) + "ftypheic".encodeToByteArray() + ByteArray(12)
        assertTrue(isHeif(heif, "image/HEIC"))
        assertFalse(isHeif(heif, "video/mp4"))
        assertFalse(isHeif(ByteArray(20), "image/heic"))
    }
}
