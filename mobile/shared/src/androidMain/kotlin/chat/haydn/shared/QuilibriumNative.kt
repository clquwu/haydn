package chat.haydn.shared

import java.io.File
import java.io.IOException
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlinx.serialization.SerialName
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
    external fun alert(handle: Long, group: String)
    external fun receive(handle: Long, groups: String): String
    external fun receiveNew(handle: Long, group: String)
    external fun prepare(handle: Long, group: String)
    external fun sendFirst(handle: Long, group: String): Boolean
    external fun send(handle: Long, group: String): Boolean
    external fun forServer(handle: Long, group: String, all: Boolean): Array<ByteArray>
    external fun handedOver(handle: Long, group: String, request: ByteArray)
    external fun wasRead(handle: Long, group: String, count: Long)
    external fun post(handle: Long, group: String, letter: ByteArray)
    external fun letters(handle: Long, group: String): Array<ByteArray>
    external fun took(handle: Long, group: String, number: Long)
    external fun registration(handle: Long, group: String): ByteArray?
    external fun setProxy(handle: Long, proxy: String)
    external fun networkChanged(handle: Long)
    external fun cleanUp(handle: Long)
}

/** What one round did, by chat. */
@Serializable
internal data class QuilibriumRound(
    /** How much came in that the chat may not have read yet. */
    val news: Map<String, Long> = emptyMap(),
    /** This round found a message or a call there. */
    val alerts: Set<String> = emptySet(),
    /** No node could be read. */
    val unread: Set<String> = emptySet(),
    /** How many nodes a letterbox that goes one way was read from. */
    @SerialName("read_from") val readFrom: Map<String, Int> = emptyMap(),
    /** Something waits to be sent. */
    @SerialName("to_send") val toSend: Set<String> = emptySet(),
    /** The other phone may not have some messages yet. */
    val unconfirmed: Set<String> = emptySet(),
)

/** No later one in the same letterbox has a lower [number]. */
internal class Letter(val number: Long, val body: ByteArray)

@Serializable
private data class NativeNode(val address: String, val id: String)

@Serializable
private data class NativeChat(
    val group: String, val config: String, val secret: String, val owner: Boolean, val nodes: List<NativeNode>, val copies: Int,
    val letters: Boolean = false, @SerialName("one_way") val oneWay: Boolean = false,
)

/**
 * The one open delivery store of this phone, in [folder]. Its files aren't encrypted, so it gets the chats' [secrets] from
 * here. It goes through the [proxy] that was set when it was opened, and then through the one from [proxyChanged].
 */
internal class QuilibriumDelivery(private val folder: File, private val proxy: () -> String, private val secrets: () -> Map<String, String>) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    /** Taken for writing only where nothing else may run. */
    private val lock = ReentrantReadWriteLock()
    private var handle = 0L

    private fun <T> use(work: (Long) -> T): T {
        while (true) {
            lock.read { if (handle != 0L) return work(handle) }
            lock.write {
                if (handle == 0L) {
                    val way = proxy()
                    if (!folder.isDirectory && !folder.mkdirs()) throw IOException("No space for Quilibrium")
                    val open = QuilibriumNative.open(folder.absolutePath, json.encodeToString(secrets()))
                    QuilibriumNative.setProxy(open, way)
                    handle = open
                }
            }
        }
    }

    fun setChat(group: String, route: QuilibriumRoute, isOwner: Boolean) = use {
        val nodes = route.nodes.map { node -> NativeNode(node.address, node.id) }
        QuilibriumNative.setChat(it, json.encodeToString(NativeChat(group, route.config, route.secret, isOwner, nodes, route.copies)))
    }

    /** Inboxes outside of any chat, see `AccountNews.kt`. Only the owner writes there, and nobody confirms anything. */
    fun setLetterbox(box: String, secret: String, isOwner: Boolean, nodes: List<QuilibriumNode>, copies: Int) = use {
        val named = nodes.map { node -> NativeNode(node.address, node.id) }
        QuilibriumNative.setChat(it, json.encodeToString(NativeChat(box, "", secret, isOwner, named, copies, letters = true, oneWay = true)))
    }

    fun post(box: String, letter: ByteArray) = use { QuilibriumNative.post(it, box, letter) }

    /** Brings them to the nodes that don't have them yet, or not since a while. False if one is on no node. */
    fun sendLetters(box: String): Boolean = use { QuilibriumNative.send(it, box) }

    /** They stay until [took]. */
    fun letters(box: String): List<Letter> = use {
        QuilibriumNative.letters(it, box).map { letter -> Letter(java.nio.ByteBuffer.wrap(letter).long, letter.copyOfRange(8, letter.size)) }
    }

    /** All up to [number]. */
    fun took(box: String, number: Long) = use { QuilibriumNative.took(it, box, number) }

    /** Tells a server who can write in a chat that was set up over nodes. */
    fun registration(group: String): ByteArray? = use { QuilibriumNative.registration(it, group) }

    fun forget(group: String) = use { QuilibriumNative.forgetChat(it, group) }

    /** Never opens a store just for this. */
    fun forgetAllBut(groups: Set<String>) {
        if (!folder.isDirectory) return
        use { open -> json.decodeFromString<Set<String>>(QuilibriumNative.chats(open)).filter { it !in groups }.forEach { QuilibriumNative.forgetChat(open, it) } }
    }

    fun receive(groups: Collection<String>): QuilibriumRound =
        use { json.decodeFromString(QuilibriumNative.receive(it, json.encodeToString(groups.toList()))) }

    /** What the chat just wrote is worth waking the other person for, should their phone only hear of it from the nodes. */
    fun alert(group: String) = use { QuilibriumNative.alert(it, group) }

    /** Quicker, for a chat that is being set up. It only looks at what the other phone writes now. */
    fun receiveNew(group: String) = use { QuilibriumNative.receiveNew(it, group) }

    /** Opens the connections of a chat meanwhile. */
    fun prepare(group: String) = use { QuilibriumNative.prepare(it, group) }

    /** The chat has read its messages since [receive] said that there are [count] new ones. */
    fun wasRead(group: String, count: Long) = use { QuilibriumNative.wasRead(it, group, count) }

    /** Call it once the new one is saved. Whatever is under way without it ends. */
    fun proxyChanged() = lock.read { if (handle != 0L) QuilibriumNative.setProxy(handle, proxy()) }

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

    /**
     * Sends what waits in a chat. What no node takes goes to a [server]. False if something still waits. With
     * [oneIsEnough], the second copy of each record waits for the next time.
     */
    fun send(group: String, oneIsEnough: Boolean = false, server: (ByteArray) -> Unit): Boolean = use { open ->
        if (if (oneIsEnough) QuilibriumNative.sendFirst(open, group) else QuilibriumNative.send(open, group)) return@use true
        try {
            open.bringTo(server, group, all = false)
            true
        } catch (_: IOException) {
            false
        }
    }

    /** For a chat that stops: brings a [server] everything that the other phone may not have, because nodes forget it. */
    fun handOver(group: String, server: (ByteArray) -> Unit) {
        if (folder.isDirectory) use { it.bringTo(server, group, all = true) }
    }

    private fun Long.bringTo(server: (ByteArray) -> Unit, group: String, all: Boolean) {
        for (request in QuilibriumNative.forServer(this, group, all)) {
            server(request)
            QuilibriumNative.handedOver(this, group, request)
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
