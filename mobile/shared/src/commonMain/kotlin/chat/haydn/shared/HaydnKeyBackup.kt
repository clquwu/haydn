package chat.haydn.shared

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Layer 1: Password-Encrypted & Passkey-PRF-Capable `.haydn-backup` Identity Key Backup.
 *
 * Security invariants:
 * - ZERO plaintext metadata (no display name, no account ID, no words) outside AES-256-GCM ciphertext.
 * - Password mode uses RFC 9106 Argon2id (`m=32 MiB, t=3, p=1`) with CSPRNG 16-byte salt.
 * - Passkey-PRF hook (`PasskeyPrfKeyDeriver`) derives a 32-byte KEK via HKDF-SHA256 from WebAuthn PRF
 *   output when supported by the device/credential manager.
 * - Full header metadata (`magic`, `version`, `kdf`, params, `saltHex`) is bound into AES-GCM AAD.
 * - All temporary passphrase, KEK, and plaintext byte buffers are zeroized in `finally`.
 */
object HaydnKeyBackup {
    const val MAGIC: String = "haydn.keybackup.v1"
    /** Files with a password have this version since December 2026. Those before used Argon2id with another order of addresses. */
    private const val PASSWORD_VERSION = 2
    const val KDF_ARGON2ID: String = "argon2id-v1"
    const val KDF_PASSKEY_PRF: String = "passkey-prf-v1"
    const val MIN_PASSPHRASE_LENGTH: Int = 10
    const val MAX_BACKUP_FILE_BYTES: Int = 32 * 1024
    /** In the file, everything takes twice as much and more. The first servers are enough to find the account. */
    private const val MAX_SERVERS_BYTES = 6_000

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    /** Optional platform Passkey-PRF provider (Android Credential Manager / iOS ASAuthorization). */
    fun interface PasskeyPrfKeyDeriver {
        suspend fun evaluatePrf(salt: ByteArray): ByteArray
    }

    @Serializable
    data class KeyBackupEnvelope(
        val magic: String = MAGIC,
        val version: Int = 1,
        val kdf: String = KDF_ARGON2ID,
        val memoryKiB: Int = Argon2id.DEFAULT_MEMORY_KIB,
        val iterations: Int = Argon2id.DEFAULT_ITERATIONS,
        val parallelism: Int = Argon2id.DEFAULT_PARALLELISM,
        val saltHex: String,
        val ciphertextHex: String,
    )

    @Serializable
    data class DecryptedKeyBackup(
        val words: List<String>,
        val displayName: String = "",
        val createdAtMs: Long = 0L,
        /** Where the account was then. Empty in files from before December 2026. */
        val servers: List<String> = emptyList(),
    )

    private fun aadFor(env: KeyBackupEnvelope): ByteArray =
        "${env.magic}|${env.version}|${env.kdf}|${env.memoryKiB}|${env.iterations}|${env.parallelism}|${env.saltHex}"
            .encodeToByteArray()

    /** Export 24 recovery words into a password-encrypted `.haydn-backup` JSON string (zero plaintext leak). */
    fun exportWithPassword(
        words: List<String>,
        passphrase: CharArray,
        displayName: String = "",
        createdAtMs: Long = PlatformCrypto.nowEpochMillis(),
        servers: List<String> = emptyList(),
        memoryKiB: Int = Argon2id.DEFAULT_MEMORY_KIB,
        iterations: Int = Argon2id.DEFAULT_ITERATIONS,
        parallelism: Int = Argon2id.DEFAULT_PARALLELISM,
    ): String {
        require(words.size == 24 && Bip39.validate24Words(words)) {
            "Recovery words must be a valid 24-word recovery phrase."
        }
        require(passphrase.size >= MIN_PASSPHRASE_LENGTH) {
            "Use a backup password with at least $MIN_PASSPHRASE_LENGTH characters."
        }
        val salt = PlatformCrypto.randomBytes(16)
        val passBytes = passphrase.concatToString().encodeToByteArray()
        val kek = try {
            Argon2id.deriveKey(
                password = passBytes,
                salt = salt,
                memoryKiB = memoryKiB,
                iterations = iterations,
                parallelism = parallelism,
                outputLength = 32,
            )
        } finally {
            passBytes.fill(0)
        }
        val headerShell = KeyBackupEnvelope(
            magic = MAGIC,
            version = PASSWORD_VERSION,
            kdf = KDF_ARGON2ID,
            memoryKiB = memoryKiB,
            iterations = iterations,
            parallelism = parallelism,
            saltHex = salt.toHexLower(),
            ciphertextHex = "",
        )
        val plainBytes = json.encodeToString(
            DecryptedKeyBackup(words = words, displayName = displayName.trim(), createdAtMs = createdAtMs, servers = servers.fitting(MAX_SERVERS_BYTES)),
        ).encodeToByteArray()
        val ct = try {
            PlatformCrypto.aes256GcmEncrypt(
                key32 = kek,
                plaintext = plainBytes,
                aad = aadFor(headerShell),
            )
        } finally {
            kek.fill(0)
            plainBytes.fill(0)
        }
        return json.encodeToString(headerShell.copy(ciphertextHex = ct.toHexLower()))
    }

