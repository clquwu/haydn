package chat.haydn.shared

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Pure-Kotlin RFC 7748 X25519 + HKDF-SHA256 + AES-256-GCM sealed-box cryptography (`commonMain`).
 *
 * Used for:
 * 1. End-to-end encrypted username contact requests (`POST /v1/handles/{handle}/request`) so
 *    username relays cannot read `sender_display_name` or `intro_text` even before acceptance.
 * 2. Fixed-size padded NTRU invite introduction payload v2 (`{"v":2,"name":"...","text":"..."}`)
 *    so private invites never leak display names to the relay.
 * 3. OHTTP 2-hop oblivious request encapsulation (Milestone 2).
 *
 * Works identically on Android API 28+, JVM, and future iOS (zero Java 11 / API 33 JCA dependencies).
 */
object X25519 {
    private val BASEPOINT = ByteArray(32).also { it[0] = 9 }

    fun generatePrivateKey(): ByteArray {
        val priv = PlatformCrypto.randomBytes(32)
        clampScalar(priv)
        return priv
    }

    fun publicFromPrivate(privateKey: ByteArray): ByteArray {
        require(privateKey.size == 32) { "X25519 private key must be 32 bytes" }
        return scalarMult(privateKey, BASEPOINT)
    }

    /** Compute RFC 7748 X25519(k, u) in constant time (TweetNaCl 16-limb Montgomery ladder over GF(2^255 - 19)). */
    fun scalarMult(scalar: ByteArray, point: ByteArray): ByteArray {
        require(scalar.size == 32 && point.size == 32) { "X25519 inputs must be 32 bytes" }
        val z = scalar.copyOf()
        clampScalar(z)
        val x = LongArray(16)
        unpack25519(x, point)

        val a = LongArray(16).also { it[0] = 1L }
        val b = x.copyOf()
        val c = LongArray(16)
        val d = LongArray(16).also { it[0] = 1L }
        val e = LongArray(16)
        val f = LongArray(16)
        val wide = LongArray(31)
        val c121665 = LongArray(16).also {
            it[0] = 0xdb41L
            it[1] = 1L
        }

        try {
            var swap = 0L
            for (i in 254 downTo 0) {
                val r = ((z[i ushr 3].toInt() ushr (i and 7)) and 1).toLong()
                swap = swap xor r
                sel25519(a, b, swap)
                sel25519(c, d, swap)
                swap = r

                add(e, a, c)
                sub(a, a, c)
                add(c, b, d)
                sub(b, b, d)
                sq(d, e, wide)
                sq(f, a, wide)
                mul(a, c, a, wide)
                mul(c, b, e, wide)
                add(e, a, c)
                sub(a, a, c)
                sq(b, a, wide)
                sub(c, d, f)
                mul(a, c, c121665, wide)
                add(a, a, d)
                mul(c, c, a, wide)
                mul(a, d, f, wide)
                mul(d, b, x, wide)
                sq(b, e, wide)
            }
            sel25519(a, b, swap)
            sel25519(c, d, swap)

            inv25519(c, c, wide)
            mul(a, a, c, wide)
            val out = ByteArray(32)
            pack25519(out, a)
            return out
        } finally {
            z.fill(0)
            wide.fill(0L)
        }
    }

    fun isAllZero(bytes: ByteArray): Boolean {
        var acc = 0
        for (b in bytes) acc = acc or (b.toInt() and 0xFF)
        return acc == 0
    }

    private fun clampScalar(z: ByteArray) {
        z[0] = (z[0].toInt() and 248).toByte()
        z[31] = ((z[31].toInt() and 127) or 64).toByte()
    }

    private fun car25519(o: LongArray) {
        for (i in 0 until 16) {
            o[i] += 1L shl 16
            val c = o[i] shr 16
            val nextIdx = (i + 1) and 15
            o[nextIdx] += (c - 1L) * if (i == 15) 38L else 1L
            o[i] -= c shl 16
        }
    }

    private fun sel25519(p: LongArray, q: LongArray, b: Long) {
        val c = -(b and 1L)
        for (i in 0 until 16) {
            val t = c and (p[i] xor q[i])
            p[i] = p[i] xor t
            q[i] = q[i] xor t
        }
    }

