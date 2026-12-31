package chat.haydn.shared

import java.math.BigInteger
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec

/** Keys on the curve P-256, which every Android version has. A public key is 65 bytes: 4, then the point. */
internal object P256 {
    private const val PART = 32
    /** What comes before the point in the usual format. It says which curve it is. */
    private val HEAD = "3059301306072a8648ce3d020106082a8648ce3d030107034200".hexToBytes()

    fun publicBytes(key: PublicKey): ByteArray {
        val point = (key as ECPublicKey).w
        return byteArrayOf(4) + fixed(point.affineX) + fixed(point.affineY)
    }

    /** Throws if it isn't a point on the curve. */
    fun publicKey(bytes: ByteArray): PublicKey {
        require(bytes.size == 1 + 2 * PART && bytes[0] == 4.toByte()) { "Not a public key" }
        val x = BigInteger(1, bytes.copyOfRange(1, 1 + PART))
        val y = BigInteger(1, bytes.copyOfRange(1 + PART, bytes.size))
        require(x < P && y < P && (y * y - (x * x * x - x * THREE + B)).mod(P).signum() == 0) { "Not a point on the curve" }
        return KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(HEAD + bytes))
    }

    fun privateKey(bytes: ByteArray): PrivateKey = KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(bytes))

    private fun fixed(number: BigInteger): ByteArray {
        val raw = number.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        return ByteArray(PART - raw.size) + raw
    }

    private val THREE = BigInteger.valueOf(3)
    private val P = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
    private val B = BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
}
