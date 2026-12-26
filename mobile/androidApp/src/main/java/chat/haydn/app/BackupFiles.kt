package chat.haydn.app

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import chat.haydn.shared.HaydnKeyBackup
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Only fixed, local messages may be shown. Provider and parser errors can contain file data. */
internal class BackupFileError(val userMessage: String) : IOException()

internal fun isExternalDocument(scheme: String?, authority: String?, packageName: String): Boolean {
    // Android can qualify a provider with a user ID, e.g. 10@authority.
    val provider = authority?.substringAfterLast('@').orEmpty()
    return scheme == "content" && provider.isNotBlank() && !provider.startsWith(packageName, ignoreCase = true)
}

private fun Context.checkBackupDocument(uri: Uri) {
    require(isExternalDocument(uri.scheme, uri.authority, packageName))
    val provider = packageManager.resolveContentProvider(requireNotNull(uri.authority).substringAfterLast('@'), 0)
    require(provider?.packageName != packageName)
}

internal suspend fun readBackupDocument(context: Context, uri: Uri): String = withContext(Dispatchers.IO) {
    context.checkBackupDocument(uri)
    context.contentResolver.openInputStream(uri)?.use { readPasswordBackup(it) } ?: throw IOException()
}

internal suspend fun readPasswordBackup(stream: InputStream): String {
    val buffer = ByteArray(HaydnKeyBackup.MAX_BACKUP_FILE_BYTES)
    try {
        var size = 0
        while (size < buffer.size) {
            currentCoroutineContext().ensureActive()
            val count = stream.read(buffer, size, buffer.size - size)
            if (count < 0) break
            if (count == 0) throw IOException()
            size += count
        }
        // Probe for EOF instead of trusting a provider's length or accepting a truncated prefix.
        if (size == buffer.size && stream.read() != -1) {
            throw BackupFileError("That file is too large. Choose a Haydn backup up to 32 KB.")
        }
        val rawJson = buffer.decodeToString(endIndex = size, throwOnInvalidSequence = true)
        val envelope = HaydnKeyBackup.inspectEnvelope(rawJson)
        if (envelope.kdf != HaydnKeyBackup.KDF_ARGON2ID) {
            throw BackupFileError("This backup needs a passkey. Choose a password backup or enter your 24 words.")
        }
        return rawJson
    } finally {
        buffer.fill(0)
    }
}

/** Fails with what to tell the user, and leaves no unfinished file behind if it can. [json] is null if Android closed the app meanwhile. */
internal suspend fun saveBackupDocument(context: Context, uri: Uri, json: String?) {
    var problem = "Backup interrupted. Export again to save a new file."
    var began = false
    var cancelled: CancellationException? = null
    if (json != null) {
        try {
            return writeBackupDocument(context, uri, json) { began = true }
        } catch (e: CancellationException) {
            cancelled = e
        } catch (_: Exception) {
            problem = "Couldn’t save the file. Try another location."
        }
    }
    val removed = if (!began) removeUnfinishedDocument(context, uri, began = false) else withContext(NonCancellable + Dispatchers.IO) {
        removeUnfinishedBackup({ readBackupDocument(context, uri) }) { DocumentsContract.deleteDocument(context.contentResolver, uri) }
    }
    throw cancelled ?: BackupFileError(if (removed) problem else "$problem An unusable file may still be in the folder.")
}

/** The user may have chosen to replace an older backup. While that one is whole, it stays. False if an unfinished file may be left. */
internal suspend fun removeUnfinishedBackup(read: suspend () -> Unit, delete: () -> Boolean): Boolean = try {
    read()
    true
} catch (e: Exception) {
    // It was read, but isn't a backup. Half a letter at the end says the same.
    if (e is IllegalArgumentException || e is CharacterCodingException) runCatching(delete).getOrDefault(false) else false
}

/** A file on its way to the place the user chose. */
internal class DocumentWrite {
    var began = false
        private set

    /** Also true when the screen closed in the meantime and [write] was cancelled at the very end. */
    var whole = false
        private set

    suspend fun write(bytes: ByteArray, open: () -> OutputStream?) = withContext(Dispatchers.IO) {
        (open() ?: throw IOException()).use {
            began = true
            it.write(bytes)
            it.flush()
        }
        whole = true
    }
}

/**
 * After saving to [uri] failed. The user may have chosen to replace a file, and until writing [began] that one is still whole, so
 * only an empty one is removed. False if an unfinished file may be left.
 */
internal suspend fun removeUnfinishedDocument(context: Context, uri: Uri, began: Boolean): Boolean = withContext(NonCancellable + Dispatchers.IO) {
    removeUnfinishedDocument(began, { context.contentResolver.openInputStream(uri) }) { DocumentsContract.deleteDocument(context.contentResolver, uri) }
}

internal fun removeUnfinishedDocument(began: Boolean, open: () -> InputStream?, delete: () -> Boolean): Boolean = runCatching {
    val isOlderFile = !began && (open() ?: throw IOException()).use { it.read() } != -1
    isOlderFile || delete()
}.getOrDefault(false)

private suspend fun writeBackupDocument(context: Context, uri: Uri, json: String, onBegin: () -> Unit) = withContext(Dispatchers.IO) {
    context.checkBackupDocument(uri)
    val bytes = json.encodeToByteArray()
    try {
        context.contentResolver.openOutputStream(uri, "wt")?.use {
            onBegin()
            it.write(bytes)
        } ?: throw IOException()
    } finally {
        bytes.fill(0)
    }
}

internal suspend fun <T> withBackupPassword(password: String, action: suspend (CharArray) -> T): T {
    val passphrase = password.toCharArray()
    return try {
        action(passphrase)
    } finally {
        passphrase.fill('\u0000')
    }
}
