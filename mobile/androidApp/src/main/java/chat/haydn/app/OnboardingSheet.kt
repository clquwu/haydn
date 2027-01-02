@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.app

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AddAPhoto
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import chat.haydn.shared.ChatInput
import chat.haydn.shared.DisplayNamePolicy
import chat.haydn.shared.HandlePolicy
import chat.haydn.shared.HaydnErrorCopy
import chat.haydn.shared.InvitePreview
import chat.haydn.shared.MOST_ICON_PIXELS
import chat.haydn.shared.decodePhoto
import chat.haydn.shared.profilePicture
import chat.haydn.ui.haydn.HaydnLogo
import chat.haydn.ui.haydn.HaydnReveal
import chat.haydn.ui.haydn.HaydnTheme
import chat.haydn.ui.haydn.haydnHorizontalSlide
import java.util.concurrent.atomic.AtomicInteger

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

/** One question at a time. [progress] is how much of its way is done. */
internal enum class SetupStep(val progress: Float, val restoring: Boolean = false) {
    Welcome(0f),
    Name(1 / 4f), Username(2 / 4f), Invite(3 / 4f),
    Words(1 / 3f, restoring = true), Finish(2 / 3f, restoring = true),
    /** The account is there already, so nothing leads back from here. */
    Lock(1f);

    val before: SetupStep?
        get() = when (this) {
            Welcome, Lock -> null
            Name, Words -> Welcome
            Username -> Name
            Invite -> Username
            Finish -> Words
        }
}

