package chat.haydn.shared

import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.text.Normalizer
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

actual object PlatformCrypto {
    private val rng = SecureRandom()

    actual fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    actual fun pbkdf2HmacSha512(
        password: String,
        salt: String,
        iterations: Int,
        keyLengthBytes: Int,
    ): ByteArray {
        val spec = PBEKeySpec(
            password.toCharArray(),
            salt.toByteArray(Charsets.UTF_8),
            iterations,
            keyLengthBytes * 8,
        )
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA512").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    actual fun randomBytes(count: Int): ByteArray = ByteArray(count).also { rng.nextBytes(it) }

    actual fun aes256GcmEncrypt(key32: ByteArray, plaintext: ByteArray, aad: ByteArray): ByteArray {
        require(key32.size == 32) { "AES-256 key must be 32 bytes" }
        val iv = randomBytes(12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(128, iv))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        val ct = cipher.doFinal(plaintext)
        return iv + ct
    }

    actual fun aes256GcmDecrypt(
        key32: ByteArray,
        nonceAndCiphertext: ByteArray,
        aad: ByteArray,
    ): ByteArray {
        require(key32.size == 32) { "AES-256 key must be 32 bytes" }
        require(nonceAndCiphertext.size >= 12 + 16) { "Ciphertext too short" }
        val iv = nonceAndCiphertext.copyOfRange(0, 12)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key32, "AES"), GCMParameterSpec(128, iv))
        if (aad.isNotEmpty()) cipher.updateAAD(aad)
        return cipher.doFinal(nonceAndCiphertext, 12, nonceAndCiphertext.size - 12)
    }

    actual fun normalizeNfkd(input: String): String =
        Normalizer.normalize(input, Normalizer.Form.NFKD)

    actual fun nowEpochMillis(): Long = System.currentTimeMillis()

    actual fun newSigningKey(): SigningKey {
        val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"), rng) }.generateKeyPair()
        return SigningKey(pair.private.encoded, P256.publicBytes(pair.public))
    }

    actual fun sign(privateKey: ByteArray, data: ByteArray): ByteArray =
        Signature.getInstance("SHA256withECDSA").run { initSign(P256.privateKey(privateKey), rng); update(data); sign() }

    actual fun verifies(publicKey: ByteArray, data: ByteArray, signature: ByteArray): Boolean = runCatching {
        Signature.getInstance("SHA256withECDSA").run { initVerify(P256.publicKey(publicKey)); update(data); verify(signature) }
    }.getOrDefault(false)

    actual fun agree(privateKey: ByteArray, publicKey: ByteArray): ByteArray =
        KeyAgreement.getInstance("ECDH").run { init(P256.privateKey(privateKey)); doPhase(P256.publicKey(publicKey), true); generateSecret() }
}
