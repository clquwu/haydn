@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.app

import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import chat.haydn.shared.ChatInput
import chat.haydn.shared.DisplayNamePolicy
import chat.haydn.shared.HandlePolicy
import chat.haydn.shared.InvitePreview
import chat.haydn.ui.haydn.HaydnLogo
import chat.haydn.ui.haydn.HaydnReveal
import chat.haydn.ui.haydn.HaydnTheme
import chat.haydn.ui.haydn.haydnFadeScale

/** A field that an imported backup fills in, unless the user wrote something else there. */
internal class ImportedField(private val initial: String = "") {
    val state = TextFieldState(initial)
    private var filledIn = initial

    /** With what the next backup says. Null if it says nothing, or if there is no backup any more. */
    fun fill(value: String?) {
        val now = state.text.toString().trim()
        if (now.isNotEmpty() && now != filledIn.trim()) return
        filledIn = value ?: initial
        state.setTextAndPlaceCursorAtEnd(filledIn)
    }
}

/**
 * Invitation-first Android Beta onboarding (`plan-stepup-codex.md` §2).
 * Audit M-03 hardened:
 * - Never saves 24-word restore input in `rememberSaveable` / SavedInstanceState.
 * - Triggers `FLAG_SECURE` whenever restore input is visible.
 * - Disables keyboard auto-correct on recovery words.
 */
