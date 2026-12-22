package chat.haydn.shared

/**
 * Platform-agnostic, swappable cryptographic engine boundary for Haydn.
 *
 * - Android (`androidMain`) implements this using official `org.coppice.client.*`
 *   (`libcoppice_mobile.so` + `libcoppice_mobile_jni.so` + `CoppiceKeyStore` API 28+).
 * - Future iOS (`iosMain`) implements the exact same interface using official
 *   `CoppiceEndpoint.swift` / `CoppiceKeychain.swift` + `libcoppice_mobile.a`.
 * - All mutations MUST run on a single serialized writer off the UI thread.
 */
interface HaydnCryptoEngine {
    /** Derive the deterministic account ID and Falcon-padded-512 root public key from a 64-byte BIP39 seed. */
    suspend fun deriveIdentity(
        application: String = HaydnConstants.IDENTITY_NAMESPACE,
        seedHex: String,
    ): DerivedIdentity

    /**
     * Run a local P0.1 device diagnostic verifying:
     * 1. Native `coppice_mobile_jni` + `libcoppice_mobile` load cleanly on this device ABI.
     * 2. Deterministic PQ identity derivation (`Falcon-padded-512`) succeeds.
     * 3. Platform protected keystore (`SealedKeyStore` / `AndroidKeyStore`, `noBackupFilesDir`)
     *    supports atomic create, read, compare-and-exchange, and reopen across handles.
     */
    suspend fun runP0DeviceSelfTest(): P0SelfTestReport
}

data class DerivedIdentity(
    val accountIdHex: String,
    val publicKeyHex: String,
)

data class P0SelfTestReport(
    val passed: Boolean,
    val nativeLoaded: Boolean,
    val derivedAccountIdPrefix: String,
    val keystoreCasVerified: Boolean,
    val backupExcludedPathVerified: Boolean,
    val accountReopenVerified: Boolean,
    val detail: String,
)
