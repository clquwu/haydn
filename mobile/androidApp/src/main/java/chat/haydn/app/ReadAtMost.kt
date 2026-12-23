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
            if (size == buffer.size) {
                val next = read()
                // Most files say how big they are, so usually it is just full now and needs no copy.
                if (next < 0) return buffer.also { buffer = ByteArray(0) }
                if (size == most) return null
                buffer = buffer.copyOf(minOf(size * 2L, most.toLong()).toInt()).also { buffer.fill(0) }
                buffer[size++] = next.toByte()
            } else {
                val count = read(buffer, size, minOf(8192, buffer.size - size))
                if (count < 0) return buffer.copyOf(size)
                if (count == 0) throw IOException()
                size += count
            }
        }
    } finally {
        buffer.fill(0)
    }
}
