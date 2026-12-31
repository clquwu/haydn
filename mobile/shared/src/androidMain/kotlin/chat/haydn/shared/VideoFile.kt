package chat.haydn.shared

import android.content.Context
import android.media.MediaDataSource
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

private const val PAGE = 64 * 1024
private const val PAGES = 16
private const val KEEP_FREE = 200L * 1024 * 1024

/**
 * A video on its way out of this phone, which can be too large for the memory. It lies in this app's own storage without
 * a name, so no other app can reach it, and Android deletes it as soon as it is closed or the app ends.
 */
class VideoFile private constructor(internal val file: RandomAccessFile, val name: String, val mimeType: String) : Closeable {
    /** False for the original without its hidden details. */
    var isSmaller = false
        internal set
    val size: Long get() = file.length()
    val descriptor: FileDescriptor get() = file.fd
    private var next = 0L

    /** The next part, for sending it. -1 at the end. */
    fun read(buffer: ByteArray, offset: Int, count: Int): Int {
        file.seek(next)
        return file.read(buffer, offset, count).also { if (it > 0) next += it }
    }

    /** All of it. Only for one that fits into the memory. */
    fun bytes(): ByteArray = ByteArray(Math.toIntExact(size)).also { file.seek(0); file.readFully(it) }

    override fun close() = file.close()

    companion object {
        internal fun create(context: Context, name: String, mimeType: String): VideoFile {
            val folder = File(context.noBackupFilesDir, "haydn-video").apply { mkdirs() }
            // Only there if Android stopped the app within the next two lines.
            folder.listFiles()?.forEach { it.delete() }
            val named = File(folder, PlatformCrypto.randomBytes(16).toHexLower())
            val file = RandomAccessFile(named, "rw")
            if (!named.delete()) {
                file.close()
                throw IOException("The file can't be hidden")
            }
            return VideoFile(file, name, mimeType)
        }

        internal fun requireRoom(context: Context, bytes: Long) =
            require(context.noBackupFilesDir.usableSpace > bytes + KEEP_FREE) { HaydnErrorCopy.PHONE_FULL }
    }
}

/** Reads and changes a file in pages. What changed is in the file after [flush]. */
internal class VideoOnDisk(private val file: FileChannel) : VideoBytes {
    private class Page(val at: Long, val bytes: ByteArray, var changed: Boolean = false)

    override val size = file.size()
    private var last: Page? = null
    private val pages = LinkedHashMap<Long, Page>(PAGES, 0.75f, true)

    private fun page(at: Long): Page {
        if (at !in 0 until size) throw IndexOutOfBoundsException()
        val number = at / PAGE
        last?.let { if (it.at == number * PAGE) return it }
        return (pages[number] ?: Page(number * PAGE, ByteArray(minOf(PAGE.toLong(), size - number * PAGE).toInt())).also {
            val into = ByteBuffer.wrap(it.bytes)
            while (into.hasRemaining()) if (file.read(into, it.at + into.position()) < 0) throw IOException("The file ends early")
            pages[number] = it
            // The one that wasn't used for longest.
            if (pages.size > PAGES) pages.keys.first().let { oldest -> pages.remove(oldest)?.let(::save) }
        }).also { last = it }
    }

    private fun save(page: Page) {
        if (last === page) last = null
        if (!page.changed) return
        write(ByteBuffer.wrap(page.bytes), page.at)
        page.changed = false
    }

    private fun write(from: ByteBuffer, at: Long) {
        while (from.hasRemaining()) file.write(from, at + from.position())
    }

    override fun get(at: Long): Byte = page(at).run { bytes[(at - this.at).toInt()] }

    override fun set(at: Long, value: Byte) = page(at).run {
        bytes[(at - this.at).toInt()] = value
        changed = true
    }

    override fun clear(from: Long, to: Long) {
        if (from < 0 || from > to || to > size) throw IndexOutOfBoundsException()
        if (from == to) return
        for (page in pages.values) {
            val (start, end) = maxOf(from, page.at) to minOf(to, page.at + page.bytes.size)
            if (start < end) page.bytes.fill(0, (start - page.at).toInt(), (end - page.at).toInt())
        }
        for (at in from until to step PAGE.toLong()) write(ByteBuffer.wrap(ZEROS, 0, minOf(PAGE.toLong(), to - at).toInt()), at)
    }

    fun flush() = pages.values.forEach(::save)

    private companion object { val ZEROS = ByteArray(PAGE) }
}

/** [VideoCleaner.clean] for a file of any size. */
internal fun VideoCleaner.cleanFile(file: RandomAccessFile) = VideoOnDisk(file.channel).let { clean(it); it.flush() }

/** For the player and for pictures of the video. Nothing of it is written anywhere. */
class VideoInPieces(private val pieces: PieceReader) : MediaDataSource() {
    override fun getSize() = pieces.size
    @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) = pieces.read(position, buffer, offset, size)
    @Synchronized override fun close() = pieces.close()
}

/** Takes over [bytes] and wipes them when it is closed. */
fun videoFrom(bytes: ByteArray): MediaDataSource = VideoInPieces(PieceReader(bytes))
