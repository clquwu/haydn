package chat.haydn.shared

import java.io.File
import java.io.RandomAccessFile
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel

/** What a run of the app left behind. */
internal class PastRun(
    val startedAtMs: Long, val bootedAtMs: Long, val build: Int, val version: String, val from: String?,
    val inFront: Boolean, val screen: String, val network: String, val steps: List<String>,
)

/**
 * The last steps from a fixed list, for a crash report. They are in memory that belongs to a file. So they are still there
 * when the app is gone from one moment to the next, and noting one costs nothing. Only on this phone, unless a report is sent.
 */
object CrashTrail {
    private const val BYTES = 256
    private const val FORMAT: Byte = 1
    private const val MOST_STEPS = 20
    private const val STEPS = 40
    private val networks = listOf("none", "Wi-Fi", "mobile", "other")
    private val screens = listOf("none", "Chats", "Chat", "Spaces", "Settings", "Recovery words", "Call")

    private var file: MappedByteBuffer? = null

    /** Returns what the last run left. */
    @Synchronized
    internal fun start(path: File, build: Int, version: String, from: String?, nowMs: Long, bootedAtMs: Long): PastRun? {
        val map = RandomAccessFile(path, "rw").use { it.channel.map(FileChannel.MapMode.READ_WRITE, 0, BYTES.toLong()) }
        val before = runCatching { read(map) }.getOrNull()
        for (at in 0 until BYTES) map.put(at, 0)
        map.putLong(8, nowMs).putLong(16, bootedAtMs).putInt(32, build)
        putText(map, 64, version)
        putText(map, 112, from.orEmpty())
        map.put(0, FORMAT)
        file = map
        step(CrashStep.START)
        return before
    }

    @Synchronized
    internal fun now(): PastRun? = file?.let(::read)

    @Synchronized
    fun step(step: CrashStep) {
        val map = file ?: return
        val count = map.getInt(36)
        map.put(STEPS + count % MOST_STEPS, (step.ordinal + 1).toByte())
        map.putInt(36, if (count == Int.MAX_VALUE) 0 else count + 1)
        when (step) {
            CrashStep.FRONT -> map.put(1, 1)
            CrashStep.BACK -> map.put(1, 0)
            CrashStep.CHATS -> screen("Chats")
            CrashStep.CHAT -> screen("Chat")
            CrashStep.SPACES -> screen("Spaces")
            CrashStep.SETTINGS -> screen("Settings")
            CrashStep.WORDS -> screen("Recovery words")
            else -> Unit
        }
    }

    @Synchronized
    fun network(name: String) { file?.put(3, networks.indexOf(name).coerceAtLeast(0).toByte()) }

    /** Over whatever else is open. */
    @Synchronized
    fun inCall(shows: Boolean) { file?.put(4, if (shows) 1 else 0) }

    private fun screen(name: String) { file?.put(2, screens.indexOf(name).toByte()) }

    private fun putText(map: MappedByteBuffer, at: Int, text: String) {
        val bytes = text.encodeToByteArray().let { it.copyOf(minOf(it.size, 40)) }
        map.put(at, bytes.size.toByte())
        bytes.forEachIndexed { i, byte -> map.put(at + 1 + i, byte) }
    }

    private fun text(map: MappedByteBuffer, at: Int) = ByteArray(map.get(at).toInt().coerceIn(0, 40)) { map.get(at + 1 + it) }.decodeToString()

    private fun read(map: MappedByteBuffer): PastRun? {
        if (map.get(0) != FORMAT) return null
        val count = map.getInt(36).coerceAtLeast(0)
        val steps = (maxOf(0, count - MOST_STEPS) until count).mapNotNull { CrashStep.entries.getOrNull(map.get(STEPS + it % MOST_STEPS) - 1)?.label }
        return PastRun(
            map.getLong(8), map.getLong(16), map.getInt(32), text(map, 64), text(map, 112).ifEmpty { null },
            map.get(1).toInt() == 1, if (map.get(4).toInt() == 1) "Call" else screens.getOrElse(map.get(2).toInt()) { "none" },
            networks.getOrElse(map.get(3).toInt()) { "none" }, steps,
        )
    }
}
