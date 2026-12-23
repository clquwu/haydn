package chat.haydn.app

import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Everything in this stream, or null if that is more than [most] bytes. Leaves no other copy in memory. */
internal suspend fun InputStream.readAtMost(most: Int): ByteArray? {
    var buffer = ByteArray((runCatching { available() }.getOrDefault(0)).coerceIn(minOf(8192, most), most))
    var size = 0
    try {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (size == most) return if (read() == -1) buffer.copyOf() else null
            if (size == buffer.size) buffer = buffer.copyOf(minOf(size * 2L, most.toLong()).toInt()).also { buffer.fill(0) }
            val count = read(buffer, size, minOf(8192, buffer.size - size))
            if (count < 0) return buffer.copyOf(size)
            if (count == 0) throw IOException()
            size += count
        }
    } finally {
        buffer.fill(0)
    }
}
