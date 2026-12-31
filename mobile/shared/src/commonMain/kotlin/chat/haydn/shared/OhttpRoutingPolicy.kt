package chat.haydn.shared

/** Parse `host:port` for an optional SOCKS5 proxy (e.g. `127.0.0.1:9050` for Tor/Orbot). */
fun parseSocks5Address(raw: String): Pair<String, Int>? {
    val trimmed = raw.trim().removePrefix("socks5://").removePrefix("socks5h://")
    if (trimmed.isEmpty()) return null
    val idx = trimmed.lastIndexOf(':')
    if (idx <= 0 || idx == trimmed.lastIndex) return null
    val host = trimmed.substring(0, idx).trim()
    val port = trimmed.substring(idx + 1).trim().toIntOrNull() ?: return null
    if (host.isEmpty() || port !in 1..65535) return null
    return host to port
}

/**
 * Pure-KMP 2-hop OHTTP routing policy:
 * - Explicit gateway, as for crash reports: strictly fail-closed via that one. Requests to the gateway itself need another server.
 * - Production default (2+ distinct HTTPS nodes configured, no explicit override):
 *   automatically routes Node A -> Node B and Node B -> Node A (fail-closed once active).
 * - Single-node / local HTTP dev setups with no explicit gateway: connects directly.
 */
object OhttpRoutingPolicy {
    fun normalizeOrigin(url: String): String {
        val trimmed = url.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val schemeIdx = trimmed.indexOf("://")
        if (schemeIdx <= 0) return trimmed.lowercase()
        val scheme = trimmed.substring(0, schemeIdx).lowercase()
        val rest = trimmed.substring(schemeIdx + 3)
        val slashIdx = rest.indexOf('/')
        val authority = (if (slashIdx >= 0) rest.substring(0, slashIdx) else rest).lowercase()
        val cleanedAuth = when {
            scheme == "https" && authority.endsWith(":443") -> authority.removeSuffix(":443")
            scheme == "http" && authority.endsWith(":80") -> authority.removeSuffix(":80")
            else -> authority
        }
        return "$scheme://$cleanedAuth"
    }

    fun isProductionHttpsOrigin(origin: String): Boolean {
        if (!origin.startsWith("https://")) return false
        val hostPort = origin.removePrefix("https://")
        val host = hostPort.substringBefore(':').lowercase()
        return host.isNotEmpty() && host != "localhost" && host != "127.0.0.1" && host != "10.0.2.2"
    }

    fun isAutoTwoHopActive(configuredRelayUrls: List<String>): Boolean {
        val prodOrigins = configuredRelayUrls
            .map(::normalizeOrigin)
            .filter(::isProductionHttpsOrigin)
            .distinct()
        return prodOrigins.size >= 2
    }

    fun resolveGatewaysForTarget(
        targetUrl: String,
        configuredRelayUrls: List<String>,
        explicitGatewayUrl: String = "",
        autoTwoHopEnabled: Boolean = true,
    ): List<String> {
        val targetOrigin = normalizeOrigin(targetUrl)
        if (targetOrigin.isEmpty()) return emptyList()
        val explicit = normalizeOrigin(explicitGatewayUrl)
        // For the gateway itself, another of the user's servers passes the request on.
        if (explicit.isNotEmpty() && explicit != targetOrigin) return listOf(explicit)
        if (!autoTwoHopEnabled || !isProductionHttpsOrigin(targetOrigin)) return emptyList()
        val distinctProd = configuredRelayUrls
            .map(::normalizeOrigin)
            .filter(::isProductionHttpsOrigin)
            .distinct()
        if (distinctProd.size < 2 && explicit.isEmpty()) return emptyList()
        return distinctProd.filter { it != targetOrigin }
    }
}
