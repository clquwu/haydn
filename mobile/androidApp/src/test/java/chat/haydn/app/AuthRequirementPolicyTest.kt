package chat.haydn.app

import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.StorageInitState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec

class AuthRequirementPolicyTest {
    private val ready = HaydnAppState(
        meAccountIdHex = "account", isOnboarded = true, storageInitState = StorageInitState.READY,
    )

    @Test
    fun appOpenIsOptInEvenWithAPasskey() {
        assertFalse(ready.appLockEnabled)
        for (passkey in listOf(false, true)) {
            val off = ready.copy(passkeyEnabled = passkey)
            val on = off.copy(appLockEnabled = true)
            assertNull(AuthRequirementPolicy.requiredStep(AuthAction.APP_OPEN, off))
            assertEquals(if (passkey) AuthStep.PASSKEY else AuthStep.SCREEN_LOCK, AuthRequirementPolicy.requiredStep(AuthAction.APP_OPEN, on))
        }
    }

    @Test
    fun appLockOnlyAppliesToReadyOnboardedAccounts() {
        for (storage in StorageInitState.entries) {
            for (onboarded in listOf(false, true)) {
                val state = ready.copy(appLockEnabled = true, storageInitState = storage, isOnboarded = onboarded)
                val expected = onboarded && storage == StorageInitState.READY
                assertEquals(expected, AuthSession().requiresUnlock(state))
                assertEquals(expected, AuthRequirementPolicy.requiredStep(AuthAction.APP_OPEN, state) != null)
            }
        }
    }

    @Test
    fun sensitiveActionsAlwaysAskOnceAndOnlyForThePasskeyWhenThereIsOne() {
        val actions = listOf(
            AuthAction.LINK_DEVICE, AuthAction.RECOVERY_WORDS,
            AuthAction.BACKUP_ACCESS, AuthAction.SECURITY_SETTINGS,
        )
        // Nothing else asks. A phone without a screen lock couldn't restore an account otherwise.
        assertEquals(AuthAction.entries - AuthAction.APP_OPEN, actions)
        val fresh = HaydnAppState(storageInitState = StorageInitState.FRESH)
        for (action in actions) {
            for (state in listOf(ready, ready.copy(appLockEnabled = true), fresh)) {
                assertEquals(action.name, AuthStep.SCREEN_LOCK, AuthRequirementPolicy.requiredStep(action, state))
                assertEquals(action.name, AuthStep.PASSKEY, AuthRequirementPolicy.requiredStep(action, state.copy(passkeyEnabled = true)))
            }
        }
    }

    @Test
    fun legacyPinAllowsPromptEvenWithoutFingerprintHardwareOrEnrollment() {
        for (status in listOf(BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE, BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED)) {
            assertNull(AuthRequirementPolicy.identityCheckError(status, legacyDeviceSecure = true))
            val error = requireNotNull(AuthRequirementPolicy.identityCheckError(status, legacyDeviceSecure = false))
            assertTrue(error.offerSettings)
            assertEquals("Set up a fingerprint or PIN in your phone’s security settings, then try again.", error.userMessage)
        }
    }

    @Test
    fun combinedScreenLockCheckDistinguishesAvailabilityFromTemporaryFailure() {
        assertNull(AuthRequirementPolicy.identityCheckError(BiometricManager.BIOMETRIC_SUCCESS, false))
        assertNull(AuthRequirementPolicy.identityCheckError(BiometricManager.BIOMETRIC_STATUS_UNKNOWN, false))
        val error = requireNotNull(AuthRequirementPolicy.identityCheckError(BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE, false))
        assertFalse(error.offerSettings)
    }

    @Test
    fun promptOffersSettingsOnlyForMissingBiometricsOrDeviceCredential() {
        assertTrue(AuthRequirementPolicy.promptError(BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL).offerSettings)
        assertTrue(AuthRequirementPolicy.promptError(BiometricPrompt.ERROR_NO_BIOMETRICS).offerSettings)
        assertTrue(AuthRequirementPolicy.promptError(BiometricPrompt.ERROR_HW_NOT_PRESENT).offerSettings)
        assertFalse(AuthRequirementPolicy.promptError(BiometricPrompt.ERROR_HW_UNAVAILABLE).offerSettings)
        assertFalse(AuthRequirementPolicy.promptError(BiometricPrompt.ERROR_LOCKOUT).offerSettings)
        assertFalse(AuthRequirementPolicy.promptError(BiometricPrompt.ERROR_USER_CANCELED).offerSettings)
        assertFalse(AuthRequirementPolicy.promptError(BiometricPrompt.ERROR_TIMEOUT).offerSettings)
    }

    @Test
    fun tooManyWrongFingersSayWhatToDo() {
        val short = AuthRequirementPolicy.promptError(BiometricPrompt.ERROR_LOCKOUT).userMessage
        val long = AuthRequirementPolicy.promptError(BiometricPrompt.ERROR_LOCKOUT_PERMANENT).userMessage
        assertTrue(short, "30 seconds" in short)
        assertTrue(long, "unlock it with your PIN" in long)
    }

    @Test
    fun returningToAnOrdinaryScreenClearsSecureFlagUnlessLocked() {
        val session = AuthSession()
        val locked = ready.copy(appLockEnabled = true)
        session.stop(10)
        session.start(30_011)
        assertFalse(session.requiresSecureWindow(ready, sensitiveScreen = false))
        assertTrue(session.requiresSecureWindow(ready, sensitiveScreen = true))
        assertTrue(session.requiresSecureWindow(locked, sensitiveScreen = false))
        session.unlock(locked.meAccountIdHex)
        assertFalse(session.requiresSecureWindow(locked, sensitiveScreen = false))
        assertTrue(session.requiresSecureWindow(locked, sensitiveScreen = true))
    }

