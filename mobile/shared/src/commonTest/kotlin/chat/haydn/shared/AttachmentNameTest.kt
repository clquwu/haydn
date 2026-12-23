package chat.haydn.shared

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails

class AttachmentNameTest {
    @Test
    fun imageNamesUseTheResolvedTypeWhenThePickerOmitsAnExtension() {
        assertEquals("1000012345.jpg", attachmentDisplayName("1000012345", "image/jpeg"))
        assertEquals("photo.png", attachmentDisplayName(null, "image/png"))
        assertEquals("photo.webp", attachmentDisplayName(" attachment.bin ", "IMAGE/WEBP"))
        assertEquals("holiday.jpg", attachmentDisplayName("holiday.bin", "image/jpeg; charset=binary"))
        assertEquals("a".repeat(75) + ".webp", attachmentDisplayName("a".repeat(100), "image/webp"))
        assertEquals("a".repeat(75) + ".jpg", attachmentDisplayName("a".repeat(75) + "\uD83D\uDE00", "image/jpeg"), "no half of a smiley")
    }

    @Test
    fun existingExtensionsAndNonImageNamesArePreserved() {
        assertEquals("my.photo.JPEG", attachmentDisplayName("my.photo.JPEG", "image/jpeg"))
        assertEquals("holiday.jpg", attachmentDisplayName("holiday.GIF", "image/jpeg"), "a chat would take it for a GIF")
        assertEquals("wave.gif", attachmentDisplayName("wave.gif", "image/gif"))
        assertEquals("notes", attachmentDisplayName("notes", "text/plain"))
        assertEquals("report.pdf", attachmentDisplayName("report.pdf", "application/pdf"))
        assertEquals("attachment.bin", attachmentDisplayName("  ", "application/octet-stream"))
        assertEquals("photo", attachmentDisplayName("photo", "image/*"))
    }

    @Test
    fun aLongNameKeepsItsEnding() {
        assertEquals("a".repeat(76) + ".pdf", attachmentDisplayName("a".repeat(90) + ".pdf", "application/pdf"))
        assertEquals("a".repeat(75) + ".jpeg", attachmentDisplayName("a".repeat(90) + ".jpeg", "image/jpeg"))
        assertEquals("a".repeat(80), ("a".repeat(90)).shortFileName())
        assertEquals("a".repeat(75) + ".pdf", ("a".repeat(75) + ".b".repeat(5) + ".pdf").shortFileName(), "cut after a dot")
        assertEquals("a".repeat(75) + ".pdf", ("a".repeat(75) + "\uD83D\uDE00".repeat(9) + ".pdf").shortFileName(), "no half of a smiley")
    }

    @Test
    fun unsafeProviderTextCannotReorderTheDisplayedExtension() {
        assertEquals("a_b_c.jpg", attachmentDisplayName("a/b\\c\u202E\n", "image/jpeg"))
    }

    @Test
    fun hexIsExactAndStrict() {
        val all = ByteArray(256) { it.toByte() }
        assertEquals((0..255).joinToString("") { it.toString(16).padStart(2, '0') }, all.toHexLower())
        assertContentEquals(all, all.toHexLower().hexToBytes())
        assertContentEquals(all, all.toHexLower().uppercase().hexToBytes())
        for (bad in listOf("0", "0g", "+1", "-1", " 1", "１２")) assertFails(bad) { bad.hexToBytes() }
    }
}