/**
 * Setting up an account, or getting one back (`plan-stepup-codex.md` §2).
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
    proxy: String,
    onProxy: suspend (String) -> Unit,
    /** Haydn's own Space, or empty. */
    haydnSpace: String,
    storageLockedOrCorrupted: Boolean,
    /** The account is whole, but its keys only open after the next PIN or fingerprint. */
    waitsForUnlock: Boolean,
    /** Only then may somebody start over. */
    accountLost: Boolean,
    hasPendingRestore: Boolean = false,
    busy: Boolean,
    errorText: String?,
    screenLockMissing: Boolean,
    onSetUpScreenLock: () -> Unit,
    onRetryUnlockStorage: () -> Unit,
    onStartOver: () -> Unit,
    onRestoreVisibleChanged: (Boolean) -> Unit,
    onImportBackup: ImportBackup,
    /** Runs while a new account is being set up and Haydn is open. */
    onPrepare: suspend () -> Unit = {},
    onStopPreparing: () -> Unit = {},
    /** The account is there. Only the question about a lock for Haydn is left. */
    offersLock: Boolean = false,
    onUseLock: suspend () -> Unit = {},
    onDeclineLock: () -> Unit = {},
    onComplete: (
        name: String,
        restoreWords: List<String>?,
        editedRelayUrlOrNull: String?,
        inviteToken: String?,
        introText: String?,
        revokeOtherDevices: Boolean,
        publicUsername: String?,
        spaceToJoin: String?,
        profilePicture: ByteArray?,
    ) -> Unit,
) {
    val importedName = remember { ImportedField() }
    val displayName = importedName.state
    val username = remember { TextFieldState() }
    var chosenPicture by remember { mutableStateOf<ByteArray?>(null) }
    val pictureAction = rememberEditorAction()
    val pickPicture = rememberPicturePicker(pictureAction, ::profilePicture) { chosenPicture = it }
    val chosenPreview = remember(chosenPicture) {
        chosenPicture?.let { decodePhoto(it, side = 256, mostPixels = MOST_ICON_PIXELS, isOwn = true)?.asImageBitmap() }
    }
    // Audit R2-L03: keep invite tokens & intro text RAM-only (NEVER persist in SavedInstanceState!)
    val inviteForm = remember(initialInviteToken) { JoinForm(initialInviteToken.orEmpty(), usual = "") }
    val inviteCode = inviteForm.input
    val introText = remember(inviteForm, inviteCode.text) { inviteForm.helloFor(ChatInput.classify(inviteCode.text.toString())) }
    // Audit Codex R10-H03: track whether user explicitly edited the full relay URL list so untouched
    // multi-operator restores preserve all configured operators verbatim!
    val importedServers = remember(defaultRelayUrl) { ImportedField(defaultRelayUrl) }
    val relayUrl = importedServers.state
    val relayEdited = relayUrl.text.toString().trim() != defaultRelayUrl.trim()
    var chosen by remember { mutableStateOf(SetupStep.Welcome) }
    val step = if (offersLock) SetupStep.Lock else chosen
    val locking = rememberEditorAction()
    val restoring = step.restoring
    val usernameInvalid = !HandlePolicy.isValidOptional(username.text.toString())
    // Audit M-03 & H-06: use remember (RAM-only), NEVER rememberSaveable for 24-word seed!
    val restoreWordsInput = remember { TextFieldState() }
    var importedWords by remember { mutableStateOf(false) }
    var importPending by remember { mutableStateOf(false) }
    var revokeOtherDevices by remember { mutableStateOf(true) }
    var joinsHaydnSpace by remember { mutableStateOf(true) }
    var showNetwork by remember { mutableStateOf(false) }
    val proxyField = remember(showNetwork) { TextFieldState(proxy) }
    val input = remember(proxyField.text) { NetworkPrivacyInput(proxyField.text.toString()) }
    val saving = rememberEditorAction()

    fun forgetBackup() {
        restoreWordsInput.clearText()
        importedWords = false
        importedName.fill(null)
        importedServers.fill(null)
    }

    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { if (importedWords) forgetBackup() }
    ClearSecrets { restoreWordsInput.clearText() }

    // The words were forgotten meanwhile, and without them there is nothing to finish.
    LaunchedEffect(step, restoreWordsInput.text.isEmpty(), busy) {
        if (step == SetupStep.Finish && !busy && restoreWordsInput.text.isEmpty()) chosen = SetupStep.Words
    }
    LaunchedEffect(offersLock) { if (offersLock) restoreWordsInput.clearText() }
    // Audit R8-M19: bind invite preview strictly to the exact unmodified initial invite input!
    val activePreview = invitePreview?.takeIf {
        !initialInviteToken.isNullOrBlank() && inviteCode.text.toString().trim() == initialInviteToken.trim()
    }
    // Audit R8-H04: refuse unrelated fresh Continue while a pending restore transaction is unresolved!
    val blocked = storageLockedOrCorrupted || waitsForUnlock || hasPendingRestore
    // Trying again never helps then.
    val tooOld = storageLockedOrCorrupted && errorText == HaydnErrorCopy.OLD_ACCOUNT
    val wordCount = RecoveryWord.findAll(restoreWordsInput.text).count()
    val ready = when (step) {
        SetupStep.Welcome -> !blocked
        SetupStep.Name -> displayName.text.isNotBlank() && !pictureAction.busy
        SetupStep.Username -> !usernameInvalid
        SetupStep.Invite -> !blocked && !usernameInvalid && displayName.text.isNotBlank()
        SetupStep.Words -> !importPending && wordCount == 24
        SetupStep.Finish -> displayName.text.isNotBlank() && restoreWordsInput.text.isNotBlank()
        SetupStep.Lock -> false
    } && !busy

    fun finish() {
        // They stay in the form until the account is there. Nobody wants to write them twice.
        onComplete(
            displayName.text.toString().trim(),
            if (restoring) RecoveryWord.findAll(restoreWordsInput.text).map { it.value }.toList() else null,
            if (relayEdited) relayUrl.text.toString() else null,
            // A restore sends nothing from the other form. An opened invite comes up again afterwards.
            if (restoring) null else inviteCode.text.toString().ifBlank { null },
            if (restoring) null else introText.text.toString().ifBlank { null },
            restoring && revokeOtherDevices,
            if (restoring) null else username.text.toString().trim().ifBlank { null },
            haydnSpace.takeIf { !restoring && joinsHaydnSpace && it.isNotEmpty() },
            if (restoring) null else chosenPicture,
        )
    }

    fun goOn() {
        if (!ready) return
        when (step) {
            SetupStep.Welcome -> chosen = SetupStep.Name
            SetupStep.Name -> chosen = SetupStep.Username
            SetupStep.Username -> chosen = SetupStep.Invite
            SetupStep.Words -> chosen = SetupStep.Finish
            SetupStep.Invite, SetupStep.Finish -> finish()
            SetupStep.Lock -> Unit
        }
    }

    fun goBack() {
        if (step == SetupStep.Lock && !locking.busy) onDeclineLock()
        val before = step.before ?: return
        if (busy) return
        if (step == SetupStep.Words) forgetBackup()
        chosen = before
    }
    BackHandler(enabled = step != SetupStep.Welcome) { goBack() }

    if (!blocked && step in listOf(SetupStep.Name, SetupStep.Username, SetupStep.Invite)) {
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        LaunchedEffect(lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { onPrepare() } }
        DisposableEffect(Unit) { onDispose(onStopPreparing) }
    }

    // Keep FLAG_SECURE through the final frame of the outgoing restore form.
    val restoreSteps = remember { AtomicInteger() }

    HaydnTheme {
        val motion = MaterialTheme.motionScheme
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding()) {
                // The buttons are at the bottom, or below the rest when the keyboard or large text needs the space.
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = maxHeight).padding(horizontal = 24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    SetupTopBar(step, enabled = !busy, onBack = ::goBack, onNetwork = { showNetwork = true })
                    Column(
                        Modifier.widthIn(max = 440.dp).fillMaxWidth().padding(vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        SetupLogo(step, busy)
                        AnimatedContent(
                            targetState = step,
                            transitionSpec = {
                                motion.haydnHorizontalSlide(if (targetState == SetupStep.Lock || targetState.before == initialState) 1 else -1)
                            },
                            label = "Account setup",
                        ) { shown ->
                            val current = shown == step && !busy
                            if (shown.restoring) DisposableEffect(Unit) {
                                if (restoreSteps.incrementAndGet() == 1) onRestoreVisibleChanged(true)
                                onDispose { if (restoreSteps.decrementAndGet() == 0) onRestoreVisibleChanged(false) }
                            }
                            Column(
                                Modifier.fillMaxWidth().padding(top = 24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(16.dp),
                            ) {
                                val who = activePreview?.creatorDisplayName
                                when (shown) {
                                    SetupStep.Welcome -> {
                                        when {
                                            who != null -> SetupTitle("Chat with $who", "$who invited you to Haydn. All you need is a name.", large = true)
                                            // Its server isn't known yet, so neither is who made it.
                                            inviteCode.text.isNotBlank() ->
                                                SetupTitle("You’re invited", "Create an account to say hello. All you need is a name.", large = true)
                                            else -> SetupTitle("Chat without a phone number.", "No number, no email. All you need is a name.", large = true)
                                        }
                                        Text(BETA_NOTE, color = muted, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                                    }
                                    SetupStep.Name -> {
                                        SetupTitle("What’s your name?", "A first name or nickname is enough.")
                                        Column(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalAlignment = Alignment.CenterHorizontally,
                                            verticalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(88.dp)
                                                    .clip(CircleShape)
                                                    .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                                                    .clearAndSetSemantics {}
                                                    .clickable(role = Role.Button, enabled = current && !pictureAction.busy) { pickPicture() },
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                if (chosenPreview != null) {
                                                    Image(
                                                        bitmap = chosenPreview,
                                                        contentDescription = null,
                                                        contentScale = ContentScale.Crop,
                                                        modifier = Modifier.fillMaxSize(),
                                                    )
                                                } else {
                                                    Icon(
                                                        Icons.Rounded.AddAPhoto,
                                                        contentDescription = null,
                                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        modifier = Modifier.size(32.dp),
                                                    )
                                                }
                                            }
                                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                TextButton(onClick = pickPicture, enabled = current && !pictureAction.busy) {
                                                    Text(if (chosenPicture != null) "Change photo" else "Add photo (optional)")
                                                }
                                                if (chosenPicture != null) {
                                                    TextButton(onClick = { chosenPicture = null }, enabled = current && !pictureAction.busy) {
                                                        Text("Remove")
                                                    }
                                                }
                                            }
                                            pictureAction.Feedback()
                                        }
                                        DisplayNameField(displayName, enabled = current, onNext = ::goOn)
                                    }
                                    SetupStep.Username -> {
                                        SetupTitle("Choose a username", "It’s optional and public. Anyone who types it exactly can ask to chat with you.")
                                        SheetTextField(
                                            state = username,
                                            label = "Username (optional)",
                                            supportingText = if (usernameInvalid) ({ Text(HandlePolicy.FORMAT_ERROR) }) else null,
                                            isError = usernameInvalid,
                                            enabled = current,
                                            singleLine = true,
                                            keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                                            onNext = ::goOn,
                                        )
                                    }
                                    SetupStep.Invite -> {
                                        if (who != null) {
                                            SetupTitle(
                                                "Say hello to $who",
                                                "A name alone doesn’t prove who sent the invite. Check with your friend before sharing anything sensitive.",
                                            )
                                        } else {
                                            SetupTitle("Got an invite?", "Paste a friend’s link to say hello. Without one, you can invite people later.")
                                            // Audit R7-M23: allow pasting a full pinned invite link directly during onboarding!
                                            SheetTextField(
                                                state = inviteCode,
                                                label = "Invite link (optional)",
                                                enabled = current,
                                                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
                                                singleLine = true,
                                            )
                                        }
                                        HaydnReveal(inviteCode.text.isNotBlank()) {
                                            SheetTextField(
                                                state = introText,
                                                inputTransformation = IntroLimit,
                                                label = "Say hello",
                                                enabled = current,
                                                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                                            )
                                        }
                                        if (who != null) TextButton({ inviteCode.clearText() }, Modifier.heightIn(min = 48.dp), enabled = current) {
                                            Text("Don’t use this invite")
                                        }
                                        if (haydnSpace.isNotEmpty()) SettingSwitchRow(
                                            title = "Join the Haydn Space",
                                            subtitle = "News and help. Haydn joins it for you within a few hours. Members see your name. Its server sees your IP address and an account made only for this Space.",
                                            checked = joinsHaydnSpace,
                                            onCheckedChange = { joinsHaydnSpace = it },
                                            enabled = current,
                                        )
                                    }
                                    SetupStep.Words -> {
                                        SetupTitle("Welcome back", "Import your backup file, or type your 24 recovery words.")
                                        BackupRestoreEditor(
                                            enabled = current,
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
                                                enabled = current,
                                                label = "24 recovery words, separated by spaces",
                                                minLines = 3,
                                                keyboardOptions = BackupKeyboard,
                                                supportingText = { Text("$wordCount of 24 words") },
                                            )
                                        }
                                    }
                                    SetupStep.Finish -> {
                                        SetupTitle("Almost there", "Your account comes back to this phone. Your messages follow if they were backed up.")
                                        DisplayNameField(displayName, enabled = current)
                                        // Audit H-02: explicit lost-device revocation option during restore
                                        SettingSwitchRow(
                                            title = "Remove all other devices",
                                            subtitle = if (revokeOtherDevices) {
                                                (if (BuildConfig.LINKED_BROWSER) "Your old phone and linked browsers lose access." else "Your old phone loses access.") +
                                                    " Your chats go on here, each within some hours or when you open it."
                                            } else {
                                                "Your contacts keep writing to your old phone. Those messages won’t arrive here. Only choose this if you still use it."
                                            },
                                            checked = revokeOtherDevices,
                                            onCheckedChange = { revokeOtherDevices = it },
                                            enabled = current,
                                        )
                                    }
                                    SetupStep.Lock -> {
                                        SetupTitle("Lock Haydn too?", "Somebody with your unlocked phone can’t open your chats without your fingerprint or PIN.")
                                        Text(
                                            "Haydn asks when you open it, or come back after more than 30 seconds. Alerts won’t show who wrote or what.",
                                            color = muted, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    Column(
                        Modifier.widthIn(max = 440.dp).fillMaxWidth().padding(bottom = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        InlineFeedback(
                            when {
                                step == SetupStep.Lock -> null
                                screenLockMissing -> if (storageLockedOrCorrupted) HaydnErrorCopy.KEY_ERASED else HaydnErrorCopy.NEEDS_SCREEN_LOCK
                                step == SetupStep.Name || step == SetupStep.Username -> null
                                else -> errorText
                            },
                            isError = !waitsForUnlock && (!screenLockMissing || storageLockedOrCorrupted), centered = true,
                        )
                        if (step == SetupStep.Invite) Text(
                            "Next, save your recovery words in “You”. Until then, this phone is the only way into your account.",
                            Modifier.padding(bottom = 8.dp), color = muted, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                        )
                        // Audit H-07 / Neon R7 Info #3: protect existing storage & resume pending restore cleanly!
                        if (step == SetupStep.Lock) {
                            locking.Feedback(centered = true)
                            Text(
                                "You can change this in the settings.",
                                Modifier.padding(bottom = 8.dp), color = muted, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                            )
                            Button({
                                locking.run("Confirm your identity…", "Couldn’t turn on the lock. Try again.") {
                                    onUseLock()
                                    null
                                }
                            }, SetupControl, enabled = !locking.busy) { Text("Use fingerprint or PIN") }
                            OutlinedButton(onDeclineLock, SetupControl, enabled = !locking.busy) { Text("Not now") }
                        } else if (screenLockMissing) Button(onSetUpScreenLock, SetupControl, enabled = !busy) {
                            Text("Set up screen lock")
                        } else if (tooOld && step == SetupStep.Welcome) Button({ chosen = SetupStep.Words }, SetupControl, enabled = !busy) {
                            Text("Restore with my 24 words")
                        } else if (blocked && !restoring) Button(onRetryUnlockStorage, SetupControl, enabled = !busy) {
                            Text(if (hasPendingRestore && !storageLockedOrCorrupted) "Resume account setup" else "Try opening my account again")
                        } else Button(::goOn, SetupControl, enabled = ready) {
                            Text(
                                when {
                                    busy -> if (restoring) "Restoring your account…" else "Setting up your account…"
                                    step == SetupStep.Welcome -> "Create account"
                                    step == SetupStep.Username && username.text.isBlank() -> "Skip"
                                    step == SetupStep.Invite -> if (inviteCode.text.isNotBlank()) "Finish & send hello" else "Finish"
                                    step == SetupStep.Finish -> "Restore Haydn account"
                                    else -> "Continue"
                                },
                            )
                        }
                        if (step == SetupStep.Welcome && !tooOld && !waitsForUnlock) TextButton({ chosen = SetupStep.Words }, SetupControl, enabled = !busy) {
                            Text("I already have an account")
                        }
                        if (step == SetupStep.Welcome && accountLost && !screenLockMissing) StartOver(enabled = !busy, onStartOver)
                    }
                }
            }
        }
        if (showNetwork) EditorSheet("Network settings", busy = saving.busy, onDismiss = { showNetwork = false }) {
            Text("Haydn uses these servers for your account. Only use others if you trust whoever runs them. A server that we didn’t check can’t read your private chats. But it may keep a record of your IP address, of when you write, and of how much, and it can lose or hold back messages.", color = muted, style = MaterialTheme.typography.bodyMedium)
            SheetTextField(
                state = relayUrl,
                label = "Server addresses (comma-separated)",
                singleLine = true,
                enabled = !saving.busy,
                keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Uri),
            )
            ProxyField(proxyField, input, enabled = !saving.busy)
            saving.Feedback()
            Button({
                saving.run("Saving…", "Couldn’t save network settings. Check the address and try again.") {
                    onProxy(input.socks)
                    showNetwork = false
                    null
                }
            }, SheetControl, enabled = !input.invalidProxy && !saving.busy) { Text("Done") }
        }
    }
}

/** For somebody whose key is gone and who has no recovery words. */
@Composable
private fun StartOver(enabled: Boolean, confirmed: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    val danger = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)
    TextButton({ asking = true }, SetupControl, enabled = enabled, colors = danger) { Text("Start over") }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Start over with a new account?") },
        text = {
            Text(
                "This erases your old account and its chats from this phone. Without your 24 recovery words you can’t get it back. " +
                    "Your contacts have to add you again.",
            )
        },
        confirmButton = {
            TextButton({ asking = false; confirmed() }, Modifier.heightIn(min = 48.dp), colors = danger) { Text("Erase and start over") }
        },
        dismissButton = { TextButton({ asking = false }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}

/** True until an outside expert has checked it, see AGENTS.md. Then this goes from here, the settings and the documents. */
internal const val BETA_NOTE = "Haydn is a beta. No outside expert has checked its encryption yet."

private val SetupControl = Modifier.fillMaxWidth().heightIn(min = 56.dp)

@Composable
private fun SetupTopBar(step: SetupStep, enabled: Boolean, onBack: () -> Unit, onNetwork: () -> Unit) {
    val progress by animateFloatAsState(step.progress, MaterialTheme.motionScheme.slowSpatialSpec(), label = "Setup progress")
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val first = step == SetupStep.Welcome
        val last = step == SetupStep.Lock
        if (first || last) Spacer(Modifier.size(48.dp))
        else IconButton(onBack, Modifier.size(48.dp), enabled = enabled) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back") }
        Box(Modifier.weight(1f)) {
            if (!first) LinearWavyProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        }
        if (last) Spacer(Modifier.size(48.dp))
        else IconButton(onNetwork, Modifier.size(48.dp), enabled = enabled) {
            Icon(Icons.Rounded.Dns, "Network settings", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Large on the first screen. Each step turns what is behind it a little further, and it keeps turning while the account is made. */
@Composable
private fun SetupLogo(step: SetupStep, busy: Boolean) {
    val motion = MaterialTheme.motionScheme
    val size by animateDpAsState(if (step == SetupStep.Welcome) 136.dp else 76.dp, motion.defaultSpatialSpec(), label = "Logo size")
    val turned by animateFloatAsState(step.progress * 180f, motion.slowSpatialSpec(), label = "Logo turn")
    val arrival = remember { Animatable(0.6f) }
    LaunchedEffect(Unit) { arrival.animateTo(1f, motion.slowSpatialSpec()) }
    val working = if (!busy) 0f else rememberInfiniteTransition(label = "Setting up").animateFloat(
        0f, 360f, infiniteRepeatable(tween(8_000, easing = LinearEasing)), label = "Logo turning",
    ).value
    Box(Modifier.graphicsLayer { scaleX = arrival.value; scaleY = arrival.value }, contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(size * 1.5f).graphicsLayer { rotationZ = turned + working }
                .background(MaterialTheme.colorScheme.tertiaryContainer, MaterialShapes.Cookie9Sided.toShape()),
        )
        HaydnLogo(size)
    }
}

@Composable
private fun SetupTitle(title: String, text: String, large: Boolean = false) {
    val type = MaterialTheme.typography
    Text(title, Modifier.semantics { heading() }, style = if (large) type.headlineLarge else type.headlineMedium, textAlign = TextAlign.Center)
    Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = type.bodyLarge, textAlign = TextAlign.Center)
}
