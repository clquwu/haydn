package chat.haydn.shared

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/*
 * A chat can be on Quilibrium from its first record. Whoever asks for a chat puts a secret into the request, which only the
 * other person can read. Whoever accepts answers with a route that is encrypted with it. From then on, both leave the records of
 * the chat on the nodes, about 500 KB until it is set up. Without an answer to the secret, everything goes over the servers. The few
 * short letters of the setup always go over a server, because it has to be there for the accounts and the registration anyway.
 */

/** In a request for a chat. [list] says which nodes the phone knows, because both have to know the same. */
@Serializable
data class SetupOffer(val secret: String, val list: String) {
    val isValid get() = HEX_32.matches(secret) && HEX_32.matches(list)
}

/** What the phone that asked keeps until there is an answer. */
@Serializable
data class OfferedSetup(val secret: String, val nodes: List<QuilibriumNode>) {
    val offer get() = SetupOffer(secret, nodeListMark(nodes))
}

private val HEX_32 = Regex("[0-9a-f]{64}")
private val setupJson = Json { ignoreUnknownKeys = true }

/** The same for the same nodes in any order. */
fun nodeListMark(nodes: List<QuilibriumNode>): String =
    PlatformCrypto.sha256(nodes.map { "${it.address} ${it.id}" }.distinct().sorted().joinToString("\n").encodeToByteArray()).toHexLower()

private fun derive(secret: String, what: String): ByteArray =
    RecoveryBackupCrypto.hkdfSha256(secret.hexToBytes(), "haydn quilibrium setup/1".encodeToByteArray(), what.encodeToByteArray(), 32)

/** The route of a new chat between two phones that know the same nodes, or null if it has to begin on the servers. */
fun routeFromStart(offer: SetupOffer?, known: List<KnownNode>, config: String, copies: Int, order: (KnownNode) -> String): QuilibriumRoute? {
    if (offer == null || !offer.isValid || known.isEmpty() || nodeListMark(known.map { it.node }) != offer.list) return null
    val nodes = nodesForChat(known, order)
    return QuilibriumRoute(1, config, derive(offer.secret, "chat").toHexLower(), nodes, minOf(copies, nodes.size)).takeIf { it.isValid }
}

/** The server passes this on with the answer to a request. */
fun QuilibriumRoute.sealedFor(offer: SetupOffer, group: String): String =
    PlatformCrypto.aes256GcmEncrypt(derive(offer.secret, "answer"), setupJson.encodeToString(this).encodeToByteArray(), group.encodeToByteArray()).toHexLower()

/** Only with nodes that this phone knew itself, or somebody could make it connect to anything. */
fun OfferedSetup.openRoute(sealed: String, group: String): QuilibriumRoute {
    val plain = PlatformCrypto.aes256GcmDecrypt(derive(secret, "answer"), sealed.hexToBytes(), group.encodeToByteArray())
    val route = setupJson.decodeFromString<QuilibriumRoute>(plain.decodeToString())
    require(route.isValid && route.nodes.all { it in nodes }) { "This chat can't go over Quilibrium" }
    return route
}
