package chat.haydn.app

import chat.haydn.shared.HaydnErrorCopy
import chat.haydn.shared.HaydnKeyBackup
import chat.haydn.shared.MessageBackupResult
import chat.haydn.shared.NotDoneException
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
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
    private val header = """{"magic":"haydn.keybackup.v1","version":2,"kdf":"argon2id-v1","saltHex":"00","ciphertextHex":"00"}"""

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
        val cut = header.dropLast(10).toByteArray() + "é".toByteArray().first()
        assertTrue(removeUnfinishedBackup({ readPasswordBackup(cut.inputStream()) }) { deleted++; true })
        assertEquals(3, deleted--)
        // Nobody knows what is in it, so the user is told.
        assertFalse(removeUnfinishedBackup({ throw IOException() }) { deleted++; true })
        assertEquals(2, deleted)
        assertFalse(removeUnfinishedBackup({ readPasswordBackup("".byteInputStream()) }) { throw SecurityException() })
    }

    @Test
    fun aBackupOfAnotherVersionSaysSoAndIsNeverDeleted() = runBlocking {
        for ((version, reason) in listOf(1 to HaydnErrorCopy.OLD_BACKUP, 3 to HaydnErrorCopy.NEWER_BACKUP)) {
            val other = header.replace("\"version\":2", "\"version\":$version")
            val refused = runCatching { readPasswordBackup(other.byteInputStream()) }.exceptionOrNull()
            assertEquals("before anybody asks for the password", reason, (refused as NotDoneException).userMessage)
            assertTrue(removeUnfinishedBackup({ readPasswordBackup(other.byteInputStream()) }) { error("It is somebody's only backup") })
        }
    }

    @Test
    fun aFileThatWasThereBeforeStaysUntilItIsWrittenTo() {
        var deleted = 0
        fun leftover(began: Boolean, content: String) = removeUnfinishedDocument(began, { content.byteInputStream() }) { deleted++; true }
        assertTrue("nothing of ours is left", leftover(began = false, content = "an older file"))
        assertEquals(0, deleted)
        assertTrue(leftover(began = false, content = ""))
        assertTrue(leftover(began = true, content = "half of the new"))
        assertEquals(2, deleted)
        // Nobody knows what is in it.
        assertFalse(removeUnfinishedDocument(false, { throw SecurityException() }) { deleted++; true })
        assertFalse(removeUnfinishedDocument(false, { null }) { deleted++; true })
        assertEquals(2, deleted)
    }

    @Test
    fun theNextBackupReplacesOnlyWhatTheLastOneFilledIn() {
        val servers = ImportedField("https://default.example")
        fun after(value: String?) = servers.run { fill(value); state.text.toString() }
        assertEquals("https://a.example", after("https://a.example"))
        assertEquals("https://b.example", after("https://b.example"))
        assertEquals("a backup without servers, or none any more", "https://default.example", after(null))
        after("https://a.example")
        servers.state.setTextAndPlaceCursorAtEnd("https://mine.example")
        assertEquals("https://mine.example", after("https://b.example"))
        assertEquals("https://mine.example", after(null))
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

    @Test
    fun aFileThatWasWrittenToTheEndCountsAlsoWhenNobodyWaitsForItAnyMore() = runBlocking {
        val document = DocumentWrite()
        val target = ByteArrayOutputStream()
        lateinit var saving: Job
        saving = launch(start = CoroutineStart.LAZY) {
            document.write(byteArrayOf(1, 2, 3)) {
                object : FilterOutputStream(target) {
                    override fun close() = super.close().also { saving.cancel() }
                }
            }
        }
        saving.join()
        assertTrue(saving.isCancelled)
        assertTrue(document.whole)
        assertEquals(3, target.size())

        val partial = DocumentWrite()
        val full = object : ByteArrayOutputStream() {
            override fun close(): Unit = throw IOException("No space left")
        }
        assertTrue(runCatching { partial.write(byteArrayOf(1)) { full } }.isFailure)
        assertTrue(partial.began)
        assertFalse(partial.whole)
    }
}
