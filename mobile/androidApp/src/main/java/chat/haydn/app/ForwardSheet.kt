package chat.haydn.app

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import chat.haydn.shared.BetaConversation
import chat.haydn.shared.BetaMessage
import chat.haydn.shared.BetaTrustStatus
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.HaydnBetaController
import chat.haydn.shared.HaydnErrorCopy
import chat.haydn.shared.HaydnEvent
import kotlinx.coroutines.CancellationException

/** Something another app gave to Haydn. */
internal class SharedIn(val text: String?, val files: List<Uri>)

/** Null for anything that Haydn can't send. The text is cut to what fits into one message. */
internal fun sharedIn(intent: Intent?): SharedIn? {
    val files = when (intent?.action) {
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> return null
    }.filter { it.scheme == "content" }
    val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.trim()?.fitting(HaydnEvent.MAX_TEXT_BODY_BYTES / 4)?.ifEmpty { null }
    return if (files.isEmpty() && text == null) null else SharedIn(text, files)
}

/** At most this many characters, without half an emoji at the end. */
internal fun String.fitting(most: Int): String =
    if (length <= most) this else take(if (this[most - 1].isHighSurrogate()) most - 1 else most)

internal fun HaydnAppState.chatsToSendTo(): List<BetaConversation> = conversations.filter {
    it.isLocalCoppiceBacked && !it.isReadOnlyArchive && !it.isLocked && it.trustStatus != BetaTrustStatus.KEY_CHANGED
}

internal const val MOST_FORWARDS = 5

/** Chooses one chat, or up to [most]. */
@Composable
internal fun ChatPickerSheet(
    title: String, action: String, state: HaydnAppState, most: Int, onDismiss: () -> Unit, onPick: (List<String>) -> Unit,
) {
    val chats = remember(state.conversations) { state.chatsToSendTo() }
    var selected by remember { mutableStateOf(emptyList<String>()) }
    // A chat can be archived while this is open.
    val ids = selected.filter { id -> chats.any { it.id == id } }
    EditorSheet(title, busy = false, onDismiss, footer = {
        if (chats.isNotEmpty()) Button(
            onClick = { onPick(ids) }, enabled = ids.isNotEmpty(), modifier = SheetControl.padding(horizontal = 16.dp, vertical = 8.dp),
        ) { Text(action) }
    }) {
        if (chats.isEmpty()) SheetHint("Start a chat first. Then you can send this there.")
        else SheetGroup(if (most == 1) "Choose a chat" else "${ids.size} of $most selected") {
            chats.forEachIndexed { index, chat ->
                if (index != 0) SheetDivider()
                val chosen = chat.id in ids
                val enabled = chosen || most == 1 || ids.size < most
                Row(
                    SheetControl.toggleable(chosen, enabled, if (most == 1) Role.RadioButton else Role.Checkbox) { add ->
                        selected = if (most == 1) listOf(chat.id) else if (add) ids + chat.id else ids - chat.id
                    }.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (most == 1) RadioButton(chosen, onClick = null) else Checkbox(chosen, onCheckedChange = null, enabled = enabled)
                    Text(chat.title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                }
            }
        }
    }
}

/** What is left of [message] to send on, or null for a line about the chat itself or a file that is gone. */
internal fun BetaMessage.canBeForwarded(): Boolean = !isNotice && !hiddenLocally && !isDeleted && !viewOnce && when {
    voiceDurationMs != null -> !voiceObjectIdHex.isNullOrBlank() && !voiceKeyHex.isNullOrBlank() && !voiceSha256Hex.isNullOrBlank()
    fileName != null -> !fileObjectIdHex.isNullOrBlank() && !fileKeyHex.isNullOrBlank() && !fileSha256Hex.isNullOrBlank()
    else -> !text.isNullOrBlank()
}

/**
 * Sends [message] again as a new one, without saying who wrote it. A file is fetched once and encrypted anew for each chat,
 * so nobody there can tell where else it is. Returns what to tell the user, or null if everybody gets it.
 */
internal suspend fun HaydnBetaController.forward(from: BetaConversation, message: BetaMessage, to: List<String>): String? {
    suspend fun fetch(id: String?, key: String?, sha: String?) =
        downloadAndDecryptMedia(from.coppiceGroupIdHex, id.orEmpty(), key.orEmpty(), sha.orEmpty(), message.mediaMirrors)
    val voice = message.voiceDurationMs
    val file = message.fileName
    val bytes = when {
        voice != null -> fetch(message.voiceObjectIdHex, message.voiceKeyHex, message.voiceSha256Hex)
        file != null -> fetch(message.fileObjectIdHex, message.fileKeyHex, message.fileSha256Hex)
        else -> null
    }?.getOrElse { return HaydnErrorCopy.download(it) }
    try {
        val failed = to.filter { chat ->
            // Whoever sends the bytes may clear them.
            val sent = when {
                voice != null -> sendVoiceNote(chat, bytes!!.copyOf(), voice, emptyList(), message.voiceCaption)
                file != null -> sendFile(chat, file, message.fileMimeType ?: "application/octet-stream", bytes!!.copyOf(), message.text.orEmpty())
                else -> sendText(chat, message.text.orEmpty())
            }
            sent.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            sent.isFailure
        }
        if (failed.isEmpty()) return null
        val names = state.value.conversations.filter { it.id in failed }.joinToString { it.title }
        return "Couldn’t forward this to $names. Check the chat before trying again."
    } finally {
        bytes?.fill(0)
    }
}
