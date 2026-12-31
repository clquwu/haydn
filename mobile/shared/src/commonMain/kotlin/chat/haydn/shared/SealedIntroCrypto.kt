package chat.haydn.shared

import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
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
 * 2. The hello in an invite (`{"v":2,"name":"...","text":"..."}`), inside of what NTRU seals,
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
    val v: Int = 2,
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
    /** The server only knows an account that was made for this request. */
    val who: WhoIAm,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class SealedInviteIntro(
    val v: Int = 3,
    val name: String,
    val text: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val setup: SetupOffer? = null,
    val who: WhoIAm,
)

/**
 * Metadata-minimizing sealed-box crypto for username contact requests and private invite intros.
 */
@OptIn(ExperimentalEncodingApi::class)
object SealedIntroCrypto {
    /** Requests with another number are refused. */
    private const val VERSION = 3
    /** Every hello has this size inside, whatever it says and however many devices the account has. Servers take up to 24 KB by username and 40 KB by invite. */
    const val BUCKET_BYTES = 35 * 512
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
        who: WhoIAm,
        setup: SetupOffer? = null,
    ): String {
        val recipientPub = recipientPubKeyHex.hexToBytes()
        require(recipientPub.size == 32) { "Invalid recipient sealed-intro public key" }
        val payloadBytes = withRoomFor(setup) {
            json.encodeToString(UsernameRequestPayload(v = 1, displayName = displayName.trim(), introText = introText.trim(), setup = it, who = who))
        }.encodeToByteArray()
        val padded = ByteArray(BUCKET_BYTES)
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
                info = "haydn.sealed_username_req.v$VERSION".encodeToByteArray(),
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
                        v = VERSION,
                        epk = ephPub.toHexLower(),
                        ct = Base64.encode(nonceAndCt),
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

    /** A long hello can leave no room for [setup]. The chat then begins on the servers. */
    private fun withRoomFor(setup: SetupOffer?, write: (SetupOffer?) -> String): String {
        fun fits(text: String) = 4 + text.encodeToByteArray().size <= BUCKET_BYTES
        return write(setup).takeIf(::fits) ?: write(null).also { require(fits(it)) { "The hello is too large" } }
    }

    /** Decrypt a sealed username contact request using the recipient's X25519 private key. */
    fun openUsernameRequest(
        recipientPrivKeyHex: String,
        recipientPubKeyHex: String,
        aadString: String,
        sealedJson: String,
    ): UsernameRequestPayload {
        val env = json.decodeFromString<SealedUsernameRequestEnvelope>(sealedJson)
        require(env.v == VERSION) { "Unsupported sealed username request version: ${env.v}" }
        val priv = recipientPrivKeyHex.hexToBytes()
        val pub = recipientPubKeyHex.hexToBytes()
        val epk = env.epk.hexToBytes()
        val ct = Base64.decode(env.ct)
        require(priv.size == 32 && pub.size == 32 && epk.size == 32 && ct.size > 28) {
            "Malformed sealed username request key/ciphertext"
        }
        val shared = X25519.scalarMult(priv, epk)
        try {
            require(!X25519.isAllZero(shared)) { "Rejected low-order ephemeral X25519 key" }
            val aeadKey = RecoveryBackupCrypto.hkdfSha256(
                ikm = shared,
                salt = epk + pub,
                info = "haydn.sealed_username_req.v$VERSION".encodeToByteArray(),
                length = 32,
            )
            try {
                val padded = PlatformCrypto.aes256GcmDecrypt(
                    key32 = aeadKey,
                    nonceAndCiphertext = ct,
                    aad = aadString.encodeToByteArray(),
                )
                try {
                    require(padded.size == BUCKET_BYTES) {
                        "Invalid sealed username request bucket size"
                    }
                    val len = ((padded[0].toInt() and 0xFF) shl 24) or
                        ((padded[1].toInt() and 0xFF) shl 16) or
                        ((padded[2].toInt() and 0xFF) shl 8) or
                        (padded[3].toInt() and 0xFF)
                    require(len in 2..(BUCKET_BYTES - 4)) {
                        "Invalid sealed username request payload length"
                    }
                    for (i in (4 + len) until BUCKET_BYTES) {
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
    fun encodeInviteIntro(displayName: String, introText: String, who: WhoIAm, setup: SetupOffer? = null): String {
        val text = withRoomFor(setup) { json.encodeToString(SealedInviteIntro(name = displayName.trim(), text = introText.trim(), setup = it, who = who)) }
        return text + " ".repeat(BUCKET_BYTES - text.encodeToByteArray().size)
    }

    /** The hello in an invite, or null for anything that doesn't say who it is from. */
    fun openInviteIntro(rawBody: String): SealedInviteIntro? =
        runCatching { json.decodeFromString<SealedInviteIntro>(rawBody.trim()) }.getOrNull()
            ?.takeIf { it.v == 3 && it.name.isNotBlank() && it.text.isNotBlank() && ChatIdentity.isValid(it.who) }

    private val inLink = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)

    /** For the creator's display name in the `#...&n=` part of an invite link. */
    fun encodeFragmentName(displayName: String): String = inLink.encode(displayName.trim().encodeToByteArray())

    fun decodeFragmentName(encoded: String): String? =
        if (encoded.length > 128) null
        else runCatching { inLink.decode(encoded).decodeToString(throwOnInvalidSequence = true).trim().take(64) }.getOrNull()?.ifEmpty { null }
}
