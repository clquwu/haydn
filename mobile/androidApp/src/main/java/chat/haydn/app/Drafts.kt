package chat.haydn.app

import android.app.Application
import android.content.Context
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import chat.haydn.shared.AndroidVoiceRecorder
import chat.haydn.shared.HaydnAppState
import chat.haydn.shared.VoiceDraftState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * What was typed and not sent, for each chat and each channel of a Space. Outlives the screen and turning the phone, but
 * is in memory only: a draft can hold an invite or something private. Gone when the app locks.
 */
internal class Drafts : ViewModel() {
    private data class Place(val account: String, val space: String?, val chat: String)

    private val texts = HashMap<Place, TextFieldState>()
    private val sending = mutableStateListOf<TextFieldState>()

    /** The message of the open chat that the next one answers. */
    var replyTargetMessageId by mutableStateOf<String?>(null)

    fun inChat(account: String, chat: String) = texts.getOrPut(Place(account, null, chat)) { TextFieldState() }

    fun inSpace(account: String, space: String, channel: String) = texts.getOrPut(Place(account, space, channel)) { TextFieldState() }

    /** Drops those of chats, channels and accounts that are gone. */
    fun keepOnly(state: HaydnAppState) {
        val account = state.meAccountIdHex
        val chats = state.conversations.map { Place(account, null, it.id) }
        val channels = state.spaces.flatMap { space -> space.manifest.channels.map { Place(account, space.id, it.channelId) } }
        texts.keys.retainAll((chats + channels).toSet())
    }

    /** One that is being sent stays until that worked. */
    fun clear() {
        texts.values.retainAll { it in sending }
        replyTargetMessageId = null
    }

    fun isSending(draft: TextFieldState) = draft in sending

    /**
     * Goes on when the phone is turned or another channel opens. Otherwise a message could be saved and still be in the
     * composer, where the next tap sends it again.
     */
    fun send(draft: TextFieldState, scope: CoroutineScope = viewModelScope, work: suspend () -> Unit) {
        if (isSending(draft)) return
        sending += draft
        scope.launch {
            try {
                work()
            } finally {
                sending -= draft
            }
        }
    }
}

/** The voice note of one chat that isn't sent yet. */
internal class VoiceNote(context: Context) {
    val recorder = AndroidVoiceRecorder(context)
    var sending by mutableStateOf(false)
        private set
    val exists get() = recorder.state.value.phase != VoiceDraftState.Phase.IDLE

    fun send(scope: CoroutineScope, work: suspend () -> Unit) {
        if (sending) return
        sending = true
        scope.launch {
            try {
                work()
            } finally {
                sending = false
            }
        }
    }

    /** While it is being sent nothing happens: if that fails, it has to be there for another try. */
    fun discard() {
        if (!sending) recorder.discard()
    }
}

/**
 * Voice notes that aren't sent yet, for each chat. Each stays with its chat until it is sent or deleted, whatever is on
 * the screen meanwhile, also when the app locks. Turning the phone recreates the activity but not this.
 */
internal class VoiceNotes(app: Application) : AndroidViewModel(app) {
    private val notes = HashMap<Pair<String, String>, VoiceNote>()

    fun inChat(account: String, chat: String) = notes.getOrPut(account to chat) { VoiceNote(getApplication()) }

    /** Turns off the microphone and the sound. What was said stays, an old error doesn't. */
    fun pause() = notes.values.forEach {
        if (!it.exists) it.discard()
        it.recorder.stopForReview()
        it.recorder.pauseReview()
    }

    /** Deletes those of chats and accounts that are gone. */
    fun keepOnly(state: HaydnAppState) {
        val chats = state.conversations.mapTo(HashSet()) { state.meAccountIdHex to it.id }
        notes.entries.removeAll { (place, note) -> (place !in chats && !note.sending).also { if (it) note.discard() } }
    }

    override fun onCleared() = notes.values.forEach { it.recorder.discard() }
}
