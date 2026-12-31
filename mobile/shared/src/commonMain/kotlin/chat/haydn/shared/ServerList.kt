package chat.haydn.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement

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
    /** We know who runs it, so it can be the one server that every pair needs, see [ServerChoice]. */
    val known: Boolean = false,
    /** `keeps` chats, `passes_on` requests, or `both`. What that means, also without it or with another word, is in [ServerChoice]. */
    val job: String = "",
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
    /** Addresses of entries that make no sense. A mistake in one doesn't mean that the server was taken off the list. */
    @Transient val unreadable: Set<String> = emptySet(),
) {
    val nodes: List<KnownNode> get() = quilibrium.map { KnownNode(QuilibriumNode(it.address, it.id), it.operator) }

    private fun find(origin: String) = servers.find { it.address == origin }

    val hasSeveralOperators: Boolean get() = servers.distinctBy { it.operator }.size > 1

    /** For a new account. */
    fun starters(): List<String> = ServerChoice(this).fillUp(emptyList(), STARTERS)

    /** For new Spaces, in the same order. */
    fun spaceStarters(): List<String> {
        val hubs = servers.filter { it.spaces.isNotEmpty() }
        return (hubs.distinctBy { it.operator } + hubs).map { it.spaces }.distinct().take(STARTERS)
    }

    /** False if one of them isn't on the list. */
    fun haveSameOperator(origin: String, other: String): Boolean = find(origin)?.operator?.let { it == find(other)?.operator } == true

    fun identityOf(origin: String): String? = find(origin)?.identity

    companion object {
        /** Enough to go on when one is down. Each one learns that the account exists. */
        internal const val STARTERS = 3
        private val json = Json { ignoreUnknownKeys = true }
        private val KEY = Regex("[0-9a-f]{64}")
        private val NODE_ADDRESS = Regex("[a-z0-9.-]{1,253}:[1-9][0-9]{0,4}")
        private val NODE_ID = Regex("Qm[1-9A-HJ-NP-Za-km-z]{44}")

        /**
         * Reads a list whose signatures were already checked. What makes no sense in it is left out, so that one mistake doesn't cost
         * everybody the rest. Null if there is no server left, or none that we know: then the list before stays.
         */
        fun parse(text: String): ServerList? {
            val all = runCatching { json.decodeFromString<Entries>(text) }.getOrNull() ?: return null
            val servers = all.servers.read<ListedServer>().filter {
                it.address == OhttpRoutingPolicy.normalizeOrigin(it.address) && "://" in it.address && KEY.matches(it.identity) &&
                    it.operator.isNotBlank() && it.operator.length <= 60 && it.country.length <= 40 &&
                    (it.spaces.isEmpty() || it.spaces == OhttpRoutingPolicy.normalizeOrigin(it.spaces) && "://" in it.spaces)
            }.withoutTwins { it.address }
            val nodes = all.quilibrium.read<ListedNode>().filter { NODE_ADDRESS.matches(it.address) && NODE_ID.matches(it.id) && it.operator.length in 1..60 }
            val addresses = all.addressServers.read<ListedAddressServer>().filter { NODE_ADDRESS.matches(it.address) && it.operator.length in 1..60 }
            if (all.version <= 0 || servers.none { it.known }) return null
            val mentioned = all.servers.take(500).mapNotNull { ((it as? JsonObject)?.get("address") as? JsonPrimitive)?.content }
                .mapTo(HashSet(), OhttpRoutingPolicy::normalizeOrigin)
            return ServerList(
                all.version, all.madeAtMs, servers, nodes.withoutTwins { it.address }, addresses.withoutTwins { it.address }.take(20),
                unreadable = mentioned - servers.mapTo(HashSet()) { it.address },
            )
        }

        private inline fun <reified T> List<JsonElement>.read(): List<T> =
            take(500).mapNotNull { runCatching { json.decodeFromJsonElement<T>(it) }.getOrNull() }

        /** Two with one address contradict each other, so neither counts. */
        private fun <T> List<T>.withoutTwins(address: (T) -> String): List<T> = groupBy(address).values.mapNotNull { it.singleOrNull() }
    }

    @Serializable
    private class Entries(
        val version: Long,
        @SerialName("made_at_ms") val madeAtMs: Long,
        val servers: List<JsonElement>,
        val quilibrium: List<JsonElement> = emptyList(),
        @SerialName("address_servers") val addressServers: List<JsonElement> = emptyList(),
    )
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

/**
 * Where a new Space is made: on the usual hubs, which have a copy each, or only on the one that the user entered. Whoever
 * chooses a server doesn't expect that another one can read the Space too. They can add a backup hub later.
 */
internal fun HaydnAppState.hubsForNewSpace(list: ServerList?): List<String> {
    val hubs = SpaceHubFailoverPolicy.orderedCandidateHubs(spaceHubUrls, emptyList())
    val usual = SpaceHubFailoverPolicy.orderedCandidateHubs(list?.spaceStarters().orEmpty(), emptyList())
    return if (hubs.firstOrNull() in usual) hubs else hubs.take(1)
}
