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
    /** The same operator's server for Spaces, if there is one. */
    val spaces: String = "",
)

/** A Quilibrium node on the signed list, for chats that go over that network. [address] is `host:port`, [id] is `Qm…`. */
@Serializable
data class ListedNode(val address: String, val id: String, val operator: String)

/** Tells a phone its own address (STUN), for calls while no server for calls can be used. [address] is `host:port`. */
@Serializable
data class ListedAddressServer(val address: String, val operator: String)

/** Servers that anybody can use. A server that isn't here works just as well when it is added by hand. */
@Serializable
data class ServerList(
    val version: Long,
    @SerialName("made_at_ms") val madeAtMs: Long,
    val servers: List<ListedServer>,
    val quilibrium: List<ListedNode> = emptyList(),
    @SerialName("address_servers") val addressServers: List<ListedAddressServer> = emptyList(),
) {
    val nodes: List<KnownNode> get() = quilibrium.map { KnownNode(QuilibriumNode(it.address, it.id), it.operator) }

    private fun find(origin: String) = servers.find { it.address == origin }

    val hasSeveralOperators: Boolean get() = servers.distinctBy { it.operator }.size > 1

    /** For a new account: the first servers on the list, of different operators as far as there are. */
    fun starters(): List<String> =
        (servers.distinctBy { it.operator } + servers).distinct().take(STARTERS).map { it.address }

    /** For new Spaces, in the same order. */
    fun spaceStarters(): List<String> {
        val hubs = servers.filter { it.spaces.isNotEmpty() }
        return (hubs.distinctBy { it.operator } + hubs).map { it.spaces }.distinct().take(STARTERS)
    }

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
        /** Enough to go on when one is down. Each one learns that the account exists. */
        private const val STARTERS = 3
        private val json = Json { ignoreUnknownKeys = true }
        private val KEY = Regex("[0-9a-f]{64}")
        private val NODE_ADDRESS = Regex("[a-z0-9.-]{1,253}:[1-9][0-9]{0,4}")
        private val NODE_ID = Regex("Qm[1-9A-HJ-NP-Za-km-z]{44}")

        /** Reads a list whose signatures were already checked. Null if it makes no sense. */
        fun parse(text: String): ServerList? = runCatching { json.decodeFromString<ServerList>(text) }.getOrNull()?.takeIf { list ->
            list.version > 0 && list.servers.size <= 500 && list.servers.distinctBy { it.address }.size == list.servers.size &&
                list.servers.all {
                    it.address == OhttpRoutingPolicy.normalizeOrigin(it.address) && "://" in it.address && KEY.matches(it.identity) &&
                        it.operator.length in 1..60 && it.country.length <= 40 &&
                        (it.spaces.isEmpty() || it.spaces == OhttpRoutingPolicy.normalizeOrigin(it.spaces) && "://" in it.spaces)
                } &&
                list.quilibrium.size <= 500 && list.quilibrium.distinctBy { it.address }.size == list.quilibrium.size &&
                list.quilibrium.all { NODE_ADDRESS.matches(it.address) && NODE_ID.matches(it.id) && it.operator.length in 1..60 } &&
                list.addressServers.size <= 20 && list.addressServers.all { NODE_ADDRESS.matches(it.address) && it.operator.length in 1..60 }
        }
    }
}

private val untouched = HaydnAppState()

/** Servers from the [list] where nobody has chosen any. An account keeps its own. */
internal fun HaydnAppState.withServersFrom(list: ServerList?): HaydnAppState {
    if (list == null) return this
    val isNew = storageInitState == StorageInitState.FRESH && relayUrls == untouched.relayUrls
    return copy(
        relayUrls = if (isNew) list.starters().ifEmpty { relayUrls } else relayUrls,
        spaceHubUrls = if (spaceHubUrls == untouched.spaceHubUrls) list.spaceStarters().ifEmpty { spaceHubUrls } else spaceHubUrls,
    )
}
