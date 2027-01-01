package chat.haydn.shared

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MediaCacheTest {
    private val key = ByteArray(32) { (it + 1).toByte() }

    private fun tempDir() = Files.createTempDirectory("media-cache-test").toFile()

    @Test
    fun unreadableFileIsKeptUntilReadableAgain() {
        val dir = tempDir()
        try {
            val cache = MediaCache(dir) { key.copyOf() }
            val content = "hello world".encodeToByteArray()
            cache.put("f1", content)
            assertTrue(cache.has("f1"))
            val stored = dir.listFiles()!!.single()
            if (!stored.setReadable(false)) return
            // Skip when running as root (chmod doesn't block reads).
            if (runCatching { stored.readBytes() }.isSuccess) return
            try {
                assertNull(cache.get("f1"))
                assertTrue(cache.has("f1"))
            } finally {
                stored.setReadable(true)
            }
            assertContentEquals(content, cache.get("f1"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun damagedOrTruncatedFileIsDeleted() {
        val dir = tempDir()
        try {
            val cache = MediaCache(dir) { key.copyOf() }
            cache.put("corrupt", "some secret data that is long enough".encodeToByteArray())
            val corruptFile = dir.listFiles()!!.single()
            val bytes = corruptFile.readBytes()
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 0xFF).toByte()
            corruptFile.writeBytes(bytes)
            assertNull(cache.get("corrupt"))
            assertFalse(cache.has("corrupt"))

            cache.put("short", "another secret payload".encodeToByteArray())
            val shortFile = dir.listFiles()!!.single()
            shortFile.writeBytes(ByteArray(10))
            assertNull(cache.get("short"))
            assertFalse(cache.has("short"))
        } finally {
            dir.deleteRecursively()
        }
    }
}
