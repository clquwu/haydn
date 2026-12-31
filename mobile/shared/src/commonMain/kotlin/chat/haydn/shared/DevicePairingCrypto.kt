package chat.haydn.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Pure-KMP Seed-Free Multi-Device & Browser Linking Cryptography (`AGENTS.md §2.6`).
 *
 * Security invariants:
 * - The 24-word recovery seed NEVER appears in the pairing link, pairing ciphertext,
 *   relay traffic, or companion browser storage.
 * - The pairing link carries ONLY an ephemeral 256-bit AES-GCM pairing key inside the
 *   client-side `#k=` fragment (never transmitted to the HTTP server).
 * - The companion generates its own local Falcon `DeviceIdentity` and submits ONLY its
 *   public `AuthorizedDevice` JSON for explicit phone-side approval.
 */

@Serializable
data class LinkedDeviceInfo(
    val deviceIdHex: String,
    val label: String,
    val isCurrentDevice: Boolean = false,
    val statementRevision: Long = 1L,
    /** Approved, but this phone has not heard from it yet. */
    val notConnectedYet: Boolean = false,
)

@Serializable
data class DeviceLinkSession(
    val sessionIdHex: String,
    val pairingKeyHex: String,
    val pairingLink: String,
    val originOperatorUrl: String,
    val expiresAtMs: Long,
    val pendingRequest: CompanionLinkRequest? = null,
    /** The answer, once approved. Kept until the server has it, and always the same one. */
    val sealedReplyHex: String? = null,
)

@Serializable
data class CompanionLinkRequest(
    val v: Int = 1,
    @SerialName("device_label") val deviceLabel: String,
    @SerialName("device_id_hex") val deviceIdHex: String,
    @SerialName("authorized_device_json") val authorizedDeviceJson: String,
)

@Serializable
data class CompanionLinkReply(
    val v: Int = 1,
    val status: String, // "authorized" | "declined"
    @SerialName("account_id_hex") val accountIdHex: String = "",
    @SerialName("statement_json") val statementJson: String = "",
    /** Opens the browser's private channel to this phone. Sealed with the one-time pairing key. */
    @SerialName("channel_key_hex") val channelKeyHex: String = "",
    @SerialName("channel_token_hex") val channelTokenHex: String = "",
)

data class ParsedDeviceLinkUri(
    val sessionIdHex: String,
    val pairingKeyHex: String,
    val accountIdHex: String,
    val relayOriginUrl: String,
)

object DevicePairingCrypto {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private val HEX_32 = Regex("^[0-9a-f]{32}$")
    private val HEX_64 = Regex("^[0-9a-f]{64}$")

    /** Whether the server has the phone's answer. Null when it is worth trying again. */
    fun replyArrived(httpCode: Int): Boolean? = when (httpCode) {
        // 409: an earlier attempt got through, only its confirmation was lost.
        in 200..299, 409 -> true
        // The server no longer knows this pairing: too late, or the browser has already picked the answer up.
        400, 404, 410 -> false
        else -> null
    }

    /** The phone and four browsers. The record of an account names all of them, and has to fit into the hello of a new chat. */
    const val MAX_DEVICES = 5
    const val TOO_MANY_BROWSERS = "You can link up to 4 browsers. Remove one, then try again."

    /** Whether the account has to authorize [publicKey]. An approval that was interrupted finds it among [devices] already. */
    fun mustAuthorize(publicKey: String, devices: List<String>): Boolean {
        require(publicKey.isNotEmpty()) { "The device has no key." }
        if (publicKey in devices) return false
        require(devices.size < MAX_DEVICES) { TOO_MANY_BROWSERS }
        return true
    }

    fun buildPairingLink(
        sessionIdHex: String,
        pairingKeyHex: String,
        accountIdHex: String,
        relayOriginUrl: String,
    ): String {
        require(HEX_32.matches(sessionIdHex)) { "Invalid session ID" }
        require(HEX_64.matches(pairingKeyHex)) { "Invalid pairing key" }
        require(HEX_64.matches(accountIdHex)) { "Invalid account ID" }
        val encodedOrigin = relayOriginUrl
            .trim()
            .trimEnd('/')
            .replace(":", "%3A")
            .replace("/", "%2F")
        return "haydn://link/$sessionIdHex?r=$encodedOrigin#k=$pairingKeyHex&a=$accountIdHex"
    }

