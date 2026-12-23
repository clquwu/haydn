package chat.haydn.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNames

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
enum class RelayAttestationStatus {
    UNKNOWN,
    /** Older versions called a matching report verified. */
    @JsonNames("VERIFIED_TEE_ENCLAVE")
    UNATTESTED_SOFTWARE,
    PIN_MISMATCH,
}

@Serializable
data class RelayAttestationReport(
    @SerialName("schema_version") val schemaVersion: Int = 1,
    val mode: String = "software_unattested",
    val operator: String = "",
    @SerialName("public_origin") val publicOrigin: String = "",
    @SerialName("binary_sha256") val binarySha256: String = "",
    @SerialName("source_repo") val sourceRepo: String = "",
    @SerialName("no_log_policy") val noLogPolicy: String = "",
    @SerialName("pcr0_hex") val pcr0Hex: String = "",
    @SerialName("quote_b64") val quoteB64: String = "",
    @SerialName("generated_at_ms") val generatedAtMs: Long = 0L,
)

/**
 * Compares a relay's `/v1/attestation` document with the user's pinned measurements. Nothing here checks the quote's
 * signature, so any server can report any measurement: a match is never called verified.
 */
object RelayAttestationVerifier {
    private val VALID_TEE_MODES = setOf("aws_nitro_enclave", "amd_sev_snp", "intel_tdx")
    private val HEX_64_TO_128 = Regex("^[0-9a-f]{64,128}$")

    fun evaluate(
        report: RelayAttestationReport,
        pinnedMeasurements: List<String>,
    ): Pair<RelayAttestationStatus, String> {
        val cleanPins = pinnedMeasurements
            .map { it.trim().lowercase() }
            .filter { HEX_64_TO_128.matches(it) }
            .toSet()
        val mode = report.mode.trim().lowercase()
        val pcr0 = report.pcr0Hex.trim().lowercase()
        val binSha = report.binarySha256.trim().lowercase()
        val hasQuote = report.quoteB64.trim().isNotEmpty()

        if (mode !in VALID_TEE_MODES || !hasQuote || !HEX_64_TO_128.matches(pcr0)) {
            return if (cleanPins.isNotEmpty()) {
                RelayAttestationStatus.PIN_MISMATCH to
                    "Server is running without hardware enclave attestation, which does not match your pinned measurements."
            } else {
                val shortSha = if (binSha.length >= 12) binSha.take(12) else "unknown"
                RelayAttestationStatus.UNATTESTED_SOFTWARE to
                    "Standard relay (unattested software · build $shortSha)"
            }
        }
        val modeLabel = when (mode) {
            "aws_nitro_enclave" -> "AWS Nitro Enclave"
            "amd_sev_snp" -> "AMD SEV-SNP"
            "intel_tdx" -> "Intel TDX"
            else -> mode
        }
        if (cleanPins.isEmpty()) {
            return RelayAttestationStatus.UNATTESTED_SOFTWARE to
                "$modeLabel quote published (PCR0 ${pcr0.take(12)}…). Haydn can’t check that it is true."
        }
        return if (pcr0 in cleanPins) {
            RelayAttestationStatus.UNATTESTED_SOFTWARE to
                "The server reports the measurement you saved ($modeLabel · ${pcr0.take(12)}…). Haydn can’t check that it is true."
        } else {
            RelayAttestationStatus.PIN_MISMATCH to
                "$modeLabel measurement (${pcr0.take(12)}…) does not match your pinned enclave measurements."
        }
    }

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
}

/**
 * Pure-KMP 2-hop OHTTP routing policy:
 * - Explicit `ohttpGatewayUrl`: strictly fail-closed via that pinned gateway. Requests to the gateway itself need another server.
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

    fun isAutoTwoHopActive(
        configuredRelayUrls: List<String>,
        explicitGatewayUrl: String = "",
    ): Boolean {
        if (explicitGatewayUrl.isNotBlank()) return true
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

    /** The user wants every request to go through a gateway, but nobody can pass on the ones to [targetUrl]. */
    fun hasNoWay(targetUrl: String, configuredRelayUrls: List<String>, explicitGatewayUrl: String): Boolean =
        explicitGatewayUrl.isNotBlank() && resolveGatewaysForTarget(targetUrl, configuredRelayUrls, explicitGatewayUrl).isEmpty()

    /**
     * Somebody else to pass a request on when none of the user's [own] servers answered. Only one, because without a
     * connection it fails as well.
     */
    fun spareForwarder(targetOrigin: String, own: List<String>, spares: List<String>): String? =
        (spares.map(::normalizeOrigin).filter(::isProductionHttpsOrigin) - own.map(::normalizeOrigin).toSet() - targetOrigin).distinct().randomOrNull()
}
