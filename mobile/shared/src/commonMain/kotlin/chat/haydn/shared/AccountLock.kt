package chat.haydn.shared

import kotlin.io.encoding.Base64

/**
 * Locks the secrets of the accounts that are only for one chat, group or Space. Any phone can lock, because it has the public
 * half of the key. Only the 24 words open: the private half is made from them and is never saved.
 *
 * It is the sealing of requests by username in [SealedIntroCrypto], with a name of its own, so that nothing that was locked
 * there opens here or the other way round.
 *
 * Accounts are made before anybody knows what for, and then their secret is locked and forgotten at once. So [lock] ties it
 * to the account, and [tie] locks that once more for the chat or Space. The first form is gone from the phone then, so nobody
 * can put the secret of one chat into another.
 */
object AccountLock {
    private const val NAME = "haydn.account_secret.v1"
    private const val KEY_BYTES = 32
    private const val NONCE_AND_TAG_BYTES = 12 + 16

    /** The first byte of what is locked. */
    private const val FOR_NOTHING_YET = 1
    private const val TIED = 2

    fun chat(id: String) = "chat|$id"
    fun space(id: String) = "space|$id"

    /** From the 24 words. The caller erases it. */
    fun privateHalf(rootSeed64: ByteArray): ByteArray {
        require(rootSeed64.size == 64) { "Root seed must be 64 bytes" }
        return RecoveryBackupCrypto.hkdfSha256(ikm = rootSeed64, salt = "haydn.accounts.v1".encodeToByteArray(), info = "lock-key".encodeToByteArray(), length = KEY_BYTES)
    }

    /** The other half, in hex. */
    fun publicHalf(privateHalf: ByteArray): String = X25519.publicFromPrivate(privateHalf).toHexLower()

    fun lock(publicHalfHex: String, accountIdHex: String, secret: ByteArray): String = Base64.encode(seal(publicHalfHex, FOR_NOTHING_YET, "", accountIdHex, secret))

    /** [locked] comes from [lock]. */
    fun tie(publicHalfHex: String, place: String, accountIdHex: String, locked: String): String =
        Base64.encode(seal(publicHalfHex, TIED, place, accountIdHex, Base64.decode(locked)))

    fun isTied(locked: String): Boolean = runCatching { Base64.decode(locked)[0].toInt() == TIED }.getOrDefault(false)

    /** Fails for anything that wasn't locked for exactly this [place] and account, or for other words. The caller erases what it gets. */
    fun open(privateHalf: ByteArray, place: String, accountIdHex: String, locked: String): ByteArray =
        unseal(privateHalf, FOR_NOTHING_YET, "", accountIdHex, unseal(privateHalf, TIED, place, accountIdHex, Base64.decode(locked)))

    /** [once] is a private key that is only used here. [encrypt] puts a new nonce before what it returns. */
    internal fun seal(
        publicHalfHex: String, kind: Int, place: String, accountIdHex: String, secret: ByteArray, once: ByteArray = X25519.generatePrivateKey(),
        encrypt: (key: ByteArray, plain: ByteArray, about: ByteArray) -> ByteArray = { key, plain, about -> PlatformCrypto.aes256GcmEncrypt(key32 = key, plaintext = plain, aad = about) },
    ): ByteArray = try {
        val theirs = publicHalfHex.hexToBytes()
        require(secret.isNotEmpty() && theirs.size == KEY_BYTES) { "Can't lock this" }
        val onceOpen = X25519.publicFromPrivate(once)
        byteArrayOf(kind.toByte()) + onceOpen + withKey(once, theirs, onceOpen + theirs) { encrypt(it, secret, about(kind, place, accountIdHex)) }
    } finally {
        once.fill(0)
    }

    private fun unseal(privateHalf: ByteArray, kind: Int, place: String, accountIdHex: String, locked: ByteArray): ByteArray {
        require(locked.size > 1 + KEY_BYTES + NONCE_AND_TAG_BYTES && locked[0].toInt() == kind) { "Not a locked secret" }
        val once = locked.copyOfRange(1, 1 + KEY_BYTES)
        return withKey(privateHalf, once, once + X25519.publicFromPrivate(privateHalf)) {
            PlatformCrypto.aes256GcmDecrypt(key32 = it, nonceAndCiphertext = locked.copyOfRange(1 + KEY_BYTES, locked.size), aad = about(kind, place, accountIdHex))
        }
    }

    private fun about(kind: Int, place: String, accountIdHex: String) = "$NAME|$kind|$accountIdHex|$place".encodeToByteArray()

    private inline fun withKey(mine: ByteArray, theirs: ByteArray, salt: ByteArray, use: (ByteArray) -> ByteArray): ByteArray {
        val shared = X25519.scalarMult(mine, theirs)
        try {
            require(!X25519.isAllZero(shared)) { "Rejected low-order X25519 public key" }
            val key = RecoveryBackupCrypto.hkdfSha256(ikm = shared, salt = salt, info = NAME.encodeToByteArray(), length = KEY_BYTES)
            try {
                return use(key)
            } finally {
                key.fill(0)
            }
        } finally {
            shared.fill(0)
        }
    }
}
