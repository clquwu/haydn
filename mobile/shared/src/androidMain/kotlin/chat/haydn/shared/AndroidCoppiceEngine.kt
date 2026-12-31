package chat.haydn.shared

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import org.coppice.client.CoppiceIdentity
import org.json.JSONObject

data class DerivedIdentity(
    val accountIdHex: String,
    val publicKeyHex: String,
)

/**
 * Works out the account that belongs to the 24 words, with the official `org.coppice.client.*`
 * (`libcoppice_mobile.so` + `libcoppice_mobile_jni.so` + Android Keystore `SealedKeyStore`).
 *
 * Enforces the mandatory Haydn contract:
 * - Single serialized writer off the UI thread (`limitedParallelism(1)`).
 * - Never logs seeds, private keys, or decrypted plaintext.
 */
class AndroidCoppiceEngine {
    @OptIn(ExperimentalCoroutinesApi::class)
    private val singleWriter: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

    /** Derive the deterministic account ID and Falcon-padded-512 root public key from a 64-byte BIP39 seed. */
    suspend fun deriveIdentity(
        application: String = HaydnConstants.IDENTITY_NAMESPACE,
        seedHex: String,
    ): DerivedIdentity = withContext(singleWriter) {
        val cmd = JSONObject()
            .put("op", "derive")
            .put("application", application)
            .put("seed", seedHex)
            .toString()
            .toByteArray(Charsets.UTF_8)
        val rawReply = try {
            CoppiceIdentity.call(cmd)
        } finally {
            cmd.fill(0)
        }
        val root = JSONObject(rawReply.toString(Charsets.UTF_8))
        val ok = root.getJSONObject("ok")
        DerivedIdentity(
            accountIdHex = ok.getString("account"),
            publicKeyHex = ok.getString("public_key"),
        )
    }
}