    fun parsePairingLink(raw: String): ParsedDeviceLinkUri {
        val trimmed = raw.trim()
        require(trimmed.startsWith("haydn://link/", ignoreCase = true)) {
            "Device link must start with haydn://link/"
        }
        val beforeFrag = trimmed.substringBefore('#')
        val frag = trimmed.substringAfter('#', "")
        require(frag.isNotBlank()) { "Missing pairing key fragment" }
        var keyHex: String? = null
        var acctHex: String? = null
        for (part in frag.split('&')) {
            val kv = part.split('=', limit = 2)
            require(kv.size == 2) { "Malformed link fragment" }
            when (kv[0].lowercase()) {
                "k" -> keyHex = kv[1].lowercase()
                "a" -> acctHex = kv[1].lowercase()
                else -> error("Unexpected device link fragment parameter")
            }
        }
        val k = requireNotNull(keyHex).also { require(HEX_64.matches(it)) { "Invalid pairing key" } }
        val a = requireNotNull(acctHex).also { require(HEX_64.matches(it)) { "Invalid account pin" } }
        val beforeQuery = beforeFrag.substringBefore('?')
        val query = beforeFrag.substringAfter('?', "")
        val sessionId = beforeQuery.substringAfterLast('/').lowercase()
        require(HEX_32.matches(sessionId)) { "Invalid pairing session ID" }
        val rawOrigin = query.split('&')
            .map { it.split('=', limit = 2) }
            .firstOrNull { it.size == 2 && it[0].lowercase() == "r" }
            ?.get(1)
            ?.replace("%3A", ":", ignoreCase = true)
            ?.replace("%2F", "/", ignoreCase = true)
            ?: error("Missing relay origin in device link")
        val canonicalOrigin = canonicalizeOperatorOriginUrl(rawOrigin, allowLanHttp = true)
            ?: error("Invalid relay origin in device link")
        return ParsedDeviceLinkUri(sessionId, k, a, canonicalOrigin)
    }

    private fun deriveChannelKey(pairingKeyHex: String, sessionIdHex: String, info: String): ByteArray =
        RecoveryBackupCrypto.hkdfSha256(
            ikm = pairingKeyHex.hexToBytes(),
            salt = sessionIdHex.encodeToByteArray(),
            info = info.encodeToByteArray(),
            length = 32,
        )

    fun encryptRequest(
        pairingKeyHex: String,
        sessionIdHex: String,
        accountIdHex: String,
        request: CompanionLinkRequest,
    ): ByteArray {
        val key = deriveChannelKey(pairingKeyHex, sessionIdHex, "haydn.pairing.req.v1")
        val aad = "haydn.pairing.req.v1|$sessionIdHex|$accountIdHex".encodeToByteArray()
        val plain = json.encodeToString(request).encodeToByteArray()
        return try {
            PlatformCrypto.aes256GcmEncrypt(key, plain, aad)
        } finally {
            key.fill(0)
            plain.fill(0)
        }
    }

    fun decryptRequest(
        pairingKeyHex: String,
        sessionIdHex: String,
        accountIdHex: String,
        ciphertext: ByteArray,
    ): CompanionLinkRequest {
        val key = deriveChannelKey(pairingKeyHex, sessionIdHex, "haydn.pairing.req.v1")
        val aad = "haydn.pairing.req.v1|$sessionIdHex|$accountIdHex".encodeToByteArray()
        return try {
            val plain = PlatformCrypto.aes256GcmDecrypt(key, ciphertext, aad)
            try {
                val req = json.decodeFromString<CompanionLinkRequest>(plain.decodeToString(throwOnInvalidSequence = true))
                require(req.v == 1 && HEX_64.matches(req.deviceIdHex.lowercase())) {
                    "Malformed companion link request"
                }
                req.copy(
                    deviceLabel = req.deviceLabel.trim().take(48).ifEmpty { "Linked browser" },
                    deviceIdHex = req.deviceIdHex.lowercase(),
                )
            } finally {
                plain.fill(0)
            }
        } finally {
            key.fill(0)
        }
    }

    fun encryptReply(
        pairingKeyHex: String,
        sessionIdHex: String,
        accountIdHex: String,
        reply: CompanionLinkReply,
    ): ByteArray {
        val key = deriveChannelKey(pairingKeyHex, sessionIdHex, "haydn.pairing.resp.v1")
        val aad = "haydn.pairing.resp.v1|$sessionIdHex|$accountIdHex".encodeToByteArray()
        val plain = json.encodeToString(reply).encodeToByteArray()
        return try {
            PlatformCrypto.aes256GcmEncrypt(key, plain, aad)
        } finally {
            key.fill(0)
            plain.fill(0)
        }
    }

    fun decryptReply(
        pairingKeyHex: String,
        sessionIdHex: String,
        accountIdHex: String,
        ciphertext: ByteArray,
    ): CompanionLinkReply {
        val key = deriveChannelKey(pairingKeyHex, sessionIdHex, "haydn.pairing.resp.v1")
        val aad = "haydn.pairing.resp.v1|$sessionIdHex|$accountIdHex".encodeToByteArray()
        return try {
            val plain = PlatformCrypto.aes256GcmDecrypt(key, ciphertext, aad)
            try {
                json.decodeFromString<CompanionLinkReply>(plain.decodeToString(throwOnInvalidSequence = true))
            } finally {
                plain.fill(0)
            }
        } finally {
            key.fill(0)
        }
    }
}
