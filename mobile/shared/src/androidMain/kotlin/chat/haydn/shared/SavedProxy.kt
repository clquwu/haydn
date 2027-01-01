package chat.haydn.shared

import java.io.File
import java.io.IOException

/** The proxy in a small plain file. It also has to be known while the account can't be read, and where crash reports are sent. */
internal class SavedProxy(private val folder: File, private val pid: () -> Int = { android.os.Process.myPid() }) {
    private val file = File(folder, "proxy")

    /** Empty means no proxy. Null means that nobody knows, because the file is missing or can't be read. */
    fun read(): String? = runCatching { file.readText().trim() }.getOrNull()

    fun isMissing(): Boolean = !file.exists()

    fun write(address: String) {
        if (read() == address) return
        folder.mkdirs()
        val new = File(folder, "proxy.${pid()}")
        new.outputStream().use { it.write(address.encodeToByteArray()); it.fd.sync() }
        if (!new.renameTo(file)) throw IOException("Can't save the proxy")
    }
}

/** If [save] fails, the old address counts again. Otherwise the next start would use one that the app said it didn't save. */
internal inline fun <T> SavedProxy.around(address: String, before: String, save: () -> T): T {
    write(address)
    try { return save() } catch (t: Throwable) { runCatching { write(before) }; throw t }
}

/** A non-empty saved proxy wins over the state, in case it was set while the account couldn't be read or the app ended early. */
internal fun proxyToUse(saved: String?, inState: String): String =
    saved.orEmpty().trim().ifEmpty { inState.trim() }
