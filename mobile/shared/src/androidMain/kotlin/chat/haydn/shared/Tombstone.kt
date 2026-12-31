package chat.haydn.shared

import java.io.InputStream

/**
 * Reads the calls of the thread that failed from what Android keeps about a crash in a library, since Android 12. That also
 * holds memory of the app, so nothing else is taken from it. The format: system/core/debuggerd/proto/tombstone.proto
 */
internal object Tombstone {
    private const val MOST_BYTES = 8 * 1024 * 1024

    class Found(val signal: String, val places: List<String>)

    fun read(stream: InputStream): Found? = runCatching {
        val bytes = stream.readNBytesUpTo(MOST_BYTES)
        var failed = 0L
        var signal = "unknown signal"
        val threads = mutableListOf<ByteArray>()
        fields(bytes) { number, value, part ->
            when (number) {
                6 -> failed = value
                10 -> fields(part) { n, _, name -> if (n == 2) signal = name.decodeToString() }
                16 -> threads += part
            }
        }
        // An entry of a map: the thread's number, then the thread.
        val thread = threads.firstNotNullOfOrNull { entry ->
            var id = 0L
            var found = ByteArray(0)
            fields(entry) { n, value, part -> if (n == 1) id = value else if (n == 2) found = part }
            found.takeIf { id == failed }
        } ?: return@runCatching Found(CrashReport.plain(signal, 40), emptyList())
        val places = mutableListOf<String>()
        fields(thread) { number, _, frame -> if (number == 4 && places.size < 60) places += place(frame) }
        Found(CrashReport.plain(signal, 40), places)
    }.getOrNull()

    private fun place(frame: ByteArray): String {
        var (at, function, library) = Triple(0L, "", "")
        fields(frame) { number, value, part ->
            when (number) {
                1 -> at = value
                4 -> function = part.decodeToString()
                6 -> library = part.decodeToString().substringAfterLast('/')
            }
        }
        return CrashReport.plain(if (function.isEmpty()) "$library+${at.toString(16)}" else "$library+${at.toString(16)} $function", 150)
    }

    /** Protocol buffers: a number and a kind, then a number or a length with that many bytes. */
    private fun fields(bytes: ByteArray, onField: (number: Int, value: Long, part: ByteArray) -> Unit) {
        var at = 0
        fun number(): Long {
            var (value, shift) = 0L to 0
            while (true) {
                val byte = bytes[at++].toInt()
                value = value or ((byte and 0x7f).toLong() shl shift)
                if (byte >= 0) return value
                shift += 7
                require(shift < 70)
            }
        }
        while (at < bytes.size) {
            val tag = number().toInt()
            when (tag and 7) {
                0 -> onField(tag ushr 3, number(), ByteArray(0))
                1 -> at += 8
                2 -> {
                    val length = number()
                    require(length in 0..bytes.size - at)
                    onField(tag ushr 3, 0, bytes.copyOfRange(at, at + length.toInt()))
                    at += length.toInt()
                }
                5 -> at += 4
                else -> error("Unknown format")
            }
        }
    }

    /** `readNBytes` only exists since Android 13. */
    private fun InputStream.readNBytesUpTo(most: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val part = ByteArray(64 * 1024)
        while (out.size() < most) {
            val n = read(part, 0, minOf(part.size, most - out.size()))
            if (n < 0) break
            out.write(part, 0, n)
        }
        return out.toByteArray()
    }
}
