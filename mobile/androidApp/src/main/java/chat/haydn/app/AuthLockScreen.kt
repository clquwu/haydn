package chat.haydn.app

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.withResumed
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnBetaController
import chat.haydn.ui.haydn.HaydnLogo
import chat.haydn.ui.haydn.HaydnTheme

/** Activity memory only. Neither saved instance state nor a deep link can grant access. */
internal class AuthSession : ViewModel() {
    var unlockedAccount by mutableStateOf<String?>(null)
        private set
    var generation by mutableIntStateOf(0)
        private set
    /** The last step of setting up an account asks once whether Haydn should be locked too. Not saved, so it never comes back. */
    var offersLock by mutableStateOf(false)
        private set
    private var stoppedAt: Long? = null

    fun requiresUnlock(state: HaydnAppState) =
        AuthRequirementPolicy.requiresAppLock(state) && unlockedAccount != state.meAccountIdHex

    fun requiresSecureWindow(state: HaydnAppState, sensitiveScreen: Boolean) =
        sensitiveScreen || requiresUnlock(state)

    fun unlock(account: String) {
        unlockedAccount = account
    }

    /** An account was just made or restored. */
    fun setupDone(state: HaydnAppState, hasScreenLock: Boolean) {
        offersLock = hasScreenLock && state.isOnboarded && !state.appLockEnabled
    }

    fun declineLock() {
        offersLock = false
    }

    /** [confirm] asks who is there, once. If it throws, nothing changes. */
    suspend fun changeLock(account: String, enable: Boolean, confirm: suspend () -> Unit, save: suspend (Boolean) -> Result<Unit>) {
        confirm()
        // This check covers the current session, even if the state flow updates before the save returns.
        if (enable) unlock(account)
        save(enable).getOrThrow()
        offersLock = false
    }

    fun stop(now: Long) {
        stoppedAt = now
    }

    fun start(now: Long) {
        val since = stoppedAt ?: return
        stoppedAt = null
        if (now - since > 30_000L) {
            unlockedAccount = null
            generation++
        }
    }
}

@Composable
internal fun HaydnAuthLockScreen(
    activity: MainActivity,
    state: HaydnAppState,
    controller: HaydnBetaController,
    onUnlocked: () -> Unit,
) {
    var attempt by remember { mutableIntStateOf(0) }
    var failure by remember { mutableStateOf<AuthError?>(null) }
    var wordsInstead by remember { mutableStateOf(false) }
    val description = if (state.passkeyEnabled) {
        "Use your fingerprint to open Haydn."
    } else {
        "Use your fingerprint, PIN, pattern or password to open Haydn."
    }
    LaunchedEffect(attempt) {
        activity.lifecycle.withResumed { }
        authenticateForLoginOrLinking(activity, state, AuthAction.APP_OPEN, "Unlock Haydn", description)
            .onSuccess { onUnlocked() }
            .onFailure { failure = it as? AuthError ?: AuthError("Couldn’t unlock Haydn. Try again.") }
    }

    HaydnTheme {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
            ) {
                HaydnLogo()
                Text(
                    "Haydn is locked", Modifier.semantics { heading() },
                    style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center,
                )
                Text(
                    description, Modifier.widthIn(max = 400.dp), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                InlineFeedback(failure?.userMessage, isError = true, centered = true)
                val control = Modifier.widthIn(max = 400.dp).then(SheetControl)
                Button(
                    onClick = {
                        failure = null
                        attempt++
                    },
                    modifier = control,
                    enabled = failure != null,
                ) {
                    Text("Unlock Haydn", textAlign = TextAlign.Center)
                }
                if (failure?.passkeyLost == true || (wordsInstead && state.passkeyEnabled)) {
                    Column(
                        Modifier.widthIn(max = 400.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) { LostPasskey(controller, onCancel = { wordsInstead = false; failure = AuthError("Haydn stays locked. Try again.") }) }
                } else if (AuthRequirementPolicy.offersWords(state, failure)) {
                    OutlinedButton({ wordsInstead = true }, control) { Text("Use my 24 words instead", textAlign = TextAlign.Center) }
                }
                if (failure?.offerSettings == true) {
                    OutlinedButton(
                        onClick = {
                            if (!openSecuritySettings(activity)) {
                                failure = AuthError("Open Security in your phone’s settings to set up a screen lock.", true)
                            }
                        },
                        modifier = control,
                    ) { Text("Open security settings", textAlign = TextAlign.Center) }
                }
            }
        }
    }
}