@Composable
fun HaydnOnboardingScreen(
    initialInviteToken: String?,
    invitePreview: InvitePreview?,
    defaultRelayUrl: String,
    storageLockedOrCorrupted: Boolean,
    hasPendingRestore: Boolean = false,
    busy: Boolean,
    errorText: String?,
    onRetryUnlockStorage: () -> Unit,
    onRestoreVisibleChanged: (Boolean) -> Unit,
    onImportBackup: ImportBackup,
    onComplete: (
        name: String,
        restoreWords: List<String>?,
        editedRelayUrlOrNull: String?,
        inviteToken: String?,
        introText: String?,
        revokeOtherDevices: Boolean,
        publicUsername: String?,
    ) -> Unit,
) {
    val importedName = remember { ImportedField() }
    val displayName = importedName.state
    val username = remember { TextFieldState() }
    // Audit R2-L03: keep invite tokens & intro text RAM-only (NEVER persist in SavedInstanceState!)
    val inviteForm = remember(initialInviteToken) { JoinForm(initialInviteToken.orEmpty(), usual = "") }
    val inviteCode = inviteForm.input
    val introText = remember(inviteForm, inviteCode.text) { inviteForm.helloFor(ChatInput.classify(inviteCode.text.toString())) }
    // Audit Codex R10-H03: track whether user explicitly edited the full relay URL list so untouched
    // multi-operator restores preserve all configured operators verbatim!
    val importedServers = remember(defaultRelayUrl) { ImportedField(defaultRelayUrl) }
    val relayUrl = importedServers.state
    val relayEdited = relayUrl.text.toString().trim() != defaultRelayUrl.trim()
    var showRestore by remember { mutableStateOf(false) }
    val usernameInvalid = !showRestore && !HandlePolicy.isValidOptional(username.text.toString())
    // Audit M-03 & H-06: use remember (RAM-only), NEVER rememberSaveable for 24-word seed!
    val restoreWordsInput = remember { TextFieldState() }
    var importedWords by remember { mutableStateOf(false) }
    var importPending by remember { mutableStateOf(false) }
    var revokeOtherDevices by remember { mutableStateOf(true) }
    var showRelayAdvanced by rememberSaveable { mutableStateOf(false) }

    fun forgetBackup() {
        restoreWordsInput.clearText()
        importedWords = false
        importedName.fill(null)
        importedServers.fill(null)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { if (importedWords) forgetBackup() }
    ClearSecrets { restoreWordsInput.clearText() }

    HaydnTheme {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .safeDrawingPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // Audit R8-M19: bind invite preview strictly to the exact unmodified initial invite input!
                val activePreview = invitePreview?.takeIf {
                    !initialInviteToken.isNullOrBlank() && inviteCode.text.toString().trim() == initialInviteToken.trim()
                }
                val heading = if (activePreview != null) {
                    "Chat with ${activePreview.creatorDisplayName}"
                } else {
                    "Chat without a phone number."
                }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    HaydnLogo(64.dp)
                    Text(heading, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.headlineLarge)
                }
                Text(
                    if (activePreview != null) {
                        "A name alone doesn’t prove who sent the invite. Check with your friend before sharing anything sensitive. Until you save your recovery words, you’ll need this phone to get back in."
                    } else {
                        "Use an invite from a friend or create your own account. You can save your recovery words later."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                DisplayNameField(displayName, enabled = !busy)

                val motion = MaterialTheme.motionScheme
                AnimatedContent(
                    targetState = showRestore,
                    transitionSpec = { motion.haydnFadeScale() },
                    label = "Account setup",
                ) { restoring ->
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        if (restoring) {
                            // Keep FLAG_SECURE through the final frame of the outgoing restore form.
                            DisposableEffect(Unit) {
                                onRestoreVisibleChanged(true)
                                onDispose { onRestoreVisibleChanged(false) }
                            }
                            BackupRestoreEditor(
                                enabled = showRestore && !busy,
                                onImportBackup = onImportBackup,
                                onPendingChanged = { importPending = it },
                            ) { backup ->
                                restoreWordsInput.setTextAndPlaceCursorAtEnd(backup.words.joinToString(" "))
                                importedWords = true
                                importedServers.fill(backup.servers.joinToString(", ").ifEmpty { null })
                                importedName.fill(backup.displayName.trim().takeIf(DisplayNamePolicy::fits))
                            }
                            if (!importPending) {
                                SheetTextField(
                                    state = restoreWordsInput,
                                    enabled = showRestore && !busy,
                                    label = "24 recovery words, separated by spaces",
                                    minLines = 3,
                                    keyboardOptions = BackupKeyboard,
                                )
                            }
                            // Audit H-02: explicit lost-device revocation option during restore
                            SettingSwitchRow(
                                title = "Remove all other devices",
                                subtitle = if (revokeOtherDevices) {
                                    (if (BuildConfig.LINKED_BROWSER) "Your old phone and linked browsers lose access." else "Your old phone loses access.") +
                                        " Your contacts start a new chat with this phone."
                                } else {
                                    "Your contacts keep writing to your old phone. Those messages won’t arrive here. Only choose this if you still use it."
                                },
                                checked = revokeOtherDevices,
                                onCheckedChange = { revokeOtherDevices = it },
                                enabled = showRestore && !busy,
                            )
                        } else {
                            SheetTextField(
                                state = username,
                                label = "Username (optional)",
                                supportingText = {
                                    Text(
                                        if (usernameInvalid) HandlePolicy.FORMAT_ERROR
                                        else "This will be public. Anyone who types your exact username can request a chat.",
                                    )
                                },
                                isError = usernameInvalid,
                                enabled = !busy,
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                            )
                            // Audit R7-M23: allow pasting a full pinned invite link directly during onboarding!
                            SheetTextField(
                                state = inviteCode,
                                label = "Invite link (optional)",
                                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                                supportingText = { Text("Paste a link from a friend, or leave blank to start fresh") },
                                singleLine = true,
                            )
                            if (inviteCode.text.isNotBlank() || activePreview != null) {
                                SheetTextField(
                                    state = introText,
                                    inputTransformation = IntroLimit,
                                    label = "Say hello",
                                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                                )
                            }
                        }
                    }
                }

                // Audit H-07 / Neon R7 Info #3: protect existing storage & resume pending restore cleanly!
                if ((storageLockedOrCorrupted || hasPendingRestore) && !showRestore) {
                    Button(
                        onClick = onRetryUnlockStorage,
                        enabled = !busy,
                        modifier = SheetControl,
                    ) {
                        Text(
                            if (hasPendingRestore && !storageLockedOrCorrupted) {
                                "Resume account setup"
                            } else {
                                "Try opening my account again"
                            },
                        )
                    }
                }

                if (errorText != null) {
                    Text(
                        errorText,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                Button(
                    onClick = {
                        val words = if (showRestore) {
                            RecoveryWord.findAll(restoreWordsInput.text).map { it.value }.toList()
                        } else null
                        // They stay in the form until the account is there. Nobody wants to write them twice.
                        onComplete(
                            displayName.text.toString().trim(),
                            words,
                            if (relayEdited) relayUrl.text.toString() else null,
                            // A restore sends nothing from the other form. An opened invite comes up again afterwards.
                            if (showRestore) null else inviteCode.text.toString().ifBlank { null },
                            if (showRestore) null else introText.text.toString().ifBlank { null },
                            showRestore && revokeOtherDevices,
                            if (showRestore) null else username.text.toString().trim().ifBlank { null },
                        )
                    },
                    // Audit R8-H04: refuse unrelated fresh Continue while a pending restore transaction is unresolved!
                    enabled = !busy && displayName.text.isNotBlank() && !usernameInvalid &&
                        (!showRestore || (!importPending && restoreWordsInput.text.isNotBlank())) &&
                        ((!storageLockedOrCorrupted && !hasPendingRestore) || showRestore),
                    modifier = SheetControl,
                ) {
                    Text(
                        when {
                            busy -> if (showRestore) "Restoring your account…" else "Setting up your account…"
                            showRestore -> "Restore Haydn account"
                            inviteCode.text.isNotBlank() -> "Continue & send hello"
                            else -> "Continue"
                        },
                    )
                }

                OutlinedButton(
                    onClick = {
                        if (showRestore) forgetBackup()
                        showRestore = !showRestore
                    },
                    enabled = !busy && !importPending,
                    modifier = SheetControl,
                ) {
                    Text(if (showRestore) "Create account" else "Restore with 24 words or a backup file")
                }
                TextButton(
                    onClick = { showRelayAdvanced = !showRelayAdvanced },
                    modifier = SheetControl
                        .semantics { stateDescription = if (showRelayAdvanced) "Expanded" else "Collapsed" },
                ) {
                    val muted = MaterialTheme.colorScheme.onSurfaceVariant
                    Text("Advanced network settings", color = muted, modifier = Modifier.weight(1f, fill = false))
                    ExpandChevron(showRelayAdvanced)
                }
                HaydnReveal(showRelayAdvanced) {
                    SheetTextField(
                        state = relayUrl,
                        label = "Server addresses (comma-separated)",
                        singleLine = true,
                    )
                }
            }
        }
    }
}
