package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PhotosTest {
    @Test
    fun heifIsRecognized() {
        val heif = byteArrayOf(0, 0, 0, 24) + "ftypheic".encodeToByteArray() + ByteArray(12)
        assertTrue(isHeif(heif, "image/HEIC"))
        assertFalse(isHeif(heif, "video/mp4"))
        assertFalse(isHeif(ByteArray(20), "image/heic"))
    }
}
