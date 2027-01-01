package chat.haydn.app

import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.withResumed
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.StorageInitState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.UnrecoverableKeyException
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal enum class AuthStep { SCREEN_LOCK, PASSKEY }
/** Restoring isn't one: whoever has the words can do it on any phone. Neither is a backup of messages, which runs by itself anyway. */
internal enum class AuthAction { APP_OPEN, LINK_DEVICE, RECOVERY_WORDS, BACKUP_ACCESS, SECURITY_SETTINGS }

internal object AuthRequirementPolicy {
    fun requiresAppLock(state: HaydnAppState) =
        state.appLockEnabled && state.isOnboarded && state.storageInitState == StorageInitState.READY

    /** Always one check. The passkey only takes a fingerprint, which would pass the screen lock too. */
    fun requiredStep(action: AuthAction, state: HaydnAppState): AuthStep? = when {
        action == AuthAction.APP_OPEN && !requiresAppLock(state) -> null
        state.passkeyEnabled -> AuthStep.PASSKEY
        else -> AuthStep.SCREEN_LOCK
    }

    fun identityCheckError(status: Int, legacyDeviceSecure: Boolean): AuthError? = when {
        legacyDeviceSecure || status == BiometricManager.BIOMETRIC_SUCCESS ||
            status == BiometricManager.BIOMETRIC_STATUS_UNKNOWN -> null
        status == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED ||
            status == BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> AuthError(SETUP, offerSettings = true)
        else -> AuthError("Screen lock unavailable. Try again later.")
    }

    // Older Android versions may only discover the lack of enrollment inside the prompt.
    fun promptError(errorCode: Int): AuthError = when (errorCode) {
        BiometricPrompt.ERROR_NO_BIOMETRICS,
        BiometricPrompt.ERROR_HW_NOT_PRESENT,
        BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL -> AuthError(SETUP, offerSettings = true)
        // Only the passkey gets here, because the screen lock then takes the PIN.
        BiometricPrompt.ERROR_LOCKOUT -> AuthError("Too many tries. Wait 30 seconds, then try again.")
        BiometricPrompt.ERROR_LOCKOUT_PERMANENT ->
            AuthError("Too many tries. Lock your phone, unlock it with your PIN, pattern or password.")
        else -> AuthError("Couldn’t confirm your identity. Try again.")
    }

    /** A broken sensor never says that it is broken, so this is there after every failure. */
    fun offersWords(state: HaydnAppState, error: AuthError?) = state.passkeyEnabled && error != null && !error.passkeyLost
}

internal class AuthError(val userMessage: String, val offerSettings: Boolean = false, val passkeyLost: Boolean = false) :
    Exception(userMessage)

private const val STORE = "AndroidKeyStore"
private const val SIGNATURE = "SHA256withECDSA"
private const val PASSKEY_ERROR = "Couldn’t verify this phone’s passkey. Try again on the phone where you set it up."
private const val PASSKEY_LOST = "Your phone’s fingerprints changed, so your passkey stopped working. Turn it off with your 24 recovery words."
private const val SCREEN_LOCK = BIOMETRIC_STRONG or DEVICE_CREDENTIAL
private const val SETUP = "Set up a fingerprint or PIN in your phone’s security settings, then try again."

private suspend fun <T> authResult(fallback: String, work: suspend () -> T): Result<T> = try {
    Result.success(work())
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Result.failure(e as? AuthError ?: AuthError(fallback))
}

internal fun openSecuritySettings(activity: FragmentActivity): Boolean {
    if (Build.VERSION.SDK_INT >= 30) {
        val enroll = Intent(Settings.ACTION_BIOMETRIC_ENROLL)
            .putExtra(Settings.EXTRA_BIOMETRIC_AUTHENTICATORS_ALLOWED, SCREEN_LOCK)
        if (runCatching { activity.startActivity(enroll) }.isSuccess) return true
    }
    return runCatching { activity.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }.isSuccess
}

// AndroidX shares callbacks across prompts on the same host. Never replace an active callback.
private val promptInUse = Mutex()

private suspend fun prompt(
    activity: FragmentActivity,
    title: String,
    subtitle: String,
    signature: Signature? = null,
) = withContext(Dispatchers.Main) {
    activity.lifecycle.withResumed { }
    if (!promptInUse.tryLock()) throw AuthError("Finish the current check and try again.")
    try {
        if (signature == null && Build.VERSION.SDK_INT == Build.VERSION_CODES.Q) {
            confirmInSettings(activity, title, subtitle)
            return@withContext
        }
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(subtitle)
            .apply {
                when {
                    signature != null -> setAllowedAuthenticators(BIOMETRIC_STRONG).setNegativeButtonText("Cancel")
                    Build.VERSION.SDK_INT >= 30 -> setAllowedAuthenticators(SCREEN_LOCK)
                    else -> {
                        // API 28 cannot combine BIOMETRIC_STRONG and DEVICE_CREDENTIAL.
                        @Suppress("DEPRECATION")
                        setDeviceCredentialAllowed(true)
                    }
                }
            }
            .build()
        suspendCancellableCoroutine<Unit> { continuation ->
            val executor = ContextCompat.getMainExecutor(activity)
            val prompt = BiometricPrompt(activity, executor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (!continuation.isActive) return
                    if (signature != null && result.cryptoObject?.signature !== signature) {
                        continuation.resumeWithException(AuthError(PASSKEY_ERROR))
                    } else {
                        continuation.resume(Unit)
                    }
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (!continuation.isActive) return
                    continuation.resumeWithException(AuthRequirementPolicy.promptError(errorCode))
                }
            })
            continuation.invokeOnCancellation { executor.execute { prompt.cancelAuthentication() } }
            if (signature == null) prompt.authenticate(info)
            else prompt.authenticate(info, BiometricPrompt.CryptoObject(signature))
        }
    } finally {
        promptInUse.unlock()
    }
}

