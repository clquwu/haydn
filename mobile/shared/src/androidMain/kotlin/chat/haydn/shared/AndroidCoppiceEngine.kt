package chat.haydn.shared

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import org.coppice.client.CoppiceAccount
import org.coppice.client.CoppiceIdentity
import org.coppice.client.CoppiceKeyStore
import org.coppice.client.CoppiceStorage
import org.json.JSONObject
import java.io.File
import java.security.SecureRandom

/**
 * Android implementation of [HaydnCryptoEngine] backed by official `org.coppice.client.*`
 * (`libcoppice_mobile.so` + `libcoppice_mobile_jni.so` + Android Keystore `SealedKeyStore`).
 *
 * Enforces the mandatory Haydn contract:
 * - Single serialized writer off the UI thread (`limitedParallelism(1)`).
 * - All state placed under `noBackupFilesDir` via [CoppiceStorage.directory].
 * - Never logs seeds, private keys, or decrypted plaintext.
 */
class AndroidCoppiceEngine(
    context: Context,
) : HaydnCryptoEngine {

    private val appContext: Context = context.applicationContext

    @OptIn(ExperimentalCoroutinesApi::class)
    private val singleWriter: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

    override suspend fun deriveIdentity(
        application: String,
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

    override suspend fun runP0DeviceSelfTest(): P0SelfTestReport = withContext(singleWriter) {
        val namespace = "haydn.p0.selftest"
        var nativeLoaded = false
        var derivedPrefix = ""
        var keystoreCasOk = false
        var backupExcludedOk = false
        var reopenOk = false
        val stateDir: File = CoppiceStorage.directory(appContext, namespace)
        val accountLeasePath = File(stateDir, "account.lease")

        try {
            // 1. Verify storage is strictly inside Android noBackupFilesDir
            val noBackupRoot = appContext.noBackupFilesDir.canonicalPath
            backupExcludedOk = stateDir.canonicalPath.startsWith(noBackupRoot)

            // 2. Clean any previous self-test run so the test is deterministic
            CoppiceKeyStore.eraseNamespace(appContext, namespace)
            if (accountLeasePath.exists()) accountLeasePath.delete()

            // 3. Verify AndroidKeyStore / SealedKeyStore CAS directly
            val keyStore = CoppiceKeyStore(appContext, namespace)
            val probeSlot = "haydn.p0.probe"
            val v1 = byteArrayOf(1, 2, 3, 4)
            val v2 = byteArrayOf(5, 6, 7, 8)
            val inserted = keyStore.compareExchange(probeSlot, null, v1)
            val read1 = keyStore.read(probeSlot)
            val staleRejected = !keyStore.compareExchange(probeSlot, null, v2)
            val updated = read1 != null && keyStore.compareExchange(probeSlot, read1.copyOfRange(0, 32), v2)
            val read2 = keyStore.read(probeSlot)
            val deleted = read2 != null && keyStore.delete(probeSlot, read2.copyOfRange(0, 32))
            keystoreCasOk = inserted && staleRejected && updated && deleted && keyStore.read(probeSlot) == null

            // 4. Verify native libcoppice_mobile_jni + libcoppice_mobile load & derive PQ root
            val randomSeed = ByteArray(64).also { SecureRandom().nextBytes(it) }
            val seedHex = randomSeed.joinToString("") { "%02x".format(it.toInt() and 0xff) }
            randomSeed.fill(0)

            val derived = deriveIdentity(HaydnConstants.IDENTITY_NAMESPACE, seedHex)
            nativeLoaded = true
            derivedPrefix = derived.accountIdHex.take(16)

            // 5. Verify CoppiceAccount create -> close -> reopen (without seed!) using AndroidKeyStore
            val createConfig = JSONObject()
                .put("version", 1)
                .put("path", accountLeasePath.absolutePath)
                .put("namespace", namespace)
                .put("application", HaydnConstants.IDENTITY_NAMESPACE)
                .put("deployment", HaydnConstants.DEPLOYMENT_LOCAL_TEST_V1_HEX)
                .put("mode", JSONObject().put("kind", "create").put("seed", seedHex))
                .toString()
                .toByteArray(Charsets.UTF_8)

            val createdDeviceId = try {
                CoppiceAccount.open(createConfig, keyStore).use { account ->
                    val status = JSONObject(
                        account.call("""{"op":"status"}""".toByteArray(Charsets.UTF_8))
                            .toString(Charsets.UTF_8),
                    ).getJSONObject("ok")
                    status.getString("device_id")
                }
            } finally {
                createConfig.fill(0)
            }

            // Reopen strictly via mode="existing" (NO seed passed!)
            val reopenConfig = JSONObject()
                .put("version", 1)
                .put("path", accountLeasePath.absolutePath)
                .put("namespace", namespace)
                .put("application", HaydnConstants.IDENTITY_NAMESPACE)
                .put("deployment", HaydnConstants.DEPLOYMENT_LOCAL_TEST_V1_HEX)
                .put("mode", JSONObject().put("kind", "existing").put("account", derived.accountIdHex))
                .toString()
                .toByteArray(Charsets.UTF_8)

            val reopenedDeviceId = CoppiceAccount.open(reopenConfig, keyStore).use { account ->
                val status = JSONObject(
                    account.call("""{"op":"status"}""".toByteArray(Charsets.UTF_8))
                        .toString(Charsets.UTF_8),
                ).getJSONObject("ok")
                status.getString("device_id")
            }

            reopenOk = createdDeviceId.isNotEmpty() && createdDeviceId == reopenedDeviceId

            // Clean up self-test state
            CoppiceKeyStore.eraseNamespace(appContext, namespace)
            if (accountLeasePath.exists()) accountLeasePath.delete()

            val allOk = nativeLoaded && keystoreCasOk && backupExcludedOk && reopenOk
            P0SelfTestReport(
                passed = allOk,
                nativeLoaded = nativeLoaded,
                derivedAccountIdPrefix = derivedPrefix,
                keystoreCasVerified = keystoreCasOk,
                backupExcludedPathVerified = backupExcludedOk,
                accountReopenVerified = reopenOk,
                detail = if (allOk) {
                    "PASS: coppice-mobile JNI + SealedKeyStore CAS + seed-free reopen verified (acct $derivedPrefix…)"
                } else {
                    "INCOMPLETE: native=$nativeLoaded cas=$keystoreCasOk noBackup=$backupExcludedOk reopen=$reopenOk"
                },
            )
        } catch (t: Throwable) {
            P0SelfTestReport(
                passed = false,
                nativeLoaded = nativeLoaded,
                derivedAccountIdPrefix = derivedPrefix,
                keystoreCasVerified = keystoreCasOk,
                backupExcludedPathVerified = backupExcludedOk,
                accountReopenVerified = reopenOk,
                detail = "FAIL: ${t::class.simpleName}: ${t.message}",
            )
        }
    }
}
