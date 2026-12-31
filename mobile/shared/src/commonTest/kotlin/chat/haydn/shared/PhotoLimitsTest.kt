package chat.haydn.shared

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PhotoLimitsTest {
    private fun bytes(vararg all: Int) = ByteArray(all.size) { all[it].toByte() }

    /** Only what the limits look at. [kind]: 0xc2 loads step by step, 0xc0 from top to bottom. */
    private fun jpeg(width: Int, height: Int, steps: Int, kind: Int = 0xc2, before: ByteArray = ByteArray(0), colors: Int = 1): ByteArray {
        var photo = bytes(0xff, 0xd8) + before + bytes(0xff, kind, 0, 11, 8, height shr 8, height and 255, width shr 8, width and 255, colors, 1, 0x11, 0)
        // In the picture itself, 0xff 0x00 and 0xff 0xd0 aren't marks.
        val step = bytes(0xff, 0xda, 0, 8, 1, 1, 0, 0, 63, 0, 1, 2, 0xff, 0, 3, 0xff, 0xd0, 4)
        repeat(steps) { photo += step }
        return photo + bytes(0xff, 0xd9)
    }

    @Test
    fun usualPhotosAreAllowed() {
        assertTrue(PhotoLimits.allows(jpeg(4096, 3072, 12)))
        assertTrue(PhotoLimits.allows(jpeg(8000, 8000, 10)))
        assertTrue(PhotoLimits.allows(jpeg(640, 480, PhotoLimits.MOST_STEPS)))
        // Without steps it needs little memory, however large it is.
        assertTrue(PhotoLimits.allows(jpeg(16_000, 12_000, 1, kind = 0xc0)))
        assertTrue(PhotoLimits.allows(bytes(0x89, 0x50, 0x4e, 0x47, 1, 2, 3, 4)))
    }

    @Test
    fun aPhotoThatIsTooMuchWorkIsNotDecoded() {
        assertFalse(PhotoLimits.allows(jpeg(8, 8, PhotoLimits.MOST_STEPS + 1)))
        assertFalse(PhotoLimits.allows(jpeg(65_000, 65_000, 1)))
        assertFalse(PhotoLimits.allows(jpeg(8000, 8000, 30)))
        // Behind something that looks like a picture without steps.
        val hidden = bytes(0xff, 0xe1, 0, 14) + bytes(0xff, 0xc0, 0, 8, 8, 0, 1, 0, 1, 1, 0xff, 0xd9)
        assertFalse(PhotoLimits.allows(jpeg(65_000, 65_000, 1, before = hidden)))
        // Filled up between two marks.
        assertFalse(PhotoLimits.allows(jpeg(65_000, 65_000, 1, before = bytes(0xff, 0xff, 0xff))))
    }

    @Test
    fun colorsOneAfterTheOtherCountAsSteps() {
        assertTrue(PhotoLimits.allows(jpeg(4096, 3072, 3, kind = 0xc0, colors = 3)))
        assertFalse(PhotoLimits.allows(jpeg(14_000, 14_000, 3, kind = 0xc0, colors = 3)))
        assertFalse(PhotoLimits.allows(jpeg(8, 8, PhotoLimits.MOST_STEPS + 1, kind = 0xc1, colors = 3)))
        // The rare kind with steps that is packed differently.
        assertFalse(PhotoLimits.allows(jpeg(14_000, 14_000, 1, kind = 0xca)))
    }

    private fun png(width: Int, height: Int, bits: Int = 8, isStepwise: Boolean = false): ByteArray {
        fun number(n: Int) = bytes(n ushr 24, n shr 16 and 255, n shr 8 and 255, n and 255)
        return bytes(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52) +
            number(width) + number(height) + bytes(bits, 6, 0, 0, if (isStepwise) 1 else 0, 0, 0, 0, 0)
    }

    @Test
    fun aPngThatTakesTooMuchMemoryIsNotDecoded() {
        assertTrue(PhotoLimits.allows(png(14_800, 14_800)))
        assertTrue(PhotoLimits.allows(png(4096, 4096, isStepwise = true)))
        assertFalse(PhotoLimits.allows(png(14_800, 14_800, isStepwise = true)))
        assertTrue(PhotoLimits.allows(png(4000, 6000, bits = 16)))
        assertFalse(PhotoLimits.allows(png(8000, 7990, bits = 16)))
        assertFalse(PhotoLimits.allows(png(8000, 7990, bits = 16, isStepwise = true)))
        assertFalse(PhotoLimits.allows(png(-1, -1, isStepwise = true)))
        for (end in 0..33) PhotoLimits.allows(png(0, 0, bits = 16, isStepwise = true).copyOf(end))
        assertEquals(PhotoLimits.MOST_STILL_POINTS, PhotoLimits.mostPoints("image/jpeg", isMoving = false, isOwn = false))
        assertEquals(PhotoLimits.MOST_STILL_POINTS, PhotoLimits.mostPoints("image/jpeg", isMoving = false, isOwn = true))
        assertEquals(PhotoLimits.MOST_STILL_POINTS, PhotoLimits.mostPoints("image/png", isMoving = false, isOwn = false))
        assertEquals(PhotoLimits.MOST_STILL_POINTS, PhotoLimits.mostPoints("image/png", isMoving = false, isOwn = true))
        assertEquals(PhotoLimits.MOST_DEEP_POINTS, PhotoLimits.mostPoints("image/webp", isMoving = false, isOwn = false))
        assertEquals(PhotoLimits.MOST_STILL_POINTS, PhotoLimits.mostPoints("image/webp", isMoving = false, isOwn = true))
        assertEquals(PhotoLimits.MOST_DEEP_POINTS, PhotoLimits.mostPoints("image/heic", isMoving = false, isOwn = false))
        assertEquals(PhotoLimits.MOST_STILL_POINTS, PhotoLimits.mostPoints("image/heic", isMoving = false, isOwn = true))
        assertEquals(PhotoLimits.MOST_DEEP_POINTS, PhotoLimits.mostPoints("image/gif", isMoving = false, isOwn = false))
        assertEquals(PhotoLimits.MOST_DEEP_POINTS, PhotoLimits.mostPoints("image/gif", isMoving = false, isOwn = true))
        assertEquals(PhotoLimits.MOST_DEEP_POINTS, PhotoLimits.mostPoints("image/webp", isMoving = true, isOwn = false))
        assertEquals(PhotoLimits.MOST_DEEP_POINTS, PhotoLimits.mostPoints("image/webp", isMoving = true, isOwn = true))
    }

    @Test
    fun damagedPhotosDoNotStopIt() {
        val photo = jpeg(4096, 3072, 12)
        for (end in 0..photo.size) PhotoLimits.allows(photo.copyOf(end))
        val random = Random(7)
        repeat(20_000) {
            val damaged = photo.copyOf()
            repeat(1 + random.nextInt(8)) { damaged[random.nextInt(damaged.size)] = random.nextInt().toByte() }
            PhotoLimits.allows(damaged)
            PhotoSoFar.showable(damaged)
        }
    }
}