/**
 * Android 10 cancels a prompt with a fingerprint as soon as somebody chooses the PIN instead, and then forgets that the
 * PIN was right. The screen of its settings offers the same two ways, and gives its answer to Haydn itself.
 */
private suspend fun confirmInSettings(activity: FragmentActivity, title: String, subtitle: String) {
    @Suppress("DEPRECATION")
    val intent = activity.getSystemService(KeyguardManager::class.java)?.createConfirmDeviceCredentialIntent(title, subtitle)
        ?: throw AuthError(SETUP, offerSettings = true)
    var launcher: ActivityResultLauncher<Intent>? = null
    try {
        suspendCancellableCoroutine { continuation ->
            // Never the same key twice. An answer nobody waited for would otherwise count for the next check.
            launcher = activity.activityResultRegistry.register(UUID.randomUUID().toString(), StartActivityForResult()) {
                if (!continuation.isActive) return@register
                if (it.resultCode == Activity.RESULT_OK) continuation.resume(Unit)
                else continuation.resumeWithException(AuthRequirementPolicy.promptError(BiometricPrompt.ERROR_CANCELED))
            }
            launcher?.launch(intent)
        }
    } finally {
        launcher?.unregister()
    }
}

/** Why nobody can be asked for the phone's fingerprint or PIN, or null. */
internal fun screenLockError(activity: FragmentActivity): AuthError? {
    val legacy = Build.VERSION.SDK_INT < 30
    val status = BiometricManager.from(activity).canAuthenticate(if (legacy) BIOMETRIC_STRONG else SCREEN_LOCK)
    val legacyDeviceSecure = legacy && activity.getSystemService(KeyguardManager::class.java)?.isDeviceSecure == true
    return AuthRequirementPolicy.identityCheckError(status, legacyDeviceSecure)
}

private suspend fun confirmScreenLock(activity: FragmentActivity, title: String, subtitle: String) {
    screenLockError(activity)?.let { throw it }
    prompt(activity, title, subtitle)
}

private fun alias(accountIdHex: String): String {
    require(accountIdHex.isNotBlank())
    return "haydn.passkey.v1.$accountIdHex"
}

private fun keyStore() = KeyStore.getInstance(STORE).apply { load(null) }

@Suppress("DEPRECATION")
private fun generatePasskey(accountIdHex: String): String {
    val spec = KeyGenParameterSpec.Builder(alias(accountIdHex), KeyProperties.PURPOSE_SIGN)
        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
        .setDigests(KeyProperties.DIGEST_SHA256)
        .setUserAuthenticationRequired(true)
        .apply {
            if (Build.VERSION.SDK_INT >= 30) setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG)
            else setUserAuthenticationValidityDurationSeconds(-1)
        }
        .build()
    val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE)
    generator.initialize(spec)
    val pair = generator.generateKeyPair()
    val info = KeyFactory.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE)
        .getKeySpec(pair.private, KeyInfo::class.java)
    if (!info.isInsideSecureHardware) throw AuthError("This phone doesn’t support hardware passkeys.")
    return pair.public.encoded.toHexString()
}

internal suspend fun deleteHardwarePasskey(accountIdHex: String) = withContext(Dispatchers.IO) {
    keyStore().deleteEntry(alias(accountIdHex))
}

internal suspend fun enrollHardwarePasskey(activity: FragmentActivity, accountIdHex: String): Result<String> =
    authResult("Couldn’t set up a device passkey. Check your fingerprint settings and try again.") {
        val status = BiometricManager.from(activity).canAuthenticate(BIOMETRIC_STRONG)
        if (status != BiometricManager.BIOMETRIC_SUCCESS && status != BiometricManager.BIOMETRIC_STATUS_UNKNOWN) {
            throw AuthError("Set up a fingerprint in your phone’s security settings before adding a passkey.", true)
        }
        var verified = false
        try {
            val publicKeyHex = withContext(Dispatchers.IO) { generatePasskey(accountIdHex) }
            verifyHardwarePasskey(
                activity, accountIdHex, publicKeyHex,
                "Turn on passkey", "Use your fingerprint to turn on your passkey.",
            ).getOrThrow()
            verified = true
            publicKeyHex
        } finally {
            if (!verified) withContext(NonCancellable) { deleteHardwarePasskey(accountIdHex) }
        }
    }

