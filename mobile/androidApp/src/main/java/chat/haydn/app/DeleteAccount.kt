package chat.haydn.app

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chat.haydn.shared.*
import chat.haydn.ui.haydn.HaydnTheme

@Composable
internal fun DeleteAccountSheet(state: HaydnAppState, controller: HaydnBetaController, onDismiss: () -> Unit) {
    val activity = LocalActivity.current as MainActivity
    val action = rememberEditorAction()
    val owned = state.spaces.filter { it.isMine }
    val ownedIds = owned.map { it.id }.toSet()
    // Both start again when a Space comes or goes while this is open.
    var agreed by remember(ownedIds) { mutableStateOf(owned.isEmpty()) }
    var asking by remember(ownedIds) { mutableStateOf(false) }
    // Somebody may just have handed over a Space.
    LaunchedEffect(Unit) { controller.refreshSpacesAndDigests() }
    EditorSheet("Delete account", action.busy, onDismiss) {
        Part("What goes", "Your account, username, requests, invites, backups and files on the servers this phone knows. " +
            "Your name and what you wrote in other people’s Spaces. Everything Haydn keeps on this phone.")
        Part("What stays", "Messages and files that people already received. " +
            "Haydn’s program on the servers keeps your account ID, so the account can’t come back. For about a year it can also keep a note that your phone signed, with the public keys of your devices. Their encrypted backups are gone after about 9 days.")
        Part("You can’t undo this", "Your 24 recovery words won’t bring the account back.")
        if (owned.isNotEmpty()) {
            Part("Spaces you own", owned.joinToString("\n") { it.name })
            SheetHint("They are deleted for all their members. To keep one, first give it to somebody else: open it, then Space info and members, Members, Transfer ownership.")
            Row(
                SheetControl.toggleable(agreed, !action.busy, Role.Checkbox) { agreed = it },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Checkbox(agreed, onCheckedChange = null, enabled = !action.busy)
                Text(if (owned.size == 1) "Delete this Space too" else "Delete these ${owned.size} Spaces too", Modifier.weight(1f))
            }
        }
        action.Feedback()
        TextButton({ asking = true }, SheetControl, enabled = agreed && !action.busy,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Delete my account") }
    }
    if (asking) AlertDialog(
        onDismissRequest = { asking = false },
        title = { Text("Delete your account?") },
        text = { Text("Your account and everything in this app will be gone for good.") },
        confirmButton = {
            TextButton({
                asking = false
                action.run("Deleting…", "Could not delete your account. Check your connection and try again.") {
                    authenticateForLoginOrLinking(activity, state, AuthAction.RECOVERY_WORDS, "Delete account", "Confirm your identity to delete your account.")
                        .getOrThrow()
                    controller.deleteAccount(ownedIds).getOrThrow()
                    null
                }
            }, Modifier.heightIn(min = 48.dp)) { Text("Delete for good") }
        },
        dismissButton = { TextButton({ asking = false }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
    )
}

@Composable
private fun Part(title: String, text: String) = Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleSmall)
    Text(text, style = MaterialTheme.typography.bodyMedium)
}

/** Instead of the app, from the moment the servers are asked until the phone is erased. */
@Composable
internal fun AccountDeletionScreen(deletion: AccountDeletion, controller: HaydnBetaController) {
    val deleting by controller.deletingAccount.collectAsState()
    val state by controller.state.collectAsState()
    val action = rememberEditorAction()
    var erase by remember { mutableStateOf(false) }
    HaydnTheme {
        Surface(Modifier.fillMaxSize()) {
            Column(
                Modifier.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState()).padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(deletion.title(deleting), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                if (deleting) {
                    InlineFeedback("Asking each server to delete it. Keep Haydn open.", isError = false, loading = true)
                    return@Column
                }
                if (!deletion.onlyPhoneIsLeft) {
                    Text("These servers didn’t confirm it, so they may still have your account:")
                    deletion.waitingFor.forEach { Text(it, style = MaterialTheme.typography.titleMedium) }
                    SheetHint("A server may be down. You can try again later. Until then, Haydn doesn’t send or receive anything.")
                }
                if (deletion.handedOver.isNotEmpty()) {
                    Text("You are now also the owner of ${deletion.handedOver.values.joinToString()}. “Try again” deletes ${if (deletion.handedOver.size == 1) "it" else "them"} for all members too.")
                }
                if (deletion.canBeUndone) deletion.spacesNotes(state.spaces.map { it.id }).forEach { Text(it) }
                action.Feedback()
                Button({
                    action.run("Trying again…", "That didn’t work. Unlock your phone, check your connection and try again.") {
                        (if (deletion.onlyPhoneIsLeft) controller.eraseThisPhone() else controller.deleteAccount(null)).getOrThrow()
                        null
                    }
                }, SheetControl, enabled = !action.busy) { Text("Try again") }
                if (deletion.canBeUndone) OutlinedButton({
                    action.run("Asking the servers…", "That didn’t work. Unlock your phone and try again.") {
                        controller.keepAccount()
                        null
                    }
                }, SheetControl, enabled = !action.busy) { Text("Keep my account") }
                if (!deletion.onlyPhoneIsLeft) TextButton({ erase = true }, SheetControl, enabled = !action.busy,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text("Erase this phone anyway") }
            }
        }
        if (erase) AlertDialog(
            onDismissRequest = { erase = false },
            title = { Text("Erase Haydn on this phone?") },
            text = {
                Text(
                    "Your account may stay on these servers:\n${deletion.waitingFor.joinToString("\n")}\n" +
                        "Once this phone is erased, it can’t ask them again.",
                    Modifier.verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton({
                    erase = false
                    action.run("Erasing…", "That didn’t work. Unlock your phone and try again.") {
                        controller.eraseThisPhone().getOrThrow()
                        null
                    }
                }, Modifier.heightIn(min = 48.dp)) { Text("Erase this phone") }
            },
            dismissButton = { TextButton({ erase = false }, Modifier.heightIn(min = 48.dp)) { Text("Cancel") } },
        )
    }
}

private val AccountDeletion.onlyPhoneIsLeft get() = erasing || waitingFor.isEmpty()
private val AccountDeletion.canBeUndone get() = !begun && !erasing

/** What doesn't come back when the user keeps the account. [here] are the Spaces that are still on this phone. */
internal fun AccountDeletion.spacesNotes(here: List<String>): List<String> {
    val (unsure, gone) = spaces.entries.partition { it.key in here }
    fun note(start: String, some: List<Map.Entry<String, String>>) = if (some.isEmpty()) null else "$start: ${some.joinToString { it.value }}"
    return listOfNotNull(note("Already deleted for all members", gone), note("May already be deleted for all members", unsure))
}

internal fun AccountDeletion.title(deleting: Boolean): String = when {
    deleting -> "Deleting your account"
    onlyPhoneIsLeft -> "This phone isn’t erased yet"
    begun -> "Your account isn’t deleted everywhere yet"
    unsure.isNotEmpty() -> "Your account may already be deleted"
    else -> "Your account wasn’t deleted"
}