    private fun unpack25519(o: LongArray, n: ByteArray) {
        for (i in 0 until 16) {
            o[i] = (n[2 * i].toInt() and 0xFF).toLong() +
                ((n[2 * i + 1].toInt() and 0xFF).toLong() shl 8)
        }
        o[15] = o[15] and 0x7fffL
    }

    private fun pack25519(o: ByteArray, n: LongArray) {
        val t = n.copyOf()
        val m = LongArray(16)
        car25519(t)
        car25519(t)
        car25519(t)
        for (j in 0 until 2) {
            m[0] = t[0] - 0xffedL
            for (i in 1 until 15) {
                m[i] = t[i] - 0xffffL - ((m[i - 1] shr 16) and 1L)
                m[i - 1] = m[i - 1] and 0xffffL
            }
            m[15] = t[15] - 0x7fffL - ((m[14] shr 16) and 1L)
            val b = (m[15] shr 16) and 1L
            m[14] = m[14] and 0xffffL
            sel25519(t, m, 1L - b)
        }
        for (i in 0 until 16) {
            o[2 * i] = (t[i] and 0xffL).toByte()
            o[2 * i + 1] = ((t[i] shr 8) and 0xffL).toByte()
        }
    }

    private fun add(o: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until 16) o[i] = a[i] + b[i]
    }

    private fun sub(o: LongArray, a: LongArray, b: LongArray) {
        for (i in 0 until 16) o[i] = a[i] - b[i]
    }

    /** [t] is only there so that it isn't allocated thousands of times. */
    private fun mul(o: LongArray, a: LongArray, b: LongArray, t: LongArray) {
        t.fill(0L)
        for (i in 0 until 16) {
            for (j in 0 until 16) {
                t[i + j] += a[i] * b[j]
            }
        }
        for (i in 0 until 15) {
            t[i] += 38L * t[i + 16]
        }
        for (i in 0 until 16) o[i] = t[i]
        car25519(o)
        car25519(o)
    }

    private fun sq(o: LongArray, a: LongArray, t: LongArray) = mul(o, a, a, t)

    private fun inv25519(o: LongArray, i: LongArray, wide: LongArray) {
        val c = i.copyOf()
        for (a in 253 downTo 0) {
            sq(c, c, wide)
            if (a != 2 && a != 4) mul(c, c, i, wide)
        }
        for (k in 0 until 16) o[k] = c[k]
    }
}

