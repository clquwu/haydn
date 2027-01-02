package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PhotosTest {
    @Test
    fun heifIsRecognized() {
        val heif = byteArrayOf(0, 0, 0, 24) + "ftypheic".encodeToByteArray() + ByteArray(12)
        assertTrue(isHeif(heif, "image/HEIC"))
        assertFalse(isHeif(heif, "video/mp4"))
        assertFalse(isHeif(ByteArray(20), "image/heic"))
    }

    @Test
    fun pickBestQualityFindsHighestFittingQuality() {
        // Photo fits at q <= 66 (e.g. 5.5 KB), fails at 67+. Old coarse ladder dropped all the way to 50.
        val found = pickBestQuality(30, 85) { q -> if (q <= 66) byteArrayOf(q.toByte()) else null }
        assertEquals(66.toByte(), found?.single())

        // All qualities fit -> picks highest (85).
        assertEquals(85.toByte(), pickBestQuality(30, 85) { q -> byteArrayOf(q.toByte()) }?.single())

        // Even lowest fails -> null.
        assertNull(pickBestQuality(30, 85) { null })

        // Single-point range.
        assertEquals(40.toByte(), pickBestQuality(40, 40) { q -> byteArrayOf(q.toByte()) }?.single())
        assertNull(pickBestQuality(40, 40) { null })

        // Exact lower boundary.
        assertEquals(30.toByte(), pickBestQuality(30, 85) { q -> if (q == 30) byteArrayOf(q.toByte()) else null }?.single())
    }
}
