package chat.haydn.shared

import java.io.File
import java.io.FileOutputStream
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import javax.crypto.AEADBadTagException

internal interface DiskSync {
    fun writeFile(file: File, bytes: ByteArray)
    fun rename(from: File, to: File): Boolean
    fun syncFolder(folder: File)
}

internal object RealDiskSync : DiskSync {
    override fun writeFile(file: File, bytes: ByteArray) {
        FileOutputStream(file).use { it.write(bytes); it.fd.sync() }
    }

    override fun rename(from: File, to: File): Boolean = from.renameTo(to)

    override fun syncFolder(folder: File) {
        FileChannel.open(folder.toPath(), StandardOpenOption.READ).use { it.force(true) }
    }
}

/**
 * Pictures, GIFs and voice notes that were already downloaded, so that they aren't downloaded again.
 * Names and contents are encrypted with [key], and what was not used for longest goes first. A file from a chat also
 * keeps its own encryption: once its message is gone, nobody can open it, even before it is deleted here.
 */
class MediaCache internal constructor(
    private val folder: File,
    private val maxBytes: Long = MAX_BYTES,
    private val lasts: Boolean = false,
    private val disk: DiskSync = RealDiskSync,
    private val key: () -> ByteArray?,
) {
    private var secret: ByteArray? = null
    private var size = -1L

    /** What still has to be sent from here stays, however much there is. */
    @Volatile
    var waiting: () -> Collection<String> = { emptyList() }

    /** Another number after [clear]. */
    @Volatile
    var turn = 0
        private set

    @Synchronized
    fun get(id: String): ByteArray? = quietly { secret ->
        val file = file(id, secret).takeIf { it.isFile } ?: return@quietly null
        // If this fails, quietly() answers null and the file stays: a full memory or a busy disk says nothing about it.
        val sealed = file.readBytes()
        val content = if (sealed.size < 28) null else try {
            PlatformCrypto.aes256GcmDecrypt(secret, sealed, id.encodeToByteArray())
        } catch (_: AEADBadTagException) {
            null
        }
        // Damaged, or cut off when the phone ran out of battery.
        if (content == null) remove(file) else file.setLastModified(System.currentTimeMillis())
        content
    }

    @Synchronized
    fun has(id: String): Boolean = quietly { file(id, it).isFile } == true

    /** [since] is the [turn] when the download or upload began. Nothing of a wiped account comes back here. */
    @Synchronized
    fun put(id: String, content: ByteArray, since: Int = turn) {
        if (since != turn) return
        quietly { secret ->
            if (content.size > maxBytes / 4) return@quietly
            val file = file(id, secret)
            if (file.isFile) return@quietly
            folder.mkdirs()
            if (size < 0) size = files().sumOf { it.length() }
            val sealed = PlatformCrypto.aes256GcmEncrypt(secret, content, id.encodeToByteArray())
            val unfinished = File(folder, UNFINISHED)
            if (lasts) {
                disk.writeFile(unfinished, sealed)
                if (!disk.rename(unfinished, file)) return@quietly
                // A new name is only safe once its folder is saved too.
                try {
                    disk.syncFolder(folder)
                } catch (e: Throwable) {
                    file.delete()
                    throw e
                }
            } else {
                unfinished.writeBytes(sealed)
                if (!unfinished.renameTo(file)) return@quietly
            }
            size += sealed.size
            if (size > maxBytes) {
                // Android may have deleted some of it meanwhile.
                val files = files()
                size = files.sumOf { it.length() }
                if (size <= maxBytes) return@quietly
                // A bit more than needed, so this doesn't happen again with the next picture.
                // Each file is asked for its time once, because sorting compares it many times.
                val needed = waiting().mapTo(hashSetOf(file)) { file(it, secret) }
                for ((old) in files.filterNot(needed::contains).map { it to it.lastModified() }.sortedBy { it.second }) {
                    if (size <= maxBytes * 9 / 10) break
                    remove(old)
                }
            }
        }
    }

    @Synchronized
    fun forget(id: String) {
        quietly { remove(file(id, it)) }
    }

    @Synchronized
    fun keepOnly(ids: Collection<String>) {
        quietly { secret ->
            val kept = ids.mapTo(HashSet()) { file(it, secret) }
            files().filterNot(kept::contains).forEach(::remove)
        }
    }

    /** For a wiped account. The next one gets another key. */
    @Synchronized
    fun clear() {
        turn++
        folder.deleteRecursively()
        secret?.fill(0)
        secret = null
        size = -1
    }

    private fun files(): List<File> = folder.listFiles().orEmpty().filter { it.name != UNFINISHED }

    private fun file(id: String, secret: ByteArray) = File(folder, PlatformCrypto.sha256(secret + id.encodeToByteArray()).toHexLower())

    private fun remove(file: File) {
        val length = file.length()
        if (file.delete() && size >= 0) size -= length
    }

    /** Without the cache everything still works, only slower. */
    private fun <T> quietly(work: (ByteArray) -> T): T? = runCatching { (secret ?: key()?.also { secret = it })?.let(work) }.getOrNull()

    companion object {
        const val MAX_BYTES = 100L * 1024 * 1024
        private const val UNFINISHED = "unfinished"
    }
}
