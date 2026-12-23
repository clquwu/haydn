package chat.haydn.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** A server on the signed list. Who runs it, and the key that proves it is that server. */
@Serializable
data class ListedServer(
    val address: String,
    val operator: String,
    val country: String = "",
    /** Its identity key in hex. See `sealed.rs` in haydn-nodes. */
    val identity: String,
)

/** Servers that anybody can use. A server that isn't here works just as well when it is added by hand. */
@Serializable
data class ServerList(
    val version: Long,
    @SerialName("made_at_ms") val madeAtMs: Long,
    val servers: List<ListedServer>,
) {
    private fun find(origin: String) = servers.find { it.address == origin }

    fun identityOf(origin: String): String? = find(origin)?.identity

    /**
     * [forwarders] with the ones that somebody else runs first. Only two different operators together
     * can't link an IP address to an account.
     */
    fun othersFirst(target: String, forwarders: List<String>): List<String> {
        val operator = find(target)?.operator ?: return forwarders
        return forwarders.sortedBy { forwarder -> if (find(forwarder).let { it != null && it.operator != operator }) 0 else 1 }
    }

    companion object {
        private val json = Json { ignoreUnknownKeys = true }
        private val KEY = Regex("[0-9a-f]{64}")

        /** Reads a list whose signatures were already checked. Null if it makes no sense. */
        fun parse(text: String): ServerList? = runCatching { json.decodeFromString<ServerList>(text) }.getOrNull()?.takeIf { list ->
            list.version > 0 && list.servers.size <= 500 && list.servers.distinctBy { it.address }.size == list.servers.size &&
                list.servers.all {
                    it.address == OhttpRoutingPolicy.normalizeOrigin(it.address) && "://" in it.address && KEY.matches(it.identity) &&
                        it.operator.length in 1..60 && it.country.length <= 40
                }
        }
    }
}
