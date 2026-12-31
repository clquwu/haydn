package chat.haydn.shared

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/*
 * Requests that only their destination can read, handed to another server that passes them on.
 * The other half, with the exact format, is services/haydn-relay/src/sealed.rs in haydn-nodes.
 */

internal const val SEALED_TYPE = "application/vnd.haydn.sealed"
private const val VERSION: Byte = 3
private const val NONCE_BYTES = 12
private const val TAG_BYTES = 16
private const val PAD_TO = 1024

/** Someone in between may be pretending to be this server, so nothing is sent to it. */
class ServerKeyChangedException(server: String) : IOException("The key of $server is not the one this phone knows.")

/** [identity] never changes. [current] is replaced every day. */
class SealedServerKeys(val identity: ByteArray, val current: ByteArray)

/** What this phone knows about the keys of servers. [saved] are the identities from earlier runs, [listed] the signed list. */
class ServerKeyring(
    private val listed: () -> ServerList? = { null }, private val saved: () -> Map<String, String> = { emptyMap() }, private val delays: () -> ServerDelays = { ServerDelays() },
) {
    private class Made(val list: ServerList?, val delays: ServerDelays, val choice: ServerChoice)
    @Volatile private var made: Made? = null

    /** Which servers may be used together, with the newest list. */
    val choice: ServerChoice get() {
        val (list, times) = listed() to delays()
        made?.takeIf { it.list === list && it.delays === times }?.let { return it.choice }
        return ServerChoice(list, times).also { made = Made(list, times, it) }
    }

    /** Identities seen since the app started, by server address. */
    val learned = ConcurrentHashMap<String, String>()
    private val current = ConcurrentHashMap<String, SealedServerKeys>()

    /** The list comes first: it also names the new key of a server that had to start over. */
    fun identityOf(server: String): String? = listed()?.identityOf(server) ?: saved()[server] ?: learned[server]
    fun get(server: String): SealedServerKeys? = current[server]
    fun forgetCurrent(server: String) { current.remove(server) }
    /** Another question may have brought newer ones already. */
    fun forget(server: String, refused: SealedServerKeys) { current.remove(server, refused) }

    fun remember(server: String, keys: SealedServerKeys) {
        val identity = keys.identity.toHexLower()
        val known = identityOf(server) ?: learned.putIfAbsent(server, identity) ?: identity
        if (known != identity) throw ServerKeyChangedException(server)
        current[server] = keys
    }

    fun clear() {
        learned.clear()
        current.clear()
    }
}

/**
 * Which keys of [target] to believe the first time, from what forwarders said and what it says [itself]. [independent]: at least two
 * who said so aren't the same operator, who could name a key of their own twice.
 */
internal fun firstKeys(
    target: String, named: List<SealedServerKeys>, trustsOne: Boolean, independent: Boolean = true, itself: (() -> SealedServerKeys?)?,
): SealedServerKeys? {
    val enough = if (trustsOne) named.isNotEmpty() else named.size >= 2 && independent
    val keys = (if (enough) named.first() else itself?.invoke()) ?: return null
    if (named.any { !it.identity.contentEquals(keys.identity) }) throw ServerKeyChangedException(target)
    return keys
}

internal class SealedReply(val status: Int, val backupRevision: Long, val body: ByteArray)

/** One request for the server with [keys], and the key that opens its reply. */
internal class SealedRequest(keys: SealedServerKeys, method: String, path: String, headers: Map<String, String>, body: ByteArray) {
    val bytes: ByteArray
    private val publicHead: ByteArray
    private val replyKey: ByteArray

    init {
        val secret = X25519.generatePrivateKey()
        val public = X25519.publicFromPrivate(secret)
        val first = X25519.scalarMult(secret, keys.identity)
        val second = X25519.scalarMult(secret, keys.current)
        val shared = first + second
        val requestKey: ByteArray
        try {
            if (X25519.isAllZero(first) || X25519.isAllZero(second)) throw IOException("The server sent an unusable key.")
            val salt = public + keys.identity + keys.current
            requestKey = RecoveryBackupCrypto.hkdfSha256(shared, salt, "haydn.sealed.req.v3".encodeToByteArray(), 32)
            replyKey = RecoveryBackupCrypto.hkdfSha256(shared, salt, "haydn.sealed.resp.v3".encodeToByteArray(), 32)
        } finally {
            listOf(secret, first, second, shared).forEach { it.fill(0) }
        }
        publicHead = byteArrayOf(VERSION) + PlatformCrypto.sha256(keys.identity + keys.current).copyOf(8) + public
        val head = buildJsonObject {
            put("method", method)
            put("path", path)
            putJsonObject("headers") { headers.forEach { (name, value) -> put(name, value) } }
        }.toString().encodeToByteArray()
        val length = 8 + head.size + body.size
        val plain = ByteBuffer.allocate((length + PAD_TO - 1) / PAD_TO * PAD_TO)
            .putInt(head.size).putInt(body.size).put(head).put(body).array()
        val nonce = PlatformCrypto.randomBytes(NONCE_BYTES)
        try {
            bytes = publicHead + nonce + cipher(Cipher.ENCRYPT_MODE, requestKey, nonce).doFinal(plain)
        } finally {
            requestKey.fill(0)
        }
    }

    fun open(reply: ByteArray): SealedReply = try {
        val plain = ByteBuffer.wrap(
            cipher(Cipher.DECRYPT_MODE, replyKey, reply.copyOf(NONCE_BYTES)).doFinal(reply, NONCE_BYTES, reply.size - NONCE_BYTES),
        )
        val head = ByteArray(plain.getInt().also { require(it in 0..64 * 1024) })
        val body = ByteArray(plain.getInt().also { require(it in 0..plain.remaining() - head.size) })
        plain.get(head).get(body)
        val fields = Json.parseToJsonElement(head.decodeToString()).jsonObject
        SealedReply(fields.getValue("status").jsonPrimitive.int, fields["backup_revision"]?.jsonPrimitive?.longOrNull ?: 0, body)
    } catch (e: Exception) {
        throw IOException("The reply could not be opened.", e)
    } finally {
        replyKey.fill(0)
    }

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray): Cipher = Cipher.getInstance("ChaCha20-Poly1305").apply {
        init(mode, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonce))
        updateAAD(publicHead)
    }

    companion object {
        /** How much larger a reply is than what it carries, at most. */
        const val OVERHEAD_BYTES = NONCE_BYTES + TAG_BYTES + PAD_TO + 8 + 1024
    }
}
