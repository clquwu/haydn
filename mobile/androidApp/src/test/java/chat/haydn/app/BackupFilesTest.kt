package chat.haydn.app

import chat.haydn.shared.HaydnKeyBackup
import chat.haydn.shared.MessageBackupResult
import java.io.ByteArrayInputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupFilesTest {
    private val app = "chat.haydn.app"
    // A header fixture only. Authentication and word validation happen at unlock.
    private val header = """{"magic":"haydn.keybackup.v1","version":1,"kdf":"argon2id-v1","saltHex":"00","ciphertextHex":"00"}"""

    @Test
    fun aBackupThatIsNotFinishedIsNotCalledUpToDate() {
        assertEquals("Message backup is up to date", backupResultText(MessageBackupResult(0)))
        for (result in listOf(MessageBackupResult(0, changesWait = true), MessageBackupResult(0, serversNotReached = 1, changesWait = true))) {
            assertEquals("Part of your backup couldn’t be updated. Haydn tries again later.", backupResultText(result))
        }
    }

    @Test
    fun acceptsOnlyExternalContentAuthorities() {
        assertTrue(isExternalDocument("content", "com.android.externalstorage.documents", app))
        assertFalse(isExternalDocument("file", "other", app))
        assertFalse(isExternalDocument("content", null, app))
        assertFalse(isExternalDocument("content", app, app))
        assertFalse(isExternalDocument("content", "10@CHAT.HAYDN.APP.files", app))
    }

    @Test
    fun acceptsExactly32KiBEvenWithShortReads() = runBlocking {
        val json = header.padEnd(HaydnKeyBackup.MAX_BACKUP_FILE_BYTES)
        val stream = object : ByteArrayInputStream(json.encodeToByteArray()) {
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(7, len))
        }
        assertEquals(json, readPasswordBackup(stream))
    }

    @Test
    fun rejectsValidPrefixWithoutReadingTheRest() {
        val limit = HaydnKeyBackup.MAX_BACKUP_FILE_BYTES
        val stream = header.padEnd(limit * 2).byteInputStream()
        assertThrows(BackupFileError::class.java) { runBlocking { readPasswordBackup(stream) } }
        assertEquals(limit - 1, stream.available())
    }

    @Test
    fun rejectsMalformedFilesAndUnsupportedHeadersBeforePasswordEntry() {
        listOf("", "{}", header.replace("haydn.keybackup.v1", "other"), header.replace("argon2id-v1", "other"))
            .forEach { input ->
                assertThrows(IllegalArgumentException::class.java) { runBlocking { readPasswordBackup(input.byteInputStream()) } }
            }
        assertThrows(BackupFileError::class.java) {
            runBlocking { readPasswordBackup(header.replace("argon2id-v1", "passkey-prf-v1").byteInputStream()) }
        }
        assertThrows(IOException::class.java) {
            runBlocking { readPasswordBackup(ByteArrayInputStream(byteArrayOf(0xFF.toByte()))) }
        }
    }

    @Test
    fun onlyAnUnfinishedFileIsRemovedAfterAnExportThatFailed() = runBlocking {
        var deleted = 0
        suspend fun leftover(content: String) = removeUnfinishedBackup({ readPasswordBackup(content.byteInputStream()) }) { deleted++; true }
        assertTrue(leftover(""))
        assertTrue(leftover(header.dropLast(10)))
        assertEquals(2, deleted)
        assertTrue(leftover(header))
        assertEquals("the older backup that it should have replaced", 2, deleted)
        // Nobody knows what is in it, so the user is told.
        assertFalse(removeUnfinishedBackup({ throw IOException() }) { deleted++; true })
        assertEquals(2, deleted)
        assertFalse(removeUnfinishedBackup({ readPasswordBackup("".byteInputStream()) }) { throw SecurityException() })
    }

    @Test
    fun clearsCallerPasswordOnSuccessFailureAndCancellation() {
        val password = "test password"
        for (error in listOf(null, IOException(), CancellationException())) {
            lateinit var passed: CharArray
            val result = runCatching {
                runBlocking {
                    withBackupPassword(password) {
                        passed = it
                        assertArrayEquals(password.toCharArray(), it)
                        if (error != null) throw error
                    }
                }
            }
            assertEquals(error, result.exceptionOrNull())
            assertArrayEquals(CharArray(password.length), passed)
        }
    }
}
