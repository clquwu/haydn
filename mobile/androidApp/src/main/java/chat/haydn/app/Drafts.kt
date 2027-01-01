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
import chat.haydn.shared.SpaceChat
import chat.haydn.shared.VoiceDraftState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * What was typed and not sent, for each chat and each channel of a Space. Outlives the screen and turning the phone, but
 * is in memory only: a draft can hold an invite or something private. Gone when the app locks.
 */
internal class Drafts : ViewModel() {
    private data class Place(val account: String, val space: String?, val chat: String)

    /** By chat, its first number. It gets another one after somebody set up Haydn on a new phone, and what was typed stays. */
    private val firstIds = HashMap<String, String>()

    private fun placeOf(account: String, chat: String) = Place(account, null, firstIds[chat] ?: chat)

    private val texts = HashMap<Place, TextFieldState>()
    private val sending = mutableStateListOf<TextFieldState>()
    /** Why the last send in a chat didn't go through, kept here so turning the phone doesn't hide it. */
    var problem by mutableStateOf<Pair<TextFieldState, String>?>(null)

    private val photos = HashMap<Place, ChosenPhotos>()

    /** Chosen for the next message in this chat or channel. */
    fun photosIn(account: String, chat: String) = photos.getOrPut(placeOf(account, chat)) { ChosenPhotos() }

    /** A photo that was opened once, for as long as it is on the screen. Turning the phone doesn't take it away. */
    var openedOnce by mutableStateOf<OpenedOnce?>(null)

    /** A video that is being watched. It goes on when the phone is turned, and closes when the app locks. */
    var openedVideo by mutableStateOf<OpenedVideo?>(null)

    /** A photo that fills the screen. It is loaded again when the phone is turned, and closes when the app locks. */
    var openedPhoto by mutableStateOf<OpenedPhoto?>(null)

    private var reply by mutableStateOf<Pair<Place, String>?>(null)

    /** The message that the next one in this chat answers. */
    fun replyIn(account: String, chat: String?): String? = reply?.takeIf { it.first == placeOf(account, chat.orEmpty()) }?.second

    fun startReply(account: String, chat: String, to: String) {
        reply = placeOf(account, chat) to to
    }

    fun forgetReply() {
        reply = null
    }

    /**
     * Once anything is sent, also a file or voice note. They can't answer a message, but the text after them isn't meant to
     * either. Meanwhile the user may have chosen to answer another one.
     */
    fun endReply(to: String?) {
        if (reply?.second == to) reply = null
    }

    fun inChat(account: String, chat: String) = texts.getOrPut(placeOf(account, chat)) { TextFieldState() }

    fun inSpace(account: String, space: String, channel: String) = texts.getOrPut(Place(account, space, channel)) { TextFieldState() }

    /** Drops those of chats, channels and accounts that are gone. */
    fun keepOnly(state: HaydnAppState) {
        val account = state.meAccountIdHex
        for (chat in state.conversations) if (chat.firstId.isNotEmpty()) firstIds[chat.id] = chat.firstId
        val chats = state.conversations.map { placeOf(account, it.id) }
        val channels = state.spaces.flatMap { space -> space.manifest.channels.map { Place(account, space.id, it.channelId) } }
        texts.keys.retainAll((chats + channels).toSet())
        if (problem?.first !in texts.values) problem = null
        photos.keys.retainAll { it.account == account && (it in chats || SpaceChat.of(it.chat) != null) }
    }

    /** One that is being sent stays until that worked. */
    fun clear() {
        texts.values.retainAll { it in sending }
        problem = null
        photos.clear()
        openedOnce = null
        openedVideo = null
        openedPhoto = null
        reply = null
    }

    fun isSending(draft: TextFieldState) = draft in sending

    /**
     * Goes on when the phone is turned or another channel opens. Otherwise a message could be saved and still be in the
     * composer, where the next tap sends it again.
     */
    fun send(draft: TextFieldState, scope: CoroutineScope = viewModelScope, work: suspend () -> Unit) {
        if (isSending(draft)) return
        if (problem?.first === draft) problem = null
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
internal class VoiceNote(context: Context, worker: Executor) {
    val recorder = AndroidVoiceRecorder(context, worker)
    var sending by mutableStateOf(false)
        private set
    private var gone = false
    val exists get() = recorder.state.value.phase != VoiceDraftState.Phase.IDLE

    /** The screen can show a chat for a moment longer than it exists. Nobody would turn the microphone off again then. */
    fun start() {
        if (!gone) recorder.startRecording()
    }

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

    /** For good, because its chat is gone. */
    fun end() {
        gone = true
        recorder.discard()
    }
}

/** One for all chats, so one recording has stopped before the next begins. */
private val recording: Executor = Executors.newSingleThreadExecutor { Thread(it, "haydn-voice-notes").apply { isDaemon = true } }

/**
 * Voice notes that aren't sent yet, for each chat. Each stays with its chat until it is sent or deleted, whatever is on
 * the screen meanwhile, also when the app locks. Turning the phone recreates the activity but not this.
 */
internal class VoiceNotes @JvmOverloads constructor(app: Application, private val worker: Executor = recording) : AndroidViewModel(app) {
    private val notes = HashMap<Pair<String, String>, VoiceNote>()

    fun inChat(account: String, chat: String) = notes.getOrPut(account to chat) { VoiceNote(getApplication(), worker) }

    /** Turns off the microphone and the sound. What was said stays, an old error doesn't. */
    fun pause() = notes.values.forEach {
        it.recorder.clearError()
        it.recorder.stopForReview()
        it.recorder.stopReview()
    }

    /** Like [pause], and returns once the microphone is free. A call needs it for itself. */
    suspend fun letGo() {
        pause()
        withContext(worker.asCoroutineDispatcher()) {}
    }

    /** Deletes those of chats and accounts that are gone. */
    fun keepOnly(state: HaydnAppState) {
        val chats = state.conversations.mapTo(HashSet()) { state.meAccountIdHex to it.id }
        val spaces = state.spaces.mapTo(HashSet()) { it.id }
        fun isInSpace(place: Pair<String, String>) = place.first == state.meAccountIdHex && SpaceChat.of(place.second)?.spaceId in spaces
        notes.entries.removeAll { (place, note) -> (place !in chats && !isInSpace(place) && !note.sending).also { if (it) note.end() } }
    }

    override fun onCleared() = notes.values.forEach { it.end() }
}
