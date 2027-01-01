package chat.haydn.shared

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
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

    @Test
    fun durablePutSyncsFileRenameAndFolderInOrderAndCleansUpOnFolderFailure() {
        val dir = tempDir()
        try {
            val steps = mutableListOf<String>()
            var failFolder = false
            val recorder = object : DiskSync {
                override fun writeFile(file: java.io.File, bytes: ByteArray) {
                    steps += "file"
                    RealDiskSync.writeFile(file, bytes)
                }

                override fun rename(from: java.io.File, to: java.io.File): Boolean {
                    steps += "rename"
                    return RealDiskSync.rename(from, to)
                }

                override fun syncFolder(folder: java.io.File) {
                    steps += "folder"
                    if (failFolder) throw java.io.IOException("folder sync failed")
                    RealDiskSync.syncFolder(folder)
                }
            }
            val cache = MediaCache(dir, lasts = true, disk = recorder) { key.copyOf() }
            cache.put("ok", "durable".encodeToByteArray())
            assertEquals(listOf("file", "rename", "folder"), steps)
            assertTrue(cache.has("ok"))

            steps.clear()
            failFolder = true
            cache.put("bad", "lost".encodeToByteArray())
            assertEquals(listOf("file", "rename", "folder"), steps)
            assertFalse(cache.has("bad"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun waitingFileSurvivesCacheFolderDeletion() {
        val cacheDir = tempDir()
        val postDir = tempDir()
        try {
            val postFiles = MediaCache(postDir, maxBytes = Long.MAX_VALUE, lasts = true) { key.copyOf() }
            val content = "waiting post file".encodeToByteArray()
            postFiles.put("part0", content)
            cacheDir.deleteRecursively()
            assertTrue(postFiles.has("part0"))
            assertContentEquals(content, postFiles.get("part0"))
        } finally {
            cacheDir.deleteRecursively()
            postDir.deleteRecursively()
        }
    }
}