    @Test
    fun coldStartAndLongBackgroundOnlyLockWhenEnabled() {
        val session = AuthSession()
        val locked = ready.copy(appLockEnabled = true)
        session.start(100)
        assertFalse(session.requiresUnlock(ready))
        assertTrue(session.requiresUnlock(locked))
        assertNull(session.unlockedAccount)
        session.unlock("account")
        session.stop(500)
        session.start(30_500)
        assertFalse(session.requiresUnlock(locked))
        assertTrue(session.requiresUnlock(locked.copy(meAccountIdHex = "different")))
        assertEquals("account", session.unlockedAccount)
        assertEquals(0, session.generation)
        session.stop(32_000)
        session.start(62_001)
        assertFalse(session.requiresUnlock(ready))
        assertTrue(session.requiresUnlock(locked))
        assertNull(session.unlockedAccount)
        assertEquals(1, session.generation)
    }

    /** For a new account and for a restored one. */
    @Test
    fun theSetupOffersTheLockOnceAndOnlyWithAScreenLock() {
        val session = AuthSession()
        assertFalse(session.offersLock)
        session.setupDone(ready, hasScreenLock = false)
        assertFalse(session.offersLock)
        session.setupDone(HaydnAppState(hasPendingRestore = true), hasScreenLock = true)
        assertFalse("the restore isn't finished", session.offersLock)
        session.setupDone(ready.copy(appLockEnabled = true), hasScreenLock = true)
        assertFalse(session.offersLock)
        session.setupDone(ready, hasScreenLock = true)
        assertTrue(session.offersLock)
        session.stop(0)
        session.start(60_000)
        assertTrue("still there after a look at another app", session.offersLock)
        session.declineLock()
        assertFalse(session.offersLock)
        assertFalse("whoever opens the app again starts with a new session", AuthSession().offersLock)
    }

    @Test
    fun takingTheLockAsksOnceAndCancellingChangesNothing() = runBlocking {
        val session = AuthSession()
        session.setupDone(ready, hasScreenLock = true)
        var asked = 0
        val saved = mutableListOf<Boolean>()
        val cancelled = runCatching {
            session.changeLock("account", true, { asked++; throw AuthError("Cancelled") }) { saved += it; Result.success(Unit) }
        }
        assertTrue(cancelled.exceptionOrNull() is AuthError)
        assertTrue("back to the step", session.offersLock)
        assertNull(session.unlockedAccount)
        val failed = runCatching { session.changeLock("account", true, { asked++ }) { Result.failure(java.io.IOException()) } }
        assertTrue(failed.isFailure && session.offersLock)

        asked = 0
        session.changeLock("account", true, { asked++ }) {
            assertFalse("it doesn't ask again while it saves", session.requiresUnlock(ready.copy(appLockEnabled = true)))
            saved += it
            Result.success(Unit)
        }
        assertEquals(listOf(true) to 1, saved to asked)
        assertFalse(session.offersLock)
        assertFalse(session.requiresUnlock(ready.copy(appLockEnabled = true)))
    }

    @Test
    fun changedAccountOrSecuritySettingsInvalidatePrompt() {
        val state = HaydnAppState(meAccountIdHex = "aa", passkeyEnabled = true, passkeyPublicKeyHex = "01")
        assertTrue(state.sameAuthAs(state.copy(relayConnected = true)))
        assertFalse(state.sameAuthAs(state.copy(meAccountIdHex = "bb")))
        assertFalse(state.sameAuthAs(state.copy(appLockEnabled = true)))
        assertFalse(state.sameAuthAs(state.copy(isOnboarded = true)))
        assertFalse(state.sameAuthAs(state.copy(storageInitState = StorageInitState.FRESH)))
        assertFalse(state.sameAuthAs(state.copy(passkeyEnabled = false)))
        assertFalse(state.sameAuthAs(state.copy(passkeyPublicKeyHex = "02")))
    }

    @Test
    fun signatureMustMatchBothStoredKeyAndFreshChallenge() {
        val generator = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        val pair = generator.generateKeyPair()
        val publicHex = pair.public.encoded.toHexString()
        val challenge = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val signed = Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private)
            update(challenge)
            sign()
        }
        assertTrue(verifyPasskeySignature(publicHex, challenge, signed))
        val otherKey = generator.generateKeyPair().public.encoded.toHexString()
        assertFalse(verifyPasskeySignature(otherKey, challenge, signed))
        challenge[0] = challenge[0].inc()
        assertFalse(verifyPasskeySignature(publicHex, challenge, signed))
    }

    @Test
    fun offersWordsAfterFailureWithPasskeyOnly() {
        val withPasskey = ready.copy(passkeyEnabled = true)
        val failure = AuthError("Couldn’t confirm your identity. Try again.")
        val lost = AuthError("Lost", passkeyLost = true)
        assertTrue(AuthRequirementPolicy.offersWords(withPasskey, failure))
        assertFalse(AuthRequirementPolicy.offersWords(ready, failure))
        assertFalse(AuthRequirementPolicy.offersWords(withPasskey, null))
        assertFalse(AuthRequirementPolicy.offersWords(withPasskey, lost))
    }
}