internal fun verifyPasskeySignature(expectedPublicKeyHex: String, challenge: ByteArray, signed: ByteArray): Boolean {
    val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(expectedPublicKeyHex.hexToByteArray()))
    return Signature.getInstance(SIGNATURE).run {
        initVerify(key)
        update(challenge)
        verify(signed)
    }
}

internal suspend fun verifyHardwarePasskey(
    activity: FragmentActivity,
    accountIdHex: String,
    expectedPublicKeyHex: String,
    title: String,
    subtitle: String,
): Result<Unit> = authResult(PASSKEY_ERROR) {
    val signer = withContext(Dispatchers.IO) {
        val store = keyStore()
        val name = alias(accountIdHex)
        // Android destroys the key when a fingerprint is added or all are removed.
        val lost = AuthError(PASSKEY_LOST, passkeyLost = true)
        try {
            val privateKey = store.getKey(name, null) as? PrivateKey ?: throw lost
            check(store.getCertificate(name).publicKey.encoded.contentEquals(expectedPublicKeyHex.hexToByteArray()))
            Signature.getInstance(SIGNATURE).apply { initSign(privateKey) }
        } catch (_: KeyPermanentlyInvalidatedException) {
            throw lost
        } catch (_: UnrecoverableKeyException) {
            throw lost
        }
    }
    prompt(activity, title, subtitle, signature = signer)
    withContext(Dispatchers.IO) {
        val challenge = ByteArray(32).also { SecureRandom().nextBytes(it) }
        signer.update(challenge)
        check(verifyPasskeySignature(expectedPublicKeyHex, challenge, signer.sign()))
    }
}

internal fun HaydnAppState.sameAuthAs(other: HaydnAppState) =
    meAccountIdHex == other.meAccountIdHex && appLockEnabled == other.appLockEnabled &&
        isOnboarded == other.isOnboarded && storageInitState == other.storageInitState &&
        passkeyEnabled == other.passkeyEnabled &&
        passkeyPublicKeyHex == other.passkeyPublicKeyHex

// Keep key replacement and configuration writes serialized across activity recreation.
private val passkeyChange = Mutex()

internal suspend fun changePasskeySetting(
    activity: MainActivity,
    controller: HaydnBetaController,
    state: HaydnAppState,
    enable: Boolean,
) = passkeyChange.withLock {
    val account = state.meAccountIdHex
    val generation = activity.authSession.generation
    check(state.sameAuthAs(controller.state.value) && enable != state.passkeyEnabled)
    if (enable && !state.wordsSaved) {
        throw AuthError("Save your 24 recovery words first. You need them if the fingerprints on this phone change.")
    }
    if (enable) {
        // Asks for the fingerprint itself.
        val publicKey = enrollHardwarePasskey(activity, account).getOrThrow()
        try {
            activity.lifecycle.withResumed {
                check(activity.authSession.generation == generation && state.sameAuthAs(controller.state.value))
            }
            withContext(NonCancellable) {
                controller.setPasskeyAuthConfig(true, "Device passkey", publicKey).getOrThrow()
            }
        } finally {
            if (!controller.state.value.passkeyEnabled) {
                withContext(NonCancellable) { deleteHardwarePasskey(account) }
            }
        }
    } else {
        authenticateForLoginOrLinking(
            activity, state, AuthAction.SECURITY_SETTINGS,
            "Turn off passkey", "Confirm your identity to change your passkey settings.",
        ).getOrThrow()
        withContext(NonCancellable) {
            // A failed save must never strand a locked account without its required key.
            controller.setPasskeyAuthConfig(false).getOrThrow()
            try {
                deleteHardwarePasskey(account)
            } catch (e: Exception) {
                throw AuthError("Passkey turned off, but this phone couldn’t delete the saved key.")
            }
        }
    }
}

internal suspend fun authenticateForLoginOrLinking(
    activity: MainActivity,
    state: HaydnAppState,
    action: AuthAction,
    actionTitle: String,
    actionSubtitle: String,
): Result<Unit> = authResult("Couldn’t confirm your identity. Try again.") {
    val generation = activity.authSession.generation
    when (checkNotNull(AuthRequirementPolicy.requiredStep(action, state))) {
        AuthStep.SCREEN_LOCK -> confirmScreenLock(activity, actionTitle, actionSubtitle)
        AuthStep.PASSKEY -> verifyHardwarePasskey(
            activity, state.meAccountIdHex, state.passkeyPublicKeyHex, actionTitle, actionSubtitle,
        ).getOrThrow()
    }
    activity.lifecycle.withResumed {
        check(generation == activity.authSession.generation)
        check(state.sameAuthAs(HaydnAppControllerHolder.get(activity).state.value))
    }
}
