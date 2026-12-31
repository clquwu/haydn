@file:OptIn(ExperimentalMaterial3Api::class, androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package chat.haydn.app

import androidx.compose.material.icons.rounded.EditNote
import android.content.ClipData
import android.widget.Toast
import android.os.Build
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.GroupAdd
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.SecureFlagPolicy
import chat.haydn.shared.ChatInput
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.OpenInvite
import chat.haydn.shared.PendingHandleRequest
import chat.haydn.shared.PendingInviteRequest
import chat.haydn.ui.haydn.HaydnReveal
import chat.haydn.ui.haydn.haydnFadeScale
import chat.haydn.ui.haydn.haydnHorizontalSlide
import chat.haydn.ui.variants.codex.Mono
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop

enum class InviteTab { Invite, Join, Requests }

/** Android 13 and newer don't show the text itself then, and keyboards shouldn't keep it. */
internal fun Context.copySensitive(label: String, text: String) {
    val clip = ClipData.newPlainText(label, text)
    clip.description.extras = PersistableBundle().apply {
        putBoolean("android.content.extra.IS_SENSITIVE", true)
    }
    getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

internal fun copyMessage(context: Context, text: String) {
    context.copySensitive("Message", text)
    // Android 13 and newer show what was copied by themselves.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
}

@Composable
internal fun InvitesAndRequestsSheet(
    state: HaydnAppState,
    initialTab: InviteTab,
    form: JoinForm,
    progress: String?,
    actionError: String?,
    onClearError: () -> Unit,
    onDismiss: () -> Unit,
    onCreateInvite: () -> Unit,
    onTakeBackInvite: (token: String) -> Unit,
    onOpenNotes: () -> Unit,
    onCreateGroup: (String, List<String>) -> Unit,
    onShareInviteLink: (String) -> Unit,
    onAcceptRequest: (PendingInviteRequest) -> Unit,
    onDeclineRequest: (String) -> Unit,
    onReserveCode: (token: String, intro: String) -> Unit,
    onSendHandleRequest: (handle: String, intro: String) -> Unit,
    onDecideHandleRequest: (req: PendingHandleRequest, accept: Boolean, block: Boolean) -> Unit,
) {
    val input = form.input
    var tab by remember(initialTab, form) {
        mutableStateOf(if (input.text.isBlank()) initialTab else InviteTab.Join)
    }
    val target = remember(input.text) { ChatInput.classify(input.text.toString()) }
    LaunchedEffect(input) {
        snapshotFlow { input.text }.drop(1).collect { onClearError() }
    }
    val focus = LocalFocusManager.current
    val motion = MaterialTheme.motionScheme
    val end = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val count = state.pendingRequests.size + state.pendingHandleRequests.size
    val busy = progress != null
    val scroll = rememberScrollState()
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    // Background reconciliation belongs in Settings. It can run every few seconds.
    val error = actionError ?: state.lastError?.takeUnless { it.startsWith("Sync issues:") }
    LaunchedEffect(tab, progress, actionError, form) { scroll.scrollTo(0) }

    var newGroup by remember(initialTab, form) { mutableStateOf(false) }
    if (newGroup) {
        NewGroupSheet(
            state, progress, actionError,
            onDismiss = {
                newGroup = false
                onClearError()
            },
            onCreate = onCreateGroup,
        )
        return
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = colors.surfaceContainerLow,
        sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
        // Whoever has a picture of the QR code can use the invite.
        properties = ModalBottomSheetProperties(securePolicy = SecureFlagPolicy.SecureOn),
    ) {
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(scroll)
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // Let the pills wrap at large font scales instead of clipping the request count.
            FlowRow(
                Modifier.fillMaxWidth().selectableGroup()
                    .background(colors.surfaceContainerHigh, RoundedCornerShape(28.dp)).padding(4.dp),
                maxItemsInEachRow = if (LocalDensity.current.fontScale > 1.4f) 2 else 3,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                InviteTab.entries.forEach { option ->
                    val selected = option == tab
                    val fill by animateColorAsState(
                        if (selected) colors.primaryContainer else colors.surfaceContainerHigh,
                        motion.fastEffectsSpec(),
                    )
                    val ink by animateColorAsState(
                        if (selected) colors.onPrimaryContainer else colors.onSurface,
                        motion.fastEffectsSpec(),
                    )
                    val outline by animateColorAsState(
                        if (selected) colors.primary else colors.surfaceContainerHigh,
                        motion.fastEffectsSpec(),
                    )
                    val label = if (option == InviteTab.Requests && count > 0) "Requests ($count)" else option.name
                    Box(
                        Modifier.weight(if (option == InviteTab.Requests) 1.5f else 1f)
                            .clip(CircleShape)
                            .background(fill)
                            .border(1.dp, outline, CircleShape)
                            .selectable(selected, enabled = !busy, role = Role.Tab) {
                                if (!selected) {
                                    focus.clearFocus()
                                    onClearError()
                                    tab = option
                                }
                            }
                            .heightIn(min = 48.dp).padding(horizontal = 8.dp, vertical = 6.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label, style = type.labelLarge, textAlign = TextAlign.Center,
                            color = ink,
                        )
                    }
                }
            }

            InlineFeedback(progress ?: error, isError = progress == null, loading = progress != null)

            if (tab == InviteTab.Invite) {
                FilledTonalButton(
                    onClick = {
                        onClearError()
                        newGroup = true
                    },
                    enabled = !busy,
                    modifier = SheetControl,
                ) {
                    Icon(Icons.Rounded.GroupAdd, null)
                    Spacer(Modifier.width(8.dp))
                    Text("New group")
                }
                OutlinedButton(onOpenNotes, SheetControl, enabled = !busy) {
                    Icon(Icons.Rounded.EditNote, null)
                    Spacer(Modifier.width(8.dp))
                    Text("Note to self")
                }
            }

            AnimatedContent(
                targetState = tab,
                modifier = Modifier.fillMaxWidth(),
                transitionSpec = {
                    motion.haydnHorizontalSlide(if (targetState.ordinal > initialState.ordinal) end else -end)
                },
                label = "Start a chat",
            ) { page ->
                val disabled = busy || page != tab
                when (page) {
                    InviteTab.Invite -> CreateInvitePanel(state, disabled, onCreateInvite, onTakeBackInvite, onShareInviteLink)
                    InviteTab.Join -> {
                        val intro = remember(form, target) { form.helloFor(target) }
                        AddSomeoneCard(
                            input = input, target = target,
                            intro = intro,
                            busy = disabled,
                            onSend = {
                                when (target) {
                                    is ChatInput.Invite -> onReserveCode(target.prefill, intro.text.toString())
                                    is ChatInput.Username -> onSendHandleRequest(target.handle, intro.text.toString())
                                    null -> Unit
                                }
                            },
                        )
                    }
                    InviteTab.Requests -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (count == 0) {
                            Text(
                                "No pending requests", Modifier.fillMaxWidth().padding(vertical = 56.dp),
                                style = type.titleMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center,
                            )
                        }
                        state.pendingRequests.forEach { req ->
                            PendingRequestCard(
                                req.joinerDisplayName, "Via invite link", req.introText, disabled,
                                onAccept = { onAcceptRequest(req) },
                                onDecline = { onDeclineRequest(req.token) },
                            )
                        }
                        state.pendingHandleRequests.forEach { req ->
                            PendingRequestCard(
                                req.senderDisplayName, "Via @${req.handle}", req.introText, disabled,
                                onAccept = { onDecideHandleRequest(req, true, false) },
                                onDecline = { onDecideHandleRequest(req, false, false) },
                                onBlock = { onDecideHandleRequest(req, false, true) },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CreateInvitePanel(
    state: HaydnAppState,
    busy: Boolean,
    onCreate: () -> Unit,
    onTakeBack: (token: String) -> Unit,
    onShare: (String) -> Unit,
) {
    val link = state.activeInviteLink
    val code = state.activeInviteCode
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    var copied by remember(link) { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            delay(3_000)
            copied = false
        }
    }
    Column(
        Modifier.fillMaxWidth().animateContentSize(MaterialTheme.motionScheme.fastSpatialSpec()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            "Share this link or QR code with one person. They can use it once, within 7 days.",
            style = type.bodyMedium, textAlign = TextAlign.Center, color = colors.onSurfaceVariant,
        )
        if (link == null || code == null) {
            Button(modifier = SheetControl, onClick = onCreate, enabled = !busy) {
                Text("Create one-time invite")
            }
        } else {
            Card(modifier = Modifier.fillMaxWidth(), shape = SheetShape, colors = CardDefaults.cardColors(containerColor = colors.surfaceContainer)) {
                Column(
                    Modifier.fillMaxWidth().padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    HaydnQrPlate(payload = link, size = 216.dp, description = "One-time invite QR code")
                    Text("Invite code", style = type.labelMedium, color = colors.onSurfaceVariant)
                    Text(
                        code.chunked(4).joinToString(" "),
                        fontFamily = Mono, style = type.bodyMedium, textAlign = TextAlign.Center,
                    )
                    HorizontalDivider()
                    Text(
                        link.substringBefore('#'), style = type.bodyMedium, color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            modifier = SheetControl,
                            enabled = !busy,
                            onClick = {
                                // Always copy both pins, even though the displayed address is abbreviated.
                                context.copySensitive("Haydn invite", link)
                                copied = true
                            },
                        ) {
                            Text(
                                if (copied) "Copied" else "Copy link",
                                Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                        Button(modifier = SheetControl, onClick = { onShare(link) }, enabled = !busy) {
                            Icon(Icons.Rounded.Share, null, Modifier.size(22.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Share")
                        }
                    }
                }
            }
            OutlinedButton(modifier = SheetControl, onClick = onCreate, enabled = !busy) { Text("New invite") }
        }
        // Not only the one above: each one works until somebody uses it.
        if (state.openInvites.isNotEmpty()) OpenInvites(state.openInvites, shown = code, busy, onTakeBack)
    }
}

@Composable
private fun OpenInvites(invites: List<OpenInvite>, shown: String?, busy: Boolean, onTakeBack: (token: String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val time = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    Card(Modifier.fillMaxWidth(), shape = SheetShape, colors = CardDefaults.cardColors(containerColor = colors.surfaceContainer)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Open invites", Modifier.semantics { heading() }, style = type.titleMedium)
            Text("Nobody has used these yet. If you take one back, its link stops working.", style = type.bodyMedium, color = colors.onSurfaceVariant)
            for (invite in invites) key(invite.token) {
                val made = time.format(Date(invite.madeAtMs))
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(if (invite.token == shown) "The one above" else "From $made", style = type.bodyLarge)
                        Text("Ends ${time.format(Date(invite.endsAtMs))}", style = type.bodyMedium, color = colors.onSurfaceVariant)
                    }
                    TextButton(
                        onClick = { onTakeBack(invite.token) },
                        enabled = !busy,
                        modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "Take back the invite from $made" },
                    ) { Text("Take back") }
                }
            }
        }
    }
}

@Composable
private fun AddSomeoneCard(
    input: TextFieldState,
    target: ChatInput?,
    intro: TextFieldState,
    busy: Boolean,
    onSend: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    var pasteFailed by remember(input.text) { mutableStateOf(false) }
    val needsFullLink = target is ChatInput.Invite && target.needsFullLink
    val notice = when (target) {
        is ChatInput.Invite -> "Your hello is sealed before sending."
        is ChatInput.Username -> "Your hello and your name are sealed for the account that your server names for this username. Compare your security codes in the chat to be sure it’s the right person."
        null -> "Paste an invite link from a friend, or type their exact username."
    }
    val action = when (target) {
        is ChatInput.Invite -> "Send private request"
        is ChatInput.Username -> "Send request to ${target.prefill}"
        null -> "Send request"
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = SheetShape,
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainer),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Add someone", Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium)
            SheetTextField(
                state = input,
                label = "Invite link or exact username",
                supportingText = {
                    Text(
                        when {
                            pasteFailed -> "Copy a link or username first, then tap Paste."
                            needsFullLink -> "Ask your friend for the full invite link or scan their QR code."
                            else -> "Paste an invite link or type a username like @alice"
                        },
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                },
                trailingIcon = {
                    IconButton(
                        enabled = !busy,
                        onClick = {
                            // Only plain text, only on tap. Never resolve a clipboard URI.
                            val text = runCatching {
                                context.getSystemService(ClipboardManager::class.java)
                                    .primaryClip?.getItemAt(0)?.text?.toString()?.trim()
                            }.getOrNull()
                            pasteFailed = text.isNullOrBlank()
                            if (!text.isNullOrBlank()) input.setTextAndPlaceCursorAtEnd(text)
                        },
                    ) { Icon(Icons.Rounded.ContentPaste, "Paste") }
                },
                singleLine = true,
                enabled = !busy,
                keyboardOptions = KeyboardOptions(
                    autoCorrectEnabled = false, keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next,
                ),
            )
            InlineFeedback(notice)
            val canIntroduce = target != null && !needsFullLink
            HaydnReveal(canIntroduce) {
                val visibleIntro = rememberExitFrame(canIntroduce, intro)
                key(visibleIntro) {
                    SheetTextField(
                        state = visibleIntro,
                        inputTransformation = IntroLimit,
                        label = "Say hello",
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false),
                        enabled = canIntroduce && !busy,
                    )
                }
            }
            Button(
                onClick = onSend,
                enabled = !busy && canIntroduce && intro.text.isNotBlank(),
                modifier = SheetControl,
                colors = ButtonDefaults.buttonColors(
                    disabledContainerColor = colors.surfaceContainerHigh,
                    disabledContentColor = colors.onSurfaceVariant,
                ),
            ) {
                AnimatedContent(
                    targetState = action,
                    contentKey = { it.substringBefore(" @") },
                    transitionSpec = { motion.haydnFadeScale() },
                    label = "Request action",
                ) { Text(it, textAlign = TextAlign.Center) }
            }
        }
    }
}

@Composable
private fun PendingRequestCard(
    name: String,
    source: String,
    intro: String,
    busy: Boolean,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
    onBlock: (() -> Unit)? = null,
) {
    Card(modifier = Modifier.fillMaxWidth(), shape = SheetShape, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium)
            Text(source, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(intro, style = MaterialTheme.typography.bodyMedium)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(modifier = SheetControl, onClick = onAccept, enabled = !busy) { Text("Accept") }
                OutlinedButton(modifier = SheetControl, onClick = onDecline, enabled = !busy) { Text("Decline") }
                if (onBlock != null) TextButton(modifier = SheetControl, onClick = onBlock, enabled = !busy) { Text("Block") }
            }
        }
    }
}