@Serializable
data class SealedUsernameRequestEnvelope(
    val v: Int = 1,
    val epk: String,
    val ct: String,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class UsernameRequestPayload(
    val v: Int = 1,
    @SerialName("display_name") val displayName: String,
    @SerialName("intro_text") val introText: String,
    /** See `QuilibriumSetup.kt`. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val setup: SetupOffer? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class SealedInviteIntroV2(
    val v: Int = 2,
    val name: String,
    val text: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val setup: SetupOffer? = null,
)

/**
 * Metadata-minimizing sealed-box crypto for username contact requests and private invite intros.
 */
object SealedIntroCrypto {
    private const val USERNAME_REQ_BUCKET_BYTES = 1024
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /**
     * Seal `{displayName, introText}` into a fixed-size padded AES-256-GCM ciphertext using
     * ephemeral X25519 + HKDF-SHA256 bound to `aadString`.
     */
    fun sealUsernameRequest(
        recipientPubKeyHex: String,
        aadString: String,
        displayName: String,
        introText: String,
        setup: SetupOffer? = null,
    ): String {
        val recipientPub = recipientPubKeyHex.hexToBytes()
        require(recipientPub.size == 32) { "Invalid recipient sealed-intro public key" }
        fun payload(setup: SetupOffer?) = json.encodeToString(
            UsernameRequestPayload(v = 1, displayName = displayName.trim(), introText = introText.trim(), setup = setup),
        ).encodeToByteArray()
        // A long hello leaves no room for it. The chat then begins on the servers.
        val payloadBytes = payload(setup).takeIf { 4 + it.size <= USERNAME_REQ_BUCKET_BYTES } ?: payload(null)
        require(4 + payloadBytes.size <= USERNAME_REQ_BUCKET_BYTES) {
            "Username request exceeds fixed padded bucket"
        }
        val padded = ByteArray(USERNAME_REQ_BUCKET_BYTES)
        val len = payloadBytes.size
        padded[0] = ((len ushr 24) and 0xFF).toByte()
        padded[1] = ((len ushr 16) and 0xFF).toByte()
        padded[2] = ((len ushr 8) and 0xFF).toByte()
        padded[3] = (len and 0xFF).toByte()
        payloadBytes.copyInto(padded, 4)

        val ephPriv = X25519.generatePrivateKey()
        val ephPub = X25519.publicFromPrivate(ephPriv)
        val shared = X25519.scalarMult(ephPriv, recipientPub)
        try {
            require(!X25519.isAllZero(shared)) { "Rejected low-order X25519 public key" }
            val aeadKey = RecoveryBackupCrypto.hkdfSha256(
                ikm = shared,
                salt = ephPub + recipientPub,
                info = "haydn.sealed_username_req.v1".encodeToByteArray(),
                length = 32,
            )
            try {
                val nonceAndCt = PlatformCrypto.aes256GcmEncrypt(
                    key32 = aeadKey,
                    plaintext = padded,
                    aad = aadString.encodeToByteArray(),
                )
                return json.encodeToString(
                    SealedUsernameRequestEnvelope(
                        v = 1,
                        epk = ephPub.toHexLower(),
                        ct = nonceAndCt.toHexLower(),
                    ),
                )
            } finally {
                aeadKey.fill(0)
            }
        } finally {
            ephPriv.fill(0)
            shared.fill(0)
            padded.fill(0)
        }
    }

    /** Decrypt a sealed username contact request using the recipient's X25519 private key. */
    fun openUsernameRequest(
        recipientPrivKeyHex: String,
        recipientPubKeyHex: String,
        aadString: String,
        sealedJson: String,
    ): UsernameRequestPayload {
        val env = json.decodeFromString<SealedUsernameRequestEnvelope>(sealedJson)
        require(env.v == 1) { "Unsupported sealed username request version: ${env.v}" }
        val priv = recipientPrivKeyHex.hexToBytes()
        val pub = recipientPubKeyHex.hexToBytes()
        val epk = env.epk.hexToBytes()
        val ct = env.ct.hexToBytes()
        require(priv.size == 32 && pub.size == 32 && epk.size == 32 && ct.size > 28) {
            "Malformed sealed username request key/ciphertext"
        }
        val shared = X25519.scalarMult(priv, epk)
        try {
            require(!X25519.isAllZero(shared)) { "Rejected low-order ephemeral X25519 key" }
            val aeadKey = RecoveryBackupCrypto.hkdfSha256(
                ikm = shared,
                salt = epk + pub,
                info = "haydn.sealed_username_req.v1".encodeToByteArray(),
                length = 32,
            )
            try {
                val padded = PlatformCrypto.aes256GcmDecrypt(
                    key32 = aeadKey,
                    nonceAndCiphertext = ct,
                    aad = aadString.encodeToByteArray(),
                )
                try {
                    require(padded.size == USERNAME_REQ_BUCKET_BYTES) {
                        "Invalid sealed username request bucket size"
                    }
                    val len = ((padded[0].toInt() and 0xFF) shl 24) or
                        ((padded[1].toInt() and 0xFF) shl 16) or
                        ((padded[2].toInt() and 0xFF) shl 8) or
                        (padded[3].toInt() and 0xFF)
                    require(len in 2..(USERNAME_REQ_BUCKET_BYTES - 4)) {
                        "Invalid sealed username request payload length"
                    }
                    for (i in (4 + len) until USERNAME_REQ_BUCKET_BYTES) {
                        require(padded[i] == 0.toByte()) { "Non-zero padding in sealed username request" }
                    }
                    val payloadStr = padded.copyOfRange(4, 4 + len).decodeToString(throwOnInvalidSequence = true)
                    val decoded = json.decodeFromString<UsernameRequestPayload>(payloadStr)
                    require(decoded.v == 1) { "Unsupported username request payload version" }
                    return decoded
                } finally {
                    padded.fill(0)
                }
            } finally {
                aeadKey.fill(0)
            }
        } finally {
            priv.fill(0)
            shared.fill(0)
        }
    }

    /** Encode joiner display name + intro text inside the NTRU-encrypted invite body (zero plaintext name on relay). */
    fun encodeInviteIntroV2(displayName: String, introText: String, setup: SetupOffer? = null): String =
        json.encodeToString(SealedInviteIntroV2(v = 2, name = displayName.trim(), text = introText.trim(), setup = setup))

    fun setupIn(rawBody: String): SetupOffer? =
        runCatching { json.decodeFromString<SealedInviteIntroV2>(rawBody.trim()).setup }.getOrNull()?.takeIf { it.isValid }

    /** Decode invite intro body; gracefully falls back to legacy raw text + relay display name if older client. */
    fun decodeInviteIntro(rawBody: String, fallbackDisplayName: String): Pair<String, String> {
        val trimmed = rawBody.trim()
        if (trimmed.startsWith("{") && trimmed.contains("\"v\"")) {
            runCatching {
                val parsed = json.decodeFromString<SealedInviteIntroV2>(trimmed)
                if (parsed.v == 2 && parsed.name.isNotBlank() && parsed.text.isNotBlank()) {
                    return parsed.name to parsed.text
                }
            }
        }
        return fallbackDisplayName.ifBlank { "Contact" } to rawBody
    }

    /** Base64url (no padding) helper for putting creator display name inside the invite URL `#...&n=` fragment. */
    fun encodeFragmentName(displayName: String): String {
        val bytes = displayName.trim().encodeToByteArray()
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val sb = StringBuilder((bytes.size * 4 + 2) / 3)
        var i = 0
        while (i < bytes.size) {
            val b0 = bytes[i].toInt() and 0xFF
            val has1 = i + 1 < bytes.size
            val has2 = i + 2 < bytes.size
            val b1 = if (has1) bytes[i + 1].toInt() and 0xFF else 0
            val b2 = if (has2) bytes[i + 2].toInt() and 0xFF else 0
            sb.append(alphabet[b0 ushr 2])
            sb.append(alphabet[((b0 and 0x03) shl 4) or (b1 ushr 4)])
            if (has1) sb.append(alphabet[((b1 and 0x0F) shl 2) or (b2 ushr 6)])
            if (has2) sb.append(alphabet[b2 and 0x3F])
            i += 3
        }
        return sb.toString()
    }

    fun decodeFragmentName(encoded: String): String? {
        if (encoded.isEmpty() || encoded.length > 128) return null
        val rev = IntArray(128) { -1 }
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        for (idx in alphabet.indices) rev[alphabet[idx].code] = idx
        val out = ByteArray((encoded.length * 3) / 4)
        var outPos = 0
        var i = 0
        while (i < encoded.length) {
            val c0 = encoded[i].code.takeIf { it < 128 }?.let { rev[it] } ?: return null
            if (c0 < 0 || i + 1 >= encoded.length) return null
            val c1 = encoded[i + 1].code.takeIf { it < 128 }?.let { rev[it] } ?: return null
            if (c1 < 0) return null
            out[outPos++] = ((c0 shl 2) or (c1 ushr 4)).toByte()
            if (i + 2 < encoded.length) {
                val c2 = encoded[i + 2].code.takeIf { it < 128 }?.let { rev[it] } ?: return null
                if (c2 < 0) return null
                out[outPos++] = (((c1 and 0x0F) shl 4) or (c2 ushr 2)).toByte()
                if (i + 3 < encoded.length) {
                    val c3 = encoded[i + 3].code.takeIf { it < 128 }?.let { rev[it] } ?: return null
                    if (c3 < 0) return null
                    out[outPos++] = (((c2 and 0x03) shl 6) or c3).toByte()
                }
            }
            i += 4
        }
        return runCatching {
            out.copyOfRange(0, outPos).decodeToString(throwOnInvalidSequence = true).trim().take(64)
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }
}
