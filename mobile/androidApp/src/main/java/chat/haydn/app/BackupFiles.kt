package chat.haydn.app

import android.content.Context
import android.net.Uri
import chat.haydn.shared.HaydnKeyBackup
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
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

internal suspend fun writeBackupDocument(context: Context, uri: Uri, json: String) = withContext(Dispatchers.IO) {
    context.checkBackupDocument(uri)
    val bytes = json.encodeToByteArray()
    try {
        context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(bytes) } ?: throw IOException()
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