    /** Export 24 recovery words wrapped with a hardware Passkey-PRF secret (where supported). */
    suspend fun exportWithPasskeyPrf(
        words: List<String>,
        prfDeriver: PasskeyPrfKeyDeriver,
        displayName: String = "",
        createdAtMs: Long = PlatformCrypto.nowEpochMillis(),
        servers: List<String> = emptyList(),
    ): String {
        require(words.size == 24 && Bip39.validate24Words(words)) {
            "Recovery words must be a valid 24-word recovery phrase."
        }
        val salt = PlatformCrypto.randomBytes(32)
        val prfSecret = prfDeriver.evaluatePrf(salt)
        val kek = try {
            require(prfSecret.size >= 32) { "Passkey PRF output must be at least 32 bytes." }
            RecoveryBackupCrypto.hkdfSha256(
                ikm = prfSecret,
                salt = salt,
                info = "haydn.keybackup.prf.v1".encodeToByteArray(),
                length = 32,
            )
        } finally {
            prfSecret.fill(0)
        }
        val headerShell = KeyBackupEnvelope(
            magic = MAGIC,
            version = 1,
            kdf = KDF_PASSKEY_PRF,
            memoryKiB = 0,
            iterations = 0,
            parallelism = 0,
            saltHex = salt.toHexLower(),
            ciphertextHex = "",
        )
        val plainBytes = json.encodeToString(
            DecryptedKeyBackup(words = words, displayName = displayName.trim(), createdAtMs = createdAtMs, servers = servers.fitting(MAX_SERVERS_BYTES)),
        ).encodeToByteArray()
        val ct = try {
            PlatformCrypto.aes256GcmEncrypt(
                key32 = kek,
                plaintext = plainBytes,
                aad = aadFor(headerShell),
            )
        } finally {
            kek.fill(0)
            plainBytes.fill(0)
        }
        return json.encodeToString(headerShell.copy(ciphertextHex = ct.toHexLower()))
    }

    /** Parse and validate envelope header without decrypting (used by UI to pick password vs Passkey-PRF). */
    fun inspectEnvelope(rawJson: String): KeyBackupEnvelope {
        require(rawJson.encodeToByteArray().size <= MAX_BACKUP_FILE_BYTES) {
            "Backup file is too large."
        }
        val env = json.decodeFromString<KeyBackupEnvelope>(rawJson.trim())
        require(env.magic == MAGIC && env.version in 1..PASSWORD_VERSION) {
            "This file isn’t a supported Haydn backup."
        }
        require(env.kdf == KDF_ARGON2ID || env.kdf == KDF_PASSKEY_PRF) {
            "Unsupported backup protection format."
        }
        return env
    }

    /** Decrypt a password-protected `.haydn-backup` file and validate the recovered 24 words. */
    fun importWithPassword(rawJson: String, passphrase: CharArray): DecryptedKeyBackup {
        val env = inspectEnvelope(rawJson)
        require(env.kdf == KDF_ARGON2ID) { "This backup uses a passkey instead of a password." }
        require(env.memoryKiB in Argon2id.MIN_IMPORT_MEMORY_KIB..Argon2id.MAX_IMPORT_MEMORY_KIB) {
            "Backup file memory setting is outside safe limits."
        }
        require(env.iterations in Argon2id.MIN_IMPORT_ITERATIONS..Argon2id.MAX_IMPORT_ITERATIONS) {
            "Backup file iteration setting is outside safe limits."
        }
        require(env.parallelism in Argon2id.MIN_IMPORT_PARALLELISM..Argon2id.MAX_IMPORT_PARALLELISM) {
            "Backup file parallelism setting is outside safe limits."
        }
        val salt = env.saltHex.hexToBytes()
        require(salt.size in 16..64) { "Invalid backup salt." }
        val passBytes = passphrase.concatToString().encodeToByteArray()
        val kek = try {
            Argon2id.deriveKey(
                password = passBytes,
                salt = salt,
                memoryKiB = env.memoryKiB,
                iterations = env.iterations,
                parallelism = env.parallelism,
                outputLength = 32,
                addressesOfOldFiles = env.version < PASSWORD_VERSION,
            )
        } finally {
            passBytes.fill(0)
        }
        return decryptWithKek(env, kek)
    }

    /** Decrypt a Passkey-PRF-protected `.haydn-backup` file and validate the recovered 24 words. */
    suspend fun importWithPasskeyPrf(
        rawJson: String,
        prfDeriver: PasskeyPrfKeyDeriver,
    ): DecryptedKeyBackup {
        val env = inspectEnvelope(rawJson)
        require(env.kdf == KDF_PASSKEY_PRF) { "This backup uses a password instead of a passkey." }
        val salt = env.saltHex.hexToBytes()
        require(salt.size in 16..64) { "Invalid passkey backup salt." }
        val prfSecret = prfDeriver.evaluatePrf(salt)
        val kek = try {
            require(prfSecret.size >= 32) { "Passkey PRF output invalid." }
            RecoveryBackupCrypto.hkdfSha256(
                ikm = prfSecret,
                salt = salt,
                info = "haydn.keybackup.prf.v1".encodeToByteArray(),
                length = 32,
            )
        } finally {
            prfSecret.fill(0)
        }
        return decryptWithKek(env, kek)
    }

    internal fun decryptWithKek(env: KeyBackupEnvelope, kek: ByteArray): DecryptedKeyBackup {
        val plainBytes = try {
            PlatformCrypto.aes256GcmDecrypt(
                key32 = kek,
                nonceAndCiphertext = env.ciphertextHex.hexToBytes(),
                aad = aadFor(env),
            )
        } catch (_: Throwable) {
            throw IllegalArgumentException("Wrong backup password or corrupted backup file.")
        } finally {
            kek.fill(0)
        }
        val decoded = try {
            json.decodeFromString<DecryptedKeyBackup>(plainBytes.decodeToString())
        } finally {
            plainBytes.fill(0)
        }
        require(decoded.words.size == 24 && Bip39.validate24Words(decoded.words)) {
            "Backup file did not contain valid 24 recovery words."
        }
        return decoded
    }
}
