package chat.haydn.shared

import java.io.File
import java.io.IOException
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** `core/haydn-quil-delivery/src/android.rs`. Everything may block and throws an [IOException]. */
internal object QuilibriumNative {
    init {
        System.loadLibrary("haydn_quil_delivery")
    }

    external fun open(folder: String, secrets: String): Long
    external fun close(handle: Long)
    external fun setChat(handle: Long, chat: String)
    external fun forgetChat(handle: Long, group: String)
    external fun chats(handle: Long): String
    external fun exchange(handle: Long, group: String, request: ByteArray): ByteArray
    external fun merge(request: ByteArray, own: ByteArray, server: ByteArray): ByteArray
    external fun sync(handle: Long, groups: String, proxy: String): String
    external fun send(handle: Long, group: String, proxy: String): Boolean
    external fun forServer(handle: Long, group: String): Array<ByteArray>
    external fun handedOver(handle: Long, group: String, request: ByteArray)
    external fun networkChanged(handle: Long)
    external fun cleanUp(handle: Long)
}

/** What one round did, by chat. */
@Serializable
internal data class QuilibriumRound(
    /** Something new came in. */
    val news: Set<String> = emptySet(),
    /** No node could be read. */
    val unread: Set<String> = emptySet(),
    /** Something waits that no node took. */
    val refused: Set<String> = emptySet(),
)

@Serializable
private data class NativeNode(val address: String, val id: String)

@Serializable
private data class NativeChat(
    val group: String, val config: String, val secret: String, val owner: Boolean, val nodes: List<NativeNode>, val copies: Int,
)

/** The one open delivery store of this phone, in [folder]. Its files aren't encrypted, so it gets the chats' [secrets] from here. */
internal class QuilibriumDelivery(private val folder: File, private val secrets: () -> Map<String, String>) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    /** Taken for writing only where nothing else may run. */
    private val lock = ReentrantReadWriteLock()
    private var handle = 0L

    private fun <T> use(work: (Long) -> T): T {
        while (true) {
            lock.read { if (handle != 0L) return work(handle) }
            lock.write {
                if (handle == 0L) {
                    if (!folder.isDirectory && !folder.mkdirs()) throw IOException("No space for Quilibrium")
                    handle = QuilibriumNative.open(folder.absolutePath, json.encodeToString(secrets()))
                }
            }
        }
    }

    fun setChat(group: String, route: QuilibriumRoute, isOwner: Boolean) = use {
        val nodes = route.nodes.map { node -> NativeNode(node.address, node.id) }
        QuilibriumNative.setChat(it, json.encodeToString(NativeChat(group, route.config, route.secret, isOwner, nodes, route.copies)))
    }

    /** Never opens a store just for this. */
    fun forgetAllBut(groups: Set<String>) {
        if (!folder.isDirectory) return
        use { open -> json.decodeFromString<Set<String>>(QuilibriumNative.chats(open)).filter { it !in groups }.forEach { QuilibriumNative.forgetChat(open, it) } }
    }

    fun sync(groups: Collection<String>, proxy: String): QuilibriumRound =
        use { json.decodeFromString(QuilibriumNative.sync(it, json.encodeToString(groups.toList()), proxy)) }

    fun networkChanged() = lock.read { if (handle != 0L) QuilibriumNative.networkChanged(handle) }

    fun cleanUp() = use(QuilibriumNative::cleanUp)

    /** Answers a chat's endpoint. [server] is only asked for what isn't on this phone, and may fail. */
    fun exchange(group: String, request: ByteArray, server: (ByteArray) -> ByteArray): ByteArray {
        val reply = use { QuilibriumNative.exchange(it, group, request) }
        val own = reply.copyOfRange(1, reply.size)
        return when (reply[0].toInt()) {
            DONE -> own
            INCOMPLETE -> try {
                QuilibriumNative.merge(request, own, server(request))
            } catch (_: IOException) {
                own
            }
            else -> server(request)
        }
    }

    /** Sends what waits in a chat. What no node takes goes to a [server]. False if something still waits. */
    fun send(group: String, proxy: String, server: (ByteArray) -> Unit): Boolean = use { open ->
        if (QuilibriumNative.send(open, group, proxy)) return@use true
        try {
            for (request in QuilibriumNative.forServer(open, group)) {
                server(request)
                QuilibriumNative.handedOver(open, group, request)
            }
            true
        } catch (_: IOException) {
            false
        }
    }

    fun erase(): Boolean = lock.write {
        if (handle != 0L) QuilibriumNative.close(handle)
        handle = 0L
        !folder.exists() || folder.deleteRecursively()
    }

    private companion object {
        const val DONE = 0
        const val INCOMPLETE = 1
    }
}
